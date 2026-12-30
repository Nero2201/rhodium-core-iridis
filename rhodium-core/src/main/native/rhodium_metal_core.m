// Rhodium Core: Native Apple Metal 4 & Metal 3.2 Core Bridge (Objective-C ARC, Apache-2.0)
#import "rhodium_metal_internal.h"
#import <MetalFX/MetalFX.h>
#import <QuartzCore/CAMetalLayer.h>
#import <objc/runtime.h>
#import <pthread.h>
#import <stdatomic.h>
#import <string.h>

extern void *objc_autoreleasePoolPush(void);
extern void objc_autoreleasePoolPop(void *pool);

static const int32_t kRhodiumMtl4Slots = 6;
static const NSUInteger kRhodiumInlineBufSize = 2u * 1024u * 1024u; // 2 MiB per in-flight slot
static char kRhodiumResidencyKey = 0;

@class RhodiumContextObj;

// Zero-cost weak back-reference shared by all allocations owned by a context so rhodium_release()
// removes buffers/textures from MTLResidencySet without needing a ctx pointer in the C ABI.
@interface RhodiumWeakCtx : NSObject
@property (nonatomic, weak) RhodiumContextObj *ctx;
@end

@implementation RhodiumWeakCtx
@end

// Internal context holding the MTLDevice, Metal 4 / Metal 3.2 queues, residency set, compiler,
// binary archive, utility pipelines, and atomic GPU completion tracker.
@interface RhodiumContextObj : NSObject
@property (nonatomic, strong) id<MTLDevice> device;
@property (nonatomic, strong) id<MTLCommandQueue> queue;
@property (nonatomic, strong) NSCondition *submitCond;
@property (nonatomic, assign) int64_t completedSubmit;
@property (nonatomic, assign) int64_t lastGpuTimeNs;
@property (nonatomic, assign) int64_t prevGpuTimeNs;
@property (nonatomic, assign) int32_t appleGpuFamily;
@property (nonatomic, strong) id<MTLLibrary> utilityLibrary;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, id<MTLRenderPipelineState>> *utilityPipelines;
@property (nonatomic, strong) NSMutableDictionary<NSString *, id<MTLComputePipelineState>> *clearComputePipelines;
@property (nonatomic, strong) id<MTLDepthStencilState> depthAlwaysWrite;
@property (nonatomic, strong) id<MTLBinaryArchive> binaryArchive;
@property (nonatomic, strong) NSString *binaryArchivePath;
@property (nonatomic, strong) NSLock *binaryArchiveLock;
@property (nonatomic, assign) BOOL binaryArchiveDirty;

// Metal 4 runtime state (macOS 26.0+ / Apple Silicon)
@property (nonatomic, assign) BOOL supportsMetal4;
@property (nonatomic, assign) BOOL metal4Active;
@property (nonatomic, strong) RhodiumWeakCtx *weakRef;
@property (nonatomic, strong) NSLock *residencyLock;
@property (nonatomic, assign) BOOL residencyDirty;
@property (nonatomic, assign) uint64_t nextMtl4Slot;
@property (nonatomic, assign) uint64_t nextMtl4CommitSeq;
@property (nonatomic, assign) uint64_t completedMtl4Seq;
@property (nonatomic, strong) NSMutableArray *mtl4Allocators;
@property (nonatomic, strong) NSMutableArray *mtl4CmdBuffers;
@property (nonatomic, strong) NSMutableArray *mtl4PresentAllocators;
@property (nonatomic, strong) NSMutableArray *mtl4PresentCmdBuffers;
@property (nonatomic, strong) NSMutableArray *mtl4PresentFragTables;
@property (nonatomic, strong) NSMutableArray *mtl4RenderPassDescs;
@property (nonatomic, strong) NSMutableArray *mtl4InlineBuffers;
@property (nonatomic, strong) NSMutableArray *mtl4VertTables;
@property (nonatomic, strong) NSMutableArray *mtl4FragTables;
@property (nonatomic, strong) NSMutableArray *mtl4CompTables;
#if RHODIUM_HAS_METAL4_SDK
@property (nonatomic, strong) id<MTL4CommandQueue> mtl4Queue API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4Compiler> mtl4Compiler API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4Compiler> mtl4UtilityCompiler API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4PipelineDataSetSerializer> mtl4Serializer API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4Archive> mtl4Archive API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTLResidencySet> residencySet API_AVAILABLE(macos(15.0));
@property (nonatomic, strong) id<MTLResidencySet> layerResidencySet API_AVAILABLE(macos(15.0));
#endif
@end

@implementation RhodiumContextObj {
@public
    uint64_t _slotCommitSeq[6];
    NSUInteger _slotBytesOffset[6];
    pthread_rwlock_t _compilerRwLock;
    BOOL _compilerRwLockInit;
}
- (void)dealloc {
    if (_compilerRwLockInit) {
        pthread_rwlock_destroy(&_compilerRwLock);
        _compilerRwLockInit = NO;
    }
}
@end

// Embedded utility shaders: present blit (RGBA8 -> BGRA8 + vertical flip + scaling) and partial scissor clear.
static NSString *const kRhodiumUtilityMsl = @""
"#include <metal_stdlib>\n"
"using namespace metal;\n"
"struct RhodiumFsOut {\n"
"    float4 pos [[position]];\n"
"    float2 uv;\n"
"};\n"
"vertex RhodiumFsOut rhodium_fs_vert(uint vid [[vertex_id]]) {\n"
"    float2 uv = float2((vid << 1) & 2, vid & 2);\n"
"    RhodiumFsOut o;\n"
"    o.pos = float4(uv * 2.0f - 1.0f, 0.0f, 1.0f);\n"
"    o.uv = uv;\n"
"    return o;\n"
"}\n"
"fragment float4 rhodium_present_frag(RhodiumFsOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {\n"
"    constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::linear);\n"
"    return float4(src.sample(s, in.uv).rgb, 1.0f);\n"
"}\n"
"struct RhodiumClearVals {\n"
"    float4 color;\n"
"    float depth;\n"
"    float _pad0;\n"
"    float _pad1;\n"
"    float _pad2;\n"
"};\n"
"fragment float4 rhodium_clear_color_frag(constant RhodiumClearVals &v [[buffer(0)]]) {\n"
"    return v.color;\n"
"}\n"
"struct RhodiumClearColorDepthOut {\n"
"    float4 color [[color(0)]];\n"
"    float depth [[depth(any)]];\n"
"};\n"
"fragment RhodiumClearColorDepthOut rhodium_clear_color_depth_frag(constant RhodiumClearVals &v [[buffer(0)]]) {\n"
"    RhodiumClearColorDepthOut o;\n"
"    o.color = v.color;\n"
"    o.depth = v.depth;\n"
"    return o;\n"
"}\n"
"struct RhodiumClearDepthOnlyOut {\n"
"    float depth [[depth(any)]];\n"
"};\n"
"fragment RhodiumClearDepthOnlyOut rhodium_clear_depth_only_frag(constant RhodiumClearVals &v [[buffer(0)]]) {\n"
"    RhodiumClearDepthOnlyOut o;\n"
"    o.depth = v.depth;\n"
"    return o;\n"
"}\n"
"kernel void rhodium_zero_1d_f(texture1d<float, access::write> t [[texture(0)]], uint gid [[thread_position_in_grid]]) {\n"
"    if (gid < t.get_width()) t.write(float4(0.0f), gid);\n"
"}\n"
"kernel void rhodium_zero_1d_u(texture1d<uint, access::write> t [[texture(0)]], uint gid [[thread_position_in_grid]]) {\n"
"    if (gid < t.get_width()) t.write(uint4(0u), gid);\n"
"}\n"
"kernel void rhodium_zero_1d_i(texture1d<int, access::write> t [[texture(0)]], uint gid [[thread_position_in_grid]]) {\n"
"    if (gid < t.get_width()) t.write(int4(0), gid);\n"
"}\n"
"kernel void rhodium_zero_2d_f(texture2d<float, access::write> t [[texture(0)]], uint2 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height()) t.write(float4(0.0f), gid);\n"
"}\n"
"kernel void rhodium_zero_2d_u(texture2d<uint, access::write> t [[texture(0)]], uint2 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height()) t.write(uint4(0u), gid);\n"
"}\n"
"kernel void rhodium_zero_2d_i(texture2d<int, access::write> t [[texture(0)]], uint2 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height()) t.write(int4(0), gid);\n"
"}\n"
"kernel void rhodium_zero_3d_f(texture3d<float, access::write> t [[texture(0)]], uint3 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height() && gid.z < t.get_depth()) t.write(float4(0.0f), gid);\n"
"}\n"
"kernel void rhodium_zero_3d_u(texture3d<uint, access::write> t [[texture(0)]], uint3 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height() && gid.z < t.get_depth()) t.write(uint4(0u), gid);\n"
"}\n"
"kernel void rhodium_zero_3d_i(texture3d<int, access::write> t [[texture(0)]], uint3 gid [[thread_position_in_grid]]) {\n"
"    if (gid.x < t.get_width() && gid.y < t.get_height() && gid.z < t.get_depth()) t.write(int4(0), gid);\n"
"}\n";

@interface RhodiumFrameObj : NSObject
@property (nonatomic, strong) RhodiumContextObj *ctx;
@property (nonatomic, strong) id<MTLCommandBuffer> cmdBuf;
@property (nonatomic, assign) BOOL isMetal4;
@property (nonatomic, assign) int32_t slotIndex;
@property (nonatomic, assign) BOOL hasWorldWork;
@property (nonatomic, assign) BOOL needsPostMfxBarrier;
@property (nonatomic, assign) NSUInteger dirtyForVertex;
@property (nonatomic, strong) id<MTLDrawable> presentDrawable;
@property (nonatomic, strong) id<MTLTexture> presentSrcTex;
@property (nonatomic, assign) int32_t presentWidth;
@property (nonatomic, assign) int32_t presentHeight;
@property (nonatomic, assign) double presentMinDuration;
@property (nonatomic, strong) NSMutableArray<id<MTLBuffer>> *overflowBuffers;
#if RHODIUM_HAS_METAL4_SDK
@property (nonatomic, strong) id<MTL4CommandBuffer> cmdBuf4 API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4ComputeCommandEncoder> activeBlitEnc4 API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) MTL4RenderPassDescriptor *rpd4 API_AVAILABLE(macos(26.0));
@property (nonatomic, assign) int32_t rpdLastColorCount;
@property (nonatomic, assign) BOOL rpdHadDepth;
@property (nonatomic, assign) BOOL rpdHadStencil;
@property (nonatomic, strong) id<MTL4ArgumentTable> vertTable API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4ArgumentTable> fragTable API_AVAILABLE(macos(26.0));
@property (nonatomic, strong) id<MTL4ArgumentTable> compTable API_AVAILABLE(macos(26.0));
#endif
@end

@implementation RhodiumFrameObj {
@public
    uintptr_t _blitWritten[8];
    int32_t _blitWrittenCount;
}
@end

#if RHODIUM_HAS_METAL4_SDK
API_AVAILABLE(macos(26.0))
@interface RhodiumMtl4RenderEnc : NSObject
@property (nonatomic, strong) RhodiumFrameObj *frame;
@property (nonatomic, strong) id<MTL4RenderCommandEncoder> enc;
@property (nonatomic, strong) id<MTL4ArgumentTable> vertTable;
@property (nonatomic, strong) id<MTL4ArgumentTable> fragTable;
@end

@implementation RhodiumMtl4RenderEnc
@end

API_AVAILABLE(macos(26.0))
@interface RhodiumMtl4ComputeEnc : NSObject
@property (nonatomic, strong) RhodiumFrameObj *frame;
@property (nonatomic, strong) id<MTL4ComputeCommandEncoder> enc;
@property (nonatomic, strong) id<MTL4ArgumentTable> compTable;
@end

@implementation RhodiumMtl4ComputeEnc
@end

static Class g_mtl4RenderEncClass = Nil;
static Class g_mtl4ComputeEncClass = Nil;
#endif

static void copy_cstr(char *dst, int32_t cap, const char *src) {
    if (!dst || cap <= 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }
    size_t len = strlen(src);
    if (len >= (size_t)cap) len = (size_t)cap - 1;
    memcpy(dst, src, len);
    dst[len] = '\0';
}

