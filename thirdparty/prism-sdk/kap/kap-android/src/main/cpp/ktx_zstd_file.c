#include "ktx_zstd_file.h"

#include <zstd.h>
#include <errno.h>
#include <stdlib.h>
#include <unistd.h>

bool ktx_decode_zstd_to_file(int inputFd, int64_t offset, int64_t compressedLength,
                             int outputFd, int64_t decodedLength,
                             bool (*cancelled)(void *), void *context, int64_t prefixLength) {
    if (inputFd < 0 || outputFd < 0 || offset < 0 || compressedLength <= 0 ||
        decodedLength <= 0 || prefixLength < 0 || prefixLength > decodedLength ||
        offset > INT64_MAX - compressedLength) {
        return false;
    }
    bool success = false;
    ZSTD_DStream *stream = ZSTD_createDStream();
    if (!stream) return false;
    char *input = NULL;
    char *output = NULL;
    if (ZSTD_isError(ZSTD_initDStream(stream)) ||
        ZSTD_isError(ZSTD_DCtx_setParameter(stream, ZSTD_d_windowLogMax, 25))) {
        goto cleanup;
    }
    // At most a 32 MiB decoder window plus two ~128 KiB I/O buffers.
    const size_t inputSize = ZSTD_DStreamInSize();
    const size_t outputSize = ZSTD_DStreamOutSize();
    input = malloc(inputSize);
    output = malloc(outputSize);
    if (!input || !output) goto cleanup;
    int64_t consumed = 0;
    int64_t written = 0;
    size_t remaining = 1;
    while (consumed < compressedLength) {
        if (cancelled && cancelled(context)) goto cleanup;
        const int64_t unread = compressedLength - consumed;
        const size_t count = unread < (int64_t) inputSize ? (size_t) unread : inputSize;
        ssize_t read;
        do {
            read = pread64(inputFd, input, count, offset + consumed);
        } while (read < 0 && errno == EINTR && !(cancelled && cancelled(context)));
        if (read <= 0) goto cleanup;
        consumed += read;
        ZSTD_inBuffer in = {input, (size_t) read, 0};
        bool drain = false;
        do {
            if (cancelled && cancelled(context)) goto cleanup;
            const size_t capacity = prefixLength > 0 && prefixLength - written < (int64_t) outputSize
                    ? (size_t) (prefixLength - written) : outputSize;
            ZSTD_outBuffer out = {output, capacity, 0};
            const size_t before = in.pos;
            remaining = ZSTD_decompressStream(stream, &out, &in);
            if (ZSTD_isError(remaining) || out.pos > (uint64_t) (decodedLength - written)) {
                goto cleanup;
            }
            size_t position = 0;
            while (position < out.pos) {
                if (cancelled && cancelled(context)) goto cleanup;
                const ssize_t result = write(outputFd, output + position, out.pos - position);
                if (result < 0 && errno == EINTR) continue;
                if (result <= 0) goto cleanup;
                position += (size_t) result;
            }
            written += (int64_t) out.pos;
            // Preview data is private; only full decode validates size and checksum for publication.
            if (prefixLength > 0 && written == prefixLength) {
                success = true;
                goto cleanup;
            }
            drain = out.pos == out.size && remaining != 0;
            if (before == in.pos && out.pos == 0 && in.pos < in.size) goto cleanup;
        } while (in.pos < in.size || drain);
    }
    success = remaining == 0 && written == decodedLength;
cleanup:
    free(output);
    free(input);
    ZSTD_freeDStream(stream);
    return success;
}
