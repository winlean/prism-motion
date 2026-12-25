#include "../../main/cpp/ktx_vk_pipeline_pool.c"

#include <assert.h>
#include <stdio.h>
#include <time.h>

#define HANDLE(type, value) ((type)(uintptr_t)(value))

static const VkDevice device = HANDLE(VkDevice, 1);
static const VkShaderModule vert = HANDLE(VkShaderModule, 2);
static const VkShaderModule frag = HANDLE(VkShaderModule, 3);
static const VkPipelineCache cache = HANDLE(VkPipelineCache, 4);
static const VkDescriptorSetLayout setLayout = HANDLE(VkDescriptorSetLayout, 5);
static const VkSampler sampler = HANDLE(VkSampler, 6);
static const VkShaderModule hue = HANDLE(VkShaderModule, 7);
static const VkPipelineLayout layout[2] = {HANDLE(VkPipelineLayout, 8), HANDLE(VkPipelineLayout, 9)};

static unsigned cacheCreates, cacheDestroys, setCreates, setDestroys;
static unsigned layoutCreates, layoutDestroys, samplerCreates, samplerDestroys;
static unsigned renderCreates, renderDestroys, shaderCreates, shaderDestroys;
static unsigned pipelineCreates, pipelineDestroys, activeCreates;
static bool blockCreates, failCache, failSampler, failNextPipeline;
static pthread_mutex_t gate = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t gateChanged = PTHREAD_COND_INITIALIZER;

