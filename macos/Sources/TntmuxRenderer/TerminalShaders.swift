import Foundation
import simd

/// Uniform buffer passed to all three Metal terminal render pipelines.
public struct TerminalUniforms: Sendable, Equatable {
    /// Drawable viewport size in points `(width, height)`.
    public var viewportSize: SIMD2<Float>
    /// Reserved padding to keep 16-byte alignment identical across Swift and MSL.
    public var padding: SIMD2<Float>

    public init(viewportSize: SIMD2<Float>) {
        self.viewportSize = viewportSize
        self.padding = .zero
    }
}

/// Solid rectangle instance for backgrounds, selection overlays, borders, and dividers.
public struct BackgroundInstance: Sendable, Equatable {
    /// `(x, y, width, height)` in viewport points with top-left origin.
    public var rect: SIMD4<Float>
    /// Straight RGBA color.
    public var color: SIMD4<Float>

    public init(rect: SIMD4<Float>, color: SIMD4<Float>) {
        self.rect = rect
        self.color = color
    }
}

/// Textured glyph quad instance referencing either the monochrome R8 or RGBA color atlas.
public struct GlyphInstance: Sendable, Equatable {
    /// `(x, y, width, height)` in viewport points with top-left origin.
    public var rect: SIMD4<Float>
    /// `(u0, v0, u1, v1)` normalized atlas texture coordinates.
    public var uvRect: SIMD4<Float>
    /// Foreground RGBA tint (used for monochrome glyphs; ignored when `isColor != 0`).
    public var fgColor: SIMD4<Float>
    /// `x = isColor (0 mono, 1 premultiplied RGBA emoji)`, `y/z/w = 0`.
    public var flags: SIMD4<UInt32>

    public init(rect: SIMD4<Float>, uvRect: SIMD4<Float>, fgColor: SIMD4<Float>, isColor: Bool) {
        self.rect = rect
        self.uvRect = uvRect
        self.fgColor = fgColor
        self.flags = SIMD4<UInt32>(isColor ? 1 : 0, 0, 0, 0)
    }
}

/// Decoration quad instance for underlines (single, double, curly), strikethrough, and cursors.
public struct DecorationInstance: Sendable, Equatable {
    /// `(x, y, width, height)` in viewport points with top-left origin.
    public var rect: SIMD4<Float>
    /// Straight RGBA decoration color.
    public var color: SIMD4<Float>
    /// `x = kind (0 solid, 1 single, 2 double, 3 curly)`, `y = cellWidth`, `z = strokePoints`,
    /// `w = backingScale`.
    public var params: SIMD4<Float>

    public init(rect: SIMD4<Float>, color: SIMD4<Float>, params: SIMD4<Float>) {
        self.rect = rect
        self.color = color
        self.params = params
    }
}

