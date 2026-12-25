// Host: cc -std=c17 -D_LARGEFILE64_SOURCE -D_POSIX_C_SOURCE=200809L -I../../main/cpp
//       ktx_zstd_file_test.c ../../main/cpp/ktx_zstd_file.c -lzstd -o zstd_file_test
#include "ktx_zstd_file.h"
#include <zstd.h>
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>

static FILE *temporary(const char *directory) {
    const size_t length = strlen(directory) + sizeof("/ktx-zstd-test-XXXXXX");
    char *name = malloc(length);
    assert(name);
    snprintf(name, length, "%s/ktx-zstd-test-XXXXXX", directory);
    const int fd = mkstemp(name);
    assert(fd >= 0);
    assert(unlink(name) == 0);
    free(name);
    FILE *file = fdopen(fd, "w+b");
    assert(file);
    assert(setvbuf(file, NULL, _IONBF, 0) == 0);
    return file;
}

static void clear_output(FILE *output) {
    assert(ftruncate(fileno(output), 0) == 0);
    rewind(output);
    assert(lseek(fileno(output), 0, SEEK_SET) == 0);
}

static bool decode(FILE *input, FILE *output, int64_t offset, int64_t stored, int64_t decoded) {
    clear_output(output);
    return ktx_decode_zstd_to_file(fileno(input), offset, stored,
                                  fileno(output), decoded, NULL, NULL, 0);
}

static bool cancelled(void *value) {
    return ++*(int *) value > 3;
}

static uint64_t u64(const unsigned char *header, size_t offset) {
    uint64_t result = 0;
    for (size_t i = 0; i < 8; ++i) result |= (uint64_t) header[offset + i] << (8 * i);
    return result;
}

int main(int argc, char **argv) {
    assert(argc >= 2);
    FILE *input = temporary(argv[1]);
    FILE *output = temporary(argv[1]);
    const size_t rawSize = 4 * 1024 * 1024 + 17;
    char *raw = malloc(rawSize);
    assert(raw);
    uint32_t value = 42;
    for (size_t i = 0; i < rawSize; ++i) {
        value = value * 1664525u + 1013904223u;
        raw[i] = (char) (value >> 24);
    }
    const size_t compressedCapacity = ZSTD_compressBound(rawSize);
    char *compressed = malloc(compressedCapacity);
    assert(compressed);
    const size_t size = ZSTD_compress(compressed, compressedCapacity, raw, rawSize, 3);
    assert(!ZSTD_isError(size));
    const char prefix[] = "asset-container-prefix";
    const int64_t prefixSize = sizeof(prefix) - 1;
    assert(fwrite(prefix, 1, prefixSize, input) == (size_t) prefixSize);
    assert(fwrite(compressed, 1, size, input) == size);
    assert(fflush(input) == 0);
    assert(lseek(fileno(input), 7, SEEK_SET) == 7);
    assert(decode(input, output, prefixSize, size, rawSize));
    assert(lseek(fileno(input), 0, SEEK_CUR) == 7);
    rewind(output);
    char *actual = malloc(rawSize);
    assert(actual);
    assert(fread(actual, 1, rawSize, output) == rawSize);
    assert(memcmp(actual, raw, rawSize) == 0);
    const int64_t previewLengths[] = {1, 46656, 121104, 3875328};
    for (size_t i = 0; i < sizeof(previewLengths) / sizeof(previewLengths[0]); ++i) {
        const int64_t length = previewLengths[i];
        clear_output(output);
        assert(ktx_decode_zstd_to_file(fileno(input), prefixSize, size,
                                       fileno(output), rawSize, NULL, NULL, length));
        struct stat status = {0};
        assert(fstat(fileno(output), &status) == 0 && status.st_size == length);
        rewind(output);
        assert(fread(actual, 1, length, output) == (size_t) length);
        assert(memcmp(actual, raw, length) == 0);
    }
    assert(!ktx_decode_zstd_to_file(fileno(input), prefixSize, size,
                                    fileno(output), rawSize, NULL, NULL, rawSize + 1));
    assert(!decode(input, output, prefixSize, size - 1, rawSize));
    assert(!decode(input, output, prefixSize, size, rawSize - 1));
    assert(!decode(input, output, prefixSize, size, rawSize + 1));
    assert(!decode(input, output, prefixSize, size + 1, rawSize));
    int checks = 0;
    clear_output(output);
    assert(!ktx_decode_zstd_to_file(fileno(input), prefixSize, size,
                                    fileno(output), rawSize, cancelled, &checks, 0));
    assert(!ktx_decode_zstd_to_file(-1, 0, size, fileno(output), rawSize, NULL, NULL, 0));
    // Highly compressible data exercises draining buffered output after input ends.
    memset(raw, 'a', rawSize);
    const size_t smallSize = ZSTD_compress(compressed, compressedCapacity, raw, rawSize, 3);
    assert(!ZSTD_isError(smallSize));
    assert(ftruncate(fileno(input), 0) == 0);
    rewind(input);
    assert(fwrite(prefix, 1, prefixSize, input) == (size_t) prefixSize);
    assert(fwrite(compressed, 1, smallSize, input) == smallSize);
    assert(fflush(input) == 0);
    assert(decode(input, output, prefixSize, smallSize, rawSize));
    rewind(output);
    assert(fread(actual, 1, rawSize, output) == rawSize);
    assert(memcmp(actual, raw, rawSize) == 0);
    free(actual);
    free(compressed);
    free(raw);
    puts("Zstd file decode: roundtrip, offset, truncation, size, cancellation and output draining passed");
    for (int index = 2; index < argc; ++index) {
        FILE *asset = fopen(argv[index], "rb");
        assert(asset);
        unsigned char header[104];
        assert(fread(header, 1, sizeof(header), asset) == sizeof(header));
        const uint64_t offset = u64(header, 80), stored = u64(header, 88), decoded = u64(header, 96);
        assert(offset <= INT64_MAX && stored <= SIZE_MAX && decoded <= SIZE_MAX &&
               stored <= INT64_MAX && decoded <= INT64_MAX);
        assert(decode(asset, output, offset, stored, decoded));
        char *packed = malloc(stored);
        char *expected = malloc(decoded);
        char *streamed = malloc(decoded);
        assert(packed && expected && streamed);
        assert(fseeko(asset, offset, SEEK_SET) == 0);
        assert(fread(packed, 1, stored, asset) == stored);
        assert(ZSTD_decompress(expected, decoded, packed, stored) == decoded);
        rewind(output);
        assert(fread(streamed, 1, decoded, output) == decoded);
        assert(memcmp(streamed, expected, decoded) == 0);
        const int64_t previewLength = decoded < 121104 ? (int64_t) decoded : 121104;
        clear_output(output);
        assert(ktx_decode_zstd_to_file(fileno(asset), offset, stored,
                                       fileno(output), decoded, NULL, NULL, previewLength));
        rewind(output);
        assert(fread(streamed, 1, previewLength, output) == (size_t) previewLength);
        assert(memcmp(streamed, expected, previewLength) == 0);
        free(streamed);
        free(expected);
        free(packed);
        fclose(asset);
        printf("%s: streamed content matches one-shot decode\n", argv[index]);
    }
    fclose(output);
    fclose(input);
}
