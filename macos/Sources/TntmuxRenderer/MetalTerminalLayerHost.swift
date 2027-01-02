import CoreGraphics
import Foundation
import Metal
import QuartzCore
import simd
import TntmuxFFI
import TntmuxModel

/// One placed tmux pane inside a window's terminal view.
public struct PlacedTerminalPane: Sendable, Equatable {
    public let paneId: UInt64
    /// Origin in viewport points (unscaled native font metrics).
    public let origin: CGPoint
    public let isFocused: Bool
    public let selection: TerminalSelectionRange?

    public init(
        paneId: UInt64,
        origin: CGPoint,
        isFocused: Bool,
        selection: TerminalSelectionRange? = nil
    ) {
        self.paneId = paneId
        self.origin = origin
        self.isFocused = isFocused
        self.selection = selection
    }
}

/// Demand-driven `CAMetalLayer` renderer for a single standalone macOS TNTmux window.
///
/// Runs zero idle display links and takes zero power assertions. Encodes a Metal frame strictly on
/// demand when snapshots, selection, scroll offset, resize, font size, or the 15-second cursor-blink
/// timer dirties the scene.
@MainActor
public final class MetalTerminalLayerHost {
    public enum RendererError: Error, Sendable {
        case metalUnavailable
        case shaderCompilationFailed(String)
        case pipelineCreationFailed(String)
    }

    public let device: MTLDevice
    public let commandQueue: MTLCommandQueue
    public let metalLayer: CAMetalLayer

    public private(set) var theme: TerminalTheme
    public private(set) var atlas: CoreTextGlyphAtlas
    public private(set) var pacing: FramePacingController
    public private(set) var cursorBlink = CursorBlinkStateMachine()
    public private(set) var viewportSize: CGSize = .zero
    public private(set) var backingScale: CGFloat = 2.0
    /// Unscaled scroll offset used when a `Following` remote grid is larger than window bounds.
    public var scrollOffset: CGPoint = .zero {
        didSet {
            if oldValue != scrollOffset {
                markNeedsRender(interactive: true)
            }
        }
    }

    private let backgroundPipeline: MTLRenderPipelineState
    private let glyphPipeline: MTLRenderPipelineState
    private let decorationPipeline: MTLRenderPipelineState
    private let atlasSampler: MTLSamplerState

    private var paneBuffers: [UInt64: DirtyRowBuffer] = [:]
    private var placedPanes: [PlacedTerminalPane] = []
    private var dividerRects: [CGRect] = []
    private var activePaneBorderRect: CGRect?
    private var scheduledWorkItem: DispatchWorkItem?
    private var scheduledIsDeferred: Bool = false
    private var cursorBlinkWorkItem: DispatchWorkItem?
    private var blinkPaneId: UInt64?
    private var windowIsKey: Bool = false

