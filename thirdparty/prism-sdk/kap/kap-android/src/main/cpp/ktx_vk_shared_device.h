#pragma once

#include <stdbool.h>
#include <pthread.h>
#include <vulkan/vulkan.h>

#include "ktx_vk_resource_pool.h"
#include "ktx_vk_pipeline_pool.h"

typedef struct ktx_shared_device {
    VkInstance instance;
    VkPhysicalDevice physical;
    VkDevice device;
    uint32_t graphicsQueueFamily;
    VkQueue graphicsQueue;
    VkShaderModule vertModule;
    VkShaderModule fragModule;
    VkPhysicalDeviceMemoryProperties memoryProps;
    bool astcSupported;
    bool etc2Supported;
    ktx_vk_resource_pool resourcePool;
    ktx_vk_pipeline_pool pipelinePool;

    // Vulkan queues require external synchronization for submit / present / idle.
    pthread_mutex_t queueMutex;
    int refCount;
} ktx_shared_device;

ktx_shared_device *ktx_shared_device_acquire(void);
void ktx_shared_device_release(void);
void ktx_shared_device_prewarm(void);
void ktx_shared_device_consume_prewarm(void);
