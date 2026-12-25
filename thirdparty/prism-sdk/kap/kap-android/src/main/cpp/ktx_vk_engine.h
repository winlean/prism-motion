#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct ANativeWindow ANativeWindow;

// Calls on one engine are serialized by its owner; native locking protects shared queues.
typedef struct ktx_engine ktx_engine;

ktx_engine *ktx_engine_create(void);
// False preserves ownership for a deferred retry; in-flight resources remain live.
bool ktx_engine_destroy(ktx_engine *engine);
bool ktx_engine_set_output_window(ktx_engine *engine, ANativeWindow *window, int width, int height);
bool ktx_engine_clear_output_window(ktx_engine *engine);
bool ktx_engine_set_texture_array(ktx_engine *engine, const uint8_t *data, size_t length);
bool ktx_engine_set_texture_array_raw(ktx_engine *engine, uint32_t format, uint32_t width,
                                      uint32_t height, uint32_t layers, const uint8_t *data,
                                      size_t length);
bool ktx_engine_set_texture_array_file(ktx_engine *engine, uint32_t format, uint32_t width,
                                       uint32_t height, uint32_t layers, int fd, int64_t offset,
                                       size_t length);
bool ktx_engine_set_immutable_texture_array_file(ktx_engine *engine, uint32_t format, uint32_t width,
                                                 uint32_t height, uint32_t layers, int fd, int64_t offset,
                                                 size_t length);
uint64_t ktx_engine_resident_bytes(const ktx_engine *engine);
bool ktx_engine_trim_upload_resources(ktx_engine *engine);
void ktx_engine_set_narrow_teardown(ktx_engine *engine, bool enabled);
bool ktx_engine_set_hue_rows(ktx_engine *engine, const float *rows, size_t length);
bool ktx_engine_set_texture_array_zstd(ktx_engine *engine, uint32_t format, uint32_t width,
                                       uint32_t height, uint32_t layers, const uint8_t *compressed,
                                       size_t compressedLength, size_t uncompressedLength);
bool ktx_engine_present_frame(ktx_engine *engine, uint32_t layer);
bool ktx_engine_present_frame_bytes(ktx_engine *engine, uint32_t layer, const void *bytes, size_t length);
// The owner keeps fd open; ioError distinguishes I/O failure from a temporarily unavailable output.
bool ktx_engine_present_frame_file(ktx_engine *engine, uint32_t layer, int fd, int64_t offset,
                                   size_t length, int *ioError);
bool ktx_engine_ready(const ktx_engine *engine);
