#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// Returns errno, or EIO for EOF. Partial data must never be submitted to the GPU.
int ktx_read_frame_at(int fd, int64_t offset, void *destination, size_t length);

// Valid only for a retired staging slot and its owner's still-open, immutable input.
typedef struct ktx_prepared_frame {
    bool valid;
    int fd;
    int64_t offset;
    size_t length;
} ktx_prepared_frame;

int ktx_prepare_frame_at(ktx_prepared_frame *prepared, int fd, int64_t offset,
                         void *destination, size_t length);
