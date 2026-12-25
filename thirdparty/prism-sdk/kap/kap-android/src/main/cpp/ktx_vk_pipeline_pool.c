#include "ktx_vk_pipeline_pool.h"

#include <android/log.h>
#include <stdlib.h>

#define KTX_VK_LOG_TAG "KtxAnimVk"
#define KTX_LOGI(...) __android_log_print(ANDROID_LOG_INFO, KTX_VK_LOG_TAG, __VA_ARGS__)
#define KTX_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, KTX_VK_LOG_TAG, __VA_ARGS__)

static const uint32_t kColorFrag[] =
#include "ktx_color_frag.inc"
;
enum {
    kVertexFloats = 6,
    kVertexStride = kVertexFloats * sizeof(float),
    kVertexOffsetUvAlpha = 2 * sizeof(float),
    kVertexOffsetUvRgb = 4 * sizeof(float),
    kSequenceSubpass = 0,
};
static const VkSampleCountFlagBits kSequenceSamples = VK_SAMPLE_COUNT_1_BIT;

struct ktx_vk_pipeline_format {
    VkFormat format;
    VkRenderPass renderPass;
    VkPipeline pipelines[2];
    bool creating[2];
    ktx_vk_pipeline_format *next;
};

static bool check(VkResult result, const char *what) {
    if (result == VK_SUCCESS) return true;
    KTX_LOGE("%s failed: %d", what, (int) result);
    return false;
}

static bool create_layouts(ktx_vk_pipeline_pool *pool) {
    const VkDescriptorSetLayoutBinding binding = {
            .binding = 0,
            .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .descriptorCount = 1,
            .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT,
            .pImmutableSamplers = NULL,
    };
    const VkDescriptorSetLayoutCreateInfo setLayoutInfo = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .bindingCount = 1,
            .pBindings = &binding,
    };
    if (!check(vkCreateDescriptorSetLayout(pool->device, &setLayoutInfo, NULL, &pool->setLayout),
               "seqSetLayout")) return false;
    for (unsigned variant = 0; variant < 2; ++variant) {
        const VkPushConstantRange pushRange = {
                .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT,
                .offset = 0,
                .size = variant ? (uint32_t) sizeof(ColorPush) : (uint32_t) sizeof(uint32_t),
        };
        const VkPipelineLayoutCreateInfo layoutInfo = {
                .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
                .setLayoutCount = 1,
                .pSetLayouts = &pool->setLayout,
                .pushConstantRangeCount = 1,
                .pPushConstantRanges = &pushRange,
        };
        if (!check(vkCreatePipelineLayout(pool->device, &layoutInfo, NULL, &pool->layouts[variant]),
                   "seqPipelineLayout")) return false;
    }
    return true;
}

static bool create_sampler(ktx_vk_pipeline_pool *pool) {
    const VkSamplerCreateInfo samplerInfo = {
            .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
            .magFilter = VK_FILTER_LINEAR,
            .minFilter = VK_FILTER_LINEAR,
            .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST,
            .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
            .mipLodBias = 0.f,
            .anisotropyEnable = VK_FALSE,
            .maxAnisotropy = 1.f,
            .compareEnable = VK_FALSE,
            .compareOp = VK_COMPARE_OP_ALWAYS,
            .minLod = 0.f,
            .maxLod = 0.f,
            .borderColor = VK_BORDER_COLOR_FLOAT_OPAQUE_BLACK,
            .unnormalizedCoordinates = VK_FALSE,
    };
    return check(vkCreateSampler(pool->device, &samplerInfo, NULL, &pool->sampler), "seqSampler");
}

bool ktx_vk_pipeline_pool_init(ktx_vk_pipeline_pool *pool, VkDevice device,
                               VkShaderModule vertModule, VkShaderModule fragModule) {
    *pool = (ktx_vk_pipeline_pool) {0};
    if (pthread_mutex_init(&pool->mutex, NULL) != 0) return false;
    if (pthread_cond_init(&pool->changed, NULL) != 0) {
        pthread_mutex_destroy(&pool->mutex);
        return false;
    }
    pool->device = device;
    pool->vertModule = vertModule;
    pool->fragModule = fragModule;
    // Flags=0 keeps Vulkan's internal synchronization for concurrent pipeline compilation.
    const VkPipelineCacheCreateInfo cacheInfo = {.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    if (!check(vkCreatePipelineCache(device, &cacheInfo, NULL, &pool->cache), "pipelineCache")) {
        pool->cache = VK_NULL_HANDLE;
    }
    if (!create_layouts(pool) || !create_sampler(pool)) {
        ktx_vk_pipeline_pool_destroy(pool);
        return false;
    }
    KTX_LOGI("pipeline_pool ready cache=%d set_layouts=1 pipeline_layouts=2 samplers=1", pool->cache != VK_NULL_HANDLE);
    return true;
}

static VkRenderPass create_render_pass(VkDevice device, VkFormat format) {
    const VkAttachmentDescription color = {
            .format = format,
            .samples = kSequenceSamples,
            .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
            .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
            .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
            .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
    };
    const VkAttachmentReference colorRef = {
            .attachment = 0,
            .layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
    };
    const VkSubpassDescription subpass = {
            .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
            .colorAttachmentCount = 1,
            .pColorAttachments = &colorRef,
    };
    const VkSubpassDependency dependency = {
            .srcSubpass = VK_SUBPASS_EXTERNAL,
            .dstSubpass = kSequenceSubpass,
            .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
    };
    const VkRenderPassCreateInfo createInfo = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
            .attachmentCount = 1,
            .pAttachments = &color,
            .subpassCount = 1,
            .pSubpasses = &subpass,
            .dependencyCount = 1,
            .pDependencies = &dependency,
    };
    VkRenderPass renderPass = VK_NULL_HANDLE;
    if (!check(vkCreateRenderPass(device, &createInfo, NULL, &renderPass), "renderPass")) return VK_NULL_HANDLE;
    return renderPass;
}

