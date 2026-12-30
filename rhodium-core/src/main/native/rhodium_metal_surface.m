// Rhodium Core: CAMetalLayer Swapchain, ProMotion 120 Hz Timing & MetalFX / Metal4FX Upscaling (Objective-C ARC, Apache-2.0)
#import "rhodium_metal_internal.h"
#import <AppKit/AppKit.h>
#import <CoreGraphics/CoreGraphics.h>
#import <MetalFX/MetalFX.h>
#import <simd/simd.h>
#import <QuartzCore/CAMetalLayer.h>
#import <QuartzCore/CATransaction.h>
#import <dispatch/dispatch.h>

// Background drawable prefetch state (reduces vsync input latency by acquiring between frames).
static dispatch_queue_t g_prefetchQueue = nil;
static NSCondition *g_prefetchCond = nil;
static id<CAMetalDrawable> g_prefetchedDrawable = nil;
static BOOL g_prefetchInFlight = NO;

static void ensure_prefetch_init(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        g_prefetchQueue = dispatch_queue_create("dev.rhodium.drawablePrefetch", DISPATCH_QUEUE_SERIAL);
        g_prefetchCond = [[NSCondition alloc] init];
    });
}

void rhodium_layer_setup(void *ctx_ptr, void *ca_metal_layer) {
    if (!ctx_ptr || !ca_metal_layer) return;
    @autoreleasepool {
        CAMetalLayer *layer = (__bridge CAMetalLayer *)ca_metal_layer;
        layer.device = rhodium_ctx_mtl_device(ctx_ptr);
        layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
        layer.framebufferOnly = YES;
        layer.opaque = YES;
        layer.maximumDrawableCount = 3;
        layer.allowsNextDrawableTimeout = YES;
#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_ctx_is_metal4(ctx_ptr)) {
            if (@available(macOS 26.0, *)) {
                rhodium_ctx_register_layer_residency(ctx_ptr, layer.residencySet);
            }
        }
#endif
        ensure_prefetch_init();
    }
}

void rhodium_layer_configure(void *ca_metal_layer, int32_t width, int32_t height, bool vsync) {
    if (!ca_metal_layer) return;
    @autoreleasepool {
        ensure_prefetch_init();
        // Discard any stale prefetched drawable matching the old size.
        [g_prefetchCond lock];
        g_prefetchedDrawable = nil;
        [g_prefetchCond unlock];

        CAMetalLayer *layer = (__bridge CAMetalLayer *)ca_metal_layer;
        CGSize newSize = CGSizeMake(width > 0 ? width : 1, height > 0 ? height : 1);
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        layer.drawableSize = newSize;
        layer.displaySyncEnabled = vsync ? YES : NO;
        [CATransaction commit];
    }
}

void rhodium_layer_display_timing(double *out3) {
    if (!out3) return;
    @autoreleasepool {
        double minInterval = 1.0 / 60.0;
        double maxInterval = 1.0 / 60.0;
        double granularity = 0.0;
        NSScreen *screen = [NSScreen mainScreen];
        if (screen) {
            NSInteger maxFps = screen.maximumFramesPerSecond;
            if (maxFps > 0) {
                minInterval = 1.0 / (double)maxFps;
            }
            if (@available(macOS 12.0, *)) {
                if (screen.minimumRefreshInterval > 0.0) {
                    minInterval = screen.minimumRefreshInterval;
                }
                if (screen.maximumRefreshInterval > 0.0) {
                    maxInterval = screen.maximumRefreshInterval;
                }
                granularity = screen.displayUpdateGranularity;
            }
        }
        out3[0] = minInterval;
        out3[1] = maxInterval;
        out3[2] = granularity;
    }
}

void rhodium_layer_prefetch_drawable(void *ca_metal_layer, int32_t timeout_ms) {
    if (!ca_metal_layer) return;
    @autoreleasepool {
        ensure_prefetch_init();
        CAMetalLayer *layer = (__bridge CAMetalLayer *)ca_metal_layer;
        [g_prefetchCond lock];
        if (g_prefetchedDrawable != nil || g_prefetchInFlight) {
            [g_prefetchCond unlock];
            return;
        }
        g_prefetchInFlight = YES;
        [g_prefetchCond unlock];

        dispatch_async(g_prefetchQueue, ^{
            @autoreleasepool {
                id<CAMetalDrawable> drawable = [layer nextDrawable];
                [g_prefetchCond lock];
                g_prefetchedDrawable = drawable;
                g_prefetchInFlight = NO;
                [g_prefetchCond broadcast];
                [g_prefetchCond unlock];
            }
        });
    }
}