    public init(
        device: MTLDevice? = MTLCreateSystemDefaultDevice(),
        theme: TerminalTheme = .default,
        fontSizePoints: CGFloat = 13.0,
        backingScale: CGFloat = 2.0
    ) throws {
        guard let resolvedDevice = device, let queue = resolvedDevice.makeCommandQueue() else {
            throw RendererError.metalUnavailable
        }
        self.device = resolvedDevice
        self.commandQueue = queue
        self.theme = theme
        self.backingScale = max(1.0, backingScale)
        self.atlas = CoreTextGlyphAtlas(
            device: resolvedDevice,
            fontSizePoints: fontSizePoints,
            backingScale: self.backingScale
        )
        self.pacing = FramePacingController()

        let layer = CAMetalLayer()
        layer.device = resolvedDevice
        layer.pixelFormat = .bgra8Unorm
        layer.framebufferOnly = true
        layer.presentsWithTransaction = false
        layer.displaySyncEnabled = true
        layer.contentsScale = self.backingScale
        self.metalLayer = layer

        let library: MTLLibrary
        do {
            library = try resolvedDevice.makeLibrary(source: TerminalShaders.metalSource, options: nil)
        } catch {
            throw RendererError.shaderCompilationFailed(String(describing: error))
        }

        self.backgroundPipeline = try Self.makePipeline(
            device: resolvedDevice,
            library: library,
            vertex: "backgroundVertex",
            fragment: "backgroundFragment",
            blending: true
        )
        self.glyphPipeline = try Self.makePipeline(
            device: resolvedDevice,
            library: library,
            vertex: "glyphVertex",
            fragment: "glyphFragment",
            blending: true
        )
        self.decorationPipeline = try Self.makePipeline(
            device: resolvedDevice,
            library: library,
            vertex: "decorationVertex",
            fragment: "decorationFragment",
            blending: true
        )

        let samplerDesc = MTLSamplerDescriptor()
        samplerDesc.minFilter = .nearest
        samplerDesc.magFilter = .nearest
        samplerDesc.sAddressMode = .clampToEdge
        samplerDesc.tAddressMode = .clampToEdge
        guard let sampler = resolvedDevice.makeSamplerState(descriptor: samplerDesc) else {
            throw RendererError.pipelineCreationFailed("Failed to create atlas sampler state")
        }
        self.atlasSampler = sampler
    }

    /// Current native cell metrics for window grid sizing and layout.
    public var cellMetrics: CellMetrics {
        atlas.cellMetrics
    }

    /// Updates viewport bounds and Retina backing scale; rebuilds the glyph atlas only when scale
    /// changes.
    public func updateDrawableSize(_ size: CGSize, backingScale: CGFloat) {
        let clampedScale = max(1.0, backingScale)
        let clampedSize = CGSize(width: max(0, size.width), height: max(0, size.height))
        let scaleChanged = abs(clampedScale - self.backingScale) > 0.01
        let sizeChanged = clampedSize != viewportSize

        self.backingScale = clampedScale
        self.viewportSize = clampedSize
        metalLayer.contentsScale = clampedScale
        metalLayer.drawableSize = CGSize(
            width: max(1, round(clampedSize.width * clampedScale)),
            height: max(1, round(clampedSize.height * clampedScale))
        )

        if scaleChanged {
            atlas = CoreTextGlyphAtlas(
                device: device,
                fontSizePoints: atlas.rasterizer.fontSizePoints,
                backingScale: clampedScale
            )
            rebuildAllPaneBuffers()
            markNeedsRender(interactive: true)
        } else if sizeChanged {
            markNeedsRender(interactive: true)
        }
    }

    /// Changes font point size (`Cmd+`/`-`/`0`), rebuilding the glyph atlas on demand.
    public func updateFontSize(_ fontSizePoints: CGFloat) {
        let clamped = min(max(fontSizePoints, 7.0), 72.0)
        guard abs(clamped - atlas.rasterizer.fontSizePoints) > 0.01 else { return }
        atlas = CoreTextGlyphAtlas(
            device: device,
            fontSizePoints: clamped,
            backingScale: backingScale
        )
        rebuildAllPaneBuffers()
        markNeedsRender(interactive: true)
    }

    /// Updates window visibility, key-focus, hover, and unfocused 30 fps cap state.
    public func updateWindowState(
        isVisible: Bool,
        isKey: Bool,
        isHovered: Bool,
        capUnfocusedOutputTo30Fps: Bool
    ) {
        let wasVisible = pacing.isVisible
        let wasKey = windowIsKey
        pacing.isVisible = isVisible
        pacing.isKeyOrHovered = isKey || isHovered
        pacing.capUnfocusedOutputTo30Fps = capUnfocusedOutputTo30Fps
        windowIsKey = isKey

        if !isVisible {
            cancelScheduledRender()
            cancelCursorBlink()
            cursorBlink.reset()
            blinkPaneId = nil
            return
        }

        if !wasVisible || wasKey != isKey {
            updateCursorBlinkSchedule()
            markNeedsRender(interactive: isKey)
        } else if scheduledIsDeferred && pacing.needsRender
            && (pacing.isKeyOrHovered || !pacing.capUnfocusedOutputTo30Fps)
        {
            scheduleRender(after: 0)
        }
    }