static ktx_vk_pipeline_format *get_format_locked(ktx_vk_pipeline_pool *pool, VkFormat format) {
    // This pool constructs the canonical render pass (one color attachment, 1 sample, subpass 0).
    for (ktx_vk_pipeline_format *entry = pool->formats; entry; entry = entry->next) {
        if (entry->format == format) return entry;
    }
    ktx_vk_pipeline_format *entry = calloc(1, sizeof(*entry));
    if (!entry) return NULL;
    entry->renderPass = create_render_pass(pool->device, format);
    if (!entry->renderPass) {
        free(entry);
        return NULL;
    }
    entry->format = format;
    entry->next = pool->formats;
    pool->formats = entry;
    ++pool->renderPasses;
    return entry;
}

VkRenderPass ktx_vk_pipeline_pool_render_pass(ktx_vk_pipeline_pool *pool, VkFormat format) {
    pthread_mutex_lock(&pool->mutex);
    ktx_vk_pipeline_format *entry = get_format_locked(pool, format);
    const VkRenderPass renderPass = entry ? entry->renderPass : VK_NULL_HANDLE;
    pthread_mutex_unlock(&pool->mutex);
    return renderPass;
}

static VkPipeline create_graphics_pipeline(ktx_vk_pipeline_pool *pool, VkRenderPass renderPass, bool color,
                                           bool *cacheUsed) {
    VkShaderModule colorModule = VK_NULL_HANDLE;
    if (color) {
        const VkShaderModuleCreateInfo colorInfo = {
                .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                .codeSize = sizeof(kColorFrag), .pCode = kColorFrag,
        };
        if (!check(vkCreateShaderModule(pool->device, &colorInfo, NULL, &colorModule), "colorShader")) {
            return VK_NULL_HANDLE;
        }
    }
    const VkPipelineShaderStageCreateInfo stages[2] = {
            {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                    .stage = VK_SHADER_STAGE_VERTEX_BIT,
                    .module = pool->vertModule,
                    .pName = "main"},
            {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                    .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
                    .module = color ? colorModule : pool->fragModule,
                    .pName = "main"},
    };
    const VkVertexInputBindingDescription binding = {
            .binding = 0,
            .stride = kVertexStride,
            .inputRate = VK_VERTEX_INPUT_RATE_VERTEX,
    };
    const VkVertexInputAttributeDescription attributes[3] = {
            {.location = 0, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT, .offset = 0},
            {.location = 1, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT,
                    .offset = kVertexOffsetUvAlpha},
            {.location = 2, .binding = 0, .format = VK_FORMAT_R32G32_SFLOAT,
                    .offset = kVertexOffsetUvRgb},
    };
    const VkPipelineVertexInputStateCreateInfo vertexInput = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
            .vertexBindingDescriptionCount = 1,
            .pVertexBindingDescriptions = &binding,
            .vertexAttributeDescriptionCount = 3,
            .pVertexAttributeDescriptions = attributes,
    };
    const VkPipelineInputAssemblyStateCreateInfo assembly = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
            .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP,
    };
    const VkPipelineViewportStateCreateInfo viewport = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
            .viewportCount = 1,
            .scissorCount = 1,
    };
    const VkPipelineRasterizationStateCreateInfo raster = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
            .polygonMode = VK_POLYGON_MODE_FILL,
            .cullMode = VK_CULL_MODE_NONE,
            .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE,
            .lineWidth = 1.f,
    };
    const VkPipelineMultisampleStateCreateInfo multisample = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
            .rasterizationSamples = kSequenceSamples,
    };
    const VkPipelineColorBlendAttachmentState blendAttachment = {
            .blendEnable = VK_FALSE,
            .srcColorBlendFactor = VK_BLEND_FACTOR_ONE,
            .dstColorBlendFactor = VK_BLEND_FACTOR_ZERO,
            .colorBlendOp = VK_BLEND_OP_ADD,
            .srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE,
            .dstAlphaBlendFactor = VK_BLEND_FACTOR_ZERO,
            .alphaBlendOp = VK_BLEND_OP_ADD,
            .colorWriteMask = (VkColorComponentFlags)(
                    VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                    VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT),
    };
    const VkPipelineColorBlendStateCreateInfo blend = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
            .logicOpEnable = VK_FALSE,
            .logicOp = VK_LOGIC_OP_COPY,
            .attachmentCount = 1,
            .pAttachments = &blendAttachment,
    };
    const VkDynamicState dynamicStates[] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
    const VkPipelineDynamicStateCreateInfo dynamic = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
            .dynamicStateCount = 2,
            .pDynamicStates = dynamicStates,
    };
    const VkGraphicsPipelineCreateInfo pipelineInfo = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 2,
            .pStages = stages,
            .pVertexInputState = &vertexInput,
            .pInputAssemblyState = &assembly,
            .pViewportState = &viewport,
            .pRasterizationState = &raster,
            .pMultisampleState = &multisample,
            .pColorBlendState = &blend,
            .pDynamicState = &dynamic,
            .layout = pool->layouts[color],
            .renderPass = renderPass,
            .subpass = kSequenceSubpass,
            .basePipelineIndex = -1,
    };
    VkPipeline pipeline = VK_NULL_HANDLE;
    *cacheUsed = pool->cache != VK_NULL_HANDLE;
    VkResult result = vkCreateGraphicsPipelines(pool->device, pool->cache, 1, &pipelineInfo, NULL, &pipeline);
    if (colorModule) vkDestroyShaderModule(pool->device, colorModule, NULL);
    if (!check(result, "seqPipeline")) {
        if (pipeline) vkDestroyPipeline(pool->device, pipeline, NULL);
        return VK_NULL_HANDLE;
    }
    return pipeline;
}