#if RHODIUM_HAS_METAL4_SDK
static inline void rhodium_residency_add(RhodiumContextObj *ctx, id alloc) {
    if (!ctx || !ctx.metal4Active || !alloc) return;
    if (@available(macOS 26.0, *)) {
        if (!ctx.residencySet || ![alloc conformsToProtocol:@protocol(MTLAllocation)]) return;
        [ctx.residencyLock lock];
        [ctx.residencySet addAllocation:(id<MTLAllocation>)alloc];
        ctx.residencyDirty = YES;
        [ctx.residencyLock unlock];
        objc_setAssociatedObject(alloc, &kRhodiumResidencyKey, ctx.weakRef, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
}

static inline void rhodium_residency_remove(id obj) {
    if (!obj) return;
    RhodiumWeakCtx *weakRef = objc_getAssociatedObject(obj, &kRhodiumResidencyKey);
    if (!weakRef) return;
    objc_setAssociatedObject(obj, &kRhodiumResidencyKey, nil, OBJC_ASSOCIATION_ASSIGN);
    RhodiumContextObj *ctx = weakRef.ctx;
    if (!ctx || !ctx.metal4Active) return;
    if (@available(macOS 26.0, *)) {
        if (ctx.residencySet && [obj conformsToProtocol:@protocol(MTLAllocation)]) {
            [ctx.residencyLock lock];
            [ctx.residencySet removeAllocation:(id<MTLAllocation>)obj];
            ctx.residencyDirty = YES;
            [ctx.residencyLock unlock];
        }
    }
}

static inline void rhodium_residency_commit_if_dirty(RhodiumContextObj *ctx) {
    if (!ctx || !ctx.metal4Active) return;
    if (@available(macOS 26.0, *)) {
        if (!ctx.residencySet) return;
        [ctx.residencyLock lock];
        if (ctx.residencyDirty) {
            [ctx.residencySet commit];
            ctx.residencyDirty = NO;
        }
        [ctx.residencyLock unlock];
    }
}

static MTLGPUAddress rhodium_frame_alloc_inline_bytes(RhodiumFrameObj *frame, const void *data, int32_t len) API_AVAILABLE(macos(26.0)) {
    RhodiumContextObj *ctx = frame.ctx;
    int32_t slot = frame.slotIndex;
    NSUInteger aligned = (((NSUInteger)len) + 63u) & ~(NSUInteger)63u;
    if (aligned == 0) aligned = 64u;
    id<MTLBuffer> ring = ctx.mtl4InlineBuffers[(NSUInteger)slot];
    NSUInteger off = ctx->_slotBytesOffset[slot];
    if (off + aligned <= ring.length) {
        memcpy((uint8_t *)ring.contents + off, data, (size_t)len);
        ctx->_slotBytesOffset[slot] = off + aligned;
        return ring.gpuAddress + off;
    }
    // Overflow fallback for exceptionally large single-frame push-constant bursts.
    NSUInteger allocSize = MAX(aligned, (NSUInteger)65536u);
    id<MTLBuffer> extra = [ctx.device newBufferWithLength:allocSize options:MTLResourceStorageModeShared];
    if (!extra) return 0;
    memcpy(extra.contents, data, (size_t)len);
    rhodium_residency_add(ctx, extra);
    if (!frame.overflowBuffers) {
        frame.overflowBuffers = [NSMutableArray array];
    }
    [frame.overflowBuffers addObject:extra];
    return extra.gpuAddress;
}
#endif

MTLPixelFormat rhodium_to_mtl_format(int32_t fmt) {
    switch (fmt) {
        case RHODIUM_FMT_RGBA8_UNORM:       return MTLPixelFormatRGBA8Unorm;
        case RHODIUM_FMT_RGBA8_SRGB:        return MTLPixelFormatRGBA8Unorm_sRGB;
        case RHODIUM_FMT_BGRA8_UNORM:       return MTLPixelFormatBGRA8Unorm;
        case RHODIUM_FMT_BGRA8_SRGB:        return MTLPixelFormatBGRA8Unorm_sRGB;
        case RHODIUM_FMT_R8_UNORM:          return MTLPixelFormatR8Unorm;
        case RHODIUM_FMT_RG8_UNORM:         return MTLPixelFormatRG8Unorm;
        case RHODIUM_FMT_R16_FLOAT:         return MTLPixelFormatR16Float;
        case RHODIUM_FMT_RG16_FLOAT:        return MTLPixelFormatRG16Float;
        case RHODIUM_FMT_RGBA16_FLOAT:      return MTLPixelFormatRGBA16Float;
        case RHODIUM_FMT_R32_FLOAT:         return MTLPixelFormatR32Float;
        case RHODIUM_FMT_RG32_FLOAT:        return MTLPixelFormatRG32Float;
        case RHODIUM_FMT_RGBA32_FLOAT:      return MTLPixelFormatRGBA32Float;
        case RHODIUM_FMT_RG11B10_FLOAT:     return MTLPixelFormatRG11B10Float;
        case RHODIUM_FMT_RGB10A2_UNORM:     return MTLPixelFormatRGB10A2Unorm;
        case RHODIUM_FMT_R32_UINT:          return MTLPixelFormatR32Uint;
        case RHODIUM_FMT_R32_SINT:          return MTLPixelFormatR32Sint;
        case RHODIUM_FMT_RGBA32_UINT:       return MTLPixelFormatRGBA32Uint;
        case RHODIUM_FMT_R16_UNORM:         return MTLPixelFormatR16Unorm;
        case RHODIUM_FMT_RG16_UNORM:        return MTLPixelFormatRG16Unorm;
        case RHODIUM_FMT_RGBA16_UNORM:      return MTLPixelFormatRGBA16Unorm;
        case RHODIUM_FMT_R8_SNORM:          return MTLPixelFormatR8Snorm;
        case RHODIUM_FMT_RGBA8_SNORM:       return MTLPixelFormatRGBA8Snorm;
        case RHODIUM_FMT_R16_SNORM:         return MTLPixelFormatR16Snorm;
        case RHODIUM_FMT_RGBA16_SNORM:      return MTLPixelFormatRGBA16Snorm;
        case RHODIUM_FMT_DEPTH32_FLOAT:     return MTLPixelFormatDepth32Float;
        case RHODIUM_FMT_DEPTH32_STENCIL8:  return MTLPixelFormatDepth32Float_Stencil8;
        // Apple Silicon does not support Depth24Unorm_Stencil8; promote transparently to Depth32Float_Stencil8.
        case RHODIUM_FMT_DEPTH24_STENCIL8:  return MTLPixelFormatDepth32Float_Stencil8;
        case RHODIUM_FMT_DEPTH16_UNORM:     return MTLPixelFormatDepth16Unorm;
        case RHODIUM_FMT_R8_UINT:           return MTLPixelFormatR8Uint;
        case RHODIUM_FMT_RG8_SNORM:         return MTLPixelFormatRG8Snorm;
        case RHODIUM_FMT_RGB9E5_FLOAT:      return MTLPixelFormatRGB9E5Float;
        case RHODIUM_FMT_R8_SINT:           return MTLPixelFormatR8Sint;
        case RHODIUM_FMT_RG8_UINT:          return MTLPixelFormatRG8Uint;
        case RHODIUM_FMT_RG8_SINT:          return MTLPixelFormatRG8Sint;
        case RHODIUM_FMT_RGBA8_UINT:        return MTLPixelFormatRGBA8Uint;
        case RHODIUM_FMT_RGBA8_SINT:        return MTLPixelFormatRGBA8Sint;
        case RHODIUM_FMT_R16_UINT:          return MTLPixelFormatR16Uint;
        case RHODIUM_FMT_R16_SINT:          return MTLPixelFormatR16Sint;
        case RHODIUM_FMT_RG16_UINT:         return MTLPixelFormatRG16Uint;
        case RHODIUM_FMT_RG16_SINT:         return MTLPixelFormatRG16Sint;
        case RHODIUM_FMT_RGBA16_UINT:       return MTLPixelFormatRGBA16Uint;
        case RHODIUM_FMT_RGBA16_SINT:       return MTLPixelFormatRGBA16Sint;
        case RHODIUM_FMT_RG32_UINT:         return MTLPixelFormatRG32Uint;
        case RHODIUM_FMT_RG32_SINT:         return MTLPixelFormatRG32Sint;
        case RHODIUM_FMT_RGBA32_SINT:       return MTLPixelFormatRGBA32Sint;
        case RHODIUM_FMT_RGB10A2_UINT:      return MTLPixelFormatRGB10A2Uint;
        case RHODIUM_FMT_STENCIL8:          return MTLPixelFormatStencil8;
        case RHODIUM_FMT_RG16_SNORM:        return MTLPixelFormatRG16Snorm;
        default:                           return MTLPixelFormatInvalid;
    }
}

static NSUInteger rhodium_pixel_format_bytes(int32_t fmt) {
    switch (fmt) {
        case RHODIUM_FMT_R8_UNORM:
        case RHODIUM_FMT_R8_SNORM:
        case RHODIUM_FMT_R8_UINT:
        case RHODIUM_FMT_R8_SINT:
        case RHODIUM_FMT_STENCIL8:
            return 1;
        case RHODIUM_FMT_RG8_UNORM:
        case RHODIUM_FMT_RG8_SNORM:
        case RHODIUM_FMT_RG8_UINT:
        case RHODIUM_FMT_RG8_SINT:
        case RHODIUM_FMT_R16_UNORM:
        case RHODIUM_FMT_R16_SNORM:
        case RHODIUM_FMT_R16_UINT:
        case RHODIUM_FMT_R16_SINT:
        case RHODIUM_FMT_R16_FLOAT:
        case RHODIUM_FMT_DEPTH16_UNORM:
            return 2;
        case RHODIUM_FMT_RGBA16_UNORM:
        case RHODIUM_FMT_RGBA16_SNORM:
        case RHODIUM_FMT_RGBA16_UINT:
        case RHODIUM_FMT_RGBA16_SINT:
        case RHODIUM_FMT_RGBA16_FLOAT:
        case RHODIUM_FMT_RG32_FLOAT:
        case RHODIUM_FMT_RG32_UINT:
        case RHODIUM_FMT_RG32_SINT:
        case RHODIUM_FMT_DEPTH32_STENCIL8:
        case RHODIUM_FMT_DEPTH24_STENCIL8:
            return 8;
        case RHODIUM_FMT_RGBA32_FLOAT:
        case RHODIUM_FMT_RGBA32_UINT:
        case RHODIUM_FMT_RGBA32_SINT:
            return 16;
        default:
            return 4;
    }
}

static MTLCompareFunction to_compare_func(int32_t op) {
    switch (op) {
        case 0: return MTLCompareFunctionNever;
        case 1: return MTLCompareFunctionLess;
        case 2: return MTLCompareFunctionEqual;
        case 3: return MTLCompareFunctionLessEqual;
        case 4: return MTLCompareFunctionGreater;
        case 5: return MTLCompareFunctionNotEqual;
        case 6: return MTLCompareFunctionGreaterEqual;
        case 7: return MTLCompareFunctionAlways;
        default: return MTLCompareFunctionAlways;
    }
}

static MTLSamplerAddressMode to_address_mode(int32_t mode) {
    switch (mode) {
        case 0: return MTLSamplerAddressModeRepeat;
        case 1: return MTLSamplerAddressModeClampToEdge;
        case 2: return MTLSamplerAddressModeMirrorRepeat;
        case 3: return MTLSamplerAddressModeClampToBorderColor;
        default: return MTLSamplerAddressModeRepeat;
    }
}

static MTLSamplerMinMagFilter to_min_mag_filter(int32_t mode) {
    return mode == 1 ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
}

static MTLSamplerMipFilter to_mip_filter(int32_t mode) {
    switch (mode) {
        case 1: return MTLSamplerMipFilterNearest;
        case 2: return MTLSamplerMipFilterLinear;
        default: return MTLSamplerMipFilterNotMipmapped;
    }
}

static MTLBlendFactor to_blend_factor(int32_t f) {
    switch (f) {
        case 0:  return MTLBlendFactorZero;
        case 1:  return MTLBlendFactorOne;
        case 2:  return MTLBlendFactorSourceColor;
        case 3:  return MTLBlendFactorOneMinusSourceColor;
        case 4:  return MTLBlendFactorDestinationColor;
        case 5:  return MTLBlendFactorOneMinusDestinationColor;
        case 6:  return MTLBlendFactorSourceAlpha;
        case 7:  return MTLBlendFactorOneMinusSourceAlpha;
        case 8:  return MTLBlendFactorDestinationAlpha;
        case 9:  return MTLBlendFactorOneMinusDestinationAlpha;
        case 10: return MTLBlendFactorBlendColor;
        case 11: return MTLBlendFactorOneMinusBlendColor;
        case 12: return MTLBlendFactorBlendAlpha;
        case 13: return MTLBlendFactorOneMinusBlendAlpha;
        case 14: return MTLBlendFactorSourceAlphaSaturated;
        default: return MTLBlendFactorOne;
    }
}

static MTLBlendOperation to_blend_op(int32_t op) {
    switch (op) {
        case 0: return MTLBlendOperationAdd;
        case 1: return MTLBlendOperationSubtract;
        case 2: return MTLBlendOperationReverseSubtract;
        case 3: return MTLBlendOperationMin;
        case 4: return MTLBlendOperationMax;
        default: return MTLBlendOperationAdd;
    }
}

static MTLVertexFormat to_vertex_format(int32_t f) {
    switch (f) {
        case 1:  return MTLVertexFormatFloat;
        case 2:  return MTLVertexFormatFloat2;
        case 3:  return MTLVertexFormatFloat3;
        case 4:  return MTLVertexFormatFloat4;
        case 5:  return MTLVertexFormatUChar4Normalized;
        case 6:  return MTLVertexFormatChar4Normalized;
        case 7:  return MTLVertexFormatUShort2;
        case 8:  return MTLVertexFormatShort2;
        case 9:  return MTLVertexFormatUShort2Normalized;
        case 10: return MTLVertexFormatShort2Normalized;
        case 11: return MTLVertexFormatInt;
        case 12: return MTLVertexFormatInt2;
        case 13: return MTLVertexFormatInt3;
        case 14: return MTLVertexFormatInt4;
        case 15: return MTLVertexFormatUInt;
        case 16: return MTLVertexFormatUInt2;
        case 17: return MTLVertexFormatUInt3;
        case 18: return MTLVertexFormatUInt4;
        case 19: return MTLVertexFormatUChar4;
        case 20: return MTLVertexFormatChar3Normalized;
        case 21: return MTLVertexFormatShort4;
        case 22: return MTLVertexFormatShort4Normalized;
        case 23: return MTLVertexFormatUShort4;
        case 24: return MTLVertexFormatUShort4Normalized;
        case 25: return MTLVertexFormatHalf2;
        case 26: return MTLVertexFormatHalf4;
        case 27: return MTLVertexFormatChar4;
        case 28: return MTLVertexFormatUChar2;
        case 29: return MTLVertexFormatUChar2Normalized;
        default: return MTLVertexFormatFloat4;
    }
}

static MTLPrimitiveType to_primitive(int32_t p) {
    switch (p) {
        case 0: return MTLPrimitiveTypeTriangle;
        case 1: return MTLPrimitiveTypeTriangleStrip;
        case 2: return MTLPrimitiveTypeLine;
        case 3: return MTLPrimitiveTypeLineStrip;
        case 4: return MTLPrimitiveTypePoint;
        default: return MTLPrimitiveTypeTriangle;
    }
}

static MTLLoadAction to_load_action(int32_t op) {
    switch (op) {
        case RHODIUM_LOAD_CLEAR:     return MTLLoadActionClear;
        case RHODIUM_LOAD_DONT_CARE: return MTLLoadActionDontCare;
        default:                    return MTLLoadActionLoad;
    }
}

static MTLStoreAction to_store_action(int32_t op) {
    return op == RHODIUM_STORE_DONT_CARE ? MTLStoreActionDontCare : MTLStoreActionStore;
}

// ---- Cross-TU accessors ----

id<MTLDevice> rhodium_ctx_mtl_device(void *ctx_ptr) {
    return ((__bridge RhodiumContextObj *)ctx_ptr).device;
}

bool rhodium_ctx_is_metal4(void *ctx_ptr) {
    return ctx_ptr && ((__bridge RhodiumContextObj *)ctx_ptr).metal4Active;
}

id<MTLCommandBuffer> rhodium_frame_mtl_cmdbuf(void *frame_ptr) {
    return ((__bridge RhodiumFrameObj *)frame_ptr).cmdBuf;
}

bool rhodium_frame_is_metal4(void *frame_ptr) {
    return frame_ptr && ((__bridge RhodiumFrameObj *)frame_ptr).isMetal4;
}

#if RHODIUM_HAS_METAL4_SDK
id<MTL4CommandQueue> rhodium_ctx_mtl4_queue(void *ctx_ptr) {
    return ((__bridge RhodiumContextObj *)ctx_ptr).mtl4Queue;
}

id<MTL4Compiler> rhodium_ctx_mtl4_compiler(void *ctx_ptr) {
    return ((__bridge RhodiumContextObj *)ctx_ptr).mtl4Compiler;
}

id<MTL4Compiler> rhodium_ctx_mtl4_utility_compiler(void *ctx_ptr) {
    RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
    return ctx.mtl4UtilityCompiler ? ctx.mtl4UtilityCompiler : ctx.mtl4Compiler;
}

void rhodium_ctx_register_layer_residency(void *ctx_ptr, id<MTLResidencySet> rset) {
    if (!ctx_ptr || !rset) return;
    RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
    if (!ctx.metal4Active || !ctx.mtl4Queue) return;
    if (ctx.layerResidencySet == rset) return;
    if (ctx.layerResidencySet) {
        [ctx.mtl4Queue removeResidencySet:ctx.layerResidencySet];
    }
    ctx.layerResidencySet = rset;
    [ctx.mtl4Queue addResidencySet:rset];
}

id<MTL4CommandBuffer> rhodium_frame_mtl4_cmdbuf(void *frame_ptr) {
    return ((__bridge RhodiumFrameObj *)frame_ptr).cmdBuf4;
}

id<MTL4ArgumentTable> rhodium_frame_mtl4_frag_table(void *frame_ptr) {
    return ((__bridge RhodiumFrameObj *)frame_ptr).fragTable;
}

void rhodium_frame_schedule_present(
    void *frame_ptr,
    id<MTLDrawable> drawable,
    id<MTLTexture> src_tex,
    int32_t width,
    int32_t height,
    double min_duration
) {
    if (!frame_ptr) return;
    RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
    frame.presentDrawable = drawable;
    frame.presentSrcTex = src_tex;
    frame.presentWidth = width;
    frame.presentHeight = height;
    frame.presentMinDuration = min_duration;
}

static void rhodium_frame_flush_blit4(RhodiumFrameObj *frame) API_AVAILABLE(macos(26.0));

void rhodium_frame_flush_for_mfx(void *frame_ptr) {
    if (!frame_ptr) return;
    RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
    if (frame.isMetal4) {
        rhodium_frame_flush_blit4(frame);
        frame.hasWorldWork = YES;
    }
}

void rhodium_frame_mark_post_mfx_barrier(void *frame_ptr) {
    if (!frame_ptr) return;
    RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
    frame.needsPostMfxBarrier = YES;
    frame.dirtyForVertex |= MTLStageAll;
}
#endif

id<MTLRenderPipelineState> rhodium_get_utility_pso(void *frame_ptr, int32_t kind, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt) {
    RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
    RhodiumContextObj *ctx = frame.ctx;
    uint64_t keyVal = ((uint64_t)kind << 40) | ((uint64_t)colorFmt << 20) | (uint64_t)depthFmt;
    NSNumber *key = @(keyVal);
    id<MTLRenderPipelineState> cached = ctx.utilityPipelines[key];
    if (cached) return cached;

    NSString *fragName;
    if (kind == 0) {
        fragName = @"rhodium_present_frag";
    } else if (colorFmt != MTLPixelFormatInvalid && depthFmt != MTLPixelFormatInvalid) {
        fragName = @"rhodium_clear_color_depth_frag";
    } else if (depthFmt != MTLPixelFormatInvalid) {
        fragName = @"rhodium_clear_depth_only_frag";
    } else {
        fragName = @"rhodium_clear_color_frag";
    }

    NSError *err = nil;
    id<MTLRenderPipelineState> pso = nil;

#if RHODIUM_HAS_METAL4_SDK
    if (ctx.metal4Active) {
        if (@available(macOS 26.0, *)) {
            MTL4RenderPipelineDescriptor *rpd4 = [[MTL4RenderPipelineDescriptor alloc] init];
            MTL4LibraryFunctionDescriptor *vfd = [[MTL4LibraryFunctionDescriptor alloc] init];
            vfd.library = ctx.utilityLibrary;
            vfd.name = @"rhodium_fs_vert";
            MTL4LibraryFunctionDescriptor *ffd = [[MTL4LibraryFunctionDescriptor alloc] init];
            ffd.library = ctx.utilityLibrary;
            ffd.name = fragName;
            rpd4.vertexFunctionDescriptor = vfd;
            rpd4.fragmentFunctionDescriptor = ffd;
            if (colorFmt != MTLPixelFormatInvalid) {
                rpd4.colorAttachments[0].pixelFormat = colorFmt;
                rpd4.colorAttachments[0].blendingState = MTL4BlendStateDisabled;
            }
            pso = [ctx.mtl4UtilityCompiler newRenderPipelineStateWithDescriptor:rpd4 compilerTaskOptions:nil error:&err];
        }
    }
#endif
    if (!pso && !ctx.metal4Active) {
        MTLRenderPipelineDescriptor *rpd = [[MTLRenderPipelineDescriptor alloc] init];
        rpd.vertexFunction = [ctx.utilityLibrary newFunctionWithName:@"rhodium_fs_vert"];
        rpd.fragmentFunction = [ctx.utilityLibrary newFunctionWithName:fragName];
        if (colorFmt != MTLPixelFormatInvalid) {
            rpd.colorAttachments[0].pixelFormat = colorFmt;
        }
        if (depthFmt != MTLPixelFormatInvalid) {
            rpd.depthAttachmentPixelFormat = depthFmt;
            if (depthFmt == MTLPixelFormatDepth32Float_Stencil8 || depthFmt == MTLPixelFormatDepth24Unorm_Stencil8) {
                rpd.stencilAttachmentPixelFormat = depthFmt;
            }
        }
        pso = [ctx.device newRenderPipelineStateWithDescriptor:rpd error:&err];
    }

    if (pso) {
        ctx.utilityPipelines[key] = pso;
    } else {
        NSLog(@"Rhodium Core: failed to create utility PSO (kind=%d, metal4=%d): %@", kind, ctx.metal4Active, err);
    }
    return pso;
}

static int32_t detect_apple_family(id<MTLDevice> device) {
    if ([device supportsFamily:MTLGPUFamilyApple9]) return 9;
    if ([device supportsFamily:MTLGPUFamilyApple8]) return 8;
    if ([device supportsFamily:MTLGPUFamilyApple7]) return 7;
    if ([device supportsFamily:MTLGPUFamilyApple6]) return 6;
    return 0;
}

#if RHODIUM_HAS_METAL4_SDK
static BOOL init_metal4_resources(RhodiumContextObj *ctx) API_AVAILABLE(macos(26.0)) {
    id<MTLDevice> device = ctx.device;
    if (![device respondsToSelector:@selector(newMTL4CommandQueueWithDescriptor:error:)]
        || ![device respondsToSelector:@selector(newCompilerWithDescriptor:error:)]
        || ![device respondsToSelector:@selector(newResidencySetWithDescriptor:error:)]
        || ![device respondsToSelector:@selector(newArgumentTableWithDescriptor:error:)]) {
        return NO;
    }

    NSError *err = nil;
    MTL4CommandQueueDescriptor *qd = [[MTL4CommandQueueDescriptor alloc] init];
    qd.label = @"RhodiumCore.Metal4Queue";
    id<MTL4CommandQueue> q4 = [device newMTL4CommandQueueWithDescriptor:qd error:&err];
    if (!q4) {
        NSLog(@"Rhodium Core: Metal 4 queue creation failed (%@); falling back to Metal 3.2", err);
        return NO;
    }

    MTL4PipelineDataSetSerializerDescriptor *sd = [[MTL4PipelineDataSetSerializerDescriptor alloc] init];
    sd.configuration = MTL4PipelineDataSetSerializerConfigurationCaptureBinaries;
    id<MTL4PipelineDataSetSerializer> serializer = [device newPipelineDataSetSerializerWithDescriptor:sd];

    MTL4CompilerDescriptor *cd = [[MTL4CompilerDescriptor alloc] init];
    cd.label = @"RhodiumCore.Metal4Compiler";
    cd.pipelineDataSetSerializer = serializer;
    id<MTL4Compiler> compiler = [device newCompilerWithDescriptor:cd error:&err];
    if (!compiler) {
        NSLog(@"Rhodium Core: Metal 4 compiler creation failed (%@); falling back to Metal 3.2", err);
        return NO;
    }

    MTL4CompilerDescriptor *ucd = [[MTL4CompilerDescriptor alloc] init];
    ucd.label = @"RhodiumCore.Metal4UtilityCompiler";
    id<MTL4Compiler> utilCompiler = [device newCompilerWithDescriptor:ucd error:&err];
    if (!utilCompiler) {
        utilCompiler = compiler;
    }

    MTLResidencySetDescriptor *rsd = [[MTLResidencySetDescriptor alloc] init];
    rsd.label = @"RhodiumCore.ResidencySet";
    rsd.initialCapacity = 512;
    id<MTLResidencySet> rset = [device newResidencySetWithDescriptor:rsd error:&err];
    if (!rset) {
        NSLog(@"Rhodium Core: MTLResidencySet creation failed (%@); falling back to Metal 3.2", err);
        return NO;
    }

    NSMutableArray *allocs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *cmdBufs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *presentAllocs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *presentCmdBufs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *presentFragTables = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *rpdDescs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *inlineBufs = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *vertTables = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *fragTables = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];
    NSMutableArray *compTables = [NSMutableArray arrayWithCapacity:(NSUInteger)kRhodiumMtl4Slots];

    MTL4ArgumentTableDescriptor *atd = [[MTL4ArgumentTableDescriptor alloc] init];
    atd.maxBufferBindCount = 31;
    atd.maxTextureBindCount = 128;
    atd.maxSamplerStateBindCount = 16;
    atd.initializeBindings = YES;
    atd.supportAttributeStrides = NO;

    MTL4ArgumentTableDescriptor *patd = [[MTL4ArgumentTableDescriptor alloc] init];
    patd.maxBufferBindCount = 0;
    patd.maxTextureBindCount = 1;
    patd.maxSamplerStateBindCount = 0;
    patd.initializeBindings = YES;
    patd.supportAttributeStrides = NO;

    for (int32_t i = 0; i < kRhodiumMtl4Slots; i++) {
        MTL4CommandAllocatorDescriptor *ad = [[MTL4CommandAllocatorDescriptor alloc] init];
        ad.label = [NSString stringWithFormat:@"RhodiumCore.Mtl4Alloc.%d", i];
        id<MTL4CommandAllocator> alloc = [device newCommandAllocatorWithDescriptor:ad error:&err];
        id<MTL4CommandBuffer> cb = [device newCommandBuffer];
        MTL4CommandAllocatorDescriptor *pad = [[MTL4CommandAllocatorDescriptor alloc] init];
        pad.label = [NSString stringWithFormat:@"RhodiumCore.Mtl4PresentAlloc.%d", i];
        id<MTL4CommandAllocator> pAlloc = [device newCommandAllocatorWithDescriptor:pad error:&err];
        id<MTL4CommandBuffer> pCb = [device newCommandBuffer];
        patd.label = [NSString stringWithFormat:@"RhodiumCore.PresentFragTable.%d", i];
        id<MTL4ArgumentTable> pft = [device newArgumentTableWithDescriptor:patd error:&err];
        MTL4RenderPassDescriptor *rpd = [[MTL4RenderPassDescriptor alloc] init];
        id<MTLBuffer> ibuf = [device newBufferWithLength:kRhodiumInlineBufSize options:MTLResourceStorageModeShared];
        ibuf.label = [NSString stringWithFormat:@"RhodiumCore.Mtl4Inline.%d", i];
        atd.label = [NSString stringWithFormat:@"RhodiumCore.VertTable.%d", i];
        id<MTL4ArgumentTable> vt = [device newArgumentTableWithDescriptor:atd error:&err];
        atd.label = [NSString stringWithFormat:@"RhodiumCore.FragTable.%d", i];
        id<MTL4ArgumentTable> ft = [device newArgumentTableWithDescriptor:atd error:&err];
        atd.label = [NSString stringWithFormat:@"RhodiumCore.CompTable.%d", i];
        id<MTL4ArgumentTable> ct = [device newArgumentTableWithDescriptor:atd error:&err];
        if (!alloc || !cb || !pAlloc || !pCb || !pft || !rpd || !ibuf || !vt || !ft || !ct) {
            NSLog(@"Rhodium Core: Metal 4 slot %d init failed (%@); falling back to Metal 3.2", i, err);
            return NO;
        }
        [rset addAllocation:ibuf];
        [allocs addObject:alloc];
        [cmdBufs addObject:cb];
        [presentAllocs addObject:pAlloc];
        [presentCmdBufs addObject:pCb];
        [presentFragTables addObject:pft];
        [rpdDescs addObject:rpd];
        [inlineBufs addObject:ibuf];
        [vertTables addObject:vt];
        [fragTables addObject:ft];
        [compTables addObject:ct];
        ctx->_slotCommitSeq[i] = 0;
        ctx->_slotBytesOffset[i] = 0;
    }

    [rset commit];
    [rset requestResidency];
    [q4 addResidencySet:rset];

    g_mtl4RenderEncClass = [RhodiumMtl4RenderEnc class];
    g_mtl4ComputeEncClass = [RhodiumMtl4ComputeEnc class];

    ctx.mtl4Queue = q4;
    ctx.mtl4Compiler = compiler;
    ctx.mtl4UtilityCompiler = utilCompiler;
    ctx.mtl4Serializer = serializer;
    ctx.residencySet = rset;
    ctx.residencyDirty = NO;
    ctx.mtl4Allocators = allocs;
    ctx.mtl4CmdBuffers = cmdBufs;
    ctx.mtl4PresentAllocators = presentAllocs;
    ctx.mtl4PresentCmdBuffers = presentCmdBufs;
    ctx.mtl4PresentFragTables = presentFragTables;
    ctx.mtl4RenderPassDescs = rpdDescs;
    ctx.mtl4InlineBuffers = inlineBufs;
    ctx.mtl4VertTables = vertTables;
    ctx.mtl4FragTables = fragTables;
    ctx.mtl4CompTables = compTables;
    ctx.metal4Active = YES;
    return YES;
}
#endif

// ---- Context & Lifecycle ----

void *rhodium_ctx_create_with_mode(int32_t api_mode, char *err_buf, int32_t err_cap) {
    @autoreleasepool {
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        if (!device) {
            copy_cstr(err_buf, err_cap, "MTLCreateSystemDefaultDevice() returned nil");
            return NULL;
        }

        RhodiumContextObj *ctx = [[RhodiumContextObj alloc] init];
        ctx.device = device;
        ctx.submitCond = [[NSCondition alloc] init];
        ctx.completedSubmit = 0;
        ctx.appleGpuFamily = detect_apple_family(device);
        ctx.utilityPipelines = [NSMutableDictionary dictionary];
        ctx.clearComputePipelines = [NSMutableDictionary dictionary];
        ctx.binaryArchiveLock = [[NSLock alloc] init];
        ctx.binaryArchiveDirty = NO;
        ctx.residencyLock = [[NSLock alloc] init];
        pthread_rwlock_init(&ctx->_compilerRwLock, NULL);
        ctx->_compilerRwLockInit = YES;
        ctx.weakRef = [[RhodiumWeakCtx alloc] init];
        ctx.weakRef.ctx = ctx;

#if RHODIUM_HAS_METAL4_SDK
        if (@available(macOS 26.0, *)) {
            ctx.supportsMetal4 = [device supportsFamily:MTLGPUFamilyMetal4]
                && [device respondsToSelector:@selector(newMTL4CommandQueueWithDescriptor:error:)]
                && [device respondsToSelector:@selector(newCompilerWithDescriptor:error:)];
            if (ctx.supportsMetal4 && api_mode != RHODIUM_API_METAL_3) {
                init_metal4_resources(ctx);
            }
        }
#endif

        if (!ctx.metal4Active) {
            id<MTLCommandQueue> queue = [device newCommandQueue];
            if (!queue) {
                copy_cstr(err_buf, err_cap, "Failed to create MTLCommandQueue");
                return NULL;
            }
            queue.label = @"RhodiumCore.MainQueue";
            ctx.queue = queue;
        }

        NSError *utilErr = nil;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                MTL4LibraryDescriptor *ld = [[MTL4LibraryDescriptor alloc] init];
                ld.source = kRhodiumUtilityMsl;
                ld.name = @"RhodiumCore.Utility";
                ctx.utilityLibrary = [ctx.mtl4UtilityCompiler newLibraryWithDescriptor:ld error:&utilErr];
            }
        }
#endif
        if (!ctx.utilityLibrary && !ctx.metal4Active) {
            ctx.utilityLibrary = [device newLibraryWithSource:kRhodiumUtilityMsl options:nil error:&utilErr];
        }
        if (!ctx.utilityLibrary) {
            copy_cstr(err_buf, err_cap, utilErr ? utilErr.localizedDescription.UTF8String : "Failed to compile utility shaders");
            return NULL;
        }

        MTLDepthStencilDescriptor *dsd = [[MTLDepthStencilDescriptor alloc] init];
        dsd.depthCompareFunction = MTLCompareFunctionAlways;
        dsd.depthWriteEnabled = YES;
        ctx.depthAlwaysWrite = [device newDepthStencilStateWithDescriptor:dsd];

        return (__bridge_retained void *)ctx;
    }
}