    /// Replaces the current pane layout and divider chrome rects.
    public func updateLayout(
        panes: [PlacedTerminalPane],
        dividerRects: [CGRect],
        activePaneBorderRect: CGRect?
    ) {
        self.placedPanes = panes
        self.dividerRects = dividerRects
        self.activePaneBorderRect = activePaneBorderRect

        let validIds = Set(panes.map(\.paneId))
        paneBuffers = paneBuffers.filter { validIds.contains($0.key) }
        updateCursorBlinkSchedule()
        markNeedsRender(interactive: true)
    }

    /// Applies an incremental Rust `VtRenderSnapshot` for `paneId` and schedules one demand-driven
    /// frame if visible.
    public func applySnapshot(_ snapshot: VtRenderSnapshot, forPane paneId: UInt64) {
        let buffer = paneBuffers[paneId] ?? {
            let created = DirtyRowBuffer()
            paneBuffers[paneId] = created
            return created
        }()
        let activeAtlas = atlas
        let versionBefore = activeAtlas.atlasVersion
        buffer.apply(
            snapshot: snapshot,
            metrics: activeAtlas.cellMetrics,
            theme: theme,
            atlasVersion: activeAtlas.atlasVersion
        ) { key in
            activeAtlas.entry(for: key)
        }
        // If atlas eviction occurred while rasterizing new glyphs, rebuild any other panes whose
        // retained slots still reference the previous atlas texture.
        if activeAtlas.atlasVersion != versionBefore {
            rebuildAllPaneBuffers(excluding: paneId)
        }
        updateCursorBlinkSchedule()
        markNeedsRender(interactive: false)
    }

    /// Updates the local scrollback history overlay for `paneId` (`offsetRows == 0` returns to live).
    public func updateScrollback(
        forPane paneId: UInt64,
        rows historyRows: [VtScrollbackRow],
        offsetRows: Int,
        interactive: Bool = true
    ) {
        guard let buffer = paneBuffers[paneId] else { return }
        if offsetRows <= 0 && !buffer.hasScrollbackOverlay {
            return
        }
        let activeAtlas = atlas
        let versionBefore = activeAtlas.atlasVersion
        buffer.setScrollbackOverlay(
            rows: historyRows,
            offsetRows: offsetRows,
            metrics: activeAtlas.cellMetrics,
            theme: theme,
            atlasVersion: activeAtlas.atlasVersion
        ) { key in
            activeAtlas.entry(for: key)
        }
        if activeAtlas.atlasVersion != versionBefore {
            rebuildAllPaneBuffers()
        }
        markNeedsRender(interactive: interactive)
    }

    private func rebuildAllPaneBuffers(excluding skippedPaneId: UInt64? = nil) {
        let activeAtlas = atlas
        let metrics = activeAtlas.cellMetrics
        for pass in 0..<2 {
            let versionBefore = activeAtlas.atlasVersion
            for (paneId, buffer) in paneBuffers {
                if pass == 0 && paneId == skippedPaneId {
                    continue
                }
                buffer.rebuildAllSlots(
                    metrics: metrics,
                    theme: theme,
                    atlasVersion: activeAtlas.atlasVersion
                ) { key in
                    activeAtlas.entry(for: key)
                }
            }
            if activeAtlas.atlasVersion == versionBefore {
                break
            }
        }
    }

    /// Marks the scene dirty and coalesces a single demand-driven Metal draw pass.
    public func markNeedsRender(interactive: Bool = false) {
        let now = CACurrentMediaTime()
        switch pacing.markNeedsRender(now: now, interactive: interactive) {
        case .idle:
            cancelScheduledRender()
        case .renderNow:
            scheduleRender(after: 0)
        case .deferRender(let delay):
            scheduleRender(after: delay)
        }
    }

