#pragma once

#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <vulkan/vulkan.h>

typedef struct ktx_vk_texture_key {
    uint64_t fileDevice;
    uint64_t fileInode;
    uint64_t fileSize;
    int64_t modifiedSeconds;
    long modifiedNanos;
    int64_t changedSeconds;
    long changedNanos;
    int64_t offset;
    uint64_t length;
    VkFormat format;
    uint32_t width;
    uint32_t height;
    uint32_t layers;
} ktx_vk_texture_key;

bool ktx_vk_texture_key_read(int fd, int64_t offset, size_t length,
                             VkFormat format, uint32_t width, uint32_t height,
                             uint32_t layers, ktx_vk_texture_key *key);
bool ktx_vk_texture_key_equal(const ktx_vk_texture_key *a, const ktx_vk_texture_key *b);

typedef struct ktx_vk_texture_resource {
    VkImage image;
    VkImageView view;
    VkDeviceMemory memory;
    VkDeviceSize allocationBytes;
} ktx_vk_texture_resource;

typedef struct ktx_vk_texture_lease ktx_vk_texture_lease;

typedef struct ktx_vk_staging_resource {
    VkBuffer buffer;
    VkDeviceMemory memory;
    void *mapped;
    size_t capacity;
    VkDeviceSize allocationBytes;
} ktx_vk_staging_resource;

enum { KTX_IDLE_STAGING_SLOTS = 2, KTX_IDLE_STAGING_MAX_BYTES = 2 * 1024 * 1024 };

typedef struct ktx_vk_resource_pool {
    VkDevice device;
    pthread_mutex_t mutex;
    ktx_vk_texture_lease *textures;
    ktx_vk_staging_resource idleStaging[KTX_IDLE_STAGING_SLOTS];
    VkDeviceSize idleStagingBytes;
} ktx_vk_resource_pool;

bool ktx_vk_resource_pool_init(ktx_vk_resource_pool *pool, VkDevice device);
void ktx_vk_resource_pool_destroy(ktx_vk_resource_pool *pool);

ktx_vk_texture_lease *ktx_vk_texture_acquire(ktx_vk_resource_pool *pool,
                                            const ktx_vk_texture_key *key);
// Publish only after successful upload/fence retirement; consumes candidate on success.
ktx_vk_texture_lease *ktx_vk_texture_publish(ktx_vk_resource_pool *pool,
                                            const ktx_vk_texture_key *key, int sourceFd,
                                            ktx_vk_texture_resource *candidate);
const ktx_vk_texture_resource *ktx_vk_texture_get(const ktx_vk_texture_lease *lease);
// Caller retires commands and destroys dependent descriptors before releasing its lease.
void ktx_vk_texture_release(ktx_vk_resource_pool *pool, ktx_vk_texture_lease *lease);
void ktx_vk_texture_destroy(VkDevice device, ktx_vk_texture_resource *texture);

bool ktx_vk_staging_take(ktx_vk_resource_pool *pool, size_t capacity,
                         ktx_vk_staging_resource *staging);
// Only completed or never-submitted buffers may be returned to the idle pool.
void ktx_vk_staging_return(ktx_vk_resource_pool *pool, ktx_vk_staging_resource *staging);
void ktx_vk_staging_destroy(VkDevice device, ktx_vk_staging_resource *staging);
VkDeviceSize ktx_vk_staging_idle_bytes(ktx_vk_resource_pool *pool);
