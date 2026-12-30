// Rhodium Core: Native Apple Metal & MetalFX C ABI header (Apache-2.0)
#ifndef RHODIUM_METAL_H
#define RHODIUM_METAL_H

#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

// ---- Pixel format enum (shared between Java MetalConst and Objective-C) ----
enum RhodiumPixelFormat {
    RHODIUM_FMT_INVALID = 0,
    RHODIUM_FMT_RGBA8_UNORM = 1,
    RHODIUM_FMT_RGBA8_SRGB = 2,
    RHODIUM_FMT_BGRA8_UNORM = 3,
    RHODIUM_FMT_BGRA8_SRGB = 4,
    RHODIUM_FMT_R8_UNORM = 5,
    RHODIUM_FMT_RG8_UNORM = 6,
    RHODIUM_FMT_R16_FLOAT = 7,
    RHODIUM_FMT_RG16_FLOAT = 8,
    RHODIUM_FMT_RGBA16_FLOAT = 9,
    RHODIUM_FMT_R32_FLOAT = 10,
    RHODIUM_FMT_RG32_FLOAT = 11,
    RHODIUM_FMT_RGBA32_FLOAT = 12,
    RHODIUM_FMT_RG11B10_FLOAT = 13,
    RHODIUM_FMT_RGB10A2_UNORM = 14,
    RHODIUM_FMT_R32_UINT = 15,
    RHODIUM_FMT_R32_SINT = 16,
    RHODIUM_FMT_RGBA32_UINT = 17,
    RHODIUM_FMT_R16_UNORM = 18,
    RHODIUM_FMT_RG16_UNORM = 19,
    RHODIUM_FMT_RGBA16_UNORM = 20,
    RHODIUM_FMT_R8_SNORM = 21,
    RHODIUM_FMT_RGBA8_SNORM = 22,
    RHODIUM_FMT_R16_SNORM = 23,
    RHODIUM_FMT_RGBA16_SNORM = 24,
    RHODIUM_FMT_DEPTH32_FLOAT = 25,
    RHODIUM_FMT_DEPTH32_STENCIL8 = 26,
    RHODIUM_FMT_DEPTH24_STENCIL8 = 27,
    RHODIUM_FMT_DEPTH16_UNORM = 28,
    RHODIUM_FMT_R8_UINT = 29,
    RHODIUM_FMT_RG8_SNORM = 30,
    RHODIUM_FMT_RGB9E5_FLOAT = 31,
    RHODIUM_FMT_R8_SINT = 32,
    RHODIUM_FMT_RG8_UINT = 33,
    RHODIUM_FMT_RG8_SINT = 34,
    RHODIUM_FMT_RGBA8_UINT = 35,
    RHODIUM_FMT_RGBA8_SINT = 36,
    RHODIUM_FMT_R16_UINT = 37,
    RHODIUM_FMT_R16_SINT = 38,
    RHODIUM_FMT_RG16_UINT = 39,
    RHODIUM_FMT_RG16_SINT = 40,
    RHODIUM_FMT_RGBA16_UINT = 41,
    RHODIUM_FMT_RGBA16_SINT = 42,
    RHODIUM_FMT_RG32_UINT = 43,
    RHODIUM_FMT_RG32_SINT = 44,
    RHODIUM_FMT_RGBA32_SINT = 45,
    RHODIUM_FMT_RGB10A2_UINT = 46,
    RHODIUM_FMT_STENCIL8 = 47,
    RHODIUM_FMT_RG16_SNORM = 48
};

// ---- Texture types ----
enum RhodiumTextureType {
    RHODIUM_TEX_2D = 0,
    RHODIUM_TEX_2D_ARRAY = 1,
    RHODIUM_TEX_3D = 2,
    RHODIUM_TEX_CUBE = 3,
    RHODIUM_TEX_1D = 4
};

// ---- Texture usage bitmask ----
enum RhodiumTextureUsage {
    RHODIUM_TEX_USAGE_SAMPLE = 1 << 0,
    RHODIUM_TEX_USAGE_RENDER_TARGET = 1 << 1,
    RHODIUM_TEX_USAGE_STORAGE = 1 << 2,
    RHODIUM_TEX_USAGE_PIXEL_FORMAT_VIEW = 1 << 3
};

