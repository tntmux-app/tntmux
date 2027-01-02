import CoreGraphics
import CoreText
import Foundation
import Metal

/// Cache key identifying one rasterized glyph variant inside [`CoreTextGlyphAtlas`].
public struct GlyphKey: Hashable, Sendable {
    public let text: String
    public let bold: Bool
    public let italic: Bool
    /// Display column span (`1` for standard cells, `2` for wide CJK/emoji cells).
    public let cellWidthUnits: UInt8

    public init(text: String, bold: Bool = false, italic: Bool = false, cellWidthUnits: UInt8 = 1) {
        self.text = text
        self.bold = bold
        self.italic = italic
        self.cellWidthUnits = cellWidthUnits == 2 ? 2 : 1
    }
}

/// UV placement and color-mode metadata for one cached glyph inside an atlas texture.
public struct GlyphAtlasEntry: Sendable, Equatable {
    public let uvRect: CGRect
    public let pixelSize: CGSize
    public let isColor: Bool
    public let isEmpty: Bool

    public static let empty = GlyphAtlasEntry(
        uvRect: .zero,
        pixelSize: .zero,
        isColor: false,
        isEmpty: true
    )

    public init(uvRect: CGRect, pixelSize: CGSize, isColor: Bool, isEmpty: Bool = false) {
        self.uvRect = uvRect
        self.pixelSize = pixelSize
        self.isColor = isColor
        self.isEmpty = isEmpty
    }
}

/// Pure deterministic shelf packer with bounded capacity and eviction tracking.
///
/// Packs variable-width, shelf-height glyph bitmaps with a 1-pixel gutter into a fixed-size square
/// atlas. When space runs out, `allocate` returns `nil` so the owning atlas can evict stale entries
/// and increment its generation version.
public struct ShelfAtlasPacker: Sendable, Equatable {
    public struct Allocation: Sendable, Equatable {
        public let x: Int
        public let y: Int
        public let width: Int
        public let height: Int
    }

    public let atlasWidth: Int
    public let atlasHeight: Int
    public let padding: Int

    private var cursorX: Int
    private var cursorY: Int
    private var shelfHeight: Int

    public init(atlasWidth: Int = 1024, atlasHeight: Int = 1024, padding: Int = 1) {
        self.atlasWidth = max(16, atlasWidth)
        self.atlasHeight = max(16, atlasHeight)
        self.padding = max(0, padding)
        self.cursorX = self.padding
        self.cursorY = self.padding
        self.shelfHeight = 0
    }

    public mutating func allocate(width: Int, height: Int) -> Allocation? {
        guard width > 0, height > 0 else { return nil }
        guard width + padding * 2 <= atlasWidth, height + padding * 2 <= atlasHeight else {
            return nil
        }

        if cursorX + width + padding > atlasWidth {
            cursorX = padding
            cursorY += shelfHeight + padding
            shelfHeight = 0
        }
        if cursorY + height + padding > atlasHeight {
            return nil
        }

        let allocation = Allocation(x: cursorX, y: cursorY, width: width, height: height)
        cursorX += width + padding
        shelfHeight = max(shelfHeight, height)
        return allocation
    }

    public mutating func reset() {
        cursorX = padding
        cursorY = padding
        shelfHeight = 0
    }
}

/// Rasterized CPU pixel bitmap returned by [`CoreTextGlyphRasterizer`].
public struct RasterizedGlyph: Sendable, Equatable {
    public let width: Int
    public let height: Int
    /// `true` for 4-byte-per-pixel premultiplied BGRA8 emoji, `false` for 1-byte R8 alpha mask.
    public let isColor: Bool
    public let bytesPerRow: Int
    public let pixels: [UInt8]
    public let isEmpty: Bool

    public static let empty = RasterizedGlyph(
        width: 0,
        height: 0,
        isColor: false,
        bytesPerRow: 0,
        pixels: [],
        isEmpty: true
    )
}

/// CoreText font metrics and glyph rasterizer supporting Retina scale, fallback fonts, CJK wide
/// glyphs, color emoji, and seamless box-drawing / block elements.
public final class CoreTextGlyphRasterizer: @unchecked Sendable {
    public let fontSizePoints: CGFloat
    public let backingScale: CGFloat
    public let metrics: CellMetrics

    private let baseFont: CTFont
    private let boldFont: CTFont
    private let italicFont: CTFont
    private let boldItalicFont: CTFont
    private let ascentPoints: CGFloat
    private let descentPoints: CGFloat