void *rhodium_layer_next_drawable(void *ca_metal_layer, int32_t timeout_ms) {
    if (!ca_metal_layer) return NULL;
    @autoreleasepool {
        ensure_prefetch_init();
        [g_prefetchCond lock];
        if (g_prefetchedDrawable != nil) {
            id<CAMetalDrawable> d = g_prefetchedDrawable;
            g_prefetchedDrawable = nil;
            [g_prefetchCond unlock];
            return (__bridge_retained void *)d;
        }
        if (g_prefetchInFlight && timeout_ms > 0) {
            NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:(double)timeout_ms / 1000.0];
            while (g_prefetchInFlight && g_prefetchedDrawable == nil) {
                if (![g_prefetchCond waitUntilDate:deadline]) break;
            }
            if (g_prefetchedDrawable != nil) {
                id<CAMetalDrawable> d = g_prefetchedDrawable;
                g_prefetchedDrawable = nil;
                [g_prefetchCond unlock];
                return (__bridge_retained void *)d;
            }
        }
        BOOL inFlight = g_prefetchInFlight;
        [g_prefetchCond unlock];

        if (inFlight && timeout_ms == 0) {
            return NULL;
        }
        CAMetalLayer *layer = (__bridge CAMetalLayer *)ca_metal_layer;
        id<CAMetalDrawable> drawable = [layer nextDrawable];
        if (!drawable) return NULL;
        return (__bridge_retained void *)drawable;
    }
}

void rhodium_present_blit(void *frame_ptr, void *drawable_ptr, void *src_tex_ptr, int32_t width, int32_t height, double min_duration) {
    if (!frame_ptr || !drawable_ptr || !src_tex_ptr) return;
    @autoreleasepool {
        id<CAMetalDrawable> drawable = (__bridge id<CAMetalDrawable>)drawable_ptr;
        id<MTLTexture> srcTex = (__bridge id<MTLTexture>)src_tex_ptr;
        id<MTLTexture> dstTex = drawable.texture;

        id<MTLRenderPipelineState> pso = rhodium_get_utility_pso(frame_ptr, 0, dstTex.pixelFormat, MTLPixelFormatInvalid);
        double vpW = dstTex.width > 0 ? (double)dstTex.width : (double)width;
        double vpH = dstTex.height > 0 ? (double)dstTex.height : (double)height;
        MTLViewport vp = { 0.0, 0.0, vpW, vpH, 0.0, 1.0 };

#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_frame_is_metal4(frame_ptr)) {
            if (@available(macOS 26.0, *)) {
                // Defer present blit into a dedicated lightweight MTL4CommandBuffer committed AFTER
                // worldCb4 so waitForDrawable NEVER blocks shadow/terrain/composite GPU work!
                rhodium_frame_schedule_present(frame_ptr, drawable, srcTex, width, height, min_duration);
                return;
            }
        }
#endif

        id<MTLCommandBuffer> cmdBuf = rhodium_frame_mtl_cmdbuf(frame_ptr);
        MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
        rpd.colorAttachments[0].texture = dstTex;
        rpd.colorAttachments[0].loadAction = MTLLoadActionDontCare;
        rpd.colorAttachments[0].storeAction = MTLStoreActionStore;

        if (pso) {
            id<MTLRenderCommandEncoder> enc = [cmdBuf renderCommandEncoderWithDescriptor:rpd];
            [enc setViewport:vp];
            [enc setRenderPipelineState:pso];
            [enc setFragmentTexture:srcTex atIndex:0];
            [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
            [enc endEncoding];
        }

        if (min_duration > 0.0) {
            [cmdBuf presentDrawable:drawable afterMinimumDuration:min_duration];
        } else {
            [cmdBuf presentDrawable:drawable];
        }
    }
}

// ---- MetalFX & Metal4FX Spatial / Temporal / Frame Generation ----