void *rhodium_ctx_create(char *err_buf, int32_t err_cap) {
    return rhodium_ctx_create_with_mode(RHODIUM_API_AUTO, err_buf, err_cap);
}

void rhodium_ctx_destroy(void *ctx_ptr) {
    if (!ctx_ptr) return;
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge_transfer RhodiumContextObj *)ctx_ptr;
        ctx.weakRef.ctx = nil;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                if (ctx.layerResidencySet && ctx.mtl4Queue) {
                    [ctx.mtl4Queue removeResidencySet:ctx.layerResidencySet];
                    ctx.layerResidencySet = nil;
                }
                if (ctx.residencySet) {
                    if (ctx.mtl4Queue) {
                        [ctx.mtl4Queue removeResidencySet:ctx.residencySet];
                    }
                    [ctx.residencyLock lock];
                    [ctx.residencySet removeAllAllocations];
                    [ctx.residencySet commit];
                    [ctx.residencySet endResidency];
                    ctx.residencyDirty = NO;
                    [ctx.residencyLock unlock];
                    ctx.residencySet = nil;
                }
                ctx.mtl4Archive = nil;
                ctx.mtl4Serializer = nil;
                ctx.mtl4UtilityCompiler = nil;
                ctx.mtl4Compiler = nil;
                ctx.mtl4Queue = nil;
            }
        }
#endif
        ctx.mtl4Allocators = nil;
        ctx.mtl4CmdBuffers = nil;
        ctx.mtl4PresentAllocators = nil;
        ctx.mtl4PresentCmdBuffers = nil;
        ctx.mtl4PresentFragTables = nil;
        ctx.mtl4RenderPassDescs = nil;
        ctx.mtl4InlineBuffers = nil;
        ctx.mtl4VertTables = nil;
        ctx.mtl4FragTables = nil;
        ctx.mtl4CompTables = nil;
        ctx.queue = nil;
        ctx.device = nil;
    }
}

void rhodium_ctx_device_name(void *ctx_ptr, char *out_buf, int32_t cap) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        copy_cstr(out_buf, cap, ctx.device.name.UTF8String);
    }
}

void rhodium_ctx_limits(void *ctx_ptr, int64_t *out6) {
    if (!ctx_ptr || !out6) return;
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        id<MTLDevice> d = ctx.device;
        out6[0] = (int64_t)d.maxBufferLength;
        out6[1] = 16384; // Apple Silicon 2D texture max dimension
        out6[2] = d.hasUnifiedMemory ? 1 : 0;
        out6[3] = (int64_t)ctx.appleGpuFamily;
        out6[4] = 8; // Metal MRT max color attachments
        int64_t caps = 0;
        if (NSClassFromString(@"MTLFXSpatialScalerDescriptor") != nil
            && [MTLFXSpatialScalerDescriptor supportsDevice:d]) {
            caps |= (1LL << 0);
        }
        if (NSClassFromString(@"MTLFXTemporalScalerDescriptor") != nil
            && [MTLFXTemporalScalerDescriptor supportsDevice:d]) {
            caps |= (1LL << 1);
        }
        if (@available(macOS 26.0, *)) {
            if (NSClassFromString(@"MTLFXFrameInterpolatorDescriptor") != nil
                && [MTLFXFrameInterpolatorDescriptor supportsDevice:d]) {
                caps |= (1LL << 2);
            }
        }
        if (ctx.metal4Active) {
            caps |= (1LL << 3);
        }
        if (ctx.supportsMetal4) {
            caps |= (1LL << 4);
        }
#if RHODIUM_HAS_METAL4_SDK
        if (@available(macOS 15.0, *)) {
            if (ctx.residencySet != nil) {
                caps |= (1LL << 5);
            }
        }
#endif
        if (d.supportsRaytracing) {
            caps |= (1LL << 6);
        }
        if (@available(macOS 26.0, *)) {
            if (NSClassFromString(@"MTLFXTemporalDenoisedScalerDescriptor") != nil) {
                BOOL dnOk = ctx.metal4Active
                    ? [MTLFXTemporalDenoisedScalerDescriptor supportsMetal4FX:d]
                    : [MTLFXTemporalDenoisedScalerDescriptor supportsDevice:d];
                if (dnOk) {
                    caps |= (1LL << 7);
                }
            }
        }
        out6[5] = caps;
    }
}

int64_t rhodium_ctx_residency_count(void *ctx_ptr) {
    if (!ctx_ptr) return 0;
#if RHODIUM_HAS_METAL4_SDK
    RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
    if (!ctx.metal4Active) return 0;
    if (@available(macOS 15.0, *)) {
        if (!ctx.residencySet) return 0;
        [ctx.residencyLock lock];
        int64_t count = (int64_t)ctx.residencySet.allocationCount;
        [ctx.residencyLock unlock];
        return count;
    }
#endif
    return 0;
}

int64_t rhodium_ctx_completed_submit(void *ctx_ptr) {
    RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
    [ctx.submitCond lock];
    int64_t val = ctx.completedSubmit;
    [ctx.submitCond unlock];
    return val;
}

int64_t rhodium_ctx_last_gpu_time_ns(void *ctx_ptr) {
    if (!ctx_ptr) return 0;
    RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
    [ctx.submitCond lock];
    // When FrameGen splits a frame into (world+FG) + (short present blit), return the heavier work submit
    // if the latest submit was a sub-millisecond present pass so GPU telemetry reflects true render cost.
    int64_t last = ctx.lastGpuTimeNs;
    int64_t prev = ctx.prevGpuTimeNs;
    [ctx.submitCond unlock];
    if (last > 0 && last < 500000LL && prev > last * 3LL) {
        return last + prev;
    }
    return last;
}

bool rhodium_ctx_wait_submit(void *ctx_ptr, int64_t submit_index, int64_t timeout_ns) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:(double)timeout_ns / 1e9];
        [ctx.submitCond lock];
        while (ctx.completedSubmit < submit_index) {
            if (![ctx.submitCond waitUntilDate:deadline]) {
                bool ok = ctx.completedSubmit >= submit_index;
                [ctx.submitCond unlock];
                return ok;
            }
        }
        [ctx.submitCond unlock];
        return true;
    }
}

void *rhodium_pool_push(void) {
    return objc_autoreleasePoolPush();
}

void rhodium_pool_pop(void *token) {
    if (token) {
        objc_autoreleasePoolPop(token);
    }
}

void rhodium_release(void *handle) {
    if (!handle) return;
    @autoreleasepool {
        id obj = (__bridge_transfer id)handle;
#if RHODIUM_HAS_METAL4_SDK
        rhodium_residency_remove(obj);
#endif
        (void)obj;
    }
}

void rhodium_set_label(void *handle, const char *label) {
    if (!handle || !label) return;
    @autoreleasepool {
        id obj = (__bridge id)handle;
        if ([obj respondsToSelector:@selector(setLabel:)]) {
            [obj setLabel:[NSString stringWithUTF8String:label]];
        }
    }
}

// ---- Buffers ----

void *rhodium_buffer_create(void *ctx_ptr, int64_t size, bool gpu_only) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        // Round up to 256-byte boundary so std140-padded MSL constant structs (e.g. float3 = 16 B)
        // never fail Metal bounds validation when MC requests tightly packed sizes (e.g. 12 B).
        NSUInteger req = (NSUInteger)(size > 0 ? size : 16);
        NSUInteger allocSize = (req + 255) & ~(NSUInteger)255;
        MTLResourceOptions opts = gpu_only
            ? MTLResourceStorageModePrivate
            : MTLResourceStorageModeShared;
        id<MTLBuffer> buf = [ctx.device newBufferWithLength:allocSize options:opts];
        if (!buf) return NULL;
#if RHODIUM_HAS_METAL4_SDK
        rhodium_residency_add(ctx, buf);
#endif
        return (__bridge_retained void *)buf;
    }
}

void *rhodium_buffer_contents(void *buffer) {
    if (!buffer) return NULL;
    id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
    return buf.contents;
}

uint64_t rhodium_buffer_gpu_address(void *buffer) {
    if (!buffer) return 0;
    id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
    return (uint64_t)buf.gpuAddress;
}

// ---- Textures & Samplers ----

void *rhodium_texture_create(
    void *ctx_ptr,
    int32_t format,
    int32_t width,
    int32_t height,
    int32_t depth_or_layers,
    int32_t mip_levels,
    int32_t tex_type,
    int32_t usage
) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        MTLPixelFormat mtlFmt = rhodium_to_mtl_format(format);
        if (mtlFmt == MTLPixelFormatInvalid) return NULL;

        MTLTextureDescriptor *desc = [[MTLTextureDescriptor alloc] init];
        desc.pixelFormat = mtlFmt;
        desc.width = (NSUInteger)(width > 0 ? width : 1);
        desc.height = (NSUInteger)(height > 0 ? height : 1);
        desc.mipmapLevelCount = (NSUInteger)(mip_levels > 0 ? mip_levels : 1);

        switch (tex_type) {
            case RHODIUM_TEX_1D:
                desc.textureType = MTLTextureType1D;
                desc.height = 1;
                desc.depth = 1;
                break;
            case RHODIUM_TEX_2D_ARRAY:
                desc.textureType = MTLTextureType2DArray;
                desc.arrayLength = (NSUInteger)(depth_or_layers > 0 ? depth_or_layers : 1);
                break;
            case RHODIUM_TEX_3D:
                desc.textureType = MTLTextureType3D;
                desc.depth = (NSUInteger)(depth_or_layers > 0 ? depth_or_layers : 1);
                break;
            case RHODIUM_TEX_CUBE:
                desc.textureType = MTLTextureTypeCube;
                break;
            default:
                desc.textureType = MTLTextureType2D;
                break;
        }

        MTLTextureUsage mtlUsage = 0;
        if (usage & RHODIUM_TEX_USAGE_SAMPLE) mtlUsage |= MTLTextureUsageShaderRead;
        if (usage & RHODIUM_TEX_USAGE_RENDER_TARGET) mtlUsage |= MTLTextureUsageRenderTarget;
        if (usage & RHODIUM_TEX_USAGE_STORAGE) mtlUsage |= MTLTextureUsageShaderWrite;
        if (usage & RHODIUM_TEX_USAGE_PIXEL_FORMAT_VIEW) mtlUsage |= MTLTextureUsagePixelFormatView;
        if (mtlUsage == 0) mtlUsage = MTLTextureUsageShaderRead;
        desc.usage = mtlUsage;
        desc.storageMode = MTLStorageModePrivate;

        id<MTLTexture> tex = [ctx.device newTextureWithDescriptor:desc];
        if (!tex) return NULL;
#if RHODIUM_HAS_METAL4_SDK
        rhodium_residency_add(ctx, tex);
#endif
        return (__bridge_retained void *)tex;
    }
}

void *rhodium_texture_view(
    void *texture,
    int32_t format,
    int32_t base_mip,
    int32_t mip_count,
    int32_t base_layer,
    int32_t layer_count
) {
    @autoreleasepool {
        id<MTLTexture> tex = (__bridge id<MTLTexture>)texture;
        MTLPixelFormat mtlFmt = format == RHODIUM_FMT_INVALID ? tex.pixelFormat : rhodium_to_mtl_format(format);
        NSRange levels = NSMakeRange((NSUInteger)base_mip, (NSUInteger)(mip_count > 0 ? mip_count : 1));
        NSRange slices = (tex.textureType == MTLTextureType1D || tex.textureType == MTLTextureType3D || tex.textureType == MTLTextureType2D)
            ? NSMakeRange(0, 1)
            : NSMakeRange((NSUInteger)base_layer, (NSUInteger)(layer_count > 0 ? layer_count : 1));
        id<MTLTexture> view = [tex newTextureViewWithPixelFormat:mtlFmt
                                                    textureType:tex.textureType
                                                         levels:levels
                                                         slices:slices];
        if (!view) return NULL;
        return (__bridge_retained void *)view;
    }
}

void *rhodium_texture_buffer_view(void *buffer, int64_t offset, int64_t length, int32_t format) {
    @autoreleasepool {
        id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
        MTLPixelFormat mtlFmt = rhodium_to_mtl_format(format);
        if (mtlFmt == MTLPixelFormatInvalid) return NULL;
        NSUInteger elemBytes = rhodium_pixel_format_bytes(format);

        NSUInteger texelCount = (NSUInteger)length / elemBytes;
        if (texelCount == 0) texelCount = 1;
        MTLTextureDescriptor *desc = [[MTLTextureDescriptor alloc] init];
        desc.textureType = MTLTextureTypeTextureBuffer;
        desc.pixelFormat = mtlFmt;
        desc.width = texelCount;
        desc.height = 1;
        desc.depth = 1;
        desc.usage = MTLTextureUsageShaderRead;
        desc.storageMode = buf.storageMode;
        // Metal requires bytesPerRow >= width * pixelBytes and aligned to minimumTextureBufferAlignmentForPixelFormat.
        NSUInteger align = [buf.device minimumTextureBufferAlignmentForPixelFormat:mtlFmt];
        if (align == 0) align = elemBytes;
        NSUInteger minBytes = texelCount * elemBytes;
        NSUInteger bytesPerRow = ((minBytes + align - 1) / align) * align;
        NSUInteger avail = buf.length > (NSUInteger)offset ? (buf.length - (NSUInteger)offset) : 0;
        if (bytesPerRow > avail && avail >= minBytes) {
            bytesPerRow = minBytes;
        }
        id<MTLTexture> view = [buf newTextureWithDescriptor:desc
                                                     offset:(NSUInteger)offset
                                                bytesPerRow:bytesPerRow];
        if (!view) return NULL;
        return (__bridge_retained void *)view;
    }
}

int64_t rhodium_texture_buffer_alignment(void *ctx_ptr, int32_t format) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        MTLPixelFormat mtlFmt = rhodium_to_mtl_format(format);
        if (mtlFmt == MTLPixelFormatInvalid) return 16;
        return (int64_t)[ctx.device minimumLinearTextureAlignmentForPixelFormat:mtlFmt];
    }
}

void *rhodium_sampler_create(
    void *ctx_ptr,
    int32_t addr_u,
    int32_t addr_v,
    int32_t addr_w,
    int32_t min_filter,
    int32_t mag_filter,
    int32_t mip_filter,
    float max_lod,
    int32_t max_aniso,
    int32_t compare_func
) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        MTLSamplerDescriptor *desc = [[MTLSamplerDescriptor alloc] init];
        desc.sAddressMode = to_address_mode(addr_u);
        desc.tAddressMode = to_address_mode(addr_v);
        desc.rAddressMode = to_address_mode(addr_w);
        desc.minFilter = to_min_mag_filter(min_filter);
        desc.magFilter = to_min_mag_filter(mag_filter);
        desc.mipFilter = to_mip_filter(mip_filter);
        desc.lodMinClamp = 0.0f;
        desc.lodMaxClamp = max_lod > 0.0f ? max_lod : FLT_MAX;
        desc.maxAnisotropy = (NSUInteger)(max_aniso > 1 ? max_aniso : 1);
        desc.normalizedCoordinates = YES;
        // Required so sampler.gpuResourceID is valid for Metal 4 MTL4ArgumentTable bindings.
        desc.supportArgumentBuffers = YES;
        if (compare_func >= 0) {
            desc.compareFunction = to_compare_func(compare_func);
        }
        id<MTLSamplerState> sampler = [ctx.device newSamplerStateWithDescriptor:desc];
        if (!sampler) return NULL;
        return (__bridge_retained void *)sampler;
    }
}

// ---- Shaders, Binary Archives & Pipelines ----

bool rhodium_binary_archive_open(void *ctx_ptr, const char *path) {
    if (!ctx_ptr || !path || path[0] == '\0') return false;
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        NSString *nsPath = [NSString stringWithUTF8String:path];
        NSString *parentDir = [nsPath stringByDeletingLastPathComponent];
        if (parentDir.length > 0) {
            [[NSFileManager defaultManager] createDirectoryAtPath:parentDir
                                      withIntermediateDirectories:YES
                                                       attributes:nil
                                                            error:nil];
        }
        [ctx.binaryArchiveLock lock];
        ctx.binaryArchivePath = nsPath;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                pthread_rwlock_wrlock(&ctx->_compilerRwLock);
                ctx.mtl4Archive = nil;
                if ([[NSFileManager defaultManager] fileExistsAtPath:nsPath]) {
                    NSError *err = nil;
                    ctx.mtl4Archive = [ctx.device newArchiveWithURL:[NSURL fileURLWithPath:nsPath] error:&err];
                    if (!ctx.mtl4Archive) {
                        [[NSFileManager defaultManager] removeItemAtPath:nsPath error:nil];
                    }
                }
                ctx.binaryArchiveDirty = NO;
                BOOL ok = ctx.mtl4Serializer != nil;
                pthread_rwlock_unlock(&ctx->_compilerRwLock);
                [ctx.binaryArchiveLock unlock];
                return ok ? true : false;
            }
        }
#endif
        id<MTLBinaryArchive> archive = nil;
        if ([[NSFileManager defaultManager] fileExistsAtPath:nsPath]) {
            MTLBinaryArchiveDescriptor *desc = [[MTLBinaryArchiveDescriptor alloc] init];
            desc.url = [NSURL fileURLWithPath:nsPath];
            NSError *err = nil;
            archive = [ctx.device newBinaryArchiveWithDescriptor:desc error:&err];
            if (!archive) {
                [[NSFileManager defaultManager] removeItemAtPath:nsPath error:nil];
            }
        }
        if (!archive) {
            MTLBinaryArchiveDescriptor *desc = [[MTLBinaryArchiveDescriptor alloc] init];
            desc.url = nil;
            NSError *err = nil;
            archive = [ctx.device newBinaryArchiveWithDescriptor:desc error:&err];
        }
        ctx.binaryArchive = archive;
        ctx.binaryArchiveDirty = NO;
        [ctx.binaryArchiveLock unlock];
        return archive != nil;
    }
}