    /// Builds the complete flattened batch for the current scene (used by live Metal encoding and
    /// headless offscreen / software tests).
    public func buildCurrentBatch() -> FrameInstanceBatch {
        var batch = FrameInstanceBatch()
        let metrics = atlas.cellMetrics

        for pane in placedPanes {
            guard let buffer = paneBuffers[pane.paneId] else { continue }
            let shiftedOrigin = CGPoint(
                x: pane.origin.x - scrollOffset.x,
                y: pane.origin.y - scrollOffset.y
            )
            let showCursor = pane.isFocused ? cursorBlink.shown : true
            buffer.appendInstances(
                into: &batch,
                paneOrigin: shiftedOrigin,
                metrics: metrics,
                theme: theme,
                selection: pane.selection,
                cursorShown: showCursor,
                isFocusedPane: pane.isFocused && windowIsKey
            )
        }

        for rect in dividerRects {
            batch.backgrounds.append(
                BackgroundInstance(
                    rect: SIMD4<Float>(
                        Float(rect.minX - scrollOffset.x),
                        Float(rect.minY - scrollOffset.y),
                        Float(rect.width),
                        Float(rect.height)
                    ),
                    color: theme.dividerColor
                )
            )
        }

        if let border = activePaneBorderRect, placedPanes.count > 1 {
            let stroke = Float(max(1.0, 2.0 / backingScale))
            let x = Float(border.minX - scrollOffset.x)
            let y = Float(border.minY - scrollOffset.y)
            let w = Float(border.width)
            let h = Float(border.height)
            let params = SIMD4<Float>(0, Float(metrics.cellWidth), stroke, Float(backingScale))
            let color = theme.activePaneBorderColor
            batch.decorations.append(
                DecorationInstance(rect: SIMD4<Float>(x, y, w, stroke), color: color, params: params)
            )
            batch.decorations.append(
                DecorationInstance(
                    rect: SIMD4<Float>(x, y + h - stroke, w, stroke),
                    color: color,
                    params: params
                )
            )
            batch.decorations.append(
                DecorationInstance(rect: SIMD4<Float>(x, y, stroke, h), color: color, params: params)
            )
            batch.decorations.append(
                DecorationInstance(
                    rect: SIMD4<Float>(x + w - stroke, y, stroke, h),
                    color: color,
                    params: params
                )
            )
        }

        return batch
    }

    /// Encodes and presents one Metal frame if and only if the layer is dirty and visible.
    ///
    /// Returns `true` when a frame was rendered, or `false` when idle, deferred, or occluded.
    @discardableResult
    public func renderFrameIfNeeded(forceImmediate: Bool = false) -> Bool {
        let now = CACurrentMediaTime()
        guard pacing.evaluate(now: now, interactive: forceImmediate) == .renderNow else {
            return false
        }
        guard viewportSize.width > 0, viewportSize.height > 0, let drawable = metalLayer.nextDrawable()
        else {
            return false
        }
        let batch = buildCurrentBatch()
        guard
            encodeRenderPass(
                targetTexture: drawable.texture,
                batch: batch,
                drawableToPresent: drawable
            )
        else {
            return false
        }
        pacing.didRender(at: now)
        return true
    }

