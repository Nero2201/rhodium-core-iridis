package dev.rhodium.nativebridge;

/**
 * Shared ABI constants between Java ({@link MetalNative}) and the Objective-C Metal bridge
 * ({@code rhodium_metal.h}).
 */
public final class MetalConst {
    private MetalConst() {}

    // ---- Argument table layout (Apple Silicon: 31 buffers, 128 textures, 16 samplers) ----
    public static final int MAX_UNIFORM_BUFFERS = 20;
    public static final int PUSH_CONSTANT_BUFFER = 20;
    public static final int VERTEX_BUFFER_BASE = 21;
    public static final int MAX_VERTEX_BUFFERS = 10;
    public static final int MAX_TEXTURES = 64;
    public static final int MAX_SAMPLERS = 16;

    // ---- Pixel formats (must match enum Rhodium CorePixelFormat in rhodium_metal.h) ----
    public static final int FMT_INVALID = 0;
    public static final int FMT_RGBA8_UNORM = 1;
    public static final int FMT_RGBA8_SRGB = 2;
    public static final int FMT_BGRA8_UNORM = 3;
    public static final int FMT_BGRA8_SRGB = 4;
    public static final int FMT_R8_UNORM = 5;
    public static final int FMT_RG8_UNORM = 6;
    public static final int FMT_R16_FLOAT = 7;
    public static final int FMT_RG16_FLOAT = 8;
    public static final int FMT_RGBA16_FLOAT = 9;
    public static final int FMT_R32_FLOAT = 10;
    public static final int FMT_RG32_FLOAT = 11;
    public static final int FMT_RGBA32_FLOAT = 12;
    public static final int FMT_RG11B10_FLOAT = 13;
    public static final int FMT_RGB10A2_UNORM = 14;
    public static final int FMT_R32_UINT = 15;
    public static final int FMT_R32_SINT = 16;
    public static final int FMT_RGBA32_UINT = 17;
    public static final int FMT_R16_UNORM = 18;
    public static final int FMT_RG16_UNORM = 19;
    public static final int FMT_RGBA16_UNORM = 20;
    public static final int FMT_R8_SNORM = 21;
    public static final int FMT_RGBA8_SNORM = 22;
    public static final int FMT_R16_SNORM = 23;
    public static final int FMT_RGBA16_SNORM = 24;
    public static final int FMT_DEPTH32_FLOAT = 25;
    public static final int FMT_DEPTH32_STENCIL8 = 26;
    public static final int FMT_DEPTH24_STENCIL8 = 27;
    public static final int FMT_DEPTH16_UNORM = 28;
    public static final int FMT_R8_UINT = 29;
    public static final int FMT_RG8_SNORM = 30;
    public static final int FMT_RGB9E5_FLOAT = 31;
    public static final int FMT_R8_SINT = 32;
    public static final int FMT_RG8_UINT = 33;
    public static final int FMT_RG8_SINT = 34;
    public static final int FMT_RGBA8_UINT = 35;
    public static final int FMT_RGBA8_SINT = 36;
    public static final int FMT_R16_UINT = 37;
    public static final int FMT_R16_SINT = 38;
    public static final int FMT_RG16_UINT = 39;
    public static final int FMT_RG16_SINT = 40;
    public static final int FMT_RGBA16_UINT = 41;
    public static final int FMT_RGBA16_SINT = 42;
    public static final int FMT_RG32_UINT = 43;
    public static final int FMT_RG32_SINT = 44;
    public static final int FMT_RGBA32_SINT = 45;
    public static final int FMT_RGB10A2_UINT = 46;
    public static final int FMT_STENCIL8 = 47;
    public static final int FMT_RG16_SNORM = 48;

    // ---- Texture types ----
    public static final int TEX_2D = 0;
    public static final int TEX_2D_ARRAY = 1;
    public static final int TEX_3D = 2;
    public static final int TEX_CUBE = 3;
    public static final int TEX_1D = 4;