bool rhodium_binary_archive_save(void *ctx_ptr) {
    if (!ctx_ptr) return false;
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        [ctx.binaryArchiveLock lock];
        if (!ctx.binaryArchivePath || !ctx.binaryArchiveDirty) {
            [ctx.binaryArchiveLock unlock];
            return true;
        }
        NSString *dstPath = ctx.binaryArchivePath;
        NSString *tmpPath = [dstPath stringByAppendingString:@".tmp"];
        NSURL *tmpUrl = [NSURL fileURLWithPath:tmpPath];
        NSError *err = nil;
        BOOL ok = NO;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                if (ctx.mtl4Serializer) {
                    pthread_rwlock_wrlock(&ctx->_compilerRwLock);
                    ok = [ctx.mtl4Serializer serializeAsArchiveAndFlushToURL:tmpUrl error:&err];
                    pthread_rwlock_unlock(&ctx->_compilerRwLock);
                }
            }
        } else
#endif
        if (ctx.binaryArchive) {
            ok = [ctx.binaryArchive serializeToURL:tmpUrl error:&err];
        }

        if (ok) {
            NSFileManager *fm = [NSFileManager defaultManager];
            [fm removeItemAtPath:dstPath error:nil];
            ok = [fm moveItemAtPath:tmpPath toPath:dstPath error:&err];
            if (ok) {
                ctx.binaryArchiveDirty = NO;
            }
        } else {
            [[NSFileManager defaultManager] removeItemAtPath:tmpPath error:nil];
        }
        [ctx.binaryArchiveLock unlock];
        return ok ? true : false;
    }
}

void *rhodium_library_create(
    void *ctx_ptr,
    const char *msl_source,
    int32_t math_mode,
    char *err_buf,
    int32_t err_cap
) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        NSString *src = [NSString stringWithUTF8String:msl_source];
        MTLCompileOptions *opts = [[MTLCompileOptions alloc] init];
#if defined(__MAC_15_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_15_0
        if (@available(macOS 15.0, *)) {
            opts.languageVersion = MTLLanguageVersion3_2;
            if (math_mode == RHODIUM_MATH_FAST) {
                opts.mathMode = MTLMathModeFast;
            } else if (math_mode == RHODIUM_MATH_RELAXED) {
                opts.mathMode = MTLMathModeRelaxed;
            } else {
                opts.mathMode = MTLMathModeSafe;
            }
        } else
#endif
        {
            opts.languageVersion = MTLLanguageVersion3_1;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
            opts.fastMathEnabled = (math_mode != RHODIUM_MATH_SAFE);
#pragma clang diagnostic pop
        }

        NSError *err = nil;
        id<MTLLibrary> lib = nil;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                opts.languageVersion = MTLLanguageVersion4_0;
                MTL4LibraryDescriptor *ld = [[MTL4LibraryDescriptor alloc] init];
                ld.source = src;
                ld.options = opts;
                pthread_rwlock_rdlock(&ctx->_compilerRwLock);
                lib = [ctx.mtl4Compiler newLibraryWithDescriptor:ld error:&err];
                pthread_rwlock_unlock(&ctx->_compilerRwLock);
            }
        }
#endif
        if (!lib && !ctx.metal4Active) {
            lib = [ctx.device newLibraryWithSource:src options:opts error:&err];
        }
        if (!lib) {
            copy_cstr(err_buf, err_cap, err ? err.localizedDescription.UTF8String : "Unknown Metal shader compile error");
            return NULL;
        }
        return (__bridge_retained void *)lib;
    }
}

static MTLVertexDescriptor *build_vertex_descriptor(const int32_t *desc, int32_t desc_len, int32_t idx, int32_t vbCount, int32_t vaCount) {
    if (vbCount <= 0 && vaCount <= 0) return nil;
    MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
    for (int32_t b = 0; b < vbCount; b++) {
        if (idx + 3 > desc_len) break;
        int32_t slot = desc[idx + 0];
        int32_t stride = desc[idx + 1];
        int32_t stepRate = desc[idx + 2];
        vd.layouts[slot].stride = (NSUInteger)(stride > 0 ? stride : 4);
        if (stepRate > 0) {
            vd.layouts[slot].stepFunction = MTLVertexStepFunctionPerInstance;
            vd.layouts[slot].stepRate = (NSUInteger)stepRate;
        } else {
            vd.layouts[slot].stepFunction = MTLVertexStepFunctionPerVertex;
            vd.layouts[slot].stepRate = 1;
        }
        idx += 3;
    }
    for (int32_t a = 0; a < vaCount; a++) {
        if (idx + 4 > desc_len) break;
        int32_t loc = desc[idx + 0];
        int32_t vfmt = desc[idx + 1];
        int32_t offset = desc[idx + 2];
        int32_t bufIdx = desc[idx + 3];
        vd.attributes[loc].format = to_vertex_format(vfmt);
        vd.attributes[loc].offset = (NSUInteger)offset;
        vd.attributes[loc].bufferIndex = (NSUInteger)bufIdx;
        idx += 4;
    }
    return vd;
}

static MTLColorWriteMask to_write_mask(int32_t rawMask) {
    int32_t m = rawMask & 0xF;
    MTLColorWriteMask wm = MTLColorWriteMaskNone;
    if (m & 1) wm |= MTLColorWriteMaskRed;
    if (m & 2) wm |= MTLColorWriteMaskGreen;
    if (m & 4) wm |= MTLColorWriteMaskBlue;
    if (m & 8) wm |= MTLColorWriteMaskAlpha;
    return wm;
}

void *rhodium_pipeline_create(
    void *ctx_ptr,
    void *vert_lib,
    const char *vert_entry,
    void *frag_lib,
    const char *frag_entry,
    const int32_t *desc,
    int32_t desc_len,
    const char *label,
    char *err_buf,
    int32_t err_cap
) {
    @autoreleasepool {
        if (!ctx_ptr || !vert_lib || !desc || desc_len < 7) {
            copy_cstr(err_buf, err_cap, "Invalid pipeline descriptor");
            return NULL;
        }
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        id<MTLLibrary> vlib = (__bridge id<MTLLibrary>)vert_lib;
        NSString *vName = [NSString stringWithUTF8String:vert_entry];
        id<MTLLibrary> flib = (frag_lib && frag_entry && frag_entry[0] != '\0')
            ? (__bridge id<MTLLibrary>)frag_lib : nil;
        NSString *fName = flib ? [NSString stringWithUTF8String:frag_entry] : nil;

        int32_t colorCount = desc[0];
        int32_t depthFmt = desc[1];
        int32_t stencilFmt = desc[2];
        int32_t vbCount = desc[3];
        int32_t vaCount = desc[4];
        int32_t sampleCount = desc[5] > 0 ? desc[5] : 1;

#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                MTL4RenderPipelineDescriptor *rpd4 = [[MTL4RenderPipelineDescriptor alloc] init];
                if (label && label[0] != '\0') {
                    rpd4.label = [NSString stringWithUTF8String:label];
                }
                MTL4LibraryFunctionDescriptor *vfd = [[MTL4LibraryFunctionDescriptor alloc] init];
                vfd.library = vlib;
                vfd.name = vName;
                rpd4.vertexFunctionDescriptor = vfd;
                if (flib && fName) {
                    MTL4LibraryFunctionDescriptor *ffd = [[MTL4LibraryFunctionDescriptor alloc] init];
                    ffd.library = flib;
                    ffd.name = fName;
                    rpd4.fragmentFunctionDescriptor = ffd;
                }
                rpd4.rasterSampleCount = (NSUInteger)sampleCount;

                int32_t idx = 7;
                for (int32_t i = 0; i < colorCount && i < 8; i++) {
                    if (idx + 9 > desc_len) break;
                    MTL4RenderPipelineColorAttachmentDescriptor *ca = rpd4.colorAttachments[i];
                    ca.pixelFormat = rhodium_to_mtl_format(desc[idx + 0]);
                    BOOL blendOn = desc[idx + 1] != 0;
                    ca.blendingState = blendOn ? MTL4BlendStateEnabled : MTL4BlendStateDisabled;
                    if (blendOn) {
                        ca.rgbBlendOperation = to_blend_op(desc[idx + 2]);
                        ca.sourceRGBBlendFactor = to_blend_factor(desc[idx + 3]);
                        ca.destinationRGBBlendFactor = to_blend_factor(desc[idx + 4]);
                        ca.alphaBlendOperation = to_blend_op(desc[idx + 5]);
                        ca.sourceAlphaBlendFactor = to_blend_factor(desc[idx + 6]);
                        ca.destinationAlphaBlendFactor = to_blend_factor(desc[idx + 7]);
                    }
                    ca.writeMask = to_write_mask(desc[idx + 8]);
                    idx += 9;
                }
                rpd4.vertexDescriptor = build_vertex_descriptor(desc, desc_len, idx, vbCount, vaCount);

                MTL4CompilerTaskOptions *taskOpts = nil;
                [ctx.binaryArchiveLock lock];
                id<MTL4Archive> arc4 = ctx.mtl4Archive;
                [ctx.binaryArchiveLock unlock];
                if (arc4) {
                    taskOpts = [[MTL4CompilerTaskOptions alloc] init];
                    taskOpts.lookupArchives = @[arc4];
                }

                NSError *err = nil;
                pthread_rwlock_rdlock(&ctx->_compilerRwLock);
                id<MTLRenderPipelineState> pso = [ctx.mtl4Compiler newRenderPipelineStateWithDescriptor:rpd4
                                                                                    compilerTaskOptions:taskOpts
                                                                                                  error:&err];
                pthread_rwlock_unlock(&ctx->_compilerRwLock);
                if (!pso) {
                    copy_cstr(err_buf, err_cap, err ? err.localizedDescription.UTF8String : "Failed to build Metal 4 render pipeline");
                    return NULL;
                }
                [ctx.binaryArchiveLock lock];
                ctx.binaryArchiveDirty = YES;
                [ctx.binaryArchiveLock unlock];
                return (__bridge_retained void *)pso;
            }
        }
#endif

        // Metal 3.2 path
        id<MTLFunction> vfn = [vlib newFunctionWithName:vName];
        if (!vfn) {
            copy_cstr(err_buf, err_cap, "Vertex entry point not found in MTLLibrary");
            return NULL;
        }
        id<MTLFunction> ffn = nil;
        if (flib && fName) {
            ffn = [flib newFunctionWithName:fName];
            if (!ffn) {
                copy_cstr(err_buf, err_cap, "Fragment entry point not found in MTLLibrary");
                return NULL;
            }
        }

        MTLRenderPipelineDescriptor *rpd = [[MTLRenderPipelineDescriptor alloc] init];
        if (label && label[0] != '\0') {
            rpd.label = [NSString stringWithUTF8String:label];
        }
        rpd.vertexFunction = vfn;
        rpd.fragmentFunction = ffn;
        rpd.rasterSampleCount = (NSUInteger)sampleCount;
        if (depthFmt != RHODIUM_FMT_INVALID) {
            rpd.depthAttachmentPixelFormat = rhodium_to_mtl_format(depthFmt);
        }
        if (stencilFmt != RHODIUM_FMT_INVALID) {
            rpd.stencilAttachmentPixelFormat = rhodium_to_mtl_format(stencilFmt);
        }

        int32_t idx = 7;
        for (int32_t i = 0; i < colorCount && i < 8; i++) {
            if (idx + 9 > desc_len) break;
            MTLRenderPipelineColorAttachmentDescriptor *ca = rpd.colorAttachments[i];
            ca.pixelFormat = rhodium_to_mtl_format(desc[idx + 0]);
            ca.blendingEnabled = desc[idx + 1] != 0;
            if (ca.blendingEnabled) {
                ca.rgbBlendOperation = to_blend_op(desc[idx + 2]);
                ca.sourceRGBBlendFactor = to_blend_factor(desc[idx + 3]);
                ca.destinationRGBBlendFactor = to_blend_factor(desc[idx + 4]);
                ca.alphaBlendOperation = to_blend_op(desc[idx + 5]);
                ca.sourceAlphaBlendFactor = to_blend_factor(desc[idx + 6]);
                ca.destinationAlphaBlendFactor = to_blend_factor(desc[idx + 7]);
            }
            ca.writeMask = to_write_mask(desc[idx + 8]);
            idx += 9;
        }
        rpd.vertexDescriptor = build_vertex_descriptor(desc, desc_len, idx, vbCount, vaCount);

        id<MTLBinaryArchive> archive = nil;
        if (ctx.binaryArchiveLock) {
            [ctx.binaryArchiveLock lock];
            archive = ctx.binaryArchive;
            [ctx.binaryArchiveLock unlock];
        }
        if (archive) {
            rpd.binaryArchives = @[archive];
        }

        NSError *err = nil;
        id<MTLRenderPipelineState> pso = nil;
        if (archive) {
            pso = [ctx.device newRenderPipelineStateWithDescriptor:rpd
                                                           options:MTLPipelineOptionFailOnBinaryArchiveMiss
                                                        reflection:nil
                                                             error:&err];
        }
        if (!pso) {
            err = nil;
            pso = [ctx.device newRenderPipelineStateWithDescriptor:rpd error:&err];
            if (pso && archive) {
                [ctx.binaryArchiveLock lock];
                NSError *addErr = nil;
                if ([archive addRenderPipelineFunctionsWithDescriptor:rpd error:&addErr]) {
                    ctx.binaryArchiveDirty = YES;
                }
                [ctx.binaryArchiveLock unlock];
            }
        }
        if (!pso) {
            copy_cstr(err_buf, err_cap, err ? err.localizedDescription.UTF8String : "Failed to build MTLRenderPipelineState");
            return NULL;
        }
        return (__bridge_retained void *)pso;
    }
}

void *rhodium_compute_pipeline_create(
    void *ctx_ptr,
    void *lib_ptr,
    const char *entry,
    const char *label,
    char *err_buf,
    int32_t err_cap
) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        id<MTLLibrary> lib = (__bridge id<MTLLibrary>)lib_ptr;
        NSString *entryName = [NSString stringWithUTF8String:entry];

#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                MTL4ComputePipelineDescriptor *cpd4 = [[MTL4ComputePipelineDescriptor alloc] init];
                MTL4LibraryFunctionDescriptor *cfd = [[MTL4LibraryFunctionDescriptor alloc] init];
                cfd.library = lib;
                cfd.name = entryName;
                cpd4.computeFunctionDescriptor = cfd;
                if (label && label[0] != '\0') {
                    cpd4.label = [NSString stringWithUTF8String:label];
                }
                MTL4CompilerTaskOptions *taskOpts = nil;
                [ctx.binaryArchiveLock lock];
                id<MTL4Archive> arc4 = ctx.mtl4Archive;
                [ctx.binaryArchiveLock unlock];
                if (arc4) {
                    taskOpts = [[MTL4CompilerTaskOptions alloc] init];
                    taskOpts.lookupArchives = @[arc4];
                }
                NSError *err = nil;
                pthread_rwlock_rdlock(&ctx->_compilerRwLock);
                id<MTLComputePipelineState> pso = [ctx.mtl4Compiler newComputePipelineStateWithDescriptor:cpd4
                                                                                      compilerTaskOptions:taskOpts
                                                                                                    error:&err];
                pthread_rwlock_unlock(&ctx->_compilerRwLock);
                if (!pso) {
                    copy_cstr(err_buf, err_cap, err ? err.localizedDescription.UTF8String : "Failed to create Metal 4 compute pipeline");
                    return NULL;
                }
                [ctx.binaryArchiveLock lock];
                ctx.binaryArchiveDirty = YES;
                [ctx.binaryArchiveLock unlock];
                return (__bridge_retained void *)pso;
            }
        }
#endif

        id<MTLFunction> fn = [lib newFunctionWithName:entryName];
        if (!fn) {
            copy_cstr(err_buf, err_cap, "Compute entry point not found");
            return NULL;
        }
        MTLComputePipelineDescriptor *cpd = [[MTLComputePipelineDescriptor alloc] init];
        cpd.computeFunction = fn;
        if (label && label[0] != '\0') {
            cpd.label = [NSString stringWithUTF8String:label];
        }
        id<MTLBinaryArchive> archive = nil;
        if (ctx.binaryArchiveLock) {
            [ctx.binaryArchiveLock lock];
            archive = ctx.binaryArchive;
            [ctx.binaryArchiveLock unlock];
        }
        if (archive) {
            cpd.binaryArchives = @[archive];
        }
        NSError *err = nil;
        id<MTLComputePipelineState> pso = nil;
        if (archive) {
            pso = [ctx.device newComputePipelineStateWithDescriptor:cpd
                                                            options:MTLPipelineOptionFailOnBinaryArchiveMiss
                                                         reflection:nil
                                                              error:&err];
        }
        if (!pso) {
            err = nil;
            pso = [ctx.device newComputePipelineStateWithDescriptor:cpd
                                                            options:MTLPipelineOptionNone
                                                         reflection:nil
                                                              error:&err];
            if (pso && archive) {
                [ctx.binaryArchiveLock lock];
                NSError *addErr = nil;
                if ([archive addComputePipelineFunctionsWithDescriptor:cpd error:&addErr]) {
                    ctx.binaryArchiveDirty = YES;
                }
                [ctx.binaryArchiveLock unlock];
            }
        }
        if (!pso) {
            copy_cstr(err_buf, err_cap, err ? err.localizedDescription.UTF8String : "Failed to create compute pipeline");
            return NULL;
        }
        return (__bridge_retained void *)pso;
    }
}

void *rhodium_depth_state_create(void *ctx_ptr, int32_t compare_func, bool write_enabled) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
        MTLDepthStencilDescriptor *dsd = [[MTLDepthStencilDescriptor alloc] init];
        dsd.depthCompareFunction = to_compare_func(compare_func);
        dsd.depthWriteEnabled = write_enabled ? YES : NO;
        id<MTLDepthStencilState> state = [ctx.device newDepthStencilStateWithDescriptor:dsd];
        if (!state) return NULL;
        return (__bridge_retained void *)state;
    }
}

// ---- Frames, Blits & Clears ----

#if RHODIUM_HAS_METAL4_SDK
static id<MTL4ComputeCommandEncoder> rhodium_frame_acquire_blit4(
    RhodiumFrameObj *frame, const void *src, const void *dst
) API_AVAILABLE(macos(26.0)) {
    frame.hasWorldWork = YES;
    uintptr_t srcKey = (uintptr_t)src;
    uintptr_t dstKey = (uintptr_t)dst;
    if (frame.activeBlitEnc4) {
        BOOL hazard = NO;
        for (int32_t i = 0; i < frame->_blitWrittenCount; i++) {
            uintptr_t w = frame->_blitWritten[i];
            if ((srcKey != 0 && w == srcKey) || (dstKey != 0 && w == dstKey)) {
                hazard = YES;
                break;
            }
        }
        if (hazard) {
            [frame.activeBlitEnc4 barrierAfterEncoderStages:MTLStageBlit
                                        beforeEncoderStages:MTLStageBlit
                                          visibilityOptions:MTL4VisibilityOptionDevice];
            frame->_blitWrittenCount = 0;
        }
        if (dstKey != 0) {
            if (frame->_blitWrittenCount >= 8) {
                [frame.activeBlitEnc4 barrierAfterEncoderStages:MTLStageBlit
                                            beforeEncoderStages:MTLStageBlit
                                              visibilityOptions:MTL4VisibilityOptionDevice];
                frame->_blitWrittenCount = 0;
            }
            frame->_blitWritten[frame->_blitWrittenCount++] = dstKey;
        }
        return frame.activeBlitEnc4;
    }
    id<MTL4ComputeCommandEncoder> enc = [frame.cmdBuf4 computeCommandEncoder];
    if (!enc) return nil;
    if (frame.needsPostMfxBarrier) {
        [enc barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageBlit visibilityOptions:MTL4VisibilityOptionDevice];
        frame.needsPostMfxBarrier = NO;
        frame.dirtyForVertex = 0;
    }
    frame.activeBlitEnc4 = enc;
    frame->_blitWrittenCount = 0;
    if (dstKey != 0) {
        frame->_blitWritten[frame->_blitWrittenCount++] = dstKey;
    }
    return enc;
}

static void rhodium_frame_flush_blit4(RhodiumFrameObj *frame) API_AVAILABLE(macos(26.0)) {
    if (!frame || !frame.activeBlitEnc4) return;
    [frame.activeBlitEnc4 barrierAfterStages:MTLStageBlit
                           beforeQueueStages:(MTLStageVertex | MTLStageFragment | MTLStageDispatch | MTLStageBlit | MTLStageAccelerationStructure)
                           visibilityOptions:MTL4VisibilityOptionDevice];
    [frame.activeBlitEnc4 endEncoding];
    frame.activeBlitEnc4 = nil;
    frame->_blitWrittenCount = 0;
    frame.dirtyForVertex = 0;
}
#endif