// ---- Stage bitmask ----
enum RhodiumStageBits {
    RHODIUM_STAGE_VERTEX = 1 << 0,
    RHODIUM_STAGE_FRAGMENT = 1 << 1,
    RHODIUM_STAGE_COMPUTE = 1 << 2
};

// ---- Load actions ----
enum RhodiumLoadAction {
    RHODIUM_LOAD_LOAD = 0,
    RHODIUM_LOAD_CLEAR = 1,
    RHODIUM_LOAD_DONT_CARE = 2
};

// ---- Store actions ----
enum RhodiumStoreAction {
    RHODIUM_STORE_STORE = 0,
    RHODIUM_STORE_DONT_CARE = 1
};

// ---- Math compilation policy ----
enum RhodiumMathMode {
    RHODIUM_MATH_SAFE = 0,
    RHODIUM_MATH_RELAXED = 1,
    RHODIUM_MATH_FAST = 2
};

// ---- Metal API generation selection ----
enum RhodiumApiMode {
    RHODIUM_API_AUTO = 0,
    RHODIUM_API_METAL_4 = 1,
    RHODIUM_API_METAL_3 = 2
};

// ---- Context & Lifecycle ----
void *rhodium_ctx_create(char *err_buf, int32_t err_cap);
void *rhodium_ctx_create_with_mode(int32_t api_mode, char *err_buf, int32_t err_cap);
void rhodium_ctx_destroy(void *ctx);
void rhodium_ctx_device_name(void *ctx, char *out_buf, int32_t cap);
void rhodium_ctx_limits(void *ctx, int64_t *out6);
int64_t rhodium_ctx_residency_count(void *ctx);
int64_t rhodium_ctx_completed_submit(void *ctx);
int64_t rhodium_ctx_last_gpu_time_ns(void *ctx);
bool rhodium_ctx_wait_submit(void *ctx, int64_t submit_index, int64_t timeout_ns);

void *rhodium_pool_push(void);
void rhodium_pool_pop(void *token);
void rhodium_release(void *handle);
void rhodium_set_label(void *handle, const char *label);

// ---- Buffers ----
void *rhodium_buffer_create(void *ctx, int64_t size, bool gpu_only);
void *rhodium_buffer_contents(void *buffer);
uint64_t rhodium_buffer_gpu_address(void *buffer);

// ---- Textures & Samplers ----
void *rhodium_texture_create(
    void *ctx,
    int32_t format,
    int32_t width,
    int32_t height,
    int32_t depth_or_layers,
    int32_t mip_levels,
    int32_t tex_type,
    int32_t usage
);
void *rhodium_texture_view(
    void *texture,
    int32_t format,
    int32_t base_mip,
    int32_t mip_count,
    int32_t base_layer,
    int32_t layer_count
);
void *rhodium_texture_buffer_view(void *buffer, int64_t offset, int64_t length, int32_t format);
int64_t rhodium_texture_buffer_alignment(void *ctx, int32_t format);
void *rhodium_sampler_create(
    void *ctx,
    int32_t addr_u,
    int32_t addr_v,
    int32_t addr_w,
    int32_t min_filter,
    int32_t mag_filter,
    int32_t mip_filter,
    float max_lod,
    int32_t max_aniso,
    int32_t compare_func
);

// ---- Shaders, Binary Archives & Pipelines ----
bool rhodium_binary_archive_open(void *ctx, const char *path);
bool rhodium_binary_archive_save(void *ctx);
void *rhodium_library_create(
    void *ctx,
    const char *msl_source,
    int32_t math_mode,
    char *err_buf,
    int32_t err_cap
);
void *rhodium_pipeline_create(
    void *ctx,
    void *vert_lib,
    const char *vert_entry,
    void *frag_lib,
    const char *frag_entry,
    const int32_t *desc,
    int32_t desc_len,
    const char *label,
    char *err_buf,
    int32_t err_cap
);
void *rhodium_compute_pipeline_create(
    void *ctx,
    void *lib,
    const char *entry,
    const char *label,
    char *err_buf,
    int32_t err_cap
);
void *rhodium_depth_state_create(void *ctx, int32_t compare_func, bool write_enabled);

