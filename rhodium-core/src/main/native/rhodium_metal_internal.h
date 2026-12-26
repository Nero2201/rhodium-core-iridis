// Rhodium Core: Internal shared declarations between native Metal bridge translation units (Apache-2.0)
#ifndef RHODIUM_METAL_INTERNAL_H
#define RHODIUM_METAL_INTERNAL_H

#import "rhodium_metal.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>

#if defined(__MAC_26_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_26_0
#define RHODIUM_HAS_METAL4_SDK 1
#else
#define RHODIUM_HAS_METAL4_SDK 0
#endif

MTLPixelFormat rhodium_to_mtl_format(int32_t fmt);
id<MTLDevice> rhodium_ctx_mtl_device(void *ctx_ptr);
bool rhodium_ctx_is_metal4(void *ctx_ptr);
id<MTLCommandBuffer> rhodium_frame_mtl_cmdbuf(void *frame_ptr);
bool rhodium_frame_is_metal4(void *frame_ptr);
id<MTLRenderPipelineState> rhodium_get_utility_pso(void *frame_ptr, int32_t kind, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt);

#if RHODIUM_HAS_METAL4_SDK
API_AVAILABLE(macos(26.0)) id<MTL4CommandQueue> rhodium_ctx_mtl4_queue(void *ctx_ptr);
API_AVAILABLE(macos(26.0)) id<MTL4Compiler> rhodium_ctx_mtl4_compiler(void *ctx_ptr);
API_AVAILABLE(macos(26.0)) id<MTL4Compiler> rhodium_ctx_mtl4_utility_compiler(void *ctx_ptr);
API_AVAILABLE(macos(26.0)) void rhodium_ctx_register_layer_residency(void *ctx_ptr, id<MTLResidencySet> rset);
API_AVAILABLE(macos(26.0)) id<MTL4CommandBuffer> rhodium_frame_mtl4_cmdbuf(void *frame_ptr);
API_AVAILABLE(macos(26.0)) id<MTL4ArgumentTable> rhodium_frame_mtl4_frag_table(void *frame_ptr);
API_AVAILABLE(macos(26.0)) void rhodium_frame_schedule_present(void *frame_ptr, id<MTLDrawable> drawable, id<MTLTexture> src_tex, int32_t width, int32_t height, double min_duration);
API_AVAILABLE(macos(26.0)) void rhodium_frame_flush_for_mfx(void *frame_ptr);
API_AVAILABLE(macos(26.0)) void rhodium_frame_mark_post_mfx_barrier(void *frame_ptr);
#endif

#endif // RHODIUM_METAL_INTERNAL_H