void *rhodium_frame_begin(void *ctx_ptr) {
    @autoreleasepool {
        RhodiumContextObj *ctx = (__bridge RhodiumContextObj *)ctx_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (ctx.metal4Active) {
            if (@available(macOS 26.0, *)) {
                int32_t slot = (int32_t)(ctx.nextMtl4Slot % (uint64_t)kRhodiumMtl4Slots);
                ctx.nextMtl4Slot++;
                uint64_t requiredSeq = ctx->_slotCommitSeq[slot];
                if (requiredSeq > 0) {
                    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:5.0];
                    [ctx.submitCond lock];
                    while (ctx.completedMtl4Seq < requiredSeq) {
                        if (![ctx.submitCond waitUntilDate:deadline]) break;
                    }
                    [ctx.submitCond unlock];
                }
                id<MTL4CommandAllocator> alloc = ctx.mtl4Allocators[(NSUInteger)slot];
                [alloc reset];
                ctx->_slotBytesOffset[slot] = 0;

                id<MTL4CommandBuffer> cb4 = ctx.mtl4CmdBuffers[(NSUInteger)slot];
                if (!cb4) return NULL;
                [cb4 beginCommandBufferWithAllocator:alloc];

                RhodiumFrameObj *frame = [[RhodiumFrameObj alloc] init];
                frame.ctx = ctx;
                frame.isMetal4 = YES;
                frame.slotIndex = slot;
                frame.hasWorldWork = NO;
                frame.dirtyForVertex = 0;
                frame.cmdBuf4 = cb4;
                frame.rpd4 = ctx.mtl4RenderPassDescs[(NSUInteger)slot];
                frame.rpdLastColorCount = 8;
                frame.rpdHadDepth = YES;
                frame.rpdHadStencil = YES;
                frame.vertTable = ctx.mtl4VertTables[(NSUInteger)slot];
                frame.fragTable = ctx.mtl4FragTables[(NSUInteger)slot];
                frame.compTable = ctx.mtl4CompTables[(NSUInteger)slot];
                return (__bridge_retained void *)frame;
            }
        }
#endif
        id<MTLCommandBuffer> cmdBuf = [ctx.queue commandBuffer];
        if (!cmdBuf) return NULL;
        RhodiumFrameObj *frame = [[RhodiumFrameObj alloc] init];
        frame.ctx = ctx;
        frame.isMetal4 = NO;
        frame.cmdBuf = cmdBuf;
        return (__bridge_retained void *)frame;
    }
}

void rhodium_frame_commit(void *frame_ptr, int64_t submit_index) {
    if (!frame_ptr) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge_transfer RhodiumFrameObj *)frame_ptr;
        RhodiumContextObj *ctx = frame.ctx;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                [frame.cmdBuf4 endCommandBuffer];
                rhodium_residency_commit_if_dirty(ctx);

                int32_t slot = frame.slotIndex;
                uint64_t seq = ++ctx.nextMtl4CommitSeq;
                ctx->_slotCommitSeq[slot] = seq;
                NSArray<id<MTLBuffer>> *overflows = frame.overflowBuffers;
                id<MTL4CommandBuffer> cb4 = frame.cmdBuf4;

                if (frame.presentDrawable && frame.presentSrcTex) {
                    // 1. Commit the main world/HUD command buffer IMMEDIATELY without waitForDrawable so
                    //    the Apple Silicon GPU executes shadow/terrain/deferred/composite at 100% overlap
                    //    instead of stalling idle on display scanout!
                    if (frame.hasWorldWork) {
                        MTL4CommitOptions *worldOpts = [[MTL4CommitOptions alloc] init];
                        [worldOpts addFeedbackHandler:^(id<MTL4CommitFeedback> _Nonnull feedback) {
                            if (feedback.error) {
                                NSLog(@"Rhodium Core Metal 4 world commit error: %@", feedback.error);
                            }
                            double startT = feedback.GPUStartTime;
                            double endT = feedback.GPUEndTime;
                            int64_t gpuNs = (endT > startT && startT > 0.0) ? (int64_t)((endT - startT) * 1e9) : 0;
                            if (gpuNs > 0) {
                                [ctx.submitCond lock];
                                ctx.prevGpuTimeNs = ctx.lastGpuTimeNs;
                                ctx.lastGpuTimeNs = gpuNs;
                                [ctx.submitCond unlock];
                            }
                        }];
                        [ctx.mtl4Queue commit:&cb4 count:1 options:worldOpts];
                    }

                    // 2. Encode ONLY the tiny ~0.12 ms present blit into a dedicated lightweight
                    //    MTL4CommandBuffer gated by waitForDrawable -> commit -> signalDrawable -> present.
                    id<CAMetalDrawable> drawable = (id<CAMetalDrawable>)frame.presentDrawable;
                    id<MTLTexture> dstTex = drawable.texture;
                    id<MTLTexture> srcTex = frame.presentSrcTex;
                    id<MTLRenderPipelineState> pso = rhodium_get_utility_pso(
                        (__bridge void *)frame, 0, dstTex.pixelFormat, MTLPixelFormatInvalid
                    );

                    id<MTL4CommandAllocator> pAlloc = ctx.mtl4PresentAllocators[(NSUInteger)slot];
                    [pAlloc reset];
                    id<MTL4CommandBuffer> pcb4 = ctx.mtl4PresentCmdBuffers[(NSUInteger)slot];
                    [pcb4 beginCommandBufferWithAllocator:pAlloc];

                    if (pso) {
                        MTL4RenderPassDescriptor *prpd = [[MTL4RenderPassDescriptor alloc] init];
                        prpd.colorAttachments[0].texture = dstTex;
                        prpd.colorAttachments[0].loadAction = MTLLoadActionDontCare;
                        prpd.colorAttachments[0].storeAction = MTLStoreActionStore;
                        id<MTL4RenderCommandEncoder> penc = [pcb4 renderCommandEncoderWithDescriptor:prpd];
                        if (penc) {
                            // Wait for worldCb4 writes before present fragment sampling (vertex/tiler never waits).
                            [penc barrierAfterQueueStages:(MTLStageVertex | MTLStageFragment | MTLStageDispatch | MTLStageBlit)
                                             beforeStages:MTLStageFragment
                                        visibilityOptions:MTL4VisibilityOptionDevice];
                            double vpW = dstTex.width > 0 ? (double)dstTex.width : (double)frame.presentWidth;
                            double vpH = dstTex.height > 0 ? (double)dstTex.height : (double)frame.presentHeight;
                            MTLViewport vp = { 0.0, 0.0, vpW, vpH, 0.0, 1.0 };
                            [penc setViewport:vp];
                            [penc setRenderPipelineState:pso];
                            id<MTL4ArgumentTable> pft = ctx.mtl4PresentFragTables[(NSUInteger)slot];
                            [pft setTexture:srcTex.gpuResourceID atIndex:0];
                            [penc setArgumentTable:pft atStages:MTLRenderStageFragment];
                            [penc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
                            [penc endEncoding];
                        }
                    }
                    [pcb4 endCommandBuffer];

                    MTL4CommitOptions *presentOpts = [[MTL4CommitOptions alloc] init];
                    [presentOpts addFeedbackHandler:^(id<MTL4CommitFeedback> _Nonnull feedback) {
                        if (feedback.error) {
                            NSLog(@"Rhodium Core Metal 4 present commit error: %@", feedback.error);
                        }
                        if (overflows) {
                            for (id<MTLBuffer> extra in overflows) {
                                rhodium_residency_remove(extra);
                            }
                        }
                        [ctx.submitCond lock];
                        if (submit_index > ctx.completedSubmit) {
                            ctx.completedSubmit = submit_index;
                        }
                        if (seq > ctx.completedMtl4Seq) {
                            ctx.completedMtl4Seq = seq;
                        }
                        [ctx.submitCond broadcast];
                        [ctx.submitCond unlock];
                    }];

                    [ctx.mtl4Queue waitForDrawable:drawable];
                    [ctx.mtl4Queue commit:&pcb4 count:1 options:presentOpts];
                    [ctx.mtl4Queue signalDrawable:drawable];
                    if (frame.presentMinDuration > 0.0) {
                        [drawable presentAfterMinimumDuration:frame.presentMinDuration];
                    } else {
                        [drawable present];
                    }
                    return;
                }

                MTL4CommitOptions *opts = [[MTL4CommitOptions alloc] init];
                [opts addFeedbackHandler:^(id<MTL4CommitFeedback> _Nonnull feedback) {
                    if (feedback.error) {
                        NSLog(@"Rhodium Core Metal 4 commit error: %@", feedback.error);
                    }
                    double startT = feedback.GPUStartTime;
                    double endT = feedback.GPUEndTime;
                    int64_t gpuNs = (endT > startT && startT > 0.0) ? (int64_t)((endT - startT) * 1e9) : 0;
                    if (overflows) {
                        for (id<MTLBuffer> extra in overflows) {
                            rhodium_residency_remove(extra);
                        }
                    }
                    [ctx.submitCond lock];
                    if (gpuNs > 0) {
                        ctx.prevGpuTimeNs = ctx.lastGpuTimeNs;
                        ctx.lastGpuTimeNs = gpuNs;
                    }
                    if (submit_index > ctx.completedSubmit) {
                        ctx.completedSubmit = submit_index;
                    }
                    if (seq > ctx.completedMtl4Seq) {
                        ctx.completedMtl4Seq = seq;
                    }
                    [ctx.submitCond broadcast];
                    [ctx.submitCond unlock];
                }];

                [ctx.mtl4Queue commit:&cb4 count:1 options:opts];
                return;
            }
        }
#endif
        [frame.cmdBuf addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull cb) {
            double startT = cb.GPUStartTime;
            double endT = cb.GPUEndTime;
            int64_t gpuNs = (endT > startT && startT > 0.0) ? (int64_t)((endT - startT) * 1e9) : 0;
            [ctx.submitCond lock];
            if (gpuNs > 0) {
                ctx.prevGpuTimeNs = ctx.lastGpuTimeNs;
                ctx.lastGpuTimeNs = gpuNs;
            }
            if (submit_index > ctx.completedSubmit) {
                ctx.completedSubmit = submit_index;
            }
            [ctx.submitCond broadcast];
            [ctx.submitCond unlock];
        }];
        [frame.cmdBuf commit];
    }
}

void rhodium_frame_wait_completed(void *frame_ptr) {
    if (!frame_ptr) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        if (!frame.isMetal4) {
            [frame.cmdBuf waitUntilCompleted];
        }
    }
}

void rhodium_blit_copy_buffer(void *frame_ptr, void *src, int64_t src_off, void *dst, int64_t dst_off, int64_t size) {
    if (!frame_ptr || size <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, src, dst);
                if (!enc) return;
                [enc copyFromBuffer:(__bridge id<MTLBuffer>)src
                       sourceOffset:(NSUInteger)src_off
                           toBuffer:(__bridge id<MTLBuffer>)dst
                  destinationOffset:(NSUInteger)dst_off
                               size:(NSUInteger)size];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit copyFromBuffer:(__bridge id<MTLBuffer>)src
                sourceOffset:(NSUInteger)src_off
                    toBuffer:(__bridge id<MTLBuffer>)dst
           destinationOffset:(NSUInteger)dst_off
                        size:(NSUInteger)size];
        [blit endEncoding];
    }
}

void rhodium_blit_fill_buffer(void *frame_ptr, void *buf_ptr, int64_t offset, int64_t size, int32_t value) {
    if (!frame_ptr || !buf_ptr || size <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buf_ptr;
        NSUInteger off = (NSUInteger)(offset > 0 ? offset : 0);
        if (off >= buf.length) return;
        NSUInteger len = (NSUInteger)size;
        if (off + len > buf.length) len = buf.length - off;
        if (len == 0) return;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, NULL, buf_ptr);
                if (!enc) return;
                [enc fillBuffer:buf range:NSMakeRange(off, len) value:(uint8_t)(value & 0xFF)];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit fillBuffer:buf range:NSMakeRange(off, len) value:(uint8_t)(value & 0xFF)];
        [blit endEncoding];
    }
}

static int32_t rhodium_format_kind(MTLPixelFormat fmt) {
    switch (fmt) {
        case MTLPixelFormatR8Uint:
        case MTLPixelFormatRG8Uint:
        case MTLPixelFormatRGBA8Uint:
        case MTLPixelFormatR16Uint:
        case MTLPixelFormatRG16Uint:
        case MTLPixelFormatRGBA16Uint:
        case MTLPixelFormatR32Uint:
        case MTLPixelFormatRG32Uint:
        case MTLPixelFormatRGBA32Uint:
        case MTLPixelFormatRGB10A2Uint:
            return 1; // uint
        case MTLPixelFormatR8Sint:
        case MTLPixelFormatRG8Sint:
        case MTLPixelFormatRGBA8Sint:
        case MTLPixelFormatR16Sint:
        case MTLPixelFormatRG16Sint:
        case MTLPixelFormatRGBA16Sint:
        case MTLPixelFormatR32Sint:
        case MTLPixelFormatRG32Sint:
        case MTLPixelFormatRGBA32Sint:
            return 2; // sint
        default:
            return 0; // float / unorm / snorm
    }
}

void rhodium_clear_storage_texture(void *frame_ptr, void *tex_ptr) {
    if (!frame_ptr || !tex_ptr) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        RhodiumContextObj *ctx = frame.ctx;
        id<MTLTexture> tex = (__bridge id<MTLTexture>)tex_ptr;

        int32_t kind = rhodium_format_kind(tex.pixelFormat);
        NSString *suffix = kind == 1 ? @"u" : (kind == 2 ? @"i" : @"f");
        NSString *dim;
        MTLSize tg;
        if (tex.textureType == MTLTextureType1D) {
            dim = @"1d";
            tg = MTLSizeMake(64, 1, 1);
        } else if (tex.textureType == MTLTextureType3D) {
            dim = @"3d";
            tg = MTLSizeMake(8, 8, 4);
        } else {
            dim = @"2d";
            tg = MTLSizeMake(16, 16, 1);
        }
        NSString *fnName = [NSString stringWithFormat:@"rhodium_zero_%@_%@", dim, suffix];
        id<MTLComputePipelineState> pso = ctx.clearComputePipelines[fnName];
        if (!pso) {
            NSError *err = nil;
#if RHODIUM_HAS_METAL4_SDK
            if (ctx.metal4Active) {
                if (@available(macOS 26.0, *)) {
                    MTL4ComputePipelineDescriptor *cpd4 = [[MTL4ComputePipelineDescriptor alloc] init];
                    MTL4LibraryFunctionDescriptor *cfd = [[MTL4LibraryFunctionDescriptor alloc] init];
                    cfd.library = ctx.utilityLibrary;
                    cfd.name = fnName;
                    cpd4.computeFunctionDescriptor = cfd;
                    pso = [ctx.mtl4UtilityCompiler newComputePipelineStateWithDescriptor:cpd4 compilerTaskOptions:nil error:&err];
                }
            }
#endif
            if (!pso && !ctx.metal4Active) {
                id<MTLFunction> fn = [ctx.utilityLibrary newFunctionWithName:fnName];
                if (!fn) return;
                pso = [ctx.device newComputePipelineStateWithFunction:fn error:&err];
            }
            if (!pso) {
                NSLog(@"Rhodium Core: failed to create clear compute PSO %@: %@", fnName, err);
                return;
            }
            ctx.clearComputePipelines[fnName] = pso;
        }
        MTLSize grid = MTLSizeMake(tex.width, tex.height, tex.depth);
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;
                id<MTL4ComputeCommandEncoder> enc = [frame.cmdBuf4 computeCommandEncoder];
                if (!enc) return;
                if (frame.needsPostMfxBarrier) {
                    [enc barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageDispatch visibilityOptions:MTL4VisibilityOptionDevice];
                    frame.needsPostMfxBarrier = NO;
                }
                [enc setComputePipelineState:pso];
                [frame.compTable setTexture:tex.gpuResourceID atIndex:0];
                [enc setArgumentTable:frame.compTable];
                [enc dispatchThreads:grid threadsPerThreadgroup:tg];
                [enc barrierAfterStages:MTLStageDispatch
                      beforeQueueStages:(MTLStageFragment | MTLStageDispatch | MTLStageBlit)
                      visibilityOptions:MTL4VisibilityOptionDevice];
                frame.dirtyForVertex |= MTLStageDispatch;
                [enc endEncoding];
                return;
            }
        }
#endif
        id<MTLComputeCommandEncoder> enc = [frame.cmdBuf computeCommandEncoder];
        if (!enc) return;
        [enc setComputePipelineState:pso];
        [enc setTexture:tex atIndex:0];
        [enc dispatchThreads:grid threadsPerThreadgroup:tg];
        [enc endEncoding];
    }
}

void rhodium_blit_buffer_to_texture(
    void *frame_ptr,
    void *src_buf,
    int64_t src_off,
    int64_t bytes_per_row,
    int64_t bytes_per_image,
    void *dst_tex,
    int32_t mip,
    int32_t slice,
    int32_t dst_x,
    int32_t dst_y,
    int32_t dst_z,
    int32_t w,
    int32_t h,
    int32_t d
) {
    if (!frame_ptr || w <= 0 || h <= 0 || d <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, src_buf, dst_tex);
                if (!enc) return;
                [enc copyFromBuffer:(__bridge id<MTLBuffer>)src_buf
                       sourceOffset:(NSUInteger)src_off
                  sourceBytesPerRow:(NSUInteger)bytes_per_row
                sourceBytesPerImage:(NSUInteger)bytes_per_image
                         sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, (NSUInteger)d)
                          toTexture:(__bridge id<MTLTexture>)dst_tex
                   destinationSlice:(NSUInteger)slice
                   destinationLevel:(NSUInteger)mip
                  destinationOrigin:MTLOriginMake((NSUInteger)dst_x, (NSUInteger)dst_y, (NSUInteger)dst_z)];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit copyFromBuffer:(__bridge id<MTLBuffer>)src_buf
                sourceOffset:(NSUInteger)src_off
           sourceBytesPerRow:(NSUInteger)bytes_per_row
         sourceBytesPerImage:(NSUInteger)bytes_per_image
                  sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, (NSUInteger)d)
                   toTexture:(__bridge id<MTLTexture>)dst_tex
            destinationSlice:(NSUInteger)slice
            destinationLevel:(NSUInteger)mip
           destinationOrigin:MTLOriginMake((NSUInteger)dst_x, (NSUInteger)dst_y, (NSUInteger)dst_z)];
        [blit endEncoding];
    }
}

void rhodium_blit_texture_to_buffer(
    void *frame_ptr,
    void *src_tex,
    int32_t mip,
    int32_t slice,
    int32_t src_x,
    int32_t src_y,
    int32_t w,
    int32_t h,
    void *dst_buf,
    int64_t dst_off,
    int64_t bytes_per_row
) {
    if (!frame_ptr || w <= 0 || h <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, src_tex, dst_buf);
                if (!enc) return;
                [enc copyFromTexture:(__bridge id<MTLTexture>)src_tex
                         sourceSlice:(NSUInteger)slice
                         sourceLevel:(NSUInteger)mip
                        sourceOrigin:MTLOriginMake((NSUInteger)src_x, (NSUInteger)src_y, 0)
                          sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, 1)
                            toBuffer:(__bridge id<MTLBuffer>)dst_buf
                   destinationOffset:(NSUInteger)dst_off
              destinationBytesPerRow:(NSUInteger)bytes_per_row
            destinationBytesPerImage:(NSUInteger)(bytes_per_row * h)];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit copyFromTexture:(__bridge id<MTLTexture>)src_tex
                  sourceSlice:(NSUInteger)slice
                  sourceLevel:(NSUInteger)mip
                 sourceOrigin:MTLOriginMake((NSUInteger)src_x, (NSUInteger)src_y, 0)
                   sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, 1)
                     toBuffer:(__bridge id<MTLBuffer>)dst_buf
            destinationOffset:(NSUInteger)dst_off
       destinationBytesPerRow:(NSUInteger)bytes_per_row
     destinationBytesPerImage:(NSUInteger)(bytes_per_row * h)];
        [blit endEncoding];
    }
}

void rhodium_blit_texture_to_texture(
    void *frame_ptr,
    void *src_tex,
    int32_t src_mip,
    int32_t src_slice,
    int32_t src_x,
    int32_t src_y,
    void *dst_tex,
    int32_t dst_mip,
    int32_t dst_slice,
    int32_t dst_x,
    int32_t dst_y,
    int32_t w,
    int32_t h
) {
    if (!frame_ptr || w <= 0 || h <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, src_tex, dst_tex);
                if (!enc) return;
                [enc copyFromTexture:(__bridge id<MTLTexture>)src_tex
                         sourceSlice:(NSUInteger)src_slice
                         sourceLevel:(NSUInteger)src_mip
                        sourceOrigin:MTLOriginMake((NSUInteger)src_x, (NSUInteger)src_y, 0)
                          sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, 1)
                           toTexture:(__bridge id<MTLTexture>)dst_tex
                    destinationSlice:(NSUInteger)dst_slice
                    destinationLevel:(NSUInteger)dst_mip
                   destinationOrigin:MTLOriginMake((NSUInteger)dst_x, (NSUInteger)dst_y, 0)];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit copyFromTexture:(__bridge id<MTLTexture>)src_tex
                  sourceSlice:(NSUInteger)src_slice
                  sourceLevel:(NSUInteger)src_mip
                 sourceOrigin:MTLOriginMake((NSUInteger)src_x, (NSUInteger)src_y, 0)
                   sourceSize:MTLSizeMake((NSUInteger)w, (NSUInteger)h, 1)
                    toTexture:(__bridge id<MTLTexture>)dst_tex
             destinationSlice:(NSUInteger)dst_slice
             destinationLevel:(NSUInteger)dst_mip
            destinationOrigin:MTLOriginMake((NSUInteger)dst_x, (NSUInteger)dst_y, 0)];
        [blit endEncoding];
    }
}

void rhodium_blit_generate_mipmaps(void *frame_ptr, void *tex_ptr) {
    if (!frame_ptr || !tex_ptr) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLTexture> tex = (__bridge id<MTLTexture>)tex_ptr;
        if (tex.mipmapLevelCount <= 1) return;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                id<MTL4ComputeCommandEncoder> enc = rhodium_frame_acquire_blit4(frame, tex_ptr, tex_ptr);
                if (!enc) return;
                [enc generateMipmapsForTexture:tex];
                return;
            }
        }
#endif
        id<MTLBlitCommandEncoder> blit = [frame.cmdBuf blitCommandEncoder];
        [blit generateMipmapsForTexture:tex];
        [blit endEncoding];
    }
}