void *rhodium_mfx_spatial_create(
    void *ctx_ptr,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t in_fmt,
    int32_t out_fmt,
    int32_t color_mode
) {
    if (!ctx_ptr || NSClassFromString(@"MTLFXSpatialScalerDescriptor") == nil) return NULL;
    @autoreleasepool {
        id<MTLDevice> device = rhodium_ctx_mtl_device(ctx_ptr);
        MTLFXSpatialScalerDescriptor *desc = [[MTLFXSpatialScalerDescriptor alloc] init];
        desc.inputWidth = (NSUInteger)in_w;
        desc.inputHeight = (NSUInteger)in_h;
        desc.outputWidth = (NSUInteger)out_w;
        desc.outputHeight = (NSUInteger)out_h;
        desc.colorTextureFormat = rhodium_to_mtl_format(in_fmt);
        desc.outputTextureFormat = rhodium_to_mtl_format(out_fmt);
        if (color_mode == 1) {
            desc.colorProcessingMode = MTLFXSpatialScalerColorProcessingModeLinear;
        } else if (color_mode == 2) {
            desc.colorProcessingMode = MTLFXSpatialScalerColorProcessingModeHDR;
        } else {
            desc.colorProcessingMode = MTLFXSpatialScalerColorProcessingModePerceptual;
        }
#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_ctx_is_metal4(ctx_ptr)) {
            if (@available(macOS 26.0, *)) {
                if (![MTLFXSpatialScalerDescriptor supportsMetal4FX:device]) return NULL;
                id<MTL4FXSpatialScaler> scaler4 = [desc newSpatialScalerWithDevice:device
                                                                          compiler:rhodium_ctx_mtl4_utility_compiler(ctx_ptr)];
                if (!scaler4) return NULL;
                return (__bridge_retained void *)scaler4;
            }
        }
#endif
        if (![MTLFXSpatialScalerDescriptor supportsDevice:device]) return NULL;
        id<MTLFXSpatialScaler> scaler = [desc newSpatialScalerWithDevice:device];
        if (!scaler) return NULL;
        return (__bridge_retained void *)scaler;
    }
}

bool rhodium_mfx_spatial_encode(void *frame_ptr, void *scaler_ptr, void *in_tex_ptr, void *out_tex_ptr) {
    if (!frame_ptr || !scaler_ptr || !in_tex_ptr || !out_tex_ptr) return false;
    @autoreleasepool {
        id<MTLFXSpatialScalerBase> scaler = (__bridge id<MTLFXSpatialScalerBase>)scaler_ptr;
        id<MTLTexture> inTex = (__bridge id<MTLTexture>)in_tex_ptr;
        id<MTLTexture> outTex = (__bridge id<MTLTexture>)out_tex_ptr;

        if ((inTex.usage & scaler.colorTextureUsage) != scaler.colorTextureUsage) return false;
        if ((outTex.usage & scaler.outputTextureUsage) != scaler.outputTextureUsage) return false;

        scaler.colorTexture = inTex;
        scaler.outputTexture = outTex;
        scaler.inputContentWidth = inTex.width;
        scaler.inputContentHeight = inTex.height;
#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_frame_is_metal4(frame_ptr)) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_for_mfx(frame_ptr);
                [(id<MTL4FXSpatialScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl4_cmdbuf(frame_ptr)];
                rhodium_frame_mark_post_mfx_barrier(frame_ptr);
                return true;
            }
        }
#endif
        [(id<MTLFXSpatialScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl_cmdbuf(frame_ptr)];
        return true;
    }
}