    /// Renders the current scene into an offscreen `bgra8Unorm` texture for headless verification.
    public func renderOffscreen(widthPx: Int, heightPx: Int) -> MTLTexture? {
        guard widthPx > 0, heightPx > 0 else { return nil }
        let desc = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: .bgra8Unorm,
            width: widthPx,
            height: heightPx,
            mipmapped: false
        )
        desc.usage = [.renderTarget, .shaderRead]
        desc.storageMode = .shared
        guard let texture = device.makeTexture(descriptor: desc) else { return nil }
        let batch = buildCurrentBatch()
        guard encodeRenderPass(targetTexture: texture, batch: batch, drawableToPresent: nil) else {
            return nil
        }
        return texture
    }

    /// Cancels every pending work item before window close or teardown.
    public func teardown() {
        pacing.isVisible = false
        cancelScheduledRender()
        cancelCursorBlink()
        cursorBlink.reset()
        blinkPaneId = nil
        paneBuffers.removeAll()
        placedPanes.removeAll()
        dividerRects.removeAll()
        activePaneBorderRect = nil
    }

    private func encodeRenderPass(
        targetTexture: MTLTexture,
        batch: FrameInstanceBatch,
        drawableToPresent: CAMetalDrawable?
    ) -> Bool {
        guard let commandBuffer = commandQueue.makeCommandBuffer() else { return false }
        let passDesc = MTLRenderPassDescriptor()
        passDesc.colorAttachments[0].texture = targetTexture
        passDesc.colorAttachments[0].loadAction = .clear
        passDesc.colorAttachments[0].storeAction = .store
        passDesc.colorAttachments[0].clearColor = MTLClearColor(
            red: Double(theme.background.x),
            green: Double(theme.background.y),
            blue: Double(theme.background.z),
            alpha: 1.0
        )

        guard let encoder = commandBuffer.makeRenderCommandEncoder(descriptor: passDesc) else {
            return false
        }

        var uniforms = TerminalUniforms(
            viewportSize: SIMD2<Float>(Float(viewportSize.width), Float(viewportSize.height))
        )

        if !batch.backgrounds.isEmpty,
            let bgBuffer = makeBuffer(from: batch.backgrounds)
        {
            encoder.setRenderPipelineState(backgroundPipeline)
            encoder.setVertexBytes(&uniforms, length: MemoryLayout<TerminalUniforms>.stride, index: 0)
            encoder.setVertexBuffer(bgBuffer, offset: 0, index: 1)
            encoder.drawPrimitives(
                type: .triangle,
                vertexStart: 0,
                vertexCount: 6,
                instanceCount: batch.backgrounds.count
            )
        }

        if !batch.glyphs.isEmpty,
            let monoTex = atlas.monoTexture,
            let colorTex = atlas.colorTexture,
            let glyphBuffer = makeBuffer(from: batch.glyphs)
        {
            encoder.setRenderPipelineState(glyphPipeline)
            encoder.setVertexBytes(&uniforms, length: MemoryLayout<TerminalUniforms>.stride, index: 0)
            encoder.setVertexBuffer(glyphBuffer, offset: 0, index: 1)
            encoder.setFragmentTexture(monoTex, index: 0)
            encoder.setFragmentTexture(colorTex, index: 1)
            encoder.setFragmentSamplerState(atlasSampler, index: 0)
            encoder.drawPrimitives(
                type: .triangle,
                vertexStart: 0,
                vertexCount: 6,
                instanceCount: batch.glyphs.count
            )
        }

        if !batch.decorations.isEmpty,
            let decoBuffer = makeBuffer(from: batch.decorations)
        {
            encoder.setRenderPipelineState(decorationPipeline)
            encoder.setVertexBytes(&uniforms, length: MemoryLayout<TerminalUniforms>.stride, index: 0)
            encoder.setVertexBuffer(decoBuffer, offset: 0, index: 1)
            encoder.drawPrimitives(
                type: .triangle,
                vertexStart: 0,
                vertexCount: 6,
                instanceCount: batch.decorations.count
            )
        }

        encoder.endEncoding()
        if let drawableToPresent {
            commandBuffer.present(drawableToPresent)
        }
        commandBuffer.commit()
        if drawableToPresent == nil {
            commandBuffer.waitUntilCompleted()
        }
        return true
    }

    private func makeBuffer<T>(from array: [T]) -> MTLBuffer? {
        let byteLength = array.count * MemoryLayout<T>.stride
        guard byteLength > 0 else { return nil }
        return array.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return nil }
            return device.makeBuffer(bytes: base, length: byteLength, options: .storageModeShared)
        }
    }

    private func scheduleRender(after delaySeconds: Double) {
        let wantsDeferred = delaySeconds > 0
        if scheduledWorkItem != nil {
            if !wantsDeferred && scheduledIsDeferred {
                cancelScheduledRender()
            } else {
                return
            }
        }
        scheduledIsDeferred = wantsDeferred
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.scheduledWorkItem = nil
                self.scheduledIsDeferred = false
                self.renderFrameIfNeeded(forceImmediate: true)
            }
        }
        scheduledWorkItem = item
        if delaySeconds <= 0 {
            DispatchQueue.main.async(execute: item)
        } else {
            DispatchQueue.main.asyncAfter(deadline: .now() + delaySeconds, execute: item)
        }
    }

    private func cancelScheduledRender() {
        scheduledWorkItem?.cancel()
        scheduledWorkItem = nil
        scheduledIsDeferred = false
    }

    private func updateCursorBlinkSchedule() {
        guard pacing.isVisible,
            let focused = placedPanes.first(where: \.isFocused),
            let buffer = paneBuffers[focused.paneId]
        else {
            cancelCursorBlink()
            cursorBlink.reset()
            blinkPaneId = nil
            return
        }
        if blinkPaneId != focused.paneId {
            cursorBlink.reset()
            blinkPaneId = focused.paneId
        }
        let shouldBlink = windowIsKey && buffer.cursor.visible && buffer.cursor.blink
        let restarted = cursorBlink.observe(
            visible: buffer.cursor.visible,
            blinks: shouldBlink,
            sequence: buffer.lastGeneration
        )
        if !cursorBlink.running {
            cancelCursorBlink()
        } else if restarted || cursorBlinkWorkItem == nil {
            scheduleNextCursorBlinkTick()
        }
    }

    private func scheduleNextCursorBlinkTick() {
        cancelCursorBlink()
        guard cursorBlink.running else { return }
        let item = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.cursorBlinkWorkItem = nil
                guard self.pacing.isVisible, self.cursorBlink.running else { return }
                self.cursorBlink.tick()
                self.markNeedsRender(interactive: true)
                if self.cursorBlink.running {
                    self.scheduleNextCursorBlinkTick()
                }
            }
        }
        cursorBlinkWorkItem = item
        let interval = Double(CursorBlinkStateMachine.periodMillis) / 1000.0
        DispatchQueue.main.asyncAfter(deadline: .now() + interval, execute: item)
    }

    private func cancelCursorBlink() {
        cursorBlinkWorkItem?.cancel()
        cursorBlinkWorkItem = nil
    }

    private static func makePipeline(
        device: MTLDevice,
        library: MTLLibrary,
        vertex: String,
        fragment: String,
        blending: Bool
    ) throws -> MTLRenderPipelineState {
        guard let vfn = library.makeFunction(name: vertex),
            let ffn = library.makeFunction(name: fragment)
        else {
            throw RendererError.pipelineCreationFailed("Missing shader entry \(vertex)/\(fragment)")
        }
        let desc = MTLRenderPipelineDescriptor()
        desc.vertexFunction = vfn
        desc.fragmentFunction = ffn
        desc.colorAttachments[0].pixelFormat = .bgra8Unorm
        if blending {
            desc.colorAttachments[0].isBlendingEnabled = true
            desc.colorAttachments[0].sourceRGBBlendFactor = .sourceAlpha
            desc.colorAttachments[0].destinationRGBBlendFactor = .oneMinusSourceAlpha
            desc.colorAttachments[0].rgbBlendOperation = .add
            desc.colorAttachments[0].sourceAlphaBlendFactor = .one
            desc.colorAttachments[0].destinationAlphaBlendFactor = .oneMinusSourceAlpha
            desc.colorAttachments[0].alphaBlendOperation = .add
        }
        do {
            return try device.makeRenderPipelineState(descriptor: desc)
        } catch {
            throw RendererError.pipelineCreationFailed(String(describing: error))
        }
    }
}