void rhodium_clear_texture(
    void *frame_ptr,
    void *tex_ptr,
    int32_t mip,
    int32_t slice,
    float r,
    float g,
    float b,
    float a,
    double depth,
    bool is_depth
) {
    if (!frame_ptr || !tex_ptr) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLTexture> tex = (__bridge id<MTLTexture>)tex_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;
                MTL4RenderPassDescriptor *rpd = [[MTL4RenderPassDescriptor alloc] init];
                if (is_depth) {
                    rpd.depthAttachment.texture = tex;
                    rpd.depthAttachment.level = (NSUInteger)(mip >= 0 ? mip : 0);
                    rpd.depthAttachment.slice = (NSUInteger)(slice >= 0 ? slice : 0);
                    rpd.depthAttachment.loadAction = MTLLoadActionClear;
                    rpd.depthAttachment.storeAction = MTLStoreActionStore;
                    rpd.depthAttachment.clearDepth = depth;
                } else {
                    rpd.colorAttachments[0].texture = tex;
                    rpd.colorAttachments[0].level = (NSUInteger)(mip >= 0 ? mip : 0);
                    rpd.colorAttachments[0].slice = (NSUInteger)(slice >= 0 ? slice : 0);
                    rpd.colorAttachments[0].loadAction = MTLLoadActionClear;
                    rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
                    rpd.colorAttachments[0].clearColor = MTLClearColorMake(r, g, b, a);
                }
                id<MTL4RenderCommandEncoder> enc = [frame.cmdBuf4 renderCommandEncoderWithDescriptor:rpd];
                [enc barrierAfterStages:MTLStageFragment
                      beforeQueueStages:(MTLStageFragment | MTLStageDispatch | MTLStageBlit)
                      visibilityOptions:MTL4VisibilityOptionDevice];
                frame.dirtyForVertex |= MTLStageFragment;
                [enc endEncoding];
                return;
            }
        }
#endif
        MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
        if (is_depth) {
            rpd.depthAttachment.texture = tex;
            rpd.depthAttachment.level = (NSUInteger)(mip >= 0 ? mip : 0);
            rpd.depthAttachment.slice = (NSUInteger)(slice >= 0 ? slice : 0);
            rpd.depthAttachment.loadAction = MTLLoadActionClear;
            rpd.depthAttachment.storeAction = MTLStoreActionStore;
            rpd.depthAttachment.clearDepth = depth;
        } else {
            rpd.colorAttachments[0].texture = tex;
            rpd.colorAttachments[0].level = (NSUInteger)(mip >= 0 ? mip : 0);
            rpd.colorAttachments[0].slice = (NSUInteger)(slice >= 0 ? slice : 0);
            rpd.colorAttachments[0].loadAction = MTLLoadActionClear;
            rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
            rpd.colorAttachments[0].clearColor = MTLClearColorMake(r, g, b, a);
        }
        id<MTLRenderCommandEncoder> enc = [frame.cmdBuf renderCommandEncoderWithDescriptor:rpd];
        [enc endEncoding];
    }
}

void rhodium_clear_region(
    void *frame_ptr,
    void *color_tex_ptr,
    void *depth_tex_ptr,
    int32_t mip,
    int32_t x,
    int32_t y,
    int32_t w,
    int32_t h,
    float r,
    float g,
    float b,
    float a,
    float depth
) {
    if (!frame_ptr || (!color_tex_ptr && !depth_tex_ptr) || w <= 0 || h <= 0) return;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLTexture> cTex = color_tex_ptr ? (__bridge id<MTLTexture>)color_tex_ptr : nil;
        id<MTLTexture> dTex = depth_tex_ptr ? (__bridge id<MTLTexture>)depth_tex_ptr : nil;
        id<MTLTexture> refTex = cTex ? cTex : dTex;

        NSUInteger level = (NSUInteger)(mip >= 0 ? mip : 0);
        NSUInteger tw = MAX(refTex.width >> level, (NSUInteger)1);
        NSUInteger th = MAX(refTex.height >> level, (NSUInteger)1);
        int32_t x0 = MAX(0, MIN(x, (int32_t)tw));
        int32_t y0 = MAX(0, MIN(y, (int32_t)th));
        int32_t x1 = MAX(x0, MIN(x + w, (int32_t)tw));
        int32_t y1 = MAX(y0, MIN(y + h, (int32_t)th));
        if (x1 <= x0 || y1 <= y0) return;

        id<MTLRenderPipelineState> pso = rhodium_get_utility_pso(
            frame_ptr, 1,
            cTex ? cTex.pixelFormat : MTLPixelFormatInvalid,
            dTex ? dTex.pixelFormat : MTLPixelFormatInvalid
        );
        if (!pso) return;

        MTLScissorRect sr = { (NSUInteger)x0, (NSUInteger)y0, (NSUInteger)(x1 - x0), (NSUInteger)(y1 - y0) };
        float vals[8] = { r, g, b, a, depth, 0.0f, 0.0f, 0.0f };

#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;
                MTL4RenderPassDescriptor *rpd = [[MTL4RenderPassDescriptor alloc] init];
                if (cTex) {
                    rpd.colorAttachments[0].texture = cTex;
                    rpd.colorAttachments[0].level = level;
                    rpd.colorAttachments[0].loadAction = MTLLoadActionLoad;
                    rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
                }
                if (dTex) {
                    rpd.depthAttachment.texture = dTex;
                    rpd.depthAttachment.level = level;
                    rpd.depthAttachment.loadAction = MTLLoadActionLoad;
                    rpd.depthAttachment.storeAction = MTLStoreActionStore;
                    if (dTex.pixelFormat == MTLPixelFormatDepth32Float_Stencil8 ||
                        dTex.pixelFormat == MTLPixelFormatDepth24Unorm_Stencil8) {
                        rpd.stencilAttachment.texture = dTex;
                        rpd.stencilAttachment.level = level;
                        rpd.stencilAttachment.loadAction = MTLLoadActionLoad;
                        rpd.stencilAttachment.storeAction = MTLStoreActionStore;
                    }
                }
                id<MTL4RenderCommandEncoder> enc = [frame.cmdBuf4 renderCommandEncoderWithDescriptor:rpd];
                if (frame.needsPostMfxBarrier) {
                    [enc barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageFragment visibilityOptions:MTL4VisibilityOptionDevice];
                    frame.needsPostMfxBarrier = NO;
                }
                [enc setRenderPipelineState:pso];
                if (dTex) {
                    [enc setDepthStencilState:frame.ctx.depthAlwaysWrite];
                }
                [enc setScissorRect:sr];
                MTLGPUAddress addr = rhodium_frame_alloc_inline_bytes(frame, vals, (int32_t)sizeof(vals));
                [frame.fragTable setAddress:addr atIndex:0];
                [enc setArgumentTable:frame.fragTable atStages:MTLRenderStageFragment];
                [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
                [enc barrierAfterStages:MTLStageFragment
                      beforeQueueStages:(MTLStageFragment | MTLStageDispatch | MTLStageBlit)
                      visibilityOptions:MTL4VisibilityOptionDevice];
                frame.dirtyForVertex |= MTLStageFragment;
                [enc endEncoding];
                return;
            }
        }
#endif

        MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
        if (cTex) {
            rpd.colorAttachments[0].texture = cTex;
            rpd.colorAttachments[0].level = level;
            rpd.colorAttachments[0].loadAction = MTLLoadActionLoad;
            rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
        }
        if (dTex) {
            rpd.depthAttachment.texture = dTex;
            rpd.depthAttachment.level = level;
            rpd.depthAttachment.loadAction = MTLLoadActionLoad;
            rpd.depthAttachment.storeAction = MTLStoreActionStore;
            if (dTex.pixelFormat == MTLPixelFormatDepth32Float_Stencil8 ||
                dTex.pixelFormat == MTLPixelFormatDepth24Unorm_Stencil8) {
                rpd.stencilAttachment.texture = dTex;
                rpd.stencilAttachment.level = level;
                rpd.stencilAttachment.loadAction = MTLLoadActionLoad;
                rpd.stencilAttachment.storeAction = MTLStoreActionStore;
            }
        }
        id<MTLRenderCommandEncoder> enc = [frame.cmdBuf renderCommandEncoderWithDescriptor:rpd];
        [enc setRenderPipelineState:pso];
        if (dTex) {
            [enc setDepthStencilState:frame.ctx.depthAlwaysWrite];
        }
        [enc setScissorRect:sr];
        [enc setFragmentBytes:vals length:sizeof(vals) atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [enc endEncoding];
    }
}

// ---- Render Pass ----

void *rhodium_pass_begin_ex(
    void *frame_ptr,
    int32_t color_count,
    void *const *color_texs,
    const int32_t *color_mips,
    const int32_t *color_load_ops,
    const int32_t *color_store_ops,
    const float *clear_rgba,
    void *depth_tex,
    int32_t depth_load_op,
    int32_t depth_store_op,
    double clear_depth,
    int32_t stencil_load_op,
    int32_t stencil_store_op,
    uint32_t clear_stencil,
    int32_t width,
    int32_t height,
    bool vertex_reads_gpu
) {
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;

                MTL4RenderPassDescriptor *rpd = frame.rpd4;
                if (!rpd) {
                    rpd = [[MTL4RenderPassDescriptor alloc] init];
                    frame.rpd4 = rpd;
                }
                int32_t clampedCount = color_count > 8 ? 8 : (color_count < 0 ? 0 : color_count);
                for (int32_t i = clampedCount; i < frame.rpdLastColorCount && i < 8; i++) {
                    rpd.colorAttachments[i].texture = nil;
                }
                rpd.renderTargetWidth = (width > 0 && height > 0) ? (NSUInteger)width : 0;
                rpd.renderTargetHeight = (width > 0 && height > 0) ? (NSUInteger)height : 0;
                for (int32_t i = 0; i < clampedCount; i++) {
                    MTLRenderPassColorAttachmentDescriptor *ca = rpd.colorAttachments[i];
                    if (!color_texs[i]) {
                        ca.texture = nil;
                        continue;
                    }
                    ca.texture = (__bridge id<MTLTexture>)color_texs[i];
                    ca.level = (NSUInteger)(color_mips ? color_mips[i] : 0);
                    ca.loadAction = to_load_action(color_load_ops ? color_load_ops[i] : RHODIUM_LOAD_LOAD);
                    ca.storeAction = to_store_action(color_store_ops ? color_store_ops[i] : RHODIUM_STORE_STORE);
                    if (ca.loadAction == MTLLoadActionClear && clear_rgba) {
                        ca.clearColor = MTLClearColorMake(
                            clear_rgba[i * 4 + 0],
                            clear_rgba[i * 4 + 1],
                            clear_rgba[i * 4 + 2],
                            clear_rgba[i * 4 + 3]
                        );
                    }
                }
                frame.rpdLastColorCount = clampedCount;

                BOOL hasStencil = NO;
                if (depth_tex) {
                    id<MTLTexture> dt = (__bridge id<MTLTexture>)depth_tex;
                    rpd.depthAttachment.texture = dt;
                    rpd.depthAttachment.loadAction = to_load_action(depth_load_op);
                    rpd.depthAttachment.storeAction = to_store_action(depth_store_op);
                    rpd.depthAttachment.clearDepth = clear_depth;
                    frame.rpdHadDepth = YES;
                    if (dt.pixelFormat == MTLPixelFormatDepth32Float_Stencil8 ||
                        dt.pixelFormat == MTLPixelFormatDepth24Unorm_Stencil8) {
                        rpd.stencilAttachment.texture = dt;
                        rpd.stencilAttachment.loadAction = to_load_action(stencil_load_op);
                        rpd.stencilAttachment.storeAction = to_store_action(stencil_store_op);
                        rpd.stencilAttachment.clearStencil = clear_stencil;
                        hasStencil = YES;
                    }
                } else if (frame.rpdHadDepth) {
                    rpd.depthAttachment.texture = nil;
                    frame.rpdHadDepth = NO;
                }
                if (!hasStencil && frame.rpdHadStencil) {
                    rpd.stencilAttachment.texture = nil;
                }
                frame.rpdHadStencil = hasStencil;

                id<MTL4RenderCommandEncoder> enc4 = [frame.cmdBuf4 renderCommandEncoderWithDescriptor:rpd];
                if (!enc4) return NULL;
                if (frame.needsPostMfxBarrier) {
                    MTLStages waitStages = vertex_reads_gpu
                        ? (MTLStageVertex | MTLStageFragment)
                        : MTLStageFragment;
                    [enc4 barrierAfterQueueStages:MTLStageAll
                                     beforeStages:waitStages
                                visibilityOptions:MTL4VisibilityOptionDevice];
                    frame.needsPostMfxBarrier = NO;
                    frame.dirtyForVertex = vertex_reads_gpu ? 0 : MTLStageAll;
                } else if (vertex_reads_gpu && frame.dirtyForVertex != 0) {
                    [enc4 barrierAfterQueueStages:(MTLStages)frame.dirtyForVertex
                                     beforeStages:MTLStageVertex
                                visibilityOptions:MTL4VisibilityOptionDevice];
                    frame.dirtyForVertex = 0;
                }
                [enc4 setArgumentTable:frame.vertTable atStages:MTLRenderStageVertex];
                [enc4 setArgumentTable:frame.fragTable atStages:MTLRenderStageFragment];

                RhodiumMtl4RenderEnc *wrap = [[RhodiumMtl4RenderEnc alloc] init];
                wrap.frame = frame;
                wrap.enc = enc4;
                wrap.vertTable = frame.vertTable;
                wrap.fragTable = frame.fragTable;
                return (__bridge_retained void *)wrap;
            }
        }
#endif
        MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
        if (width > 0 && height > 0) {
            rpd.renderTargetWidth = (NSUInteger)width;
            rpd.renderTargetHeight = (NSUInteger)height;
        }
        for (int32_t i = 0; i < color_count && i < 8; i++) {
            if (!color_texs[i]) continue;
            MTLRenderPassColorAttachmentDescriptor *ca = rpd.colorAttachments[i];
            ca.texture = (__bridge id<MTLTexture>)color_texs[i];
            ca.level = (NSUInteger)(color_mips ? color_mips[i] : 0);
            ca.loadAction = to_load_action(color_load_ops ? color_load_ops[i] : RHODIUM_LOAD_LOAD);
            ca.storeAction = to_store_action(color_store_ops ? color_store_ops[i] : RHODIUM_STORE_STORE);
            if (ca.loadAction == MTLLoadActionClear && clear_rgba) {
                ca.clearColor = MTLClearColorMake(
                    clear_rgba[i * 4 + 0],
                    clear_rgba[i * 4 + 1],
                    clear_rgba[i * 4 + 2],
                    clear_rgba[i * 4 + 3]
                );
            }
        }
        if (depth_tex) {
            id<MTLTexture> dt = (__bridge id<MTLTexture>)depth_tex;
            rpd.depthAttachment.texture = dt;
            rpd.depthAttachment.loadAction = to_load_action(depth_load_op);
            rpd.depthAttachment.storeAction = to_store_action(depth_store_op);
            rpd.depthAttachment.clearDepth = clear_depth;

            if (dt.pixelFormat == MTLPixelFormatDepth32Float_Stencil8 ||
                dt.pixelFormat == MTLPixelFormatDepth24Unorm_Stencil8) {
                rpd.stencilAttachment.texture = dt;
                rpd.stencilAttachment.loadAction = to_load_action(stencil_load_op);
                rpd.stencilAttachment.storeAction = to_store_action(stencil_store_op);
                rpd.stencilAttachment.clearStencil = clear_stencil;
            }
        }

        id<MTLRenderCommandEncoder> enc = [frame.cmdBuf renderCommandEncoderWithDescriptor:rpd];
        if (!enc) return NULL;
        return (__bridge_retained void *)enc;
    }
}

void *rhodium_pass_begin(
    void *frame_ptr,
    int32_t color_count,
    void *const *color_texs,
    const int32_t *color_mips,
    const int32_t *color_load_ops,
    const int32_t *color_store_ops,
    const float *clear_rgba,
    void *depth_tex,
    int32_t depth_load_op,
    int32_t depth_store_op,
    double clear_depth,
    int32_t stencil_load_op,
    int32_t stencil_store_op,
    uint32_t clear_stencil,
    int32_t width,
    int32_t height
) {
    return rhodium_pass_begin_ex(
        frame_ptr, color_count, color_texs, color_mips, color_load_ops, color_store_ops, clear_rgba,
        depth_tex, depth_load_op, depth_store_op, clear_depth,
        stencil_load_op, stencil_store_op, clear_stencil, width, height, true
    );
}

void rhodium_pass_end(void *enc_ptr) {
    if (!enc_ptr) return;
    @autoreleasepool {
        id obj = (__bridge_transfer id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
            if (@available(macOS 26.0, *)) {
                RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
                // Producer barrier covers Fragment, Compute, and Blit (including Metal4FX); Vertex
                // consumer synchronization is deferred to dirtyForVertex so fullscreen post passes
                // overlap Vertex/Tiler execution concurrently with the previous pass's Fragment stage!
                [e.enc barrierAfterStages:(MTLStageVertex | MTLStageFragment)
                        beforeQueueStages:(MTLStageFragment | MTLStageDispatch | MTLStageBlit)
                        visibilityOptions:MTL4VisibilityOptionDevice];
                e.frame.dirtyForVertex |= (MTLStageVertex | MTLStageFragment);
                [e.enc endEncoding];
                return;
            }
        }
#endif
        [(id<MTLRenderCommandEncoder>)obj endEncoding];
    }
}

void rhodium_pass_push_debug(void *enc_ptr, const char *label) {
    if (!enc_ptr || !label) return;
    @autoreleasepool {
        id obj = (__bridge id)enc_ptr;
        NSString *nsLabel = [NSString stringWithUTF8String:label];
#if RHODIUM_HAS_METAL4_SDK
        if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
            if (@available(macOS 26.0, *)) {
                [((RhodiumMtl4RenderEnc *)obj).enc pushDebugGroup:nsLabel];
                return;
            }
        }
#endif
        [(id<MTLRenderCommandEncoder>)obj pushDebugGroup:nsLabel];
    }
}

void rhodium_pass_pop_debug(void *enc_ptr) {
    if (!enc_ptr) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4RenderEnc *)obj).enc popDebugGroup];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj popDebugGroup];
}

void rhodium_pass_set_pipeline(
    void *enc_ptr,
    void *pso_ptr,
    void *depth_state_ptr,
    int32_t cull_mode,
    bool front_ccw,
    bool wireframe,
    float depth_bias,
    float slope_scale,
    bool depth_clamp
) {
    if (!enc_ptr || !pso_ptr) return;
    MTLCullMode cm = cull_mode == 1 ? MTLCullModeBack : (cull_mode == 2 ? MTLCullModeFront : MTLCullModeNone);
    MTLWinding winding = front_ccw ? MTLWindingCounterClockwise : MTLWindingClockwise;
    MTLTriangleFillMode fill = wireframe ? MTLTriangleFillModeLines : MTLTriangleFillModeFill;
    MTLDepthClipMode clip = depth_clamp ? MTLDepthClipModeClamp : MTLDepthClipModeClip;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            id<MTL4RenderCommandEncoder> enc4 = ((RhodiumMtl4RenderEnc *)obj).enc;
            [enc4 setRenderPipelineState:(__bridge id<MTLRenderPipelineState>)pso_ptr];
            if (depth_state_ptr) {
                [enc4 setDepthStencilState:(__bridge id<MTLDepthStencilState>)depth_state_ptr];
            }
            [enc4 setCullMode:cm];
            [enc4 setFrontFacingWinding:winding];
            [enc4 setTriangleFillMode:fill];
            [enc4 setDepthBias:depth_bias slopeScale:slope_scale clamp:0.0f];
            [enc4 setDepthClipMode:clip];
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    [enc setRenderPipelineState:(__bridge id<MTLRenderPipelineState>)pso_ptr];
    if (depth_state_ptr) {
        [enc setDepthStencilState:(__bridge id<MTLDepthStencilState>)depth_state_ptr];
    }
    [enc setCullMode:cm];
    [enc setFrontFacingWinding:winding];
    [enc setTriangleFillMode:fill];
    [enc setDepthBias:depth_bias slopeScale:slope_scale clamp:0.0f];
    [enc setDepthClipMode:clip];
}

void rhodium_pass_set_viewport(void *enc_ptr, double x, double y, double w, double h, double z_near, double z_far) {
    if (!enc_ptr) return;
    MTLViewport vp = { x, y, w, h, z_near, z_far };
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4RenderEnc *)obj).enc setViewport:vp];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj setViewport:vp];
}

void rhodium_pass_set_scissor(void *enc_ptr, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (!enc_ptr || w <= 0 || h <= 0) return;
    MTLScissorRect rect = { (NSUInteger)x, (NSUInteger)y, (NSUInteger)w, (NSUInteger)h };
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4RenderEnc *)obj).enc setScissorRect:rect];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj setScissorRect:rect];
}

void rhodium_pass_set_vertex_buffer(void *enc_ptr, int32_t slot, void *buffer, int64_t offset) {
    if (!enc_ptr || !buffer) return;
    id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4RenderEnc *)obj).vertTable setAddress:(buf.gpuAddress + (NSUInteger)offset) atIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj setVertexBuffer:buf offset:(NSUInteger)offset atIndex:(NSUInteger)slot];
}