    public init(fontSizePoints: CGFloat = 13.0, backingScale: CGFloat = 2.0) {
        let clampedSize = min(max(fontSizePoints, 7.0), 72.0)
        let clampedScale = max(1.0, backingScale)
        self.fontSizePoints = clampedSize
        self.backingScale = clampedScale

        let regular: CTFont =
            CTFontCreateUIFontForLanguage(.userFixedPitch, clampedSize, nil)
            ?? CTFontCreateWithName("Menlo" as CFString, clampedSize, nil)
        self.baseFont = regular
        self.boldFont =
            CTFontCreateCopyWithSymbolicTraits(regular, 0, nil, .traitBold, .traitBold) ?? regular
        self.italicFont =
            CTFontCreateCopyWithSymbolicTraits(regular, 0, nil, .traitItalic, .traitItalic)
            ?? regular
        let bothTraits: CTFontSymbolicTraits = [.traitBold, .traitItalic]
        self.boldItalicFont =
            CTFontCreateCopyWithSymbolicTraits(regular, 0, nil, bothTraits, bothTraits)
            ?? self.boldFont

        let ascent = ceil(CTFontGetAscent(regular) * clampedScale) / clampedScale
        let descent = ceil(CTFontGetDescent(regular) * clampedScale) / clampedScale
        let leading = ceil(max(0, CTFontGetLeading(regular)) * clampedScale) / clampedScale
        self.ascentPoints = ascent
        self.descentPoints = descent

        var sampleChar: UniChar = 0x4D  // 'M'
        var glyph: CGGlyph = 0
        var advance = CGSize.zero
        if CTFontGetGlyphsForCharacters(regular, &sampleChar, &glyph, 1) {
            CTFontGetAdvancesForGlyphs(regular, .horizontal, &glyph, &advance, 1)
        }
        let rawCellWidth = advance.width > 0 ? advance.width : clampedSize * 0.6
        let cellWidth = max(1.0, ceil(rawCellWidth * clampedScale) / clampedScale)
        let cellHeight = max(1.0, ceil((ascent + descent + leading) * clampedScale) / clampedScale)
        self.metrics = CellMetrics(
            cellWidth: cellWidth,
            cellHeight: cellHeight,
            baselineOffset: ascent,
            backingScale: clampedScale
        )
    }

    /// Rasterizes `key` into either an R8 alpha mask or a premultiplied BGRA8 color bitmap.
    public func rasterize(_ key: GlyphKey) -> RasterizedGlyph {
        let trimmedBlank = key.text.isEmpty || key.text == " "
        if trimmedBlank {
            return .empty
        }

        let widthPx = max(
            1,
            Int(ceil(metrics.cellWidth * CGFloat(key.cellWidthUnits) * backingScale))
        )
        let heightPx = max(1, Int(ceil(metrics.cellHeight * backingScale)))

        if let boxBitmap = rasterizeGeometricBoxOrBlock(
            text: key.text,
            widthPx: widthPx,
            heightPx: heightPx
        ) {
            return boxBitmap
        }

        let styledBase = fontFor(bold: key.bold, italic: key.italic)
        let cfText = key.text as CFString
        let fallbackFont = CTFontCreateForString(
            styledBase,
            cfText,
            CFRange(location: 0, length: CFStringGetLength(cfText))
        )
        let isColor = CTFontGetSymbolicTraits(fallbackFont).contains(.traitColorGlyphs)

        let baselineFromBottomPx = descentPoints * backingScale
        let attributes: [CFString: Any]
        if isColor {
            attributes = [kCTFontAttributeName: fallbackFont]
        } else {
            let white = CGColor(gray: 1.0, alpha: 1.0)
            attributes = [
                kCTFontAttributeName: fallbackFont,
                kCTForegroundColorAttributeName: white,
            ]
        }
        guard
            let attrString = CFAttributedStringCreate(
                kCFAllocatorDefault,
                cfText,
                attributes as CFDictionary
            )
        else {
            return .empty
        }
        let line = CTLineCreateWithAttributedString(attrString)

        if isColor {
            let bytesPerRow = widthPx * 4
            var pixels = [UInt8](repeating: 0, count: bytesPerRow * heightPx)
            let bitmapInfo =
                CGBitmapInfo.byteOrder32Little.rawValue
                | CGImageAlphaInfo.premultipliedFirst.rawValue
            let colorSpace = CGColorSpaceCreateDeviceRGB()
            pixels.withUnsafeMutableBytes { raw in
                guard
                    let context = CGContext(
                        data: raw.baseAddress,
                        width: widthPx,
                        height: heightPx,
                        bitsPerComponent: 8,
                        bytesPerRow: bytesPerRow,
                        space: colorSpace,
                        bitmapInfo: bitmapInfo
                    )
                else { return }
                context.setAllowsAntialiasing(true)
                context.setShouldAntialias(true)
                context.setAllowsFontSmoothing(false)
                context.textMatrix = .identity
                context.scaleBy(x: backingScale, y: backingScale)
                context.textPosition = CGPoint(x: 0, y: descentPoints)
                CTLineDraw(line, context)
            }
            return RasterizedGlyph(
                width: widthPx,
                height: heightPx,
                isColor: true,
                bytesPerRow: bytesPerRow,
                pixels: pixels,
                isEmpty: !pixels.contains(where: { $0 != 0 })
            )
        } else {
            let bytesPerRow = widthPx
            var pixels = [UInt8](repeating: 0, count: bytesPerRow * heightPx)
            let colorSpace = CGColorSpaceCreateDeviceGray()
            pixels.withUnsafeMutableBytes { raw in
                guard
                    let context = CGContext(
                        data: raw.baseAddress,
                        width: widthPx,
                        height: heightPx,
                        bitsPerComponent: 8,
                        bytesPerRow: bytesPerRow,
                        space: colorSpace,
                        bitmapInfo: CGImageAlphaInfo.none.rawValue
                    )
                else { return }
                context.setAllowsAntialiasing(true)
                context.setShouldAntialias(true)
                context.setAllowsFontSmoothing(false)
                context.textMatrix = .identity
                context.scaleBy(x: backingScale, y: backingScale)
                context.textPosition = CGPoint(x: 0, y: baselineFromBottomPx / backingScale)
                CTLineDraw(line, context)
            }
            return RasterizedGlyph(
                width: widthPx,
                height: heightPx,
                isColor: false,
                bytesPerRow: bytesPerRow,
                pixels: pixels,
                isEmpty: !pixels.contains(where: { $0 != 0 })
            )
        }
    }