VkPipeline ktx_vk_pipeline_pool_pipeline(ktx_vk_pipeline_pool *pool, VkFormat format, bool color) {
    pthread_mutex_lock(&pool->mutex);
    ktx_vk_pipeline_format *entry = get_format_locked(pool, format);
    if (!entry) {
        pthread_mutex_unlock(&pool->mutex);
        return VK_NULL_HANDLE;
    }
    while (entry->creating[color]) pthread_cond_wait(&pool->changed, &pool->mutex);
    if (entry->pipelines[color]) {
        const VkPipeline pipeline = entry->pipelines[color];
        ++pool->hits;
        KTX_LOGI("pipeline_pool hit format=%d color=%d created=%u hits=%u", (int) format, color, pool->created, pool->hits);
        pthread_mutex_unlock(&pool->mutex);
        return pipeline;
    }
    entry->creating[color] = true;
    ++pool->attempts;
    pthread_mutex_unlock(&pool->mutex);

    // Different keys may compile concurrently; neither the pool nor queue mutex is held.
    bool cacheUsed = false;
    VkPipeline pipeline = create_graphics_pipeline(pool, entry->renderPass, color, &cacheUsed);

    pthread_mutex_lock(&pool->mutex);
    entry->pipelines[color] = pipeline;
    entry->creating[color] = false;
    if (pipeline) ++pool->created;
    if (cacheUsed) ++pool->cacheCalls;
    KTX_LOGI("pipeline_pool miss format=%d color=%d success=%d cache_used=%d created=%u hits=%u",
             (int) format, color, pipeline != VK_NULL_HANDLE, cacheUsed, pool->created, pool->hits);
    pthread_cond_broadcast(&pool->changed);
    pthread_mutex_unlock(&pool->mutex);
    return pipeline;
}

void ktx_vk_pipeline_pool_destroy(ktx_vk_pipeline_pool *pool) {
    if (!pool->device) return;
    KTX_LOGI("pipeline_pool close cache=%d render_passes=%u created=%u hits=%u attempts=%u cache_calls=%u",
             pool->cache != VK_NULL_HANDLE, pool->renderPasses, pool->created, pool->hits, pool->attempts,
             pool->cacheCalls);
    ktx_vk_pipeline_format *entry = pool->formats;
    while (entry) {
        for (unsigned variant = 0; variant < 2; ++variant) {
            if (entry->pipelines[variant]) vkDestroyPipeline(pool->device, entry->pipelines[variant], NULL);
        }
        vkDestroyRenderPass(pool->device, entry->renderPass, NULL);
        ktx_vk_pipeline_format *next = entry->next;
        free(entry);
        entry = next;
    }
    if (pool->sampler) vkDestroySampler(pool->device, pool->sampler, NULL);
    for (unsigned variant = 0; variant < 2; ++variant) {
        if (pool->layouts[variant]) vkDestroyPipelineLayout(pool->device, pool->layouts[variant], NULL);
    }
    if (pool->setLayout) vkDestroyDescriptorSetLayout(pool->device, pool->setLayout, NULL);
    if (pool->cache) vkDestroyPipelineCache(pool->device, pool->cache, NULL);
    pthread_cond_destroy(&pool->changed);
    pthread_mutex_destroy(&pool->mutex);
    *pool = (ktx_vk_pipeline_pool) {0};
}