void rhodium_pass_bind_buffer(void *enc_ptr, int32_t stages, int32_t slot, void *buffer, int64_t offset) {
    if (!enc_ptr || !buffer) return;
    id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
            MTLGPUAddress addr = buf.gpuAddress + (NSUInteger)offset;
            if (stages & RHODIUM_STAGE_VERTEX) {
                [e.vertTable setAddress:addr atIndex:(NSUInteger)slot];
            }
            if (stages & RHODIUM_STAGE_FRAGMENT) {
                [e.fragTable setAddress:addr atIndex:(NSUInteger)slot];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (stages & RHODIUM_STAGE_VERTEX) {
        [enc setVertexBuffer:buf offset:(NSUInteger)offset atIndex:(NSUInteger)slot];
    }
    if (stages & RHODIUM_STAGE_FRAGMENT) {
        [enc setFragmentBuffer:buf offset:(NSUInteger)offset atIndex:(NSUInteger)slot];
    }
}

void rhodium_pass_bind_texture(void *enc_ptr, int32_t stages, int32_t slot, void *texture) {
    if (!enc_ptr) return;
    id<MTLTexture> tex = texture ? (__bridge id<MTLTexture>)texture : nil;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
            MTLResourceID rid = tex ? tex.gpuResourceID : (MTLResourceID){0};
            if (stages & RHODIUM_STAGE_VERTEX) {
                [e.vertTable setTexture:rid atIndex:(NSUInteger)slot];
            }
            if (stages & RHODIUM_STAGE_FRAGMENT) {
                [e.fragTable setTexture:rid atIndex:(NSUInteger)slot];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (stages & RHODIUM_STAGE_VERTEX) {
        [enc setVertexTexture:tex atIndex:(NSUInteger)slot];
    }
    if (stages & RHODIUM_STAGE_FRAGMENT) {
        [enc setFragmentTexture:tex atIndex:(NSUInteger)slot];
    }
}

void rhodium_pass_bind_sampler(void *enc_ptr, int32_t stages, int32_t slot, void *sampler) {
    if (!enc_ptr) return;
    id<MTLSamplerState> smp = sampler ? (__bridge id<MTLSamplerState>)sampler : nil;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
            MTLResourceID rid = smp ? smp.gpuResourceID : (MTLResourceID){0};
            if (stages & RHODIUM_STAGE_VERTEX) {
                [e.vertTable setSamplerState:rid atIndex:(NSUInteger)slot];
            }
            if (stages & RHODIUM_STAGE_FRAGMENT) {
                [e.fragTable setSamplerState:rid atIndex:(NSUInteger)slot];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (stages & RHODIUM_STAGE_VERTEX) {
        [enc setVertexSamplerState:smp atIndex:(NSUInteger)slot];
    }
    if (stages & RHODIUM_STAGE_FRAGMENT) {
        [enc setFragmentSamplerState:smp atIndex:(NSUInteger)slot];
    }
}

void rhodium_pass_bind_batch(
    void *enc_ptr,
    int32_t ubo_stages,
    void *ubo_buf,
    int64_t ubo_off,
    int32_t tex_count,
    const int32_t *tex_stages,
    const int32_t *tex_slots,
    void *const *tex_handles,
    int32_t smp_count,
    const int32_t *smp_stages,
    const int32_t *smp_slots,
    void *const *smp_handles
) {
    if (!enc_ptr) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
            id<MTL4ArgumentTable> vt = e.vertTable;
            id<MTL4ArgumentTable> ft = e.fragTable;
            if (ubo_buf && ubo_stages != 0) {
                MTLGPUAddress addr = ((__bridge id<MTLBuffer>)ubo_buf).gpuAddress + (NSUInteger)ubo_off;
                if (ubo_stages & RHODIUM_STAGE_VERTEX) [vt setAddress:addr atIndex:0];
                if (ubo_stages & RHODIUM_STAGE_FRAGMENT) [ft setAddress:addr atIndex:0];
            }
            for (int32_t i = 0; i < tex_count; i++) {
                int32_t sm = tex_stages[i];
                NSUInteger slot = (NSUInteger)tex_slots[i];
                id<MTLTexture> tex = tex_handles[i] ? (__bridge id<MTLTexture>)tex_handles[i] : nil;
                MTLResourceID rid = tex ? tex.gpuResourceID : (MTLResourceID){0};
                if (sm & RHODIUM_STAGE_VERTEX) [vt setTexture:rid atIndex:slot];
                if (sm & RHODIUM_STAGE_FRAGMENT) [ft setTexture:rid atIndex:slot];
            }
            for (int32_t i = 0; i < smp_count; i++) {
                int32_t sm = smp_stages[i];
                NSUInteger slot = (NSUInteger)smp_slots[i];
                id<MTLSamplerState> smp = smp_handles[i] ? (__bridge id<MTLSamplerState>)smp_handles[i] : nil;
                MTLResourceID rid = smp ? smp.gpuResourceID : (MTLResourceID){0};
                if (sm & RHODIUM_STAGE_VERTEX) [vt setSamplerState:rid atIndex:slot];
                if (sm & RHODIUM_STAGE_FRAGMENT) [ft setSamplerState:rid atIndex:slot];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (ubo_buf && ubo_stages != 0) {
        id<MTLBuffer> buf = (__bridge id<MTLBuffer>)ubo_buf;
        if (ubo_stages & RHODIUM_STAGE_VERTEX) [enc setVertexBuffer:buf offset:(NSUInteger)ubo_off atIndex:0];
        if (ubo_stages & RHODIUM_STAGE_FRAGMENT) [enc setFragmentBuffer:buf offset:(NSUInteger)ubo_off atIndex:0];
    }
    for (int32_t i = 0; i < tex_count; i++) {
        int32_t sm = tex_stages[i];
        NSUInteger slot = (NSUInteger)tex_slots[i];
        id<MTLTexture> tex = tex_handles[i] ? (__bridge id<MTLTexture>)tex_handles[i] : nil;
        if (sm & RHODIUM_STAGE_VERTEX) [enc setVertexTexture:tex atIndex:slot];
        if (sm & RHODIUM_STAGE_FRAGMENT) [enc setFragmentTexture:tex atIndex:slot];
    }
    for (int32_t i = 0; i < smp_count; i++) {
        int32_t sm = smp_stages[i];
        NSUInteger slot = (NSUInteger)smp_slots[i];
        id<MTLSamplerState> smp = smp_handles[i] ? (__bridge id<MTLSamplerState>)smp_handles[i] : nil;
        if (sm & RHODIUM_STAGE_VERTEX) [enc setVertexSamplerState:smp atIndex:slot];
        if (sm & RHODIUM_STAGE_FRAGMENT) [enc setFragmentSamplerState:smp atIndex:slot];
    }
}

void rhodium_pass_set_bytes(void *enc_ptr, int32_t stages, int32_t slot, const void *data, int32_t len) {
    if (!enc_ptr || !data || len <= 0) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4RenderEnc *e = (RhodiumMtl4RenderEnc *)obj;
            MTLGPUAddress addr = rhodium_frame_alloc_inline_bytes(e.frame, data, len);
            if (stages & RHODIUM_STAGE_VERTEX) {
                [e.vertTable setAddress:addr atIndex:(NSUInteger)slot];
            }
            if (stages & RHODIUM_STAGE_FRAGMENT) {
                [e.fragTable setAddress:addr atIndex:(NSUInteger)slot];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (stages & RHODIUM_STAGE_VERTEX) {
        [enc setVertexBytes:data length:(NSUInteger)len atIndex:(NSUInteger)slot];
    }
    if (stages & RHODIUM_STAGE_FRAGMENT) {
        [enc setFragmentBytes:data length:(NSUInteger)len atIndex:(NSUInteger)slot];
    }
}

void rhodium_pass_draw(void *enc_ptr, int32_t prim, int32_t vertex_start, int32_t vertex_count, int32_t instance_count, int32_t base_instance) {
    if (!enc_ptr || vertex_count <= 0 || instance_count <= 0) return;
    MTLPrimitiveType pt = to_primitive(prim);
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4RenderEnc *)obj).enc drawPrimitives:pt
                                                  vertexStart:(NSUInteger)vertex_start
                                                  vertexCount:(NSUInteger)vertex_count
                                                instanceCount:(NSUInteger)instance_count
                                                 baseInstance:(NSUInteger)base_instance];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj drawPrimitives:pt
                                         vertexStart:(NSUInteger)vertex_start
                                         vertexCount:(NSUInteger)vertex_count
                                       instanceCount:(NSUInteger)instance_count
                                        baseInstance:(NSUInteger)base_instance];
}

void rhodium_pass_draw_indexed(
    void *enc_ptr,
    int32_t prim,
    int32_t index_count,
    int32_t index_type,
    void *index_buf,
    int64_t index_offset,
    int32_t instance_count,
    int32_t base_vertex,
    int32_t base_instance
) {
    if (!enc_ptr || !index_buf || index_count <= 0 || instance_count <= 0) return;
    MTLPrimitiveType pt = to_primitive(prim);
    MTLIndexType it = index_type == 1 ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
    id<MTLBuffer> ibuf = (__bridge id<MTLBuffer>)index_buf;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            NSUInteger off = (NSUInteger)index_offset;
            NSUInteger rem = ibuf.length > off ? (ibuf.length - off) : 0;
            [((RhodiumMtl4RenderEnc *)obj).enc drawIndexedPrimitives:pt
                                                          indexCount:(NSUInteger)index_count
                                                           indexType:it
                                                         indexBuffer:(ibuf.gpuAddress + off)
                                                   indexBufferLength:rem
                                                       instanceCount:(NSUInteger)instance_count
                                                          baseVertex:(NSInteger)base_vertex
                                                        baseInstance:(NSUInteger)base_instance];
            return;
        }
    }
#endif
    [(id<MTLRenderCommandEncoder>)obj drawIndexedPrimitives:pt
                                                 indexCount:(NSUInteger)index_count
                                                  indexType:it
                                                indexBuffer:ibuf
                                          indexBufferOffset:(NSUInteger)index_offset
                                              instanceCount:(NSUInteger)instance_count
                                                 baseVertex:(NSInteger)base_vertex
                                               baseInstance:(NSUInteger)base_instance];
}

typedef void (*RhodiumMtl4DrawIndexedFn)(
    id, SEL, MTLPrimitiveType, NSUInteger, MTLIndexType,
    MTLGPUAddress, NSUInteger, NSUInteger, NSInteger, NSUInteger
);
typedef void (*RhodiumMtl3DrawIndexedFn)(
    id, SEL, MTLPrimitiveType, NSUInteger, MTLIndexType,
    id<MTLBuffer>, NSUInteger, NSUInteger, NSInteger, NSUInteger
);

void rhodium_pass_multi_draw(
    void *enc_ptr,
    int32_t prim,
    const int32_t *params2,
    int32_t draw_count,
    int32_t instance_count,
    int32_t base_instance
) {
    if (!enc_ptr || !params2 || draw_count <= 0 || instance_count <= 0) return;
    MTLPrimitiveType pt = to_primitive(prim);
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            id<MTL4RenderCommandEncoder> enc4 = ((RhodiumMtl4RenderEnc *)obj).enc;
            for (int32_t i = 0; i < draw_count; i++) {
                int32_t firstVertex = params2[i * 2];
                int32_t vertexCount = params2[i * 2 + 1];
                if (vertexCount > 0) {
                    [enc4 drawPrimitives:pt
                             vertexStart:(NSUInteger)firstVertex
                             vertexCount:(NSUInteger)vertexCount
                           instanceCount:(NSUInteger)instance_count
                            baseInstance:(NSUInteger)base_instance];
                }
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    for (int32_t i = 0; i < draw_count; i++) {
        int32_t firstVertex = params2[i * 2];
        int32_t vertexCount = params2[i * 2 + 1];
        if (vertexCount > 0) {
            [enc drawPrimitives:pt
                    vertexStart:(NSUInteger)firstVertex
                    vertexCount:(NSUInteger)vertexCount
                  instanceCount:(NSUInteger)instance_count
                   baseInstance:(NSUInteger)base_instance];
        }
    }
}

void rhodium_pass_multi_draw_indexed(
    void *enc_ptr,
    int32_t prim,
    int32_t index_type,
    void *index_buf,
    const int32_t *params3,
    int32_t draw_count,
    int32_t instance_count,
    int32_t base_instance
) {
    if (!enc_ptr || !index_buf || !params3 || draw_count <= 0 || instance_count <= 0) return;
    MTLPrimitiveType pt = to_primitive(prim);
    MTLIndexType it = index_type == 1 ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
    NSUInteger idxElemBytes = (it == MTLIndexTypeUInt32) ? 4 : 2;
    id<MTLBuffer> ibuf = (__bridge id<MTLBuffer>)index_buf;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            id<MTL4RenderCommandEncoder> enc4 = ((RhodiumMtl4RenderEnc *)obj).enc;
            MTLGPUAddress ibBase = ibuf.gpuAddress;
            NSUInteger ibLen = ibuf.length;
            SEL sel = @selector(drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferLength:instanceCount:baseVertex:baseInstance:);
            RhodiumMtl4DrawIndexedFn drawFn = (RhodiumMtl4DrawIndexedFn)[(NSObject *)enc4 methodForSelector:sel];
            for (int32_t i = 0; i < draw_count; i++) {
                int32_t firstIndex = params3[i * 3];
                int32_t indexCount = params3[i * 3 + 1];
                int32_t baseVertex = params3[i * 3 + 2];
                if (indexCount <= 0) continue;
                NSUInteger off = (NSUInteger)firstIndex * idxElemBytes;
                NSUInteger rem = ibLen > off ? (ibLen - off) : 0;
                if (drawFn) {
                    drawFn(enc4, sel, pt, (NSUInteger)indexCount, it, ibBase + off, rem,
                           (NSUInteger)instance_count, (NSInteger)baseVertex, (NSUInteger)base_instance);
                } else {
                    [enc4 drawIndexedPrimitives:pt indexCount:(NSUInteger)indexCount indexType:it
                                    indexBuffer:(ibBase + off) indexBufferLength:rem
                                  instanceCount:(NSUInteger)instance_count
                                     baseVertex:(NSInteger)baseVertex baseInstance:(NSUInteger)base_instance];
                }
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    SEL sel3 = @selector(drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:instanceCount:baseVertex:baseInstance:);
    RhodiumMtl3DrawIndexedFn drawFn3 = (RhodiumMtl3DrawIndexedFn)[(NSObject *)enc methodForSelector:sel3];
    for (int32_t i = 0; i < draw_count; i++) {
        int32_t firstIndex = params3[i * 3];
        int32_t indexCount = params3[i * 3 + 1];
        int32_t baseVertex = params3[i * 3 + 2];
        if (indexCount <= 0) continue;
        NSUInteger off = (NSUInteger)firstIndex * idxElemBytes;
        if (drawFn3) {
            drawFn3(enc, sel3, pt, (NSUInteger)indexCount, it, ibuf, off,
                    (NSUInteger)instance_count, (NSInteger)baseVertex, (NSUInteger)base_instance);
        } else {
            [enc drawIndexedPrimitives:pt indexCount:(NSUInteger)indexCount indexType:it
                           indexBuffer:ibuf indexBufferOffset:off
                         instanceCount:(NSUInteger)instance_count
                            baseVertex:(NSInteger)baseVertex baseInstance:(NSUInteger)base_instance];
        }
    }
}

void rhodium_pass_draw_indirect(void *enc_ptr, int32_t prim, void *arg_buf, int64_t arg_offset, int32_t draw_count, int32_t stride) {
    if (!enc_ptr || !arg_buf || draw_count <= 0) return;
    id<MTLBuffer> abuf = (__bridge id<MTLBuffer>)arg_buf;
    MTLPrimitiveType pt = to_primitive(prim);
    NSUInteger step = (NSUInteger)(stride > 0 ? stride : 16);
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            id<MTL4RenderCommandEncoder> enc4 = ((RhodiumMtl4RenderEnc *)obj).enc;
            MTLGPUAddress baseAddr = abuf.gpuAddress + (NSUInteger)arg_offset;
            for (int32_t i = 0; i < draw_count; i++) {
                [enc4 drawPrimitives:pt indirectBuffer:(baseAddr + (NSUInteger)i * step)];
            }
            return;
        }
    }
#endif
    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    for (int32_t i = 0; i < draw_count; i++) {
        [enc drawPrimitives:pt
             indirectBuffer:abuf
       indirectBufferOffset:(NSUInteger)arg_offset + (NSUInteger)i * step];
    }
}

void rhodium_pass_draw_indexed_indirect(
    void *enc_ptr,
    int32_t prim,
    int32_t index_type,
    void *index_buf,
    int64_t index_offset,
    void *arg_buf,
    int64_t arg_offset,
    int32_t draw_count,
    int32_t stride
) {
    if (!enc_ptr || !index_buf || !arg_buf || draw_count <= 0) return;
    id<MTLBuffer> ibuf = (__bridge id<MTLBuffer>)index_buf;
    id<MTLBuffer> abuf = (__bridge id<MTLBuffer>)arg_buf;
    MTLPrimitiveType pt = to_primitive(prim);
    MTLIndexType it = index_type == 1 ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
    NSUInteger step = (NSUInteger)(stride > 0 ? stride : 20);
    NSUInteger idxElemBytes = (it == MTLIndexTypeUInt32) ? 4 : 2;
    const uint8_t *base = (const uint8_t *)[abuf contents];
    id obj = (__bridge id)enc_ptr;

#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4RenderEncClass != Nil && object_getClass(obj) == g_mtl4RenderEncClass) {
        if (@available(macOS 26.0, *)) {
            id<MTL4RenderCommandEncoder> enc4 = ((RhodiumMtl4RenderEnc *)obj).enc;
            MTLGPUAddress ibBase = ibuf.gpuAddress;
            NSUInteger ibLen = ibuf.length;
            if (base != NULL) {
                SEL sel = @selector(drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferLength:instanceCount:baseVertex:baseInstance:);
                RhodiumMtl4DrawIndexedFn drawFn = (RhodiumMtl4DrawIndexedFn)[(NSObject *)enc4 methodForSelector:sel];
                const uint8_t *ptr = base + (NSUInteger)arg_offset;
                for (int32_t i = 0; i < draw_count; i++, ptr += step) {
                    const uint32_t *cmd = (const uint32_t *)ptr;
                    uint32_t indexCount = cmd[0];
                    uint32_t instanceCount = cmd[1];
                    if (indexCount == 0 || instanceCount == 0) continue;
                    uint32_t firstIndex = cmd[2];
                    int32_t baseVertex = (int32_t)cmd[3];
                    uint32_t baseInstance = cmd[4];
                    NSUInteger off = (NSUInteger)index_offset + (NSUInteger)firstIndex * idxElemBytes;
                    NSUInteger rem = ibLen > off ? (ibLen - off) : 0;
                    if (drawFn) {
                        drawFn(enc4, sel, pt, indexCount, it, ibBase + off, rem,
                               instanceCount, (NSInteger)baseVertex, baseInstance);
                    } else {
                        [enc4 drawIndexedPrimitives:pt
                                         indexCount:indexCount
                                          indexType:it
                                        indexBuffer:(ibBase + off)
                                  indexBufferLength:rem
                                      instanceCount:instanceCount
                                         baseVertex:baseVertex
                                       baseInstance:baseInstance];
                    }
                }
                return;
            }
            NSUInteger off = (NSUInteger)index_offset;
            NSUInteger rem = ibLen > off ? (ibLen - off) : 0;
            MTLGPUAddress argBase = abuf.gpuAddress + (NSUInteger)arg_offset;
            for (int32_t i = 0; i < draw_count; i++) {
                [enc4 drawIndexedPrimitives:pt
                                  indexType:it
                                indexBuffer:(ibBase + off)
                          indexBufferLength:rem
                             indirectBuffer:(argBase + (NSUInteger)i * step)];
            }
            return;
        }
    }
#endif

    id<MTLRenderCommandEncoder> enc = (id<MTLRenderCommandEncoder>)obj;
    if (base != NULL) {
        SEL sel3 = @selector(drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:instanceCount:baseVertex:baseInstance:);
        RhodiumMtl3DrawIndexedFn drawFn3 = (RhodiumMtl3DrawIndexedFn)[(NSObject *)enc methodForSelector:sel3];
        const uint8_t *ptr = base + (NSUInteger)arg_offset;
        for (int32_t i = 0; i < draw_count; i++, ptr += step) {
            const uint32_t *cmd = (const uint32_t *)ptr;
            uint32_t indexCount = cmd[0];
            uint32_t instanceCount = cmd[1];
            if (indexCount == 0 || instanceCount == 0) continue;
            uint32_t firstIndex = cmd[2];
            int32_t baseVertex = (int32_t)cmd[3];
            uint32_t baseInstance = cmd[4];
            NSUInteger off = (NSUInteger)index_offset + (NSUInteger)firstIndex * idxElemBytes;
            if (drawFn3) {
                drawFn3(enc, sel3, pt, indexCount, it, ibuf, off, instanceCount, (NSInteger)baseVertex, baseInstance);
            } else {
                [enc drawIndexedPrimitives:pt
                                indexCount:indexCount
                                 indexType:it
                               indexBuffer:ibuf
                         indexBufferOffset:off
                             instanceCount:instanceCount
                                baseVertex:baseVertex
                              baseInstance:baseInstance];
            }
        }
        return;
    }
    for (int32_t i = 0; i < draw_count; i++) {
        [enc drawIndexedPrimitives:pt
                         indexType:it
                       indexBuffer:ibuf
                 indexBufferOffset:(NSUInteger)index_offset
                    indirectBuffer:abuf
              indirectBufferOffset:(NSUInteger)arg_offset + (NSUInteger)i * step];
    }
}

// ---- Compute Pass ----