void *rhodium_mfx_temporal_create(
    void *ctx_ptr,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t color_fmt,
    int32_t depth_fmt,
    int32_t motion_fmt,
    int32_t reactive_fmt,
    int32_t out_fmt
) {
    if (!ctx_ptr || NSClassFromString(@"MTLFXTemporalScalerDescriptor") == nil) return NULL;
    @autoreleasepool {
        id<MTLDevice> device = rhodium_ctx_mtl_device(ctx_ptr);
        MTLFXTemporalScalerDescriptor *desc = [[MTLFXTemporalScalerDescriptor alloc] init];
        desc.inputWidth = (NSUInteger)in_w;
        desc.inputHeight = (NSUInteger)in_h;
        desc.outputWidth = (NSUInteger)out_w;
        desc.outputHeight = (NSUInteger)out_h;
        desc.colorTextureFormat = rhodium_to_mtl_format(color_fmt);
        desc.depthTextureFormat = rhodium_to_mtl_format(depth_fmt);
        desc.motionTextureFormat = rhodium_to_mtl_format(motion_fmt);
        desc.outputTextureFormat = rhodium_to_mtl_format(out_fmt);
        desc.autoExposureEnabled = NO;
        desc.inputContentPropertiesEnabled = NO;
        desc.requiresSynchronousInitialization = NO;
        if (reactive_fmt != RHODIUM_FMT_INVALID) {
            if (@available(macOS 14.4, *)) {
                MTLPixelFormat rFmt = rhodium_to_mtl_format(reactive_fmt);
                if (rFmt != MTLPixelFormatInvalid) {
                    desc.reactiveMaskTextureEnabled = YES;
                    desc.reactiveMaskTextureFormat = rFmt;
                }
            }
        }
#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_ctx_is_metal4(ctx_ptr)) {
            if (@available(macOS 26.0, *)) {
                if (![MTLFXTemporalScalerDescriptor supportsMetal4FX:device]) return NULL;
                id<MTL4FXTemporalScaler> scaler4 = [desc newTemporalScalerWithDevice:device
                                                                            compiler:rhodium_ctx_mtl4_utility_compiler(ctx_ptr)];
                if (!scaler4) return NULL;
                return (__bridge_retained void *)scaler4;
            }
        }
#endif
        if (![MTLFXTemporalScalerDescriptor supportsDevice:device]) return NULL;
        id<MTLFXTemporalScaler> scaler = [desc newTemporalScalerWithDevice:device];
        if (!scaler) return NULL;
        return (__bridge_retained void *)scaler;
    }
}