    // ---- Texture usage bitmask ----
    public static final int TEX_USAGE_SAMPLE = 1 << 0;
    public static final int TEX_USAGE_RENDER_TARGET = 1 << 1;
    public static final int TEX_USAGE_STORAGE = 1 << 2;
    public static final int TEX_USAGE_PIXEL_FORMAT_VIEW = 1 << 3;

    // ---- Shader stages ----
    public static final int STAGE_VERTEX = 1 << 0;
    public static final int STAGE_FRAGMENT = 1 << 1;
    public static final int STAGE_COMPUTE = 1 << 2;

    // ---- Load & Store actions ----
    public static final int LOAD_LOAD = 0;
    public static final int LOAD_CLEAR = 1;
    public static final int LOAD_DONT_CARE = 2;

    public static final int STORE_STORE = 0;
    public static final int STORE_DONT_CARE = 1;

    // ---- Math mode ----
    public static final int MATH_SAFE = 0;
    public static final int MATH_RELAXED = 1;
    public static final int MATH_FAST = 2;

    // ---- Metal API generation ----
    public static final int API_AUTO = 0;
    public static final int API_METAL_4 = 1;
    public static final int API_METAL_3 = 2;

    // ---- Compare functions ----
    public static final int COMPARE_NONE = -1;
    public static final int COMPARE_NEVER = 0;
    public static final int COMPARE_LESS = 1;
    public static final int COMPARE_EQUAL = 2;
    public static final int COMPARE_LEQUAL = 3;
    public static final int COMPARE_GREATER = 4;
    public static final int COMPARE_NOTEQUAL = 5;
    public static final int COMPARE_GEQUAL = 6;
    public static final int COMPARE_ALWAYS = 7;

    // ---- Sampler address & filter modes ----
    public static final int ADDR_REPEAT = 0;
    public static final int ADDR_CLAMP_TO_EDGE = 1;
    public static final int ADDR_MIRROR_REPEAT = 2;
    public static final int ADDR_CLAMP_TO_BORDER = 3;

    public static final int FILTER_NEAREST = 0;
    public static final int FILTER_LINEAR = 1;

    public static final int MIP_NONE = 0;
    public static final int MIP_NEAREST = 1;
    public static final int MIP_LINEAR = 2;

    // ---- Blend factors & ops ----
    public static final int BLEND_ZERO = 0;
    public static final int BLEND_ONE = 1;
    public static final int BLEND_SRC_COLOR = 2;
    public static final int BLEND_ONE_MINUS_SRC_COLOR = 3;
    public static final int BLEND_DST_COLOR = 4;
    public static final int BLEND_ONE_MINUS_DST_COLOR = 5;
    public static final int BLEND_SRC_ALPHA = 6;
    public static final int BLEND_ONE_MINUS_SRC_ALPHA = 7;
    public static final int BLEND_DST_ALPHA = 8;
    public static final int BLEND_ONE_MINUS_DST_ALPHA = 9;
    public static final int BLEND_CONSTANT_COLOR = 10;
    public static final int BLEND_ONE_MINUS_CONSTANT_COLOR = 11;
    public static final int BLEND_CONSTANT_ALPHA = 12;
    public static final int BLEND_ONE_MINUS_CONSTANT_ALPHA = 13;
    public static final int BLEND_SRC_ALPHA_SATURATED = 14;

    public static final int BLEND_OP_ADD = 0;
    public static final int BLEND_OP_SUBTRACT = 1;
    public static final int BLEND_OP_REVERSE_SUBTRACT = 2;
    public static final int BLEND_OP_MIN = 3;
    public static final int BLEND_OP_MAX = 4;

