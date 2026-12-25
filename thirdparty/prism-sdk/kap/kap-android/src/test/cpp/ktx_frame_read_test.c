// Host: cc -std=c17 -D_LARGEFILE64_SOURCE -D_POSIX_C_SOURCE=200809L ktx_frame_read_test.c
//       ../../main/cpp/ktx_frame_read.c -Wl,--wrap=pread64 -o frame_read_test
#include "../../main/cpp/ktx_frame_read.h"

#include <assert.h>
#include <stdbool.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static bool shortReads;
static bool interruptRead;
static size_t readCalls;

ssize_t __real_pread64(int, void *, size_t, off64_t);
ssize_t __wrap_pread64(int fd, void *dst, size_t size, off64_t offset) {
    readCalls++;
    if (interruptRead) { errno = EINTR; return -1; }
    return __real_pread64(fd, dst, shortReads && size > 7 ? 7 : size, offset);
}

int main(void) {
    FILE *file = tmpfile();
    assert(file);
    uint8_t input[512];
    for (size_t i = 0; i < sizeof(input); ++i) input[i] = (uint8_t) (i * 17);
    assert(fwrite(input, 1, sizeof(input), file) == sizeof(input));
    assert(fflush(file) == 0);
    const int fd = fileno(file);
    uint8_t output[121];
    // Nonzero APK/asset base + frame offset; pread must not change the fd cursor.
    assert(lseek(fd, 13, SEEK_SET) == 13);
    assert(ktx_read_frame_at(fd, 173, output, sizeof(output)) == 0);
    assert(memcmp(output, input + 173, sizeof(output)) == 0);
    assert(lseek(fd, 0, SEEK_CUR) == 13);
    shortReads = true;
    assert(ktx_read_frame_at(fd, 9, output, sizeof(output)) == 0);
    assert(memcmp(output, input + 9, sizeof(output)) == 0);
    shortReads = false;
    assert(ktx_read_frame_at(fd, 500, output, sizeof(output)) == EIO);
    assert(ktx_read_frame_at(fd, 512, output, sizeof(output)) == EIO);
    assert(ktx_read_frame_at(-1, 0, output, sizeof(output)) == EINVAL);
    assert(ktx_read_frame_at(fd, -1, output, sizeof(output)) == EINVAL);
    assert(ktx_read_frame_at(fd, INT64_MAX, output, 1) == EINVAL);
    interruptRead = true;
    assert(ktx_read_frame_at(fd, 0, output, sizeof(output)) == EINTR);
    interruptRead = false;
    // Large sparse offsets must work on arm32 as well as arm64 (pread64).
    const int64_t largeOffset = (INT64_C(1) << 32) + 31;
    assert(pwrite64(fd, input, sizeof(input), largeOffset) == (ssize_t) sizeof(input));
    assert(ktx_read_frame_at(fd, largeOffset + 173, output, sizeof(output)) == 0);
    assert(memcmp(output, input + 173, sizeof(output)) == 0);

    ktx_prepared_frame prepared = {0};
    readCalls = 0;
    assert(ktx_prepare_frame_at(&prepared, fd, 173, output, sizeof(output)) == 0);
    assert(ktx_prepare_frame_at(&prepared, fd, 173, output, sizeof(output)) == 0);
    assert(readCalls == 1);
    assert(memcmp(output, input + 173, sizeof(output)) == 0);
    assert(ktx_prepare_frame_at(&prepared, fd, 9, output, sizeof(output)) == 0);
    assert(readCalls == 2);
    assert(memcmp(output, input + 9, sizeof(output)) == 0);
    prepared.valid = false;
    assert(ktx_prepare_frame_at(&prepared, fd, 9, output, sizeof(output)) == 0);
    assert(readCalls == 3);
    interruptRead = true;
    assert(ktx_prepare_frame_at(&prepared, fd, 10, output, sizeof(output)) == EINTR);
    assert(!prepared.valid);
    interruptRead = false;
    assert(ktx_prepare_frame_at(&prepared, fd, 10, output, sizeof(output)) == 0);
    assert(readCalls == 5);
    assert(ktx_prepare_frame_at(&prepared, fd, 10, output, sizeof(output) - 1) == 0);
    assert(readCalls == 6);
    const int duplicate = dup(fd);
    assert(duplicate >= 0);
    assert(ktx_prepare_frame_at(&prepared, duplicate, 10, output, sizeof(output) - 1) == 0);
    assert(readCalls == 7);
    close(duplicate);
    fclose(file);
    puts("frame reads: offsets, short reads, EOF, invalid ranges, EINTR, 64-bit offsets passed");
}
