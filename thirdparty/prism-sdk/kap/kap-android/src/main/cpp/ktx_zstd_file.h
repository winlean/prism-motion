#pragma once

#include <stdbool.h>
#include <stdint.h>

// Descriptors are borrowed; the caller owns publication and removal of partial output.
bool ktx_decode_zstd_to_file(int inputFd, int64_t offset, int64_t compressedLength,
                             int outputFd, int64_t decodedLength,
                             bool (*cancelled)(void *), void *context, int64_t prefixLength);