int __android_log_print(int priority, const char *tag, const char *format, ...) {
    (void) priority;
    (void) tag;
    (void) format;
    return 0;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreatePipelineCache(VkDevice d, const VkPipelineCacheCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkPipelineCache *out) {
    assert(d == device && !allocator && info->flags == 0 && !info->initialDataSize && !info->pInitialData);
    ++cacheCreates;
    if (failCache) return VK_ERROR_OUT_OF_HOST_MEMORY;
    *out = cache;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipelineCache(VkDevice d, VkPipelineCache handle,
        const VkAllocationCallbacks *allocator) {
    assert(d == device && handle == cache && !allocator);
    ++cacheDestroys;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateDescriptorSetLayout(VkDevice d, const VkDescriptorSetLayoutCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkDescriptorSetLayout *out) {
    assert(d == device && !allocator && info->bindingCount == 1);
    const VkDescriptorSetLayoutBinding *binding = info->pBindings;
    assert(binding->binding == 0 && binding->descriptorCount == 1 && !binding->pImmutableSamplers);
    assert(binding->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
    assert(binding->stageFlags == VK_SHADER_STAGE_FRAGMENT_BIT);
    ++setCreates;
    *out = setLayout;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyDescriptorSetLayout(VkDevice d, VkDescriptorSetLayout handle,
        const VkAllocationCallbacks *allocator) {
    assert(d == device && handle == setLayout && !allocator);
    ++setDestroys;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreatePipelineLayout(VkDevice d, const VkPipelineLayoutCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkPipelineLayout *out) {
    assert(d == device && !allocator && info->setLayoutCount == 1 && info->pSetLayouts[0] == setLayout);
    assert(info->pushConstantRangeCount == 1);
    const VkPushConstantRange *range = info->pPushConstantRanges;
    unsigned variant = layoutCreates++ % 2;
    assert(range->offset == 0 && range->stageFlags == VK_SHADER_STAGE_FRAGMENT_BIT);
    assert(range->size == (variant ? 64u : 4u));
    *out = layout[variant];
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipelineLayout(VkDevice d, VkPipelineLayout handle,
        const VkAllocationCallbacks *allocator) {
    assert(d == device && (handle == layout[0] || handle == layout[1]) && !allocator);
    ++layoutDestroys;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSampler(VkDevice d, const VkSamplerCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkSampler *out) {
    assert(d == device && !allocator && info->magFilter == VK_FILTER_LINEAR && info->minFilter == VK_FILTER_LINEAR);
    assert(info->mipmapMode == VK_SAMPLER_MIPMAP_MODE_NEAREST);
    assert(info->addressModeU == VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
    assert(info->addressModeV == info->addressModeU && info->addressModeW == info->addressModeU);
    assert(!info->anisotropyEnable && info->maxLod == 0.f && !info->unnormalizedCoordinates);
    if (failSampler) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    ++samplerCreates;
    *out = sampler;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySampler(VkDevice d, VkSampler handle, const VkAllocationCallbacks *allocator) {
    assert(d == device && handle == sampler && !allocator);
    ++samplerDestroys;
}

static VkRenderPass pass_for(VkFormat format) {
    return HANDLE(VkRenderPass, 100 + format);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateRenderPass(VkDevice d, const VkRenderPassCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkRenderPass *out) {
    assert(d == device && !allocator && info->attachmentCount == 1 && info->subpassCount == 1);
    assert(info->pAttachments[0].samples == VK_SAMPLE_COUNT_1_BIT);
    assert(info->pAttachments[0].loadOp == VK_ATTACHMENT_LOAD_OP_CLEAR);
    assert(info->pAttachments[0].finalLayout == VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
    const VkSubpassDescription *subpass = &info->pSubpasses[0];
    assert(subpass->pipelineBindPoint == VK_PIPELINE_BIND_POINT_GRAPHICS && subpass->colorAttachmentCount == 1);
    assert(subpass->pColorAttachments[0].attachment == 0 && !subpass->pDepthStencilAttachment);
    ++renderCreates;
    *out = pass_for(info->pAttachments[0].format);
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyRenderPass(VkDevice d, VkRenderPass handle, const VkAllocationCallbacks *allocator) {
    assert(d == device && handle && !allocator);
    ++renderDestroys;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateShaderModule(VkDevice d, const VkShaderModuleCreateInfo *info,
        const VkAllocationCallbacks *allocator, VkShaderModule *out) {
    assert(d == device && !allocator && info->codeSize > 20 && info->pCode[0] == 0x07230203u);
    ++shaderCreates;
    *out = hue;
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyShaderModule(VkDevice d, VkShaderModule handle, const VkAllocationCallbacks *allocator) {
    assert(d == device && handle == hue && !allocator);
    ++shaderDestroys;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateGraphicsPipelines(VkDevice d, VkPipelineCache usedCache, uint32_t count,
        const VkGraphicsPipelineCreateInfo *info, const VkAllocationCallbacks *allocator, VkPipeline *out) {
    assert(d == device && usedCache == (failCache ? VK_NULL_HANDLE : cache) && count == 1 && !allocator);
    assert(info->renderPass && info->subpass == 0 && info->stageCount == 2);
    assert(info->pStages[0].module == vert);
    const bool color = info->pStages[1].module == hue;
    assert(info->pStages[1].module == (color ? hue : frag) && info->layout == layout[color]);
    assert(info->pMultisampleState->rasterizationSamples == VK_SAMPLE_COUNT_1_BIT);
    assert(info->pVertexInputState->pVertexBindingDescriptions[0].stride == 24);
    assert(info->pVertexInputState->pVertexAttributeDescriptions[1].offset == 8);
    assert(info->pVertexInputState->pVertexAttributeDescriptions[2].offset == 16);
    assert(info->pInputAssemblyState->topology == VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP);
    assert(!info->pColorBlendState->pAttachments[0].blendEnable);
    assert(info->pDynamicState->dynamicStateCount == 2);
    assert(info->pDynamicState->pDynamicStates[0] == VK_DYNAMIC_STATE_VIEWPORT);
    assert(info->pDynamicState->pDynamicStates[1] == VK_DYNAMIC_STATE_SCISSOR);
    pthread_mutex_lock(&gate);
    *out = HANDLE(VkPipeline, 1000 + ++pipelineCreates);
    ++activeCreates;
    pthread_cond_broadcast(&gateChanged);
    while (blockCreates) pthread_cond_wait(&gateChanged, &gate);
    --activeCreates;
    const bool fail = failNextPipeline;
    failNextPipeline = false;
    pthread_mutex_unlock(&gate);
    return fail ? VK_ERROR_OUT_OF_DEVICE_MEMORY : VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyPipeline(VkDevice d, VkPipeline handle, const VkAllocationCallbacks *allocator) {
    assert(d == device && handle && !allocator);
    ++pipelineDestroys;
}

typedef struct Request {
    ktx_vk_pipeline_pool *pool;
    VkFormat format;
    bool color;
    VkPipeline result;
} Request;

static void *request_pipeline(void *arg) {
    Request *request = arg;
    request->result = ktx_vk_pipeline_pool_pipeline(request->pool, request->format, request->color);
    return NULL;
}

static void await_creates(unsigned count) {
    struct timespec deadline;
    assert(clock_gettime(CLOCK_REALTIME, &deadline) == 0);
    deadline.tv_sec += 5;
    pthread_mutex_lock(&gate);
    while (activeCreates < count) assert(pthread_cond_timedwait(&gateChanged, &gate, &deadline) == 0);
    pthread_mutex_unlock(&gate);
}

static void check_reuse_and_concurrency(void) {
    ktx_vk_pipeline_pool pool;
    assert(ktx_vk_pipeline_pool_init(&pool, device, vert, frag));
    assert(pool.cache == cache && pool.sampler == sampler && pool.setLayout == setLayout);
    const VkFormat rgba = VK_FORMAT_R8G8B8A8_UNORM, bgra = VK_FORMAT_B8G8R8A8_UNORM;
    assert(ktx_vk_pipeline_pool_render_pass(&pool, rgba) == pass_for(rgba));
    assert(ktx_vk_pipeline_pool_render_pass(&pool, rgba) == pass_for(rgba));
    assert(renderCreates == 1);

    enum { THREADS = 8 };
    pthread_t threads[THREADS];
    Request requests[THREADS];
    blockCreates = true;
    requests[0] = (Request) {&pool, rgba, false, VK_NULL_HANDLE};
    assert(pthread_create(&threads[0], NULL, request_pipeline, &requests[0]) == 0);
    await_creates(1);
    assert(pthread_mutex_trylock(&pool.mutex) == 0);
    pthread_mutex_unlock(&pool.mutex);
    for (unsigned i = 1; i < THREADS; ++i) {
        requests[i] = (Request) {&pool, rgba, i == 1, VK_NULL_HANDLE};
        assert(pthread_create(&threads[i], NULL, request_pipeline, &requests[i]) == 0);
    }
    await_creates(2);
    pthread_mutex_lock(&gate);
    assert(pipelineCreates == 2 && activeCreates == 2);
    blockCreates = false;
    pthread_cond_broadcast(&gateChanged);
    pthread_mutex_unlock(&gate);
    for (unsigned i = 0; i < THREADS; ++i) assert(pthread_join(threads[i], NULL) == 0);
    assert(requests[0].result && requests[1].result && requests[0].result != requests[1].result);
    for (unsigned i = 2; i < THREADS; ++i) assert(requests[i].result == requests[0].result);
    assert(pool.created == 2 && pool.hits == THREADS - 2 && pool.cacheCalls == 2);
    assert(shaderCreates == 1 && shaderDestroys == 1 && pipelineDestroys == 0);
    assert(ktx_vk_pipeline_pool_pipeline(&pool, rgba, false) == requests[0].result);

    failNextPipeline = true;
    assert(!ktx_vk_pipeline_pool_pipeline(&pool, bgra, false));
    assert(pipelineDestroys == 1 && pool.created == 2);
    const VkPipeline alternate = ktx_vk_pipeline_pool_pipeline(&pool, bgra, false);
    assert(alternate && alternate != requests[0].result && alternate != requests[1].result);
    assert(ktx_vk_pipeline_pool_render_pass(&pool, bgra) == pass_for(bgra));
    assert(pool.created == 3 && pool.attempts == 4 && pool.cacheCalls == 4 && pool.renderPasses == 2);
    assert(pipelineCreates == 4 && renderCreates == 2);
    ktx_vk_pipeline_pool_destroy(&pool);
    assert(!pool.device && pipelineDestroys == 4 && renderDestroys == 2);
    assert(cacheDestroys == 1 && setDestroys == 1 && layoutDestroys == 2 && samplerDestroys == 1);
    ktx_vk_pipeline_pool_destroy(&pool);
    assert(cacheDestroys == 1 && pipelineDestroys == 4);
}

static void check_failure_cleanup(void) {
    ktx_vk_pipeline_pool pool;
    failCache = true;
    assert(ktx_vk_pipeline_pool_init(&pool, device, vert, frag));
    assert(!pool.cache);
    assert(ktx_vk_pipeline_pool_pipeline(&pool, VK_FORMAT_R8G8B8A8_UNORM, false));
    assert(pool.created == 1 && pool.cacheCalls == 0);
    ktx_vk_pipeline_pool_destroy(&pool);
    assert(cacheCreates == 2 && cacheDestroys == 1 && pipelineCreates == pipelineDestroys);

    failCache = false;
    failSampler = true;
    assert(!ktx_vk_pipeline_pool_init(&pool, device, vert, frag));
    assert(!pool.device);
    assert(cacheCreates == 3 && cacheDestroys == 2);
    assert(setCreates == setDestroys && layoutCreates == layoutDestroys && samplerCreates == samplerDestroys);
    ktx_vk_pipeline_pool_destroy(&pool);
}

int main(void) {
    check_reuse_and_concurrency();
    check_failure_cleanup();
    puts("pipeline pool canonical keys, concurrent deduplication, cache, retry and destruction passed");
    return 0;
}