    private func fontFor(bold: Bool, italic: Bool) -> CTFont {
        switch (bold, italic) {
        case (false, false): baseFont
        case (true, false): boldFont
        case (false, true): italicFont
        case (true, true): boldItalicFont
        }
    }

    /// Draws pixel-exact geometric box-drawing and block glyphs so adjacent cells join seamlessly.
    private func rasterizeGeometricBoxOrBlock(
        text: String,
        widthPx: Int,
        heightPx: Int
    ) -> RasterizedGlyph? {
        guard text.unicodeScalars.count == 1, let scalar = text.unicodeScalars.first else {
            return nil
        }
        let cp = scalar.value
        let stroke = max(1, Int(round(backingScale)))
        let midX = (widthPx - stroke) / 2
        let midY = (heightPx - stroke) / 2
        var pixels = [UInt8](repeating: 0, count: widthPx * heightPx)

        func fillRect(x0: Int, y0: Int, x1: Int, y1: Int, alpha: UInt8 = 255) {
            let cx0 = max(0, min(widthPx, x0))
            let cx1 = max(0, min(widthPx, x1))
            let cy0 = max(0, min(heightPx, y0))
            let cy1 = max(0, min(heightPx, y1))
            guard cx0 < cx1, cy0 < cy1 else { return }
            for y in cy0..<cy1 {
                let rowStart = y * widthPx
                for x in cx0..<cx1 {
                    pixels[rowStart + x] = max(pixels[rowStart + x], alpha)
                }
            }
        }

        // Arms: (left, right, up, down) for light box-drawing characters.
        let arms: (Bool, Bool, Bool, Bool)?
        switch cp {
        case 0x2500: arms = (true, true, false, false)  // ─
        case 0x2502: arms = (false, false, true, true)  // │
        case 0x250C: arms = (false, true, false, true)  // ┌
        case 0x2510: arms = (true, false, false, true)  // ┐
        case 0x2514: arms = (false, true, true, false)  // └
        case 0x2518: arms = (true, false, true, false)  // ┘
        case 0x251C: arms = (false, true, true, true)  // ├
        case 0x2524: arms = (true, false, true, true)  // ┤
        case 0x252C: arms = (true, true, false, true)  // ┬
        case 0x2534: arms = (true, true, true, false)  // ┴
        case 0x253C: arms = (true, true, true, true)  // ┼
        default: arms = nil
        }

        if let (left, right, up, down) = arms {
            if left { fillRect(x0: 0, y0: midY, x1: midX + stroke, y1: midY + stroke) }
            if right { fillRect(x0: midX, y0: midY, x1: widthPx, y1: midY + stroke) }
            if up { fillRect(x0: midX, y0: 0, x1: midX + stroke, y1: midY + stroke) }
            if down { fillRect(x0: midX, y0: midY, x1: midX + stroke, y1: heightPx) }
            return RasterizedGlyph(
                width: widthPx,
                height: heightPx,
                isColor: false,
                bytesPerRow: widthPx,
                pixels: pixels,
                isEmpty: false
            )
        }

        switch cp {
        case 0x2588:  // Full block █
            fillRect(x0: 0, y0: 0, x1: widthPx, y1: heightPx)
        case 0x2580:  // Upper half block ▀
            fillRect(x0: 0, y0: 0, x1: widthPx, y1: heightPx / 2)
        case 0x2584:  // Lower half block ▄
            fillRect(x0: 0, y0: heightPx / 2, x1: widthPx, y1: heightPx)
        case 0x258C:  // Left half block ▌
            fillRect(x0: 0, y0: 0, x1: widthPx / 2, y1: heightPx)
        case 0x2590:  // Right half block ▐
            fillRect(x0: widthPx / 2, y0: 0, x1: widthPx, y1: heightPx)
        case 0x2591:  // Light shade ░
            fillRect(x0: 0, y0: 0, x1: widthPx, y1: heightPx, alpha: 64)
        case 0x2592:  // Medium shade ▒
            fillRect(x0: 0, y0: 0, x1: widthPx, y1: heightPx, alpha: 128)
        case 0x2593:  // Dark shade ▓
            fillRect(x0: 0, y0: 0, x1: widthPx, y1: heightPx, alpha: 192)
        default:
            return nil
        }

        return RasterizedGlyph(
            width: widthPx,
            height: heightPx,
            isColor: false,
            bytesPerRow: widthPx,
            pixels: pixels,
            isEmpty: false
        )
    }
}

