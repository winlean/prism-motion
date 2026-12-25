#include "ktx_vk_resource_pool.h"

#include <fcntl.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

struct ktx_vk_texture_lease {
    ktx_vk_texture_key key;
    ktx_vk_texture_resource resource;
    int sourceFd;
    size_t refs;
    ktx_vk_texture_lease *next;
};

bool ktx_vk_texture_key_read(int fd, int64_t offset, size_t length,
                             VkFormat format, uint32_t width, uint32_t height,
                             uint32_t layers, ktx_vk_texture_key *key) {
    struct stat64 info;
    if (fd < 0 || offset < 0 || length == 0 ||
        (uint64_t) length > (uint64_t) (INT64_MAX - offset) ||
        fstat64(fd, &info) != 0 || !S_ISREG(info.st_mode) ||
        info.st_size < offset || (uint64_t) length > (uint64_t) (info.st_size - offset)) {
        return false;
    }
    *key = (ktx_vk_texture_key) {
        .fileDevice = (uint64_t) info.st_dev,
        .fileInode = (uint64_t) info.st_ino,
        .fileSize = (uint64_t) info.st_size,
        .modifiedSeconds = info.st_mtim.tv_sec,
        .modifiedNanos = info.st_mtim.tv_nsec,
        .changedSeconds = info.st_ctim.tv_sec,
        .changedNanos = info.st_ctim.tv_nsec,
        .offset = offset,
        .length = length,
        .format = format,
        .width = width,
        .height = height,
        .layers = layers,
    };
    return true;
}

bool ktx_vk_texture_key_equal(const ktx_vk_texture_key *a, const ktx_vk_texture_key *b) {
    return a->fileDevice == b->fileDevice && a->fileInode == b->fileInode &&
           a->fileSize == b->fileSize && a->modifiedSeconds == b->modifiedSeconds &&
           a->modifiedNanos == b->modifiedNanos && a->changedSeconds == b->changedSeconds &&
           a->changedNanos == b->changedNanos && a->offset == b->offset &&
           a->length == b->length && a->format == b->format && a->width == b->width &&
           a->height == b->height && a->layers == b->layers;
}

bool ktx_vk_resource_pool_init(ktx_vk_resource_pool *pool, VkDevice device) {
    *pool = (ktx_vk_resource_pool) {0};
    if (pthread_mutex_init(&pool->mutex, NULL) != 0) return false;
    pool->device = device;
    return true;
}

void ktx_vk_texture_destroy(VkDevice device, ktx_vk_texture_resource *texture) {
    if (texture->view) vkDestroyImageView(device, texture->view, NULL);
    if (texture->image) vkDestroyImage(device, texture->image, NULL);
    if (texture->memory) vkFreeMemory(device, texture->memory, NULL);
    *texture = (ktx_vk_texture_resource) {0};
}

void ktx_vk_staging_destroy(VkDevice device, ktx_vk_staging_resource *staging) {
    if (staging->mapped) vkUnmapMemory(device, staging->memory);
    if (staging->buffer) vkDestroyBuffer(device, staging->buffer, NULL);
    if (staging->memory) vkFreeMemory(device, staging->memory, NULL);
    *staging = (ktx_vk_staging_resource) {0};
}

void ktx_vk_resource_pool_destroy(ktx_vk_resource_pool *pool) {
    if (!pool->device) return;
    while (pool->textures) {
        ktx_vk_texture_lease *lease = pool->textures;
        pool->textures = lease->next;
        ktx_vk_texture_destroy(pool->device, &lease->resource);
        close(lease->sourceFd);
        free(lease);
    }
    for (size_t i = 0; i < KTX_IDLE_STAGING_SLOTS; ++i) {
        ktx_vk_staging_destroy(pool->device, &pool->idleStaging[i]);
    }
    pool->idleStagingBytes = 0;
    pthread_mutex_destroy(&pool->mutex);
    pool->device = VK_NULL_HANDLE;
}

static ktx_vk_texture_lease *find_texture(ktx_vk_resource_pool *pool,
                                         const ktx_vk_texture_key *key) {
    for (ktx_vk_texture_lease *lease = pool->textures; lease; lease = lease->next) {
        if (ktx_vk_texture_key_equal(&lease->key, key)) return lease;
    }
    return NULL;
}

