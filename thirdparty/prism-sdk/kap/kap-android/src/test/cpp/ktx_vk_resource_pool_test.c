#include "../../main/cpp/ktx_vk_resource_pool.h"

#include <assert.h>
#include <stdatomic.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

static const VkDevice device = (VkDevice) (uintptr_t) 1;
static atomic_uint destroyedImages;
static atomic_uint destroyedViews;
static atomic_uint destroyedBuffers;
static atomic_uint freedMemory;
static atomic_uint unmappedMemory;

VKAPI_ATTR void VKAPI_CALL vkDestroyImage(VkDevice d, VkImage image,
                                         const VkAllocationCallbacks *allocator) {
    assert(d == device && image && !allocator);
    ++destroyedImages;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyImageView(VkDevice d, VkImageView view,
                                             const VkAllocationCallbacks *allocator) {
    assert(d == device && view && !allocator);
    ++destroyedViews;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyBuffer(VkDevice d, VkBuffer buffer,
                                          const VkAllocationCallbacks *allocator) {
    assert(d == device && buffer && !allocator);
    ++destroyedBuffers;
}

VKAPI_ATTR void VKAPI_CALL vkFreeMemory(VkDevice d, VkDeviceMemory memory,
                                       const VkAllocationCallbacks *allocator) {
    assert(d == device && memory && !allocator);
    ++freedMemory;
}

VKAPI_ATTR void VKAPI_CALL vkUnmapMemory(VkDevice d, VkDeviceMemory memory) {
    assert(d == device && memory);
    ++unmappedMemory;
}

static ktx_vk_texture_resource texture(uintptr_t id) {
    return (ktx_vk_texture_resource) {
        .image = (VkImage) id,
        .view = (VkImageView) (id + 1),
        .memory = (VkDeviceMemory) (id + 2),
        .allocationBytes = 4096,
    };
}

static ktx_vk_staging_resource staging(uintptr_t id, size_t capacity, VkDeviceSize bytes) {
    return (ktx_vk_staging_resource) {
        .buffer = (VkBuffer) id,
        .memory = (VkDeviceMemory) (id + 1),
        .mapped = (void *) (id + 2),
        .capacity = capacity,
        .allocationBytes = bytes,
    };
}

static ktx_vk_texture_key key_for(int fd, int64_t offset, size_t length,
                                  VkFormat format, uint32_t width, uint32_t layers) {
    ktx_vk_texture_key key;
    assert(ktx_vk_texture_key_read(fd, offset, length, format, width, 16, layers, &key));
    return key;
}

static void test_file_key(FILE *file) {
    const int fd = fileno(file);
    const VkFormat format = VK_FORMAT_R8G8B8A8_UNORM;
    ktx_vk_texture_key a = key_for(fd, 8, 20, format, 16, 1);
    const int copy = dup(fd);
    assert(copy >= 0);
    ktx_vk_texture_key b = key_for(copy, 8, 20, format, 16, 1);
    assert(ktx_vk_texture_key_equal(&a, &b));
    close(copy);
    b = key_for(fd, 9, 20, format, 16, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    b = key_for(fd, 8, 21, format, 16, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    b = key_for(fd, 8, 20, VK_FORMAT_ASTC_4x4_UNORM_BLOCK, 16, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    b = key_for(fd, 8, 20, format, 32, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    b = key_for(fd, 8, 20, format, 16, 2);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    b = a;
    ++b.height;
    assert(!ktx_vk_texture_key_equal(&a, &b));
    assert(!ktx_vk_texture_key_read(fd, -1, 20, format, 16, 16, 1, &b));
    assert(!ktx_vk_texture_key_read(fd, INT64_MAX, 20, format, 16, 16, 1, &b));
    assert(!ktx_vk_texture_key_read(fd, 8, 0, format, 16, 16, 1, &b));
    assert(!ktx_vk_texture_key_read(fd, 1000, 100, format, 16, 16, 1, &b));
    FILE *other = tmpfile();
    assert(other && ftruncate(fileno(other), 1024) == 0);
    b = key_for(fileno(other), 8, 20, format, 16, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    fclose(other);
    const struct timespec times[2] = {{1, 2}, {3, 4}};
    assert(futimens(fd, times) == 0);
    b = key_for(fd, 8, 20, format, 16, 1);
    assert(!ktx_vk_texture_key_equal(&a, &b));
    const int64_t high = (INT64_C(1) << 32) + 7;
    assert(ftruncate64(fd, high + 20) == 0);
    a = key_for(fd, high, 20, format, 16, 1);
    assert(a.offset == high && a.length == 20);
}

struct publication {
    ktx_vk_resource_pool *pool;
    pthread_barrier_t *barrier;
    const ktx_vk_texture_key *key;
    int fd;
    ktx_vk_texture_resource candidate;
    ktx_vk_texture_lease *lease;
};

static void *publish(void *data) {
    struct publication *attempt = data;
    pthread_barrier_wait(attempt->barrier);
    attempt->lease = ktx_vk_texture_publish(attempt->pool, attempt->key, attempt->fd,
                                            &attempt->candidate);
    return NULL;
}

static void test_texture_leases(ktx_vk_resource_pool *pool, int fd) {
    const ktx_vk_texture_key key = key_for(fd, 8, 20, VK_FORMAT_R8G8B8A8_UNORM, 16, 1);
    pthread_barrier_t barrier;
    assert(pthread_barrier_init(&barrier, NULL, 2) == 0);
    struct publication a = {pool, &barrier, &key, fd, texture(10), NULL};
    struct publication b = {pool, &barrier, &key, fd, texture(20), NULL};
    pthread_t ta, tb;
    assert(!ktx_vk_texture_acquire(pool, &key));
    assert(pthread_create(&ta, NULL, publish, &a) == 0);
    assert(pthread_create(&tb, NULL, publish, &b) == 0);
    assert(pthread_join(ta, NULL) == 0 && pthread_join(tb, NULL) == 0);
    pthread_barrier_destroy(&barrier);
    assert(a.lease && a.lease == b.lease);
    assert(!a.candidate.image && !b.candidate.image);
    assert(destroyedImages == 1 && destroyedViews == 1 && freedMemory == 1);
    ktx_vk_texture_lease *hit = ktx_vk_texture_acquire(pool, &key);
    assert(hit == a.lease && ktx_vk_texture_get(hit)->allocationBytes == 4096);
    ktx_vk_texture_key different = key;
    ++different.offset;
    assert(!ktx_vk_texture_acquire(pool, &different));
    ktx_vk_texture_release(pool, a.lease);
    ktx_vk_texture_release(pool, b.lease);
    assert(destroyedImages == 1);
    ktx_vk_texture_release(pool, hit);
    assert(destroyedImages == 2 && destroyedViews == 2 && freedMemory == 2);
    assert(!ktx_vk_texture_acquire(pool, &key));

    ktx_vk_resource_pool otherDevice;
    assert(ktx_vk_resource_pool_init(&otherDevice, device));
    ktx_vk_texture_resource independent = texture(30);
    hit = ktx_vk_texture_publish(pool, &key, fd, &independent);
    assert(hit && !ktx_vk_texture_acquire(&otherDevice, &key));
    ktx_vk_texture_release(pool, hit);
    ktx_vk_resource_pool_destroy(&otherDevice);
    assert(destroyedImages == 3 && destroyedViews == 3 && freedMemory == 3);
}

static void test_idle_staging(ktx_vk_resource_pool *pool) {
    const size_t KiB = 1024;
    ktx_vk_staging_resource small = staging(50, 128 * KiB, 256 * KiB);
    ktx_vk_staging_resource large = staging(60, 512 * KiB, 768 * KiB);
    ktx_vk_staging_return(pool, &large);
    ktx_vk_staging_return(pool, &small);
    assert(!small.buffer && !large.buffer);
    assert(ktx_vk_staging_idle_bytes(pool) == 1024 * KiB);
    assert(ktx_vk_staging_take(pool, 64 * KiB, &small));
    assert(small.buffer == (VkBuffer) (uintptr_t) 50);
    assert(ktx_vk_staging_take(pool, 64 * KiB, &large));
    assert(large.buffer == (VkBuffer) (uintptr_t) 60);
    ktx_vk_staging_resource unavailable = {0};
    assert(!ktx_vk_staging_take(pool, 1, &unavailable));
    assert(ktx_vk_staging_idle_bytes(pool) == 0);
    ktx_vk_staging_return(pool, &small);
    ktx_vk_staging_return(pool, &large);
    ktx_vk_staging_resource excess = staging(70, 64 * KiB, 128 * KiB);
    ktx_vk_staging_return(pool, &excess);
    assert(destroyedBuffers == 1 && unmappedMemory == 1);
    assert(ktx_vk_staging_idle_bytes(pool) == 1024 * KiB);
    assert(!ktx_vk_staging_take(pool, 1024 * KiB, &unavailable));
    assert(ktx_vk_staging_take(pool, 64 * KiB, &small));
    excess = staging(80, 1024 * KiB, 1536 * KiB);
    ktx_vk_staging_return(pool, &excess);
    assert(destroyedBuffers == 2);
    assert(ktx_vk_staging_idle_bytes(pool) == 768 * KiB);
    ktx_vk_staging_destroy(device, &small);
    assert(destroyedBuffers == 3 && unmappedMemory == 3);
}

int main(void) {
    FILE *file = tmpfile();
    assert(file && ftruncate(fileno(file), 1024) == 0);
    test_file_key(file);
    ktx_vk_resource_pool pool;
    assert(ktx_vk_resource_pool_init(&pool, device));
    test_texture_leases(&pool, fileno(file));
    test_idle_staging(&pool);
    fclose(file);
    ktx_vk_resource_pool_destroy(&pool);
    assert(destroyedImages == 3 && destroyedViews == 3);
    assert(destroyedBuffers == 4 && unmappedMemory == 4 && freedMemory == 7);
    assert(pool.device == VK_NULL_HANDLE && pool.idleStagingBytes == 0);
    puts("file version/region keys, concurrent texture leases, bounded staging ownership passed");
}