// ---- Frames, Blits & Clears ----
void *rhodium_frame_begin(void *ctx);
void rhodium_frame_commit(void *frame, int64_t submit_index);
void rhodium_frame_wait_completed(void *frame);
void rhodium_blit_copy_buffer(void *frame, void *src, int64_t src_off, void *dst, int64_t dst_off, int64_t size);
void rhodium_blit_fill_buffer(void *frame, void *buf, int64_t offset, int64_t size, int32_t value);
void rhodium_clear_storage_texture(void *frame, void *tex);
void rhodium_blit_buffer_to_texture(
    void *frame,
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
);
void rhodium_blit_texture_to_buffer(
    void *frame,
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
);
void rhodium_blit_texture_to_texture(
    void *frame,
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
);
void rhodium_blit_generate_mipmaps(void *frame, void *tex);
void rhodium_clear_texture(
    void *frame,
    void *tex,
    int32_t mip,
    int32_t slice,
    float r,
    float g,
    float b,
    float a,
    double depth,
    bool is_depth
);
void rhodium_clear_region(
    void *frame,
    void *color_tex,
    void *depth_tex,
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
);

// ---- Render Pass ----
void *rhodium_pass_begin(
    void *frame,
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
);
void *rhodium_pass_begin_ex(
    void *frame,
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
);
void rhodium_pass_end(void *enc);
void rhodium_pass_push_debug(void *enc, const char *label);
void rhodium_pass_pop_debug(void *enc);
void rhodium_pass_set_pipeline(
    void *enc,
    void *pso,
    void *depth_state,
    int32_t cull_mode,
    bool front_ccw,
    bool wireframe,
    float depth_bias,
    float slope_scale,
    bool depth_clamp
);
void rhodium_pass_set_viewport(void *enc, double x, double y, double w, double h, double z_near, double z_far);
void rhodium_pass_set_scissor(void *enc, int32_t x, int32_t y, int32_t w, int32_t h);
void rhodium_pass_set_vertex_buffer(void *enc, int32_t slot, void *buffer, int64_t offset);
void rhodium_pass_bind_buffer(void *enc, int32_t stages, int32_t slot, void *buffer, int64_t offset);
void rhodium_pass_bind_texture(void *enc, int32_t stages, int32_t slot, void *texture);
void rhodium_pass_bind_sampler(void *enc, int32_t stages, int32_t slot, void *sampler);
void rhodium_pass_bind_batch(
    void *enc,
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
);
void rhodium_pass_set_bytes(void *enc, int32_t stages, int32_t slot, const void *data, int32_t len);
void rhodium_pass_draw(void *enc, int32_t prim, int32_t vertex_start, int32_t vertex_count, int32_t instance_count, int32_t base_instance);
void rhodium_pass_draw_indexed(
    void *enc,
    int32_t prim,
    int32_t index_count,
    int32_t index_type,
    void *index_buf,
    int64_t index_offset,
    int32_t instance_count,
    int32_t base_vertex,
    int32_t base_instance
);
void rhodium_pass_multi_draw(
    void *enc,
    int32_t prim,
    const int32_t *params2,
    int32_t draw_count,
    int32_t instance_count,
    int32_t base_instance
);
void rhodium_pass_multi_draw_indexed(
    void *enc,
    int32_t prim,
    int32_t index_type,
    void *index_buf,
    const int32_t *params3,
    int32_t draw_count,
    int32_t instance_count,
    int32_t base_instance
);
void rhodium_pass_draw_indirect(void *enc, int32_t prim, void *arg_buf, int64_t arg_offset, int32_t draw_count, int32_t stride);
void rhodium_pass_draw_indexed_indirect(
    void *enc,
    int32_t prim,
    int32_t index_type,
    void *index_buf,
    int64_t index_offset,
    void *arg_buf,
    int64_t arg_offset,
    int32_t draw_count,
    int32_t stride
);

