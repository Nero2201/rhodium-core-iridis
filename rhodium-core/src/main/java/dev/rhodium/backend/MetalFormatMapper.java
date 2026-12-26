package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendOp;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.rhodium.nativebridge.MetalConst;

/**
 * Maps Minecraft 26.4 RenderPearl enums to native Metal bridge constants ({@link MetalConst}).
 */
public final class MetalFormatMapper {
    private MetalFormatMapper() {}

    public static int toPixelFormat(GpuFormat format) {
        if (format == null) return MetalConst.FMT_INVALID;
        return switch (format) {
            case R8_UNORM -> MetalConst.FMT_R8_UNORM;
            case R8_SNORM -> MetalConst.FMT_R8_SNORM;
            case R8_UINT -> MetalConst.FMT_R8_UINT;
            case R8_SINT -> MetalConst.FMT_R8_SINT;
            case RG8_UNORM -> MetalConst.FMT_RG8_UNORM;
            case RG8_SNORM -> MetalConst.FMT_RG8_SNORM;
            case RG8_UINT -> MetalConst.FMT_RG8_UINT;
            case RG8_SINT -> MetalConst.FMT_RG8_SINT;
            case RGBA8_UNORM -> MetalConst.FMT_RGBA8_UNORM;
            case RGBA8_SNORM -> MetalConst.FMT_RGBA8_SNORM;
            case RGBA8_UINT -> MetalConst.FMT_RGBA8_UINT;
            case RGBA8_SINT -> MetalConst.FMT_RGBA8_SINT;
            case R16_UNORM -> MetalConst.FMT_R16_UNORM;
            case R16_SNORM -> MetalConst.FMT_R16_SNORM;
            case R16_UINT -> MetalConst.FMT_R16_UINT;
            case R16_SINT -> MetalConst.FMT_R16_SINT;
            case RG16_UNORM -> MetalConst.FMT_RG16_UNORM;
            case RG16_SNORM -> MetalConst.FMT_RG16_SNORM;
            case RG16_UINT -> MetalConst.FMT_RG16_UINT;
            case RG16_SINT -> MetalConst.FMT_RG16_SINT;
            case RGBA16_UNORM -> MetalConst.FMT_RGBA16_UNORM;
            case RGBA16_SNORM -> MetalConst.FMT_RGBA16_SNORM;
            case RGBA16_UINT -> MetalConst.FMT_RGBA16_UINT;
            case RGBA16_SINT -> MetalConst.FMT_RGBA16_SINT;
            case R16_FLOAT -> MetalConst.FMT_R16_FLOAT;
            case RG16_FLOAT -> MetalConst.FMT_RG16_FLOAT;
            case RGBA16_FLOAT -> MetalConst.FMT_RGBA16_FLOAT;
            case R32_FLOAT -> MetalConst.FMT_R32_FLOAT;
            case RG32_FLOAT -> MetalConst.FMT_RG32_FLOAT;
            case RGBA32_FLOAT -> MetalConst.FMT_RGBA32_FLOAT;
            case R32_UINT -> MetalConst.FMT_R32_UINT;
            case R32_SINT -> MetalConst.FMT_R32_SINT;
            case RG32_UINT -> MetalConst.FMT_RG32_UINT;
            case RG32_SINT -> MetalConst.FMT_RG32_SINT;
            case RGBA32_UINT -> MetalConst.FMT_RGBA32_UINT;
            case RGBA32_SINT -> MetalConst.FMT_RGBA32_SINT;
            case RGB10A2_UNORM -> MetalConst.FMT_RGB10A2_UNORM;
            case RGB10A2_UINT -> MetalConst.FMT_RGB10A2_UINT;
            case RG11B10_FLOAT -> MetalConst.FMT_RG11B10_FLOAT;
            case D32_FLOAT -> MetalConst.FMT_DEPTH32_FLOAT;
            case D32_FLOAT_S8_UINT -> MetalConst.FMT_DEPTH32_STENCIL8;
            case D24_UNORM_S8_UINT -> MetalConst.FMT_DEPTH24_STENCIL8;
            case D16_UNORM -> MetalConst.FMT_DEPTH16_UNORM;
            case S8_UINT -> MetalConst.FMT_STENCIL8;
            default -> MetalConst.FMT_RGBA8_UNORM;
        };
    }

    public static int toVertexFormat(GpuFormat format) {
        return switch (format) {
            case R32_FLOAT -> MetalConst.VTX_FLOAT;
            case RG32_FLOAT -> MetalConst.VTX_FLOAT2;
            case RGB32_FLOAT -> MetalConst.VTX_FLOAT3;
            case RGBA32_FLOAT -> MetalConst.VTX_FLOAT4;
            case RGBA8_UNORM -> MetalConst.VTX_UCHAR4_NORM;
            case RGBA8_SNORM -> MetalConst.VTX_CHAR4_NORM;
            case RGBA8_UINT -> MetalConst.VTX_UCHAR4;
            case RGBA8_SINT -> MetalConst.VTX_CHAR4;
            case RG8_UINT -> MetalConst.VTX_UCHAR2;
            case RG8_UNORM -> MetalConst.VTX_UCHAR2_NORM;
            case RGB8_SNORM -> MetalConst.VTX_CHAR3_NORM;
            case RG16_UINT -> MetalConst.VTX_USHORT2;
            case RG16_SINT -> MetalConst.VTX_SHORT2;
            case RG16_UNORM -> MetalConst.VTX_USHORT2_NORM;
            case RG16_SNORM -> MetalConst.VTX_SHORT2_NORM;
            case RGBA16_SINT -> MetalConst.VTX_SHORT4;
            case RGBA16_SNORM -> MetalConst.VTX_SHORT4_NORM;
            case RGBA16_UINT -> MetalConst.VTX_USHORT4;
            case RGBA16_UNORM -> MetalConst.VTX_USHORT4_NORM;
            case RG16_FLOAT -> MetalConst.VTX_HALF2;
            case RGBA16_FLOAT -> MetalConst.VTX_HALF4;
            case R32_SINT -> MetalConst.VTX_INT;
            case RG32_SINT -> MetalConst.VTX_INT2;
            case RGB32_SINT -> MetalConst.VTX_INT3;
            case RGBA32_SINT -> MetalConst.VTX_INT4;
            case R32_UINT -> MetalConst.VTX_UINT;
            case RG32_UINT -> MetalConst.VTX_UINT2;
            case RGB32_UINT -> MetalConst.VTX_UINT3;
            case RGBA32_UINT -> MetalConst.VTX_UINT4;
            default -> MetalConst.VTX_FLOAT4;
        };
    }

