#pragma once

#include <pthread.h>
#include <stdbool.h>
#include <vulkan/vulkan.h>

typedef struct ColorPush {
    uint32_t layer;
    uint32_t padding[3];
    float rows[12];
} ColorPush;
_Static_assert(sizeof(ColorPush) == 64, "Color push constant layout");

typedef struct ktx_vk_pipeline_format ktx_vk_pipeline_format;

typedef struct ktx_vk_pipeline_pool {
    VkDevice device;
    VkShaderModule vertModule;
    VkShaderModule fragModule;
    VkPipelineCache cache;
    VkDescriptorSetLayout setLayout;
    VkPipelineLayout layouts[2];
    VkSampler sampler;
    pthread_mutex_t mutex;
    pthread_cond_t changed;
    ktx_vk_pipeline_format *formats;
    unsigned renderPasses;
    unsigned created;
    unsigned hits;
    unsigned attempts;
    unsigned cacheCalls;
} ktx_vk_pipeline_pool;

bool ktx_vk_pipeline_pool_init(ktx_vk_pipeline_pool *pool, VkDevice device,
                               VkShaderModule vertModule, VkShaderModule fragModule);
void ktx_vk_pipeline_pool_destroy(ktx_vk_pipeline_pool *pool);
// Borrowed immutable handles are valid until the device's last reference retires.
VkRenderPass ktx_vk_pipeline_pool_render_pass(ktx_vk_pipeline_pool *pool, VkFormat format);
VkPipeline ktx_vk_pipeline_pool_pipeline(ktx_vk_pipeline_pool *pool, VkFormat format, bool color);