bool rhodium_mfx_temporal_encode(
    void *frame_ptr,
    void *scaler_ptr,
    void *color_tex_ptr,
    void *depth_tex_ptr,
    void *motion_tex_ptr,
    void *reactive_tex_ptr,
    void *out_tex_ptr,
    float jitter_x,
    float jitter_y,
    bool depth_reversed,
    bool reset
) {
    if (!frame_ptr || !scaler_ptr || !color_tex_ptr || !depth_tex_ptr || !motion_tex_ptr || !out_tex_ptr) return false;
    @autoreleasepool {
        id<MTLFXTemporalScalerBase> scaler = (__bridge id<MTLFXTemporalScalerBase>)scaler_ptr;
        id<MTLTexture> colorTex = (__bridge id<MTLTexture>)color_tex_ptr;
        id<MTLTexture> depthTex = (__bridge id<MTLTexture>)depth_tex_ptr;
        id<MTLTexture> motionTex = (__bridge id<MTLTexture>)motion_tex_ptr;
        id<MTLTexture> outTex = (__bridge id<MTLTexture>)out_tex_ptr;

        if ((colorTex.usage & scaler.colorTextureUsage) != scaler.colorTextureUsage) return false;
        if ((depthTex.usage & scaler.depthTextureUsage) != scaler.depthTextureUsage) return false;
        if ((motionTex.usage & scaler.motionTextureUsage) != scaler.motionTextureUsage) return false;
        if ((outTex.usage & scaler.outputTextureUsage) != scaler.outputTextureUsage) return false;

        if (reactive_tex_ptr != NULL) {
            if (@available(macOS 14.4, *)) {
                id<MTLTexture> reactiveTex = (__bridge id<MTLTexture>)reactive_tex_ptr;
                MTLTextureUsage reqReactive = 0;
#if defined(__MAC_27_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_27_0
                if (@available(macOS 27.0, *)) {
                    reqReactive = scaler.reactiveMaskTextureUsage;
                } else
#endif
                {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
                    reqReactive = scaler.reactiveTextureUsage;
#pragma clang diagnostic pop
                }
                if ((reactiveTex.usage & reqReactive) != reqReactive) return false;
                scaler.reactiveMaskTexture = reactiveTex;
            }
        } else if (@available(macOS 14.4, *)) {
            scaler.reactiveMaskTexture = nil;
        }

        scaler.colorTexture = colorTex;
        scaler.depthTexture = depthTex;
        scaler.motionTexture = motionTex;
        scaler.outputTexture = outTex;
        scaler.inputContentWidth = colorTex.width;
        scaler.inputContentHeight = colorTex.height;
        scaler.jitterOffsetX = jitter_x;
        scaler.jitterOffsetY = jitter_y;
        scaler.motionVectorScaleX = 1.0f;
        scaler.motionVectorScaleY = 1.0f;
        scaler.depthReversed = depth_reversed ? YES : NO;
        scaler.reset = reset ? YES : NO;
#if RHODIUM_HAS_METAL4_SDK
        if (rhodium_frame_is_metal4(frame_ptr)) {
            if (@available(macOS 26.0, *)) {
                rhodium_frame_flush_for_mfx(frame_ptr);
                [(id<MTL4FXTemporalScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl4_cmdbuf(frame_ptr)];
                rhodium_frame_mark_post_mfx_barrier(frame_ptr);
                return true;
            }
        }
#endif
        [(id<MTLFXTemporalScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl_cmdbuf(frame_ptr)];
        return true;
    }
}

void *rhodium_mfx_framegen_create(
    void *ctx_ptr,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t color_fmt,
    int32_t depth_fmt,
    int32_t motion_fmt,
    int32_t out_fmt,
    int32_t ui_fmt
) {
    if (!ctx_ptr) return NULL;
    @autoreleasepool {
        if (@available(macOS 26.0, *)) {
            if (NSClassFromString(@"MTLFXFrameInterpolatorDescriptor") == nil) return NULL;
            id<MTLDevice> device = rhodium_ctx_mtl_device(ctx_ptr);

            MTLFXFrameInterpolatorDescriptor *desc = [[MTLFXFrameInterpolatorDescriptor alloc] init];
            desc.inputWidth = (NSUInteger)in_w;
            desc.inputHeight = (NSUInteger)in_h;
            desc.outputWidth = (NSUInteger)out_w;
            desc.outputHeight = (NSUInteger)out_h;
            desc.colorTextureFormat = rhodium_to_mtl_format(color_fmt);
            desc.outputTextureFormat = rhodium_to_mtl_format(out_fmt);
            desc.depthTextureFormat = rhodium_to_mtl_format(depth_fmt);
            desc.motionTextureFormat = rhodium_to_mtl_format(motion_fmt);
            desc.uiTextureFormat = (ui_fmt != RHODIUM_FMT_INVALID)
                ? rhodium_to_mtl_format(ui_fmt)
                : MTLPixelFormatInvalid;
#if defined(__MAC_27_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_27_0
            if (@available(macOS 27.0, *)) {
                desc.requiresPrevColorTexture = YES;
            }
#endif
#if RHODIUM_HAS_METAL4_SDK
            if (rhodium_ctx_is_metal4(ctx_ptr)) {
                if (![MTLFXFrameInterpolatorDescriptor supportsMetal4FX:device]) return NULL;
                id<MTL4FXFrameInterpolator> fg4 = [desc newFrameInterpolatorWithDevice:device
                                                                              compiler:rhodium_ctx_mtl4_utility_compiler(ctx_ptr)];
                if (!fg4) return NULL;
                return (__bridge_retained void *)fg4;
            }
#endif
            if (![MTLFXFrameInterpolatorDescriptor supportsDevice:device]) return NULL;
            id<MTLFXFrameInterpolator> fg = [desc newFrameInterpolatorWithDevice:device];
            if (!fg) return NULL;
            return (__bridge_retained void *)fg;
        }
        return NULL;
    }
}

bool rhodium_mfx_framegen_encode(
    void *frame_ptr,
    void *fg_ptr,
    void *color_tex_ptr,
    void *prev_color_tex_ptr,
    void *depth_tex_ptr,
    void *motion_tex_ptr,
    void *out_tex_ptr,
    void *ui_tex_ptr,
    bool ui_composited,
    float delta_time,
    float near_plane,
    float far_plane,
    float fov_deg,
    float aspect,
    bool depth_reversed,
    bool reset
) {
    if (!frame_ptr || !fg_ptr || !color_tex_ptr || !prev_color_tex_ptr || !depth_tex_ptr || !motion_tex_ptr || !out_tex_ptr) {
        return false;
    }
    @autoreleasepool {
        if (@available(macOS 26.0, *)) {
            id<MTLFXFrameInterpolatorBase> fg = (__bridge id<MTLFXFrameInterpolatorBase>)fg_ptr;
            id<MTLTexture> colorTex = (__bridge id<MTLTexture>)color_tex_ptr;
            id<MTLTexture> prevColorTex = (__bridge id<MTLTexture>)prev_color_tex_ptr;
            id<MTLTexture> depthTex = (__bridge id<MTLTexture>)depth_tex_ptr;
            id<MTLTexture> motionTex = (__bridge id<MTLTexture>)motion_tex_ptr;
            id<MTLTexture> outTex = (__bridge id<MTLTexture>)out_tex_ptr;

            if ((colorTex.usage & fg.colorTextureUsage) != fg.colorTextureUsage) return false;
            if ((prevColorTex.usage & fg.colorTextureUsage) != fg.colorTextureUsage) return false;
            if ((depthTex.usage & fg.depthTextureUsage) != fg.depthTextureUsage) return false;
            if ((motionTex.usage & fg.motionTextureUsage) != fg.motionTextureUsage) return false;
            if ((outTex.usage & fg.outputTextureUsage) != fg.outputTextureUsage) return false;

            if (ui_tex_ptr != NULL && fg.uiTextureFormat != MTLPixelFormatInvalid) {
                id<MTLTexture> uiTex = (__bridge id<MTLTexture>)ui_tex_ptr;
                if ((uiTex.usage & fg.uiTextureUsage) != fg.uiTextureUsage) return false;
                fg.uiTexture = uiTex;
                fg.uiTextureComposited = ui_composited ? YES : NO;
            } else {
                fg.uiTexture = nil;
                fg.uiTextureComposited = NO;
            }

            fg.colorTexture = colorTex;
            fg.prevColorTexture = prevColorTex;
            fg.depthTexture = depthTex;
            fg.motionTexture = motionTex;
            fg.outputTexture = outTex;
            fg.motionVectorScaleX = 1.0f;
            fg.motionVectorScaleY = 1.0f;
            fg.jitterOffsetX = 0.0f;
            fg.jitterOffsetY = 0.0f;
            fg.deltaTime = delta_time > 1e-4f ? delta_time : (1.0f / 60.0f);
            fg.nearPlane = near_plane > 1e-4f ? near_plane : 0.05f;
            fg.farPlane = far_plane > 1e-4f ? far_plane : 256.0f;
            fg.fieldOfView = (fov_deg > 1.0f && fov_deg < 179.0f) ? fov_deg : 70.0f;
            fg.aspectRatio = aspect > 0.1f ? aspect : ((float)outTex.width / (float)(outTex.height > 0 ? outTex.height : 1));
            fg.depthReversed = depth_reversed ? YES : NO;
            fg.shouldResetHistory = reset ? YES : NO;
#if RHODIUM_HAS_METAL4_SDK
            if (rhodium_frame_is_metal4(frame_ptr)) {
                rhodium_frame_flush_for_mfx(frame_ptr);
                [(id<MTL4FXFrameInterpolator>)fg encodeToCommandBuffer:rhodium_frame_mtl4_cmdbuf(frame_ptr)];
                rhodium_frame_mark_post_mfx_barrier(frame_ptr);
                return true;
            }
#endif
            [(id<MTLFXFrameInterpolator>)fg encodeToCommandBuffer:rhodium_frame_mtl_cmdbuf(frame_ptr)];
            return true;
        }
        return false;
    }
}

void *rhodium_mfx_denoised_create(
    void *ctx_ptr,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t color_fmt,
    int32_t depth_fmt,
    int32_t motion_fmt,
    int32_t diffuse_albedo_fmt,
    int32_t specular_albedo_fmt,
    int32_t normal_fmt,
    int32_t roughness_fmt,
    int32_t specular_hit_dist_fmt,
    int32_t reactive_fmt,
    int32_t out_fmt
) {
    if (!ctx_ptr) return NULL;
    @autoreleasepool {
        if (@available(macOS 26.0, *)) {
            if (NSClassFromString(@"MTLFXTemporalDenoisedScalerDescriptor") == nil) return NULL;
            id<MTLDevice> device = rhodium_ctx_mtl_device(ctx_ptr);

            MTLFXTemporalDenoisedScalerDescriptor *desc = [[MTLFXTemporalDenoisedScalerDescriptor alloc] init];
            desc.inputWidth = (NSUInteger)in_w;
            desc.inputHeight = (NSUInteger)in_h;
            desc.outputWidth = (NSUInteger)out_w;
            desc.outputHeight = (NSUInteger)out_h;
            desc.colorTextureFormat = rhodium_to_mtl_format(color_fmt);
            desc.depthTextureFormat = rhodium_to_mtl_format(depth_fmt);
            desc.motionTextureFormat = rhodium_to_mtl_format(motion_fmt);
            desc.diffuseAlbedoTextureFormat = rhodium_to_mtl_format(diffuse_albedo_fmt);
            desc.specularAlbedoTextureFormat = rhodium_to_mtl_format(specular_albedo_fmt);
            desc.normalTextureFormat = rhodium_to_mtl_format(normal_fmt);
            desc.roughnessTextureFormat = rhodium_to_mtl_format(roughness_fmt);
            desc.outputTextureFormat = rhodium_to_mtl_format(out_fmt);
            desc.autoExposureEnabled = NO;
            desc.requiresSynchronousInitialization = YES;

            if (specular_hit_dist_fmt != RHODIUM_FMT_INVALID) {
                desc.specularHitDistanceTextureEnabled = YES;
                desc.specularHitDistanceTextureFormat = rhodium_to_mtl_format(specular_hit_dist_fmt);
            }
            if (reactive_fmt != RHODIUM_FMT_INVALID) {
                desc.reactiveMaskTextureEnabled = YES;
                desc.reactiveMaskTextureFormat = rhodium_to_mtl_format(reactive_fmt);
            }

#if RHODIUM_HAS_METAL4_SDK
            if (rhodium_ctx_is_metal4(ctx_ptr)) {
                if (![MTLFXTemporalDenoisedScalerDescriptor supportsMetal4FX:device]) return NULL;
                id<MTL4FXTemporalDenoisedScaler> s4 = [desc newTemporalDenoisedScalerWithDevice:device
                                                                                       compiler:rhodium_ctx_mtl4_utility_compiler(ctx_ptr)];
                if (!s4) return NULL;
                return (__bridge_retained void *)s4;
            }
#endif
            if (![MTLFXTemporalDenoisedScalerDescriptor supportsDevice:device]) return NULL;
            id<MTLFXTemporalDenoisedScaler> s3 = [desc newTemporalDenoisedScalerWithDevice:device];
            if (!s3) return NULL;
            return (__bridge_retained void *)s3;
        }
        return NULL;
    }
}

static inline simd_float4x4 rhodium_load_mat4(const float *m) {
    if (!m) return matrix_identity_float4x4;
    return (simd_float4x4){{
        simd_make_float4(m[0],  m[1],  m[2],  m[3]),
        simd_make_float4(m[4],  m[5],  m[6],  m[7]),
        simd_make_float4(m[8],  m[9],  m[10], m[11]),
        simd_make_float4(m[12], m[13], m[14], m[15])
    }};
}

bool rhodium_mfx_denoised_encode(
    void *frame_ptr,
    void *scaler_ptr,
    void *color_tex_ptr,
    void *depth_tex_ptr,
    void *motion_tex_ptr,
    void *diffuse_albedo_tex_ptr,
    void *specular_albedo_tex_ptr,
    void *normal_tex_ptr,
    void *roughness_tex_ptr,
    void *specular_hit_dist_tex_ptr,
    void *reactive_tex_ptr,
    void *out_tex_ptr,
    const float *world_to_view_16,
    const float *view_to_clip_16,
    float jitter_x,
    float jitter_y,
    bool depth_reversed,
    bool reset
) {
    if (!frame_ptr || !scaler_ptr || !color_tex_ptr || !depth_tex_ptr || !motion_tex_ptr
        || !diffuse_albedo_tex_ptr || !specular_albedo_tex_ptr || !normal_tex_ptr
        || !roughness_tex_ptr || !out_tex_ptr) {
        return false;
    }
    @autoreleasepool {
        if (@available(macOS 26.0, *)) {
            id<MTLFXTemporalDenoisedScalerBase> scaler = (__bridge id<MTLFXTemporalDenoisedScalerBase>)scaler_ptr;
            id<MTLTexture> colorTex = (__bridge id<MTLTexture>)color_tex_ptr;
            id<MTLTexture> depthTex = (__bridge id<MTLTexture>)depth_tex_ptr;
            id<MTLTexture> motionTex = (__bridge id<MTLTexture>)motion_tex_ptr;
            id<MTLTexture> diffTex = (__bridge id<MTLTexture>)diffuse_albedo_tex_ptr;
            id<MTLTexture> specTex = (__bridge id<MTLTexture>)specular_albedo_tex_ptr;
            id<MTLTexture> normTex = (__bridge id<MTLTexture>)normal_tex_ptr;
            id<MTLTexture> roughTex = (__bridge id<MTLTexture>)roughness_tex_ptr;
            id<MTLTexture> outTex = (__bridge id<MTLTexture>)out_tex_ptr;

            if ((colorTex.usage & scaler.colorTextureUsage) != scaler.colorTextureUsage) return false;
            if ((depthTex.usage & scaler.depthTextureUsage) != scaler.depthTextureUsage) return false;
            if ((motionTex.usage & scaler.motionTextureUsage) != scaler.motionTextureUsage) return false;
            if ((diffTex.usage & scaler.diffuseAlbedoTextureUsage) != scaler.diffuseAlbedoTextureUsage) return false;
            if ((specTex.usage & scaler.specularAlbedoTextureUsage) != scaler.specularAlbedoTextureUsage) return false;
            if ((normTex.usage & scaler.normalTextureUsage) != scaler.normalTextureUsage) return false;
            if ((roughTex.usage & scaler.roughnessTextureUsage) != scaler.roughnessTextureUsage) return false;
            if ((outTex.usage & scaler.outputTextureUsage) != scaler.outputTextureUsage) return false;

            if (specular_hit_dist_tex_ptr != NULL && scaler.specularHitDistanceTextureFormat != MTLPixelFormatInvalid) {
                id<MTLTexture> hitTex = (__bridge id<MTLTexture>)specular_hit_dist_tex_ptr;
                if ((hitTex.usage & scaler.specularHitDistanceTextureUsage) != scaler.specularHitDistanceTextureUsage) return false;
                scaler.specularHitDistanceTexture = hitTex;
            } else {
                scaler.specularHitDistanceTexture = nil;
            }

            if (reactive_tex_ptr != NULL && scaler.reactiveMaskTextureFormat != MTLPixelFormatInvalid) {
                id<MTLTexture> reactTex = (__bridge id<MTLTexture>)reactive_tex_ptr;
                MTLTextureUsage reqReact = 0;
#if defined(__MAC_27_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_27_0
                if (@available(macOS 27.0, *)) {
                    reqReact = scaler.reactiveMaskTextureUsage;
                } else
#endif
                {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
                    reqReact = scaler.reactiveTextureUsage;
#pragma clang diagnostic pop
                }
                if ((reactTex.usage & reqReact) != reqReact) return false;
                scaler.reactiveMaskTexture = reactTex;
            } else {
                scaler.reactiveMaskTexture = nil;
            }

            scaler.colorTexture = colorTex;
            scaler.depthTexture = depthTex;
            scaler.motionTexture = motionTex;
            scaler.diffuseAlbedoTexture = diffTex;
            scaler.specularAlbedoTexture = specTex;
            scaler.normalTexture = normTex;
            scaler.roughnessTexture = roughTex;
            scaler.outputTexture = outTex;
            scaler.preExposure = 1.0f;
            scaler.jitterOffsetX = jitter_x;
            scaler.jitterOffsetY = jitter_y;
            scaler.motionVectorScaleX = 1.0f;
            scaler.motionVectorScaleY = 1.0f;
            scaler.depthReversed = depth_reversed ? YES : NO;
            scaler.shouldResetHistory = reset ? YES : NO;
            scaler.worldToViewMatrix = rhodium_load_mat4(world_to_view_16);
            scaler.viewToClipMatrix = rhodium_load_mat4(view_to_clip_16);

#if RHODIUM_HAS_METAL4_SDK
            if (rhodium_frame_is_metal4(frame_ptr)) {
                rhodium_frame_flush_for_mfx(frame_ptr);
                [(id<MTL4FXTemporalDenoisedScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl4_cmdbuf(frame_ptr)];
                rhodium_frame_mark_post_mfx_barrier(frame_ptr);
                return true;
            }
#endif
            [(id<MTLFXTemporalDenoisedScaler>)scaler encodeToCommandBuffer:rhodium_frame_mtl_cmdbuf(frame_ptr)];
            return true;
        }
        return false;
    }
}