ktx_vk_texture_lease *ktx_vk_texture_acquire(ktx_vk_resource_pool *pool,
                                            const ktx_vk_texture_key *key) {
    pthread_mutex_lock(&pool->mutex);
    ktx_vk_texture_lease *lease = find_texture(pool, key);
    if (lease) ++lease->refs;
    pthread_mutex_unlock(&pool->mutex);
    return lease;
}

ktx_vk_texture_lease *ktx_vk_texture_publish(ktx_vk_resource_pool *pool,
                                            const ktx_vk_texture_key *key, int sourceFd,
                                            ktx_vk_texture_resource *candidate) {
    ktx_vk_texture_lease *created = malloc(sizeof(*created));
    // A live lease must prevent inode reuse after the source path has been replaced.
    const int pinnedFd = created ? fcntl(sourceFd, F_DUPFD_CLOEXEC, 0) : -1;
    bool pinnedTransferred = false;
    pthread_mutex_lock(&pool->mutex);
    ktx_vk_texture_lease *lease = find_texture(pool, key);
    if (lease) {
        ++lease->refs;
    } else if (pinnedFd >= 0) {
        lease = created;
        *lease = (ktx_vk_texture_lease) {
            .key = *key,
            .resource = *candidate,
            .sourceFd = pinnedFd,
            .refs = 1,
            .next = pool->textures,
        };
        pool->textures = lease;
        *candidate = (ktx_vk_texture_resource) {0};
        created = NULL;
        pinnedTransferred = true;
    }
    pthread_mutex_unlock(&pool->mutex);
    if (pinnedFd >= 0 && !pinnedTransferred) close(pinnedFd);
    free(created);
    if (lease) ktx_vk_texture_destroy(pool->device, candidate);
    return lease;
}

const ktx_vk_texture_resource *ktx_vk_texture_get(const ktx_vk_texture_lease *lease) {
    return &lease->resource;
}

void ktx_vk_texture_release(ktx_vk_resource_pool *pool, ktx_vk_texture_lease *lease) {
    pthread_mutex_lock(&pool->mutex);
    const bool last = --lease->refs == 0;
    if (last) {
        ktx_vk_texture_lease **position = &pool->textures;
        while (*position != lease) position = &(*position)->next;
        *position = lease->next;
    }
    pthread_mutex_unlock(&pool->mutex);
    if (last) {
        ktx_vk_texture_destroy(pool->device, &lease->resource);
        close(lease->sourceFd);
        free(lease);
    }
}

bool ktx_vk_staging_take(ktx_vk_resource_pool *pool, size_t capacity,
                         ktx_vk_staging_resource *staging) {
    pthread_mutex_lock(&pool->mutex);
    ktx_vk_staging_resource *best = NULL;
    for (size_t i = 0; i < KTX_IDLE_STAGING_SLOTS; ++i) {
        ktx_vk_staging_resource *entry = &pool->idleStaging[i];
        if (entry->buffer && entry->capacity >= capacity &&
            (!best || entry->capacity < best->capacity)) {
            best = entry;
        }
    }
    if (best) {
        *staging = *best;
        pool->idleStagingBytes -= best->allocationBytes;
        *best = (ktx_vk_staging_resource) {0};
    }
    pthread_mutex_unlock(&pool->mutex);
    return best != NULL;
}

void ktx_vk_staging_return(ktx_vk_resource_pool *pool, ktx_vk_staging_resource *staging) {
    pthread_mutex_lock(&pool->mutex);
    if (staging->buffer && staging->mapped &&
        staging->allocationBytes <= KTX_IDLE_STAGING_MAX_BYTES - pool->idleStagingBytes) {
        for (size_t i = 0; i < KTX_IDLE_STAGING_SLOTS; ++i) {
            if (!pool->idleStaging[i].buffer) {
                pool->idleStaging[i] = *staging;
                pool->idleStagingBytes += staging->allocationBytes;
                *staging = (ktx_vk_staging_resource) {0};
                break;
            }
        }
    }
    pthread_mutex_unlock(&pool->mutex);
    ktx_vk_staging_destroy(pool->device, staging);
}

VkDeviceSize ktx_vk_staging_idle_bytes(ktx_vk_resource_pool *pool) {
    pthread_mutex_lock(&pool->mutex);
    const VkDeviceSize bytes = pool->idleStagingBytes;
    pthread_mutex_unlock(&pool->mutex);
    return bytes;
}