/// Manages paired monochrome (R8) and color emoji (BGRA8) glyph texture atlases with shelf-packed
/// page eviction.
///
/// On eviction, allocates a brand-new Metal texture for the cleared plane so any in-flight GPU
/// command buffer keeps sampling the previous texture without CPU/GPU data races.
public final class CoreTextGlyphAtlas {
    public let rasterizer: CoreTextGlyphRasterizer
    public let atlasDimension: Int
    public private(set) var monoTexture: MTLTexture?
    public private(set) var colorTexture: MTLTexture?

    /// Incremented whenever either atlas allocates a fresh page after running out of shelf space.
    /// Renderers compare against this version to rebuild cached row UVs cleanly.
    public private(set) var atlasVersion: UInt64 = 1
    public private(set) var evictionCount: Int = 0

    private let device: MTLDevice?
    private let padding: Int = 1
    private var monoPacker: ShelfAtlasPacker
    private var colorPacker: ShelfAtlasPacker
    private var entries: [GlyphKey: GlyphAtlasEntry] = [:]

    /// Creates an atlas backed by Metal textures when `device` is provided, or headless CPU-only
    /// packing when `device` is `nil` (for unit tests on headless runners).
    public init(
        device: MTLDevice?,
        fontSizePoints: CGFloat = 13.0,
        backingScale: CGFloat = 2.0,
        atlasDimension: Int = 1024
    ) {
        let dim = max(64, atlasDimension)
        self.device = device
        self.atlasDimension = dim
        self.rasterizer = CoreTextGlyphRasterizer(
            fontSizePoints: fontSizePoints,
            backingScale: backingScale
        )
        self.monoPacker = ShelfAtlasPacker(atlasWidth: dim, atlasHeight: dim, padding: padding)
        self.colorPacker = ShelfAtlasPacker(atlasWidth: dim, atlasHeight: dim, padding: padding)
        self.monoTexture = Self.makeZeroedTexture(
            device: device,
            dimension: dim,
            pixelFormat: .r8Unorm,
            bytesPerPixel: 1
        )
        self.colorTexture = Self.makeZeroedTexture(
            device: device,
            dimension: dim,
            pixelFormat: .bgra8Unorm,
            bytesPerPixel: 4
        )
    }

    public var cellMetrics: CellMetrics {
        rasterizer.metrics
    }

    public var cachedGlyphCount: Int {
        entries.count
    }

