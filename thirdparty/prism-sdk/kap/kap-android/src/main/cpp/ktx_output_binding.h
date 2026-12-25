#pragma once

#include <stdbool.h>

// Instance-owned; the engine retains the native window identity and tracks the requested size.
typedef struct ktx_output_binding {
    const void *window;
    int width;
    int height;
} ktx_output_binding;

static inline bool ktx_output_binding_can_reuse(const ktx_output_binding *binding,
                                                const void *window, int width, int height,
                                                bool resourcesReady) {
    return resourcesReady && window && binding->window == window &&
           binding->width == width && binding->height == height;
}

static inline void ktx_output_binding_record_success(ktx_output_binding *binding,
                                                     const void *window, int width, int height) {
    *binding = (ktx_output_binding) {window, width, height};
}

static inline void ktx_output_binding_invalidate(ktx_output_binding *binding) {
    *binding = (ktx_output_binding) {0};
}