    public static int toCompareOp(CompareOp op) {
        if (op == null) return MetalConst.COMPARE_ALWAYS;
        return switch (op) {
            case NEVER_PASS -> MetalConst.COMPARE_NEVER;
            case LESS_THAN -> MetalConst.COMPARE_LESS;
            case EQUAL -> MetalConst.COMPARE_EQUAL;
            case LESS_THAN_OR_EQUAL -> MetalConst.COMPARE_LEQUAL;
            case GREATER_THAN -> MetalConst.COMPARE_GREATER;
            case NOT_EQUAL -> MetalConst.COMPARE_NOTEQUAL;
            case GREATER_THAN_OR_EQUAL -> MetalConst.COMPARE_GEQUAL;
            case ALWAYS_PASS -> MetalConst.COMPARE_ALWAYS;
        };
    }

    public static int toBlendFactor(BlendFactor factor) {
        if (factor == null) return MetalConst.BLEND_ONE;
        return switch (factor) {
            case ZERO -> MetalConst.BLEND_ZERO;
            case ONE -> MetalConst.BLEND_ONE;
            case SRC_COLOR -> MetalConst.BLEND_SRC_COLOR;
            case ONE_MINUS_SRC_COLOR -> MetalConst.BLEND_ONE_MINUS_SRC_COLOR;
            case DST_COLOR -> MetalConst.BLEND_DST_COLOR;
            case ONE_MINUS_DST_COLOR -> MetalConst.BLEND_ONE_MINUS_DST_COLOR;
            case SRC_ALPHA -> MetalConst.BLEND_SRC_ALPHA;
            case ONE_MINUS_SRC_ALPHA -> MetalConst.BLEND_ONE_MINUS_SRC_ALPHA;
            case DST_ALPHA -> MetalConst.BLEND_DST_ALPHA;
            case ONE_MINUS_DST_ALPHA -> MetalConst.BLEND_ONE_MINUS_DST_ALPHA;
            case CONSTANT_COLOR -> MetalConst.BLEND_CONSTANT_COLOR;
            case ONE_MINUS_CONSTANT_COLOR -> MetalConst.BLEND_ONE_MINUS_CONSTANT_COLOR;
            case CONSTANT_ALPHA -> MetalConst.BLEND_CONSTANT_ALPHA;
            case ONE_MINUS_CONSTANT_ALPHA -> MetalConst.BLEND_ONE_MINUS_CONSTANT_ALPHA;
            case SRC_ALPHA_SATURATE -> MetalConst.BLEND_SRC_ALPHA_SATURATED;
        };
    }

    public static int toBlendOp(BlendOp op) {
        if (op == null) return MetalConst.BLEND_OP_ADD;
        return switch (op) {
            case ADD -> MetalConst.BLEND_OP_ADD;
            case SUBTRACT -> MetalConst.BLEND_OP_SUBTRACT;
            case REVERSE_SUBTRACT -> MetalConst.BLEND_OP_REVERSE_SUBTRACT;
            case MIN -> MetalConst.BLEND_OP_MIN;
            case MAX -> MetalConst.BLEND_OP_MAX;
        };
    }

    public static int toAddressMode(AddressMode mode) {
        if (mode == null) return MetalConst.ADDR_REPEAT;
        return switch (mode) {
            case REPEAT -> MetalConst.ADDR_REPEAT;
            case CLAMP_TO_EDGE -> MetalConst.ADDR_CLAMP_TO_EDGE;
        };
    }

    public static int toFilterMode(FilterMode mode) {
        return mode == FilterMode.LINEAR ? MetalConst.FILTER_LINEAR : MetalConst.FILTER_NEAREST;
    }

    public static int toPrimitive(PrimitiveTopology topology) {
        if (topology == null) return MetalConst.PRIM_TRIANGLE;
        return switch (topology) {
            case TRIANGLES, QUADS, TRIANGLE_FAN -> MetalConst.PRIM_TRIANGLE;
            case TRIANGLE_STRIP -> MetalConst.PRIM_TRIANGLE_STRIP;
            case LINES, DEBUG_LINES -> MetalConst.PRIM_LINE;
            case DEBUG_LINE_STRIP -> MetalConst.PRIM_LINE_STRIP;
            case POINTS -> MetalConst.PRIM_POINT;
        };
    }

    public static int toIndexType(IndexType type) {
        return type == IndexType.INT ? MetalConst.INDEX_UINT32 : MetalConst.INDEX_UINT16;
    }
}