    /// Looks up or rasterizes `key`, uploading its bitmap to the corresponding atlas texture.
    public func entry(for key: GlyphKey) -> GlyphAtlasEntry {
        if let existing = entries[key] {
            return existing
        }

        let bitmap = rasterizer.rasterize(key)
        if bitmap.isEmpty || bitmap.width == 0 || bitmap.height == 0 {
            entries[key] = .empty
            return .empty
        }

        // Guard oversized glyphs that can never fit in an empty page so they never thrash eviction.
        let maxUsable = atlasDimension - padding * 2
        if bitmap.width > maxUsable || bitmap.height > maxUsable {
            entries[key] = .empty
            return .empty
        }

        if let placed = insertBitmap(bitmap, for: key) {
            return placed
        }

        // Atlas page full: allocate a fresh texture for the full plane, bump `atlasVersion`, and
        // insert the requested glyph cleanly without touching any texture in flight on the GPU.
        evictPlane(isColor: bitmap.isColor)
        if let placed = insertBitmap(bitmap, for: key) {
            return placed
        }
        entries[key] = .empty
        return .empty
    }

    private func insertBitmap(_ bitmap: RasterizedGlyph, for key: GlyphKey) -> GlyphAtlasEntry? {
        let allocation: ShelfAtlasPacker.Allocation?
        if bitmap.isColor {
            allocation = colorPacker.allocate(width: bitmap.width, height: bitmap.height)
        } else {
            allocation = monoPacker.allocate(width: bitmap.width, height: bitmap.height)
        }
        guard let alloc = allocation else {
            return nil
        }

        let region = MTLRegionMake2D(alloc.x, alloc.y, alloc.width, alloc.height)
        if bitmap.isColor {
            bitmap.pixels.withUnsafeBytes { raw in
                if let ptr = raw.baseAddress {
                    colorTexture?.replace(
                        region: region,
                        mipmapLevel: 0,
                        withBytes: ptr,
                        bytesPerRow: bitmap.bytesPerRow
                    )
                }
            }
        } else {
            bitmap.pixels.withUnsafeBytes { raw in
                if let ptr = raw.baseAddress {
                    monoTexture?.replace(
                        region: region,
                        mipmapLevel: 0,
                        withBytes: ptr,
                        bytesPerRow: bitmap.bytesPerRow
                    )
                }
            }
        }

        let invDim = 1.0 / CGFloat(atlasDimension)
        let uvRect = CGRect(
            x: CGFloat(alloc.x) * invDim,
            y: CGFloat(alloc.y) * invDim,
            width: CGFloat(alloc.width) * invDim,
            height: CGFloat(alloc.height) * invDim
        )
        let entry = GlyphAtlasEntry(
            uvRect: uvRect,
            pixelSize: CGSize(width: alloc.width, height: alloc.height),
            isColor: bitmap.isColor,
            isEmpty: false
        )
        entries[key] = entry
        return entry
    }

    private func evictPlane(isColor: Bool) {
        evictionCount += 1
        atlasVersion &+= 1
        if isColor {
            colorPacker.reset()
            entries = entries.filter { !$0.value.isColor }
            colorTexture = Self.makeZeroedTexture(
                device: device,
                dimension: atlasDimension,
                pixelFormat: .bgra8Unorm,
                bytesPerPixel: 4
            )
        } else {
            monoPacker.reset()
            entries = entries.filter { $0.value.isColor || $0.value.isEmpty }
            monoTexture = Self.makeZeroedTexture(
                device: device,
                dimension: atlasDimension,
                pixelFormat: .r8Unorm,
                bytesPerPixel: 1
            )
        }
    }

    private static func makeZeroedTexture(
        device: MTLDevice?,
        dimension: Int,
        pixelFormat: MTLPixelFormat,
        bytesPerPixel: Int
    ) -> MTLTexture? {
        guard let device else { return nil }
        let desc = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: pixelFormat,
            width: dimension,
            height: dimension,
            mipmapped: false
        )
        desc.usage = [.shaderRead]
        desc.storageMode = .shared
        guard let texture = device.makeTexture(descriptor: desc) else { return nil }
        let rowBytes = dimension * bytesPerPixel
        let zeros = [UInt8](repeating: 0, count: rowBytes * dimension)
        let region = MTLRegionMake2D(0, 0, dimension, dimension)
        zeros.withUnsafeBytes { raw in
            if let ptr = raw.baseAddress {
                texture.replace(
                    region: region,
                    mipmapLevel: 0,
                    withBytes: ptr,
                    bytesPerRow: rowBytes
                )
            }
        }
        return texture
    }
}