/// Embedded Metal Shading Language source compiled via `MTLDevice.makeLibrary(source:options:)`.
///
/// Keeping the shader source inline avoids Xcode-only `.metal` build plugins so `swift test` and
/// `swift build` compile identically on any macOS host.
public enum TerminalShaders {
    public static let metalSource: String = """
        #include <metal_stdlib>
        using namespace metal;

        struct TerminalUniforms {
            float2 viewportSize;
            float2 padding;
        };

        struct BackgroundInstance {
            float4 rect;
            float4 color;
        };

        struct GlyphInstance {
            float4 rect;
            float4 uvRect;
            float4 fgColor;
            uint4 flags;
        };

        struct DecorationInstance {
            float4 rect;
            float4 color;
            float4 params;
        };

        constant float2 kUnitQuad[6] = {
            float2(0.0, 0.0),
            float2(1.0, 0.0),
            float2(0.0, 1.0),
            float2(1.0, 0.0),
            float2(1.0, 1.0),
            float2(0.0, 1.0)
        };

        inline float4 toClipPosition(float2 pointPos, float2 viewportSize) {
            float2 safeViewport = max(viewportSize, float2(1.0, 1.0));
            float2 ndc;
            ndc.x = (pointPos.x / safeViewport.x) * 2.0 - 1.0;
            ndc.y = 1.0 - (pointPos.y / safeViewport.y) * 2.0;
            return float4(ndc, 0.0, 1.0);
        }

        struct BackgroundVaryings {
            float4 position [[position]];
            float4 color;
        };

        vertex BackgroundVaryings backgroundVertex(
            uint vertexID [[vertex_id]],
            uint instanceID [[instance_id]],
            constant TerminalUniforms& uniforms [[buffer(0)]],
            constant BackgroundInstance* instances [[buffer(1)]]
        ) {
            BackgroundInstance inst = instances[instanceID];
            float2 unit = kUnitQuad[vertexID];
            float2 pos = inst.rect.xy + unit * inst.rect.zw;
            BackgroundVaryings out;
            out.position = toClipPosition(pos, uniforms.viewportSize);
            out.color = inst.color;
            return out;
        }

        fragment float4 backgroundFragment(BackgroundVaryings in [[stage_in]]) {
            return in.color;
        }

        struct GlyphVaryings {
            float4 position [[position]];
            float2 uv;
            float4 fgColor;
            uint isColor [[flat]];
        };

        vertex GlyphVaryings glyphVertex(
            uint vertexID [[vertex_id]],
            uint instanceID [[instance_id]],
            constant TerminalUniforms& uniforms [[buffer(0)]],
            constant GlyphInstance* instances [[buffer(1)]]
        ) {
            GlyphInstance inst = instances[instanceID];
            float2 unit = kUnitQuad[vertexID];
            float2 pos = inst.rect.xy + unit * inst.rect.zw;
            GlyphVaryings out;
            out.position = toClipPosition(pos, uniforms.viewportSize);
            out.uv = mix(inst.uvRect.xy, inst.uvRect.zw, unit);
            out.fgColor = inst.fgColor;
            out.isColor = inst.flags.x;
            return out;
        }

        fragment float4 glyphFragment(
            GlyphVaryings in [[stage_in]],
            texture2d<float> monoAtlas [[texture(0)]],
            texture2d<float> colorAtlas [[texture(1)]],
            sampler atlasSampler [[sampler(0)]]
        ) {
            if (in.isColor != 0u) {
                float4 texel = colorAtlas.sample(atlasSampler, in.uv);
                if (texel.a <= 0.001) {
                    discard_fragment();
                }
                // Color atlas stores premultiplied BGRA; pipeline uses standard alpha blending,
                // so un-premultiply RGB to avoid double-attenuating translucent emoji edges.
                return float4(texel.rgb / texel.a, texel.a);
            }
            float coverage = monoAtlas.sample(atlasSampler, in.uv).r;
            if (coverage <= 0.001) {
                discard_fragment();
            }
            return float4(in.fgColor.rgb, in.fgColor.a * coverage);
        }

        struct DecorationVaryings {
            float4 position [[position]];
            float2 localUV;
            float4 color;
            float4 params;
            float2 rectSize;
        };

        vertex DecorationVaryings decorationVertex(
            uint vertexID [[vertex_id]],
            uint instanceID [[instance_id]],
            constant TerminalUniforms& uniforms [[buffer(0)]],
            constant DecorationInstance* instances [[buffer(1)]]
        ) {
            DecorationInstance inst = instances[instanceID];
            float2 unit = kUnitQuad[vertexID];
            float2 pos = inst.rect.xy + unit * inst.rect.zw;
            DecorationVaryings out;
            out.position = toClipPosition(pos, uniforms.viewportSize);
            out.localUV = unit;
            out.color = inst.color;
            out.params = inst.params;
            out.rectSize = inst.rect.zw;
            return out;
        }

        fragment float4 decorationFragment(DecorationVaryings in [[stage_in]]) {
            int kind = int(round(in.params.x));
            if (kind == 3) {
                // Procedural curly underline with an integer cycle count per cell so adjacent
                // cells join seamlessly in phase across cell boundaries.
                float px = in.localUV.x * in.rectSize.x;
                float py = in.localUV.y * in.rectSize.y;
                float cellW = max(1.0, in.params.y);
                float cycles = max(1.0, round(cellW / 4.0));
                float wavelength = cellW / cycles;
                float amplitude = max(0.75, in.rectSize.y * 0.32);
                float centerY = in.rectSize.y * 0.5 + sin((px / wavelength) * 6.2831853) * amplitude;
                float halfThickness = max(0.5, in.params.z * 0.5);
                float dist = abs(py - centerY);
                float aa = max(0.5 / max(in.params.w, 1.0), 0.35);
                float alpha = 1.0 - smoothstep(halfThickness - aa, halfThickness + aa, dist);
                if (alpha <= 0.001) {
                    discard_fragment();
                }
                return float4(in.color.rgb, in.color.a * alpha);
            }
            return in.color;
        }
        """
}