void *rhodium_compute_begin(void *frame_ptr) {
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;
                id<MTL4ComputeCommandEncoder> enc4 = [frame.cmdBuf4 computeCommandEncoder];
                if (!enc4) return NULL;
                if (frame.needsPostMfxBarrier) {
                    [enc4 barrierAfterQueueStages:MTLStageAll beforeStages:MTLStageDispatch visibilityOptions:MTL4VisibilityOptionDevice];
                    frame.needsPostMfxBarrier = NO;
                }
                [enc4 setArgumentTable:frame.compTable];
                RhodiumMtl4ComputeEnc *wrap = [[RhodiumMtl4ComputeEnc alloc] init];
                wrap.frame = frame;
                wrap.enc = enc4;
                wrap.compTable = frame.compTable;
                return (__bridge_retained void *)wrap;
            }
        }
#endif
        id<MTLComputeCommandEncoder> enc = [frame.cmdBuf computeCommandEncoder];
        if (!enc) return NULL;
        return (__bridge_retained void *)enc;
    }
}

void rhodium_compute_set_pipeline(void *enc_ptr, void *pso_ptr) {
    if (!enc_ptr || !pso_ptr) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4ComputeEnc *)obj).enc setComputePipelineState:(__bridge id<MTLComputePipelineState>)pso_ptr];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setComputePipelineState:(__bridge id<MTLComputePipelineState>)pso_ptr];
}

void rhodium_compute_bind_buffer(void *enc_ptr, int32_t slot, void *buffer, int64_t offset) {
    if (!enc_ptr || !buffer) return;
    id<MTLBuffer> buf = (__bridge id<MTLBuffer>)buffer;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4ComputeEnc *)obj).compTable setAddress:(buf.gpuAddress + (NSUInteger)offset) atIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setBuffer:buf offset:(NSUInteger)offset atIndex:(NSUInteger)slot];
}

void rhodium_compute_bind_texture(void *enc_ptr, int32_t slot, void *texture) {
    if (!enc_ptr) return;
    id<MTLTexture> tex = texture ? (__bridge id<MTLTexture>)texture : nil;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            MTLResourceID rid = tex ? tex.gpuResourceID : (MTLResourceID){0};
            [((RhodiumMtl4ComputeEnc *)obj).compTable setTexture:rid atIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setTexture:tex atIndex:(NSUInteger)slot];
}

void rhodium_compute_bind_sampler(void *enc_ptr, int32_t slot, void *sampler) {
    if (!enc_ptr) return;
    id<MTLSamplerState> smp = sampler ? (__bridge id<MTLSamplerState>)sampler : nil;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            MTLResourceID rid = smp ? smp.gpuResourceID : (MTLResourceID){0};
            [((RhodiumMtl4ComputeEnc *)obj).compTable setSamplerState:rid atIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setSamplerState:smp atIndex:(NSUInteger)slot];
}

void rhodium_compute_bind_accel(void *enc_ptr, int32_t slot, void *accel_ptr) {
    if (!enc_ptr) return;
    id<MTLAccelerationStructure> as = accel_ptr ? (__bridge id<MTLAccelerationStructure>)accel_ptr : nil;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            MTLResourceID rid = as ? as.gpuResourceID : (MTLResourceID){0};
            [((RhodiumMtl4ComputeEnc *)obj).compTable setResource:rid atBufferIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setAccelerationStructure:as atBufferIndex:(NSUInteger)slot];
}

void rhodium_compute_use_resource(void *enc_ptr, void *res_ptr, bool writable) {
    if (!enc_ptr || !res_ptr) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        // Metal 4 manages residency globally via MTLResidencySet.
        return;
    }
#endif
    id res = (__bridge id)res_ptr;
    if ([res conformsToProtocol:@protocol(MTLResource)]) {
        MTLResourceUsage usage = writable
            ? (MTLResourceUsageRead | MTLResourceUsageWrite)
            : MTLResourceUsageRead;
        [(id<MTLComputeCommandEncoder>)obj useResource:(id<MTLResource>)res usage:usage];
    }
}

void rhodium_compute_set_bytes(void *enc_ptr, int32_t slot, const void *data, int32_t len) {
    if (!enc_ptr || !data || len <= 0) return;
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            RhodiumMtl4ComputeEnc *e = (RhodiumMtl4ComputeEnc *)obj;
            MTLGPUAddress addr = rhodium_frame_alloc_inline_bytes(e.frame, data, len);
            [e.compTable setAddress:addr atIndex:(NSUInteger)slot];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj setBytes:data length:(NSUInteger)len atIndex:(NSUInteger)slot];
}

void rhodium_compute_dispatch(
    void *enc_ptr,
    int32_t groups_x,
    int32_t groups_y,
    int32_t groups_z,
    int32_t threads_x,
    int32_t threads_y,
    int32_t threads_z
) {
    if (!enc_ptr || groups_x <= 0 || groups_y <= 0 || groups_z <= 0) return;
    MTLSize groups = MTLSizeMake((NSUInteger)groups_x, (NSUInteger)groups_y, (NSUInteger)groups_z);
    MTLSize threads = MTLSizeMake(
        (NSUInteger)(threads_x > 0 ? threads_x : 1),
        (NSUInteger)(threads_y > 0 ? threads_y : 1),
        (NSUInteger)(threads_z > 0 ? threads_z : 1)
    );
    id obj = (__bridge id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
    if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
        if (@available(macOS 26.0, *)) {
            [((RhodiumMtl4ComputeEnc *)obj).enc dispatchThreadgroups:groups threadsPerThreadgroup:threads];
            return;
        }
    }
#endif
    [(id<MTLComputeCommandEncoder>)obj dispatchThreadgroups:groups threadsPerThreadgroup:threads];
}

void rhodium_compute_end(void *enc_ptr) {
    if (!enc_ptr) return;
    @autoreleasepool {
        id obj = (__bridge_transfer id)enc_ptr;
#if RHODIUM_HAS_METAL4_SDK
        if (g_mtl4ComputeEncClass != Nil && object_getClass(obj) == g_mtl4ComputeEncClass) {
            if (@available(macOS 26.0, *)) {
                RhodiumMtl4ComputeEnc *e = (RhodiumMtl4ComputeEnc *)obj;
                [e.enc barrierAfterStages:MTLStageDispatch
                        beforeQueueStages:(MTLStageFragment | MTLStageDispatch | MTLStageBlit | MTLStageAccelerationStructure)
                        visibilityOptions:MTL4VisibilityOptionDevice];
                e.frame.dirtyForVertex |= MTLStageDispatch;
                [e.enc endEncoding];
                return;
            }
        }
#endif
        [(id<MTLComputeCommandEncoder>)obj endEncoding];
    }
}

// ---- Hardware Ray Tracing Acceleration Structures (BLAS / TLAS) ----

static MTLAttributeFormat rhodium_to_rt_vertex_format(int32_t fmt) {
    switch (fmt) {
        case 1: return MTLAttributeFormatFloat4;
        case 2: return MTLAttributeFormatShort3Normalized;
        case 3: return MTLAttributeFormatHalf3;
        default: return MTLAttributeFormatFloat3;
    }
}

static id<MTLBuffer> rhodium_frame_temp_buffer(RhodiumFrameObj *frame, NSUInteger length, MTLResourceOptions opts) {
    if (length == 0) length = 256;
    NSUInteger aligned = (length + 255u) & ~((NSUInteger)255u);
    id<MTLBuffer> buf = [frame.ctx.device newBufferWithLength:aligned options:opts];
    if (!buf) return nil;
#if RHODIUM_HAS_METAL4_SDK
    rhodium_residency_add(frame.ctx, buf);
#endif
    if (!frame.overflowBuffers) {
        frame.overflowBuffers = [NSMutableArray array];
    }
    [frame.overflowBuffers addObject:buf];
    return buf;
}

void *rhodium_accel_build_blas(
    void *frame_ptr,
    void *vertex_buf_ptr,
    int64_t vertex_offset,
    int32_t vertex_stride,
    int32_t vertex_format,
    void *index_buf_ptr,
    int64_t index_offset,
    int32_t index_type,
    int32_t triangle_count,
    bool opaque
) {
    if (!frame_ptr || !vertex_buf_ptr || triangle_count <= 0 || vertex_stride <= 0) return NULL;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLDevice> device = frame.ctx.device;
        if (!device.supportsRaytracing) return NULL;

        id<MTLBuffer> vbuf = (__bridge id<MTLBuffer>)vertex_buf_ptr;
        id<MTLBuffer> ibuf = index_buf_ptr ? (__bridge id<MTLBuffer>)index_buf_ptr : nil;
        MTLAttributeFormat mtlVertFmt = rhodium_to_rt_vertex_format(vertex_format);
        MTLIndexType mtlIdxType = (index_type == 1) ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;

#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;

                MTL4AccelerationStructureTriangleGeometryDescriptor *geom =
                    [[MTL4AccelerationStructureTriangleGeometryDescriptor alloc] init];
                NSUInteger vOff = (NSUInteger)MAX(vertex_offset, (int64_t)0);
                geom.vertexBuffer = MTL4BufferRangeMake(vbuf.gpuAddress + vOff, vbuf.length - vOff);
                geom.vertexFormat = mtlVertFmt;
                geom.vertexStride = (NSUInteger)vertex_stride;
                geom.triangleCount = (NSUInteger)triangle_count;
                geom.opaque = opaque ? YES : NO;
                if (ibuf) {
                    NSUInteger iOff = (NSUInteger)MAX(index_offset, (int64_t)0);
                    geom.indexBuffer = MTL4BufferRangeMake(ibuf.gpuAddress + iOff, ibuf.length - iOff);
                    geom.indexType = mtlIdxType;
                }

                MTL4PrimitiveAccelerationStructureDescriptor *desc =
                    [[MTL4PrimitiveAccelerationStructureDescriptor alloc] init];
                desc.geometryDescriptors = @[ geom ];
                desc.usage = MTLAccelerationStructureUsageNone;

                MTLAccelerationStructureSizes sizes = [device accelerationStructureSizesWithDescriptor:desc];
                if (sizes.accelerationStructureSize == 0) return NULL;

                id<MTLAccelerationStructure> blas = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
                if (!blas) return NULL;
                rhodium_residency_add(frame.ctx, blas);

                id<MTLBuffer> scratch = rhodium_frame_temp_buffer(frame, sizes.buildScratchBufferSize, MTLResourceStorageModePrivate);
                if (!scratch) {
                    rhodium_residency_remove(blas);
                    return NULL;
                }

                id<MTL4ComputeCommandEncoder> enc4 = [frame.cmdBuf4 computeCommandEncoder];
                if (!enc4) {
                    rhodium_residency_remove(blas);
                    return NULL;
                }
                [enc4 buildAccelerationStructure:blas
                                      descriptor:desc
                                   scratchBuffer:MTL4BufferRangeMake(scratch.gpuAddress, scratch.length)];
                [enc4 barrierAfterStages:MTLStageAccelerationStructure
                       beforeQueueStages:(MTLStageDispatch | MTLStageFragment | MTLStageAccelerationStructure)
                       visibilityOptions:MTL4VisibilityOptionDevice];
                [enc4 endEncoding];
                return (__bridge_retained void *)blas;
            }
        }
#endif

        MTLAccelerationStructureTriangleGeometryDescriptor *geom =
            [MTLAccelerationStructureTriangleGeometryDescriptor descriptor];
        geom.vertexBuffer = vbuf;
        geom.vertexBufferOffset = (NSUInteger)MAX(vertex_offset, (int64_t)0);
        geom.vertexFormat = mtlVertFmt;
        geom.vertexStride = (NSUInteger)vertex_stride;
        geom.triangleCount = (NSUInteger)triangle_count;
        geom.opaque = opaque ? YES : NO;
        if (ibuf) {
            geom.indexBuffer = ibuf;
            geom.indexBufferOffset = (NSUInteger)MAX(index_offset, (int64_t)0);
            geom.indexType = mtlIdxType;
        }

        MTLPrimitiveAccelerationStructureDescriptor *desc = [MTLPrimitiveAccelerationStructureDescriptor descriptor];
        desc.geometryDescriptors = @[ geom ];
        desc.usage = MTLAccelerationStructureUsageNone;

        MTLAccelerationStructureSizes sizes = [device accelerationStructureSizesWithDescriptor:desc];
        if (sizes.accelerationStructureSize == 0) return NULL;

        id<MTLAccelerationStructure> blas = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
        if (!blas) return NULL;

        id<MTLBuffer> scratch = rhodium_frame_temp_buffer(frame, sizes.buildScratchBufferSize, MTLResourceStorageModePrivate);
        if (!scratch) return NULL;

        id<MTLAccelerationStructureCommandEncoder> enc = [frame.cmdBuf accelerationStructureCommandEncoder];
        if (!enc) return NULL;
        [enc buildAccelerationStructure:blas descriptor:desc scratchBuffer:scratch scratchBufferOffset:0];
        [enc endEncoding];
        return (__bridge_retained void *)blas;
    }
}

void *rhodium_accel_build_tlas(
    void *frame_ptr,
    void *const *blas_handles,
    const float *transforms_12,
    const uint32_t *masks,
    const uint32_t *user_ids,
    int32_t instance_count
) {
    if (!frame_ptr || !blas_handles || instance_count <= 0) return NULL;
    @autoreleasepool {
        RhodiumFrameObj *frame = (__bridge RhodiumFrameObj *)frame_ptr;
        id<MTLDevice> device = frame.ctx.device;
        if (!device.supportsRaytracing) return NULL;

#if RHODIUM_HAS_METAL4_SDK
        if (frame.isMetal4) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_blit4(frame);
                frame.hasWorldWork = YES;

                NSUInteger descBytes = (NSUInteger)instance_count * sizeof(MTLIndirectAccelerationStructureInstanceDescriptor);
                id<MTLBuffer> instBuf = rhodium_frame_temp_buffer(frame, descBytes, MTLResourceStorageModeShared);
                if (!instBuf) return NULL;

                MTLIndirectAccelerationStructureInstanceDescriptor *dst =
                    (MTLIndirectAccelerationStructureInstanceDescriptor *)instBuf.contents;
                for (int32_t i = 0; i < instance_count; i++) {
                    id<MTLAccelerationStructure> blas = (__bridge id<MTLAccelerationStructure>)blas_handles[i];
                    memset(&dst[i], 0, sizeof(MTLIndirectAccelerationStructureInstanceDescriptor));
                    if (transforms_12) {
                        const float *m = transforms_12 + (size_t)i * 12u;
                        dst[i].transformationMatrix.columns[0] = MTLPackedFloat3Make(m[0], m[1], m[2]);
                        dst[i].transformationMatrix.columns[1] = MTLPackedFloat3Make(m[3], m[4], m[5]);
                        dst[i].transformationMatrix.columns[2] = MTLPackedFloat3Make(m[6], m[7], m[8]);
                        dst[i].transformationMatrix.columns[3] = MTLPackedFloat3Make(m[9], m[10], m[11]);
                    } else {
                        dst[i].transformationMatrix.columns[0] = MTLPackedFloat3Make(1.0f, 0.0f, 0.0f);
                        dst[i].transformationMatrix.columns[1] = MTLPackedFloat3Make(0.0f, 1.0f, 0.0f);
                        dst[i].transformationMatrix.columns[2] = MTLPackedFloat3Make(0.0f, 0.0f, 1.0f);
                        dst[i].transformationMatrix.columns[3] = MTLPackedFloat3Make(0.0f, 0.0f, 0.0f);
                    }
                    dst[i].options = MTLAccelerationStructureInstanceOptionNone;
                    dst[i].mask = masks ? masks[i] : 0xFFu;
                    dst[i].intersectionFunctionTableOffset = 0u;
                    dst[i].userID = user_ids ? user_ids[i] : (uint32_t)i;
                    dst[i].accelerationStructureID = blas ? blas.gpuResourceID : (MTLResourceID){0};
                }

                MTL4InstanceAccelerationStructureDescriptor *desc =
                    [[MTL4InstanceAccelerationStructureDescriptor alloc] init];
                desc.instanceDescriptorBuffer = MTL4BufferRangeMake(instBuf.gpuAddress, descBytes);
                desc.instanceDescriptorStride = sizeof(MTLIndirectAccelerationStructureInstanceDescriptor);
                desc.instanceCount = (NSUInteger)instance_count;
                desc.instanceDescriptorType = MTLAccelerationStructureInstanceDescriptorTypeIndirect;
                desc.usage = MTLAccelerationStructureUsagePreferFastBuild;

                MTLAccelerationStructureSizes sizes = [device accelerationStructureSizesWithDescriptor:desc];
                if (sizes.accelerationStructureSize == 0) return NULL;

                id<MTLAccelerationStructure> tlas = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
                if (!tlas) return NULL;
                rhodium_residency_add(frame.ctx, tlas);

                id<MTLBuffer> scratch = rhodium_frame_temp_buffer(frame, sizes.buildScratchBufferSize, MTLResourceStorageModePrivate);
                if (!scratch) {
                    rhodium_residency_remove(tlas);
                    return NULL;
                }

                id<MTL4ComputeCommandEncoder> enc4 = [frame.cmdBuf4 computeCommandEncoder];
                if (!enc4) {
                    rhodium_residency_remove(tlas);
                    return NULL;
                }
                [enc4 buildAccelerationStructure:tlas
                                      descriptor:desc
                                   scratchBuffer:MTL4BufferRangeMake(scratch.gpuAddress, scratch.length)];
                [enc4 barrierAfterStages:MTLStageAccelerationStructure
                       beforeQueueStages:(MTLStageDispatch | MTLStageFragment)
                       visibilityOptions:MTL4VisibilityOptionDevice];
                [enc4 endEncoding];
                return (__bridge_retained void *)tlas;
            }
        }
#endif

        NSMutableArray<id<MTLAccelerationStructure>> *blasArray =
            [NSMutableArray arrayWithCapacity:(NSUInteger)instance_count];
        NSUInteger descBytes = (NSUInteger)instance_count * sizeof(MTLAccelerationStructureUserIDInstanceDescriptor);
        id<MTLBuffer> instBuf = rhodium_frame_temp_buffer(frame, descBytes, MTLResourceStorageModeShared);
        if (!instBuf) return NULL;

        MTLAccelerationStructureUserIDInstanceDescriptor *dst =
            (MTLAccelerationStructureUserIDInstanceDescriptor *)instBuf.contents;
        for (int32_t i = 0; i < instance_count; i++) {
            id<MTLAccelerationStructure> blas = (__bridge id<MTLAccelerationStructure>)blas_handles[i];
            if (!blas) return NULL;
            [blasArray addObject:blas];
            memset(&dst[i], 0, sizeof(MTLAccelerationStructureUserIDInstanceDescriptor));
            if (transforms_12) {
                const float *m = transforms_12 + (size_t)i * 12u;
                dst[i].transformationMatrix.columns[0] = MTLPackedFloat3Make(m[0], m[1], m[2]);
                dst[i].transformationMatrix.columns[1] = MTLPackedFloat3Make(m[3], m[4], m[5]);
                dst[i].transformationMatrix.columns[2] = MTLPackedFloat3Make(m[6], m[7], m[8]);
                dst[i].transformationMatrix.columns[3] = MTLPackedFloat3Make(m[9], m[10], m[11]);
            } else {
                dst[i].transformationMatrix.columns[0] = MTLPackedFloat3Make(1.0f, 0.0f, 0.0f);
                dst[i].transformationMatrix.columns[1] = MTLPackedFloat3Make(0.0f, 1.0f, 0.0f);
                dst[i].transformationMatrix.columns[2] = MTLPackedFloat3Make(0.0f, 0.0f, 1.0f);
                dst[i].transformationMatrix.columns[3] = MTLPackedFloat3Make(0.0f, 0.0f, 0.0f);
            }
            dst[i].options = MTLAccelerationStructureInstanceOptionNone;
            dst[i].mask = masks ? masks[i] : 0xFFu;
            dst[i].intersectionFunctionTableOffset = 0u;
            dst[i].accelerationStructureIndex = (uint32_t)i;
            dst[i].userID = user_ids ? user_ids[i] : (uint32_t)i;
        }

        MTLInstanceAccelerationStructureDescriptor *desc = [MTLInstanceAccelerationStructureDescriptor descriptor];
        desc.instancedAccelerationStructures = blasArray;
        desc.instanceCount = (NSUInteger)instance_count;
        desc.instanceDescriptorBuffer = instBuf;
        desc.instanceDescriptorStride = sizeof(MTLAccelerationStructureUserIDInstanceDescriptor);
        desc.instanceDescriptorType = MTLAccelerationStructureInstanceDescriptorTypeUserID;
        desc.usage = MTLAccelerationStructureUsagePreferFastBuild;

        MTLAccelerationStructureSizes sizes = [device accelerationStructureSizesWithDescriptor:desc];
        if (sizes.accelerationStructureSize == 0) return NULL;

        id<MTLAccelerationStructure> tlas = [device newAccelerationStructureWithSize:sizes.accelerationStructureSize];
        if (!tlas) return NULL;

        id<MTLBuffer> scratch = rhodium_frame_temp_buffer(frame, sizes.buildScratchBufferSize, MTLResourceStorageModePrivate);
        if (!scratch) return NULL;

        id<MTLAccelerationStructureCommandEncoder> enc = [frame.cmdBuf accelerationStructureCommandEncoder];
        if (!enc) return NULL;
        [enc buildAccelerationStructure:tlas descriptor:desc scratchBuffer:scratch scratchBufferOffset:0];
        [enc endEncoding];
        return (__bridge_retained void *)tlas;
    }
}
