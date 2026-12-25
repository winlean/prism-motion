#include "ktx_frame_read.h"

#include <errno.h>
#include <unistd.h>

int ktx_read_frame_at(int fd, int64_t offset, void *destination, size_t length) {
    if (fd < 0 || !destination || offset < 0 ||
        length > (uint64_t) (INT64_MAX - offset)) {
        return EINVAL;
    }
    size_t done = 0;
    while (done < length) {
        const ssize_t count = pread64(fd, (uint8_t *) destination + done,
                                      length - done, offset + (int64_t) done);
        // Surface cancellation must be able to unwind on EINTR.
        if (count < 0) return errno;
        if (count == 0) return EIO;
        done += (size_t) count;
    }
    return 0;
}

int ktx_prepare_frame_at(ktx_prepared_frame *prepared, int fd, int64_t offset,
                         void *destination, size_t length) {
    if (prepared->valid && prepared->fd == fd && prepared->offset == offset &&
        prepared->length == length) return 0;
    prepared->valid = false;
    const int error = ktx_read_frame_at(fd, offset, destination, length);
    if (!error) *prepared = (ktx_prepared_frame){true, fd, offset, length};
    return error;
}