    // ---- Vertex formats ----
    public static final int VTX_FLOAT = 1;
    public static final int VTX_FLOAT2 = 2;
    public static final int VTX_FLOAT3 = 3;
    public static final int VTX_FLOAT4 = 4;
    public static final int VTX_UCHAR4_NORM = 5;
    public static final int VTX_CHAR4_NORM = 6;
    public static final int VTX_USHORT2 = 7;
    public static final int VTX_SHORT2 = 8;
    public static final int VTX_USHORT2_NORM = 9;
    public static final int VTX_SHORT2_NORM = 10;
    public static final int VTX_INT = 11;
    public static final int VTX_INT2 = 12;
    public static final int VTX_INT3 = 13;
    public static final int VTX_INT4 = 14;
    public static final int VTX_UINT = 15;
    public static final int VTX_UINT2 = 16;
    public static final int VTX_UINT3 = 17;
    public static final int VTX_UINT4 = 18;
    public static final int VTX_UCHAR4 = 19;
    public static final int VTX_CHAR3_NORM = 20;
    public static final int VTX_SHORT4 = 21;
    public static final int VTX_SHORT4_NORM = 22;
    public static final int VTX_USHORT4 = 23;
    public static final int VTX_USHORT4_NORM = 24;
    public static final int VTX_HALF2 = 25;
    public static final int VTX_HALF4 = 26;
    public static final int VTX_CHAR4 = 27;
    public static final int VTX_UCHAR2 = 28;
    public static final int VTX_UCHAR2_NORM = 29;

    // ---- Primitives & Cull ----
    public static final int PRIM_TRIANGLE = 0;
    public static final int PRIM_TRIANGLE_STRIP = 1;
    public static final int PRIM_LINE = 2;
    public static final int PRIM_LINE_STRIP = 3;
    public static final int PRIM_POINT = 4;

    public static final int CULL_NONE = 0;
    public static final int CULL_BACK = 1;
    public static final int CULL_FRONT = 2;

    public static final int INDEX_UINT16 = 0;
    public static final int INDEX_UINT32 = 1;

    // ---- MetalFX Spatial Color Modes ----
    public static final int MFX_COLOR_PERCEPTUAL = 0;
    public static final int MFX_COLOR_LINEAR = 1;
    public static final int MFX_COLOR_HDR = 2;

    // ---- Hardware Ray Tracing Vertex Formats ----
    public static final int RT_FMT_FLOAT3 = 0;
    public static final int RT_FMT_FLOAT4 = 1;
    public static final int RT_FMT_SHORT3_NORM = 2;
    public static final int RT_FMT_HALF3 = 3;

    public static boolean isDepthFormat(int fmt) {
        return fmt == FMT_DEPTH32_FLOAT
            || fmt == FMT_DEPTH32_STENCIL8
            || fmt == FMT_DEPTH24_STENCIL8
            || fmt == FMT_DEPTH16_UNORM;
    }

    public static boolean hasStencil(int fmt) {
        return fmt == FMT_DEPTH32_STENCIL8 || fmt == FMT_DEPTH24_STENCIL8;
    }

    public static int bytesPerPixel(int fmt) {
        return switch (fmt) {
            case FMT_R8_UNORM, FMT_R8_SNORM, FMT_R8_UINT, FMT_R8_SINT, FMT_STENCIL8 -> 1;
            case FMT_RG8_UNORM, FMT_RG8_SNORM, FMT_RG8_UINT, FMT_RG8_SINT,
                 FMT_R16_FLOAT, FMT_R16_UNORM, FMT_R16_SNORM, FMT_R16_UINT, FMT_R16_SINT,
                 FMT_DEPTH16_UNORM -> 2;
            case FMT_RGBA16_FLOAT, FMT_RGBA16_UNORM, FMT_RGBA16_SNORM, FMT_RGBA16_UINT, FMT_RGBA16_SINT,
                 FMT_RG32_FLOAT, FMT_RG32_UINT, FMT_RG32_SINT,
                 FMT_DEPTH32_STENCIL8, FMT_DEPTH24_STENCIL8 -> 8;
            case FMT_RGBA32_FLOAT, FMT_RGBA32_UINT, FMT_RGBA32_SINT -> 16;
            default -> 4;
        };
    }
}