// ---- Compute Pass ----
void *rhodium_compute_begin(void *frame);
void rhodium_compute_set_pipeline(void *enc, void *pso);
void rhodium_compute_bind_buffer(void *enc, int32_t slot, void *buffer, int64_t offset);
void rhodium_compute_bind_texture(void *enc, int32_t slot, void *texture);
void rhodium_compute_bind_sampler(void *enc, int32_t slot, void *sampler);
void rhodium_compute_bind_accel(void *enc, int32_t slot, void *accel);
void rhodium_compute_use_resource(void *enc, void *resource, bool writable);
void rhodium_compute_set_bytes(void *enc, int32_t slot, const void *data, int32_t len);
void rhodium_compute_dispatch(
    void *enc,
    int32_t groups_x,
    int32_t groups_y,
    int32_t groups_z,
    int32_t threads_x,
    int32_t threads_y,
    int32_t threads_z
);
void rhodium_compute_end(void *enc);

// ---- Hardware Ray Tracing Acceleration Structures (BLAS / TLAS) ----
void *rhodium_accel_build_blas(
    void *frame,
    void *vertex_buf,
    int64_t vertex_offset,
    int32_t vertex_stride,
    int32_t vertex_format,
    void *index_buf,
    int64_t index_offset,
    int32_t index_type,
    int32_t triangle_count,
    bool opaque
);
void *rhodium_accel_build_tlas(
    void *frame,
    void *const *blas_handles,
    const float *transforms_12,
    const uint32_t *masks,
    const uint32_t *user_ids,
    int32_t instance_count
);

// ---- Surface, ProMotion Timing & Present ----
void rhodium_layer_setup(void *ctx, void *ca_metal_layer);
void rhodium_layer_configure(void *ca_metal_layer, int32_t width, int32_t height, bool vsync);
void rhodium_layer_display_timing(double *out3);
void *rhodium_layer_next_drawable(void *ca_metal_layer, int32_t timeout_ms);
void rhodium_layer_prefetch_drawable(void *ca_metal_layer, int32_t timeout_ms);
void rhodium_present_blit(void *frame, void *drawable, void *src_tex, int32_t width, int32_t height, double min_duration);

// ---- MetalFX Upscaling ----
void *rhodium_mfx_spatial_create(
    void *ctx,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t in_fmt,
    int32_t out_fmt,
    int32_t color_mode
);
bool rhodium_mfx_spatial_encode(void *frame, void *scaler, void *in_tex, void *out_tex);
void *rhodium_mfx_temporal_create(
    void *ctx,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t color_fmt,
    int32_t depth_fmt,
    int32_t motion_fmt,
    int32_t reactive_fmt,
    int32_t out_fmt
);
bool rhodium_mfx_temporal_encode(
    void *frame,
    void *scaler,
    void *color_tex,
    void *depth_tex,
    void *motion_tex,
    void *reactive_tex,
    void *out_tex,
    float jitter_x,
    float jitter_y,
    bool depth_reversed,
    bool reset
);
void *rhodium_mfx_framegen_create(
    void *ctx,
    int32_t in_w,
    int32_t in_h,
    int32_t out_w,
    int32_t out_h,
    int32_t color_fmt,
    int32_t depth_fmt,
    int32_t motion_fmt,
    int32_t out_fmt,
    int32_t ui_fmt
);
bool rhodium_mfx_framegen_encode(
    void *frame,
    void *fg,
    void *color_tex,
    void *prev_color_tex,
    void *depth_tex,
    void *motion_tex,
    void *out_tex,
    void *ui_tex,
    bool ui_composited,
    float delta_time,
    float near_plane,
    float far_plane,
    float fov_deg,
    float aspect,
    bool depth_reversed,
    bool reset
);
void *rhodium_mfx_denoised_create(
    void *ctx,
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
);
bool rhodium_mfx_denoised_encode(
    void *frame,
    void *scaler,
    void *color_tex,
    void *depth_tex,
    void *motion_tex,
    void *diffuse_albedo_tex,
    void *specular_albedo_tex,
    void *normal_tex,
    void *roughness_tex,
    void *specular_hit_dist_tex,
    void *reactive_tex,
    void *out_tex,
    const float *world_to_view_16,
    const float *view_to_clip_16,
    float jitter_x,
    float jitter_y,
    bool depth_reversed,
    bool reset
);

#ifdef __cplusplus
}
#endif

#endif // RHODIUM_METAL_H
