// Host: compile using the NDK include directories and generated shader include;
// use -ffunction-sections -fdata-sections and -Wl,--gc-sections to omit GPU-dependent entry points.
#include "../../main/cpp/ktx_vk_engine.c"

#include <assert.h>
#include <errno.h>
#include <stdio.h>

static unsigned suboptimalLogs;

int __android_log_print(int priority, const char *tag, const char *format, ...) {
    (void) priority;
    (void) tag;
    if (strstr(format, "VK_SUBOPTIMAL_KHR")) ++suboptimalLogs;
    return 0;
}

static ktx_shared_device shared;
static FrameSlot *activeSlot;
static VkSemaphore expectedRenderFinished;
static VkResult submitOutcome, presentOutcome, waitOutcome, idleOutcome;
static unsigned submitCalls, presentCalls, waitCalls, idleCalls, destroyCalls;
static bool drainExpected;
static bool onlyAcquireFence;
static VkResult pendingFenceOutcome;
static unsigned destroyedUploadBuffers, freedUploadMemory, unmappedUploadMemory;
static unsigned destroyedUploadFences, freedUploadCommands;
static VkResult acquireOutcome, swapchainOutcome;
static unsigned acquireCalls, createSwapchainCalls;
static uintptr_t nextWsiHandle = 100;
static bool submitFailureOnce;

static void check_queue_lock(bool locked) {
    int result = pthread_mutex_trylock(&shared.queueMutex);
    if (locked) {
        assert(result == EBUSY);
    } else {
        assert(result == 0);
        pthread_mutex_unlock(&shared.queueMutex);
    }
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit(VkQueue queue, uint32_t count,
                                            const VkSubmitInfo *submits, VkFence fence) {
    check_queue_lock(true);
    assert(queue == shared.graphicsQueue && count == 1 && fence == activeSlot->fence);
    assert(submits->waitSemaphoreCount == 1 && submits->pWaitSemaphores[0] == activeSlot->imageAvailable);
    assert(submits->commandBufferCount == (drainExpected ? 0u : 1u));
    assert(submits->signalSemaphoreCount == (drainExpected ? 0u : 1u));
    if (!drainExpected) assert(submits->pSignalSemaphores[0] == expectedRenderFinished);
    submitCalls++;
    const VkResult result = submitOutcome;
    if (submitFailureOnce) {
        assert(result != VK_SUCCESS && !drainExpected);
        submitFailureOnce = false;
        submitOutcome = VK_SUCCESS;
        drainExpected = true;
    }
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueuePresentKHR(VkQueue queue, const VkPresentInfoKHR *info) {
    check_queue_lock(true);
    assert(queue == shared.graphicsQueue && info->swapchainCount == 1 && info->pImageIndices[0] == 1);
    assert(info->waitSemaphoreCount == 1 && info->pWaitSemaphores[0] == expectedRenderFinished);
    presentCalls++;
    return presentOutcome;
}

VKAPI_ATTR VkResult VKAPI_CALL vkWaitForFences(VkDevice device, uint32_t count, const VkFence *fences,
                                               VkBool32 all, uint64_t timeout) {
    check_queue_lock(false);
    assert(device == shared.device && all == VK_TRUE);
    if (onlyAcquireFence) {
        assert(count == 1 && fences[0] == activeSlot->acquireFence && timeout == UINT64_MAX);
    } else {
        assert(count == 2 && fences[0] == activeSlot->fence && fences[1] == activeSlot->acquireFence);
    }
    waitCalls++;
    return waitOutcome;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueueWaitIdle(VkQueue queue) {
    check_queue_lock(true);
    assert(queue == shared.graphicsQueue);
    idleCalls++;
    return idleOutcome;
}

VKAPI_ATTR VkResult VKAPI_CALL vkDeviceWaitIdle(VkDevice device) {
    check_queue_lock(true);
    assert(device == shared.device);
    idleCalls++;
    return idleOutcome;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySemaphore(VkDevice device, VkSemaphore semaphore,
                                             const VkAllocationCallbacks *allocator) {
    check_queue_lock(false);
    assert(device == shared.device && allocator == NULL);
    if (onlyAcquireFence) {
        assert(waitCalls > 0 && semaphore == activeSlot->imageAvailable);
    } else {
        assert(idleCalls > 0);
    }
    destroyCalls++;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyFramebuffer(VkDevice device, VkFramebuffer framebuffer,
                                               const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && framebuffer && allocator == NULL && idleCalls > 0);
    check_queue_lock(false);
    destroyCalls++;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyImageView(VkDevice device, VkImageView view,
                                             const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && view && allocator == NULL && idleCalls > 0);
    check_queue_lock(false);
    destroyCalls++;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySwapchainKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && swapchain && allocator == NULL && idleCalls > 0);
    check_queue_lock(false);
    destroyCalls++;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
        VkPhysicalDevice physical, VkSurfaceKHR surface, VkSurfaceCapabilitiesKHR *caps) {
    assert(physical == shared.physical && surface);
    check_queue_lock(false);
    *caps = (VkSurfaceCapabilitiesKHR) {
        .minImageCount = 1,
        .maxImageCount = 2,
        .currentExtent = {64, 32},
        .currentTransform = VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR,
        .supportedTransforms = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR | VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR,
        .supportedCompositeAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
    };
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetPhysicalDeviceSurfaceFormatsKHR(
        VkPhysicalDevice physical, VkSurfaceKHR surface, uint32_t *count, VkSurfaceFormatKHR *formats) {
    assert(physical == shared.physical && surface && count);
    if (formats) formats[0] = (VkSurfaceFormatKHR) {VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR};
    *count = 1;
    return VK_SUCCESS;
}

static unsigned renderPassLookups, pipelineLookups;
static VkFormat lastPipelineFormat;
static bool lastPipelineColor;

VkRenderPass ktx_vk_pipeline_pool_render_pass(ktx_vk_pipeline_pool *pool, VkFormat format) {
    assert(pool == &shared.pipelinePool);
    check_queue_lock(false);
    ++renderPassLookups;
    return (VkRenderPass) (uintptr_t) (format + 1000);
}

VkPipeline ktx_vk_pipeline_pool_pipeline(ktx_vk_pipeline_pool *pool, VkFormat format, bool color) {
    assert(pool == &shared.pipelinePool);
    check_queue_lock(false);
    ++pipelineLookups;
    lastPipelineFormat = format;
    lastPipelineColor = color;
    return (VkPipeline) (uintptr_t) (format * 2 + color + 2000);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSwapchainKHR(VkDevice device, const VkSwapchainCreateInfoKHR *info,
                                                 const VkAllocationCallbacks *allocator, VkSwapchainKHR *swapchain) {
    assert(device == shared.device && info->surface && !allocator);
    assert(info->imageExtent.width == 64 && info->imageExtent.height == 32);
    assert(info->preTransform == VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR && !info->oldSwapchain);
    ++createSwapchainCalls;
    if (swapchainOutcome == VK_SUCCESS) *swapchain = (VkSwapchainKHR) nextWsiHandle++;
    return swapchainOutcome;
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetSwapchainImagesKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                     uint32_t *count, VkImage *images) {
    assert(device == shared.device && swapchain && count);
    if (images) {
        assert(*count == 2);
        for (unsigned i = 0; i < 2; ++i) images[i] = (VkImage) nextWsiHandle++;
    }
    *count = 2;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSemaphore(VkDevice device, const VkSemaphoreCreateInfo *info,
                                               const VkAllocationCallbacks *allocator, VkSemaphore *semaphore) {
    assert(device == shared.device && info->sType == VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO && !allocator);
    *semaphore = (VkSemaphore) nextWsiHandle++;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateImageView(VkDevice device, const VkImageViewCreateInfo *info,
                                               const VkAllocationCallbacks *allocator, VkImageView *view) {
    assert(device == shared.device && info->image && !allocator);
    *view = (VkImageView) nextWsiHandle++;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateFramebuffer(VkDevice device, const VkFramebufferCreateInfo *info,
                                                 const VkAllocationCallbacks *allocator, VkFramebuffer *framebuffer) {
    assert(device == shared.device && info->renderPass && info->pAttachments[0] && !allocator);
    *framebuffer = (VkFramebuffer) nextWsiHandle++;
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkResetFences(VkDevice device, uint32_t count, const VkFence *fences) {
    assert(device == shared.device && count == 2 && fences[0] == activeSlot->fence && fences[1] == activeSlot->acquireFence);
    return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL vkAcquireNextImageKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                   uint64_t timeout, VkSemaphore semaphore, VkFence fence,
                                                   uint32_t *index) {
    assert(device == shared.device && swapchain && timeout == kAcquireTimeoutNanos);
    assert(semaphore == activeSlot->imageAvailable && fence == activeSlot->acquireFence);
    check_queue_lock(false);
    ++acquireCalls;
    if (acquireOutcome == VK_SUCCESS || acquireOutcome == VK_SUBOPTIMAL_KHR) *index = 1;
    return acquireOutcome;
}

static void check_submission_and_retirement(void) {
    assert(pthread_mutex_init(&shared.queueMutex, NULL) == 0);
    shared.device = (VkDevice)(uintptr_t)1;
    shared.graphicsQueue = (VkQueue)(uintptr_t)2;
    ktx_engine engine = {.shared = &shared, .swapchain = (VkSwapchainKHR)(uintptr_t)3};
    FrameSlot *slot = &engine.frames[0];
    activeSlot = slot;
    *slot = (FrameSlot){.fence = (VkFence)(uintptr_t)4, .acquireFence = (VkFence)(uintptr_t)5,
                        .imageAvailable = (VkSemaphore)(uintptr_t)6};
    VkSemaphore finished[] = {(VkSemaphore)(uintptr_t)7, (VkSemaphore)(uintptr_t)8};
    engine.swapRenderFinished = finished;
    expectedRenderFinished = finished[1];

    VkResult result = VK_SUCCESS;
    assert(submit_present_pair(&engine, slot, 1, &result) == VK_SUCCESS && result == VK_SUCCESS);
    assert(submitCalls == 1 && presentCalls == 1);
    presentOutcome = VK_ERROR_OUT_OF_DATE_KHR;
    assert(submit_present_pair(&engine, slot, 1, &result) == VK_SUCCESS && result == VK_ERROR_OUT_OF_DATE_KHR);
    submitOutcome = VK_ERROR_OUT_OF_DEVICE_MEMORY;
    assert(submit_present_pair(&engine, slot, 1, &result) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(submitCalls == 3 && presentCalls == 2);
    check_queue_lock(false);

    slot->submitted = true;
    waitOutcome = VK_TIMEOUT;
    assert(!wait_retire_frame(&engine, slot, 0) && slot->submitted);
    waitOutcome = VK_SUCCESS;
    assert(wait_retire_frame(&engine, slot, 0) && !slot->submitted);

    engine.swapchainWork = true;
    slot->acquired = true;
    drainExpected = true;
    submitOutcome = VK_SUCCESS;
    assert(retire_output(&engine, false));
    assert(!slot->acquired && !slot->submitted && idleCalls == 1 && destroyCalls == 0);

    slot->acquired = true;
    onlyAcquireFence = true;
    submitOutcome = VK_ERROR_OUT_OF_DEVICE_MEMORY;
    waitOutcome = VK_ERROR_OUT_OF_HOST_MEMORY;
    assert(!retire_output(&engine, false));
    assert(slot->acquired && slot->imageAvailable && idleCalls == 1 && destroyCalls == 0);
    waitOutcome = VK_SUCCESS;
    assert(retire_output(&engine, false));
    assert(!slot->acquired && !slot->imageAvailable && idleCalls == 2 && destroyCalls == 1);

    onlyAcquireFence = false;
    engine.swapImageCount = 2;
    engine.swapRenderFinished = malloc(sizeof(finished));
    engine.swapViews = calloc(2, sizeof(*engine.swapViews));
    engine.framebuffers = calloc(2, sizeof(*engine.framebuffers));
    assert(engine.swapRenderFinished && engine.swapViews && engine.framebuffers);
    memcpy(engine.swapRenderFinished, finished, sizeof(finished));
    engine.swapViews[0] = (VkImageView)(uintptr_t)9;
    engine.framebuffers[0] = (VkFramebuffer)(uintptr_t)10;
    idleOutcome = VK_ERROR_OUT_OF_HOST_MEMORY;
    assert(!destroy_swapchain(&engine, false));
    assert(engine.swapchain && engine.swapRenderFinished && destroyCalls == 1);
    idleOutcome = VK_SUCCESS;
    assert(destroy_swapchain(&engine, true));
    assert(!engine.swapchain && !engine.swapRenderFinished && !engine.swapchainWork && destroyCalls == 6);
    pthread_mutex_destroy(&shared.queueMutex);
}

static FrameSlot *next_frame(ktx_engine *engine) {
    FrameSlot *slot = &engine->frames[engine->frameIndex];
    activeSlot = slot;
    assert(!slot->acquired && !slot->submitted);
    slot->preparedRead.valid = true;
    return slot;
}

static uint32_t acquire_for_present(ktx_engine *engine, FrameSlot *slot) {
    uint32_t imageIndex = 0;
    assert(acquire_frame(engine, slot, &imageIndex));
    assert(imageIndex == 1 && slot->acquired && engine->swapchainWork);
    expectedRenderFinished = engine->swapRenderFinished[imageIndex];
    return imageIndex;
}

static void check_present_results(void) {
    assert(pthread_mutex_init(&shared.queueMutex, NULL) == 0);
    shared.physical = (VkPhysicalDevice)(uintptr_t)3;
    ktx_engine engine = {
        .shared = &shared,
        .surface = (VkSurfaceKHR)(uintptr_t)4,
        .window = (ANativeWindow *)(uintptr_t)5,
        .seqImage = (VkImage)(uintptr_t)6,
        .seqLayers = 1,
    };
    for (unsigned i = 0; i < kFramesInFlight; ++i) {
        engine.frames[i].fence = (VkFence) nextWsiHandle++;
        engine.frames[i].acquireFence = (VkFence) nextWsiHandle++;
        engine.frames[i].imageAvailable = (VkSemaphore) nextWsiHandle++;
    }
    drainExpected = false;
    submitOutcome = waitOutcome = idleOutcome = swapchainOutcome = VK_SUCCESS;
    acquireCalls = createSwapchainCalls = submitCalls = presentCalls = idleCalls = destroyCalls = suboptimalLogs = 0;
    assert(create_swapchain(&engine, 64, 32));
    ktx_output_binding_record_success(&engine.outputBinding, engine.window, 64, 32);
    VkSwapchainKHR initialSwapchain = engine.swapchain;
    assert(ready_internal(&engine) && createSwapchainCalls == 1);

    const VkResult accepted[] = {VK_SUCCESS, VK_SUBOPTIMAL_KHR, VK_SUBOPTIMAL_KHR};
    for (unsigned i = 0; i < sizeof(accepted) / sizeof(accepted[0]); ++i) {
        acquireOutcome = presentOutcome = accepted[i];
        FrameSlot *slot = next_frame(&engine);
        uint32_t imageIndex = acquire_for_present(&engine, slot);
        assert(submit_and_present(&engine, slot, imageIndex));
        assert(!slot->acquired && slot->submitted && !slot->preparedRead.valid);
        assert(engine.frameIndex == (i + 1) % kFramesInFlight);
        assert(engine.swapchain == initialSwapchain && ready_internal(&engine));
        assert(ktx_output_binding_can_reuse(&engine.outputBinding, engine.window, 64, 32, true));
        assert(wait_retire_frame(&engine, slot, 0));
    }
    assert(!ktx_output_binding_can_reuse(&engine.outputBinding, engine.window, 32, 64, true));
    assert(acquireCalls == 3 && submitCalls == 3 && presentCalls == 3 && createSwapchainCalls == 1);
    assert(idleCalls == 0 && destroyCalls == 0 && suboptimalLogs == 1);

    FrameSlot *slot = next_frame(&engine);
    acquireOutcome = VK_SUCCESS;
    presentOutcome = VK_ERROR_OUT_OF_DATE_KHR;
    uint32_t imageIndex = acquire_for_present(&engine, slot);
    assert(!submit_and_present(&engine, slot, imageIndex));
    assert(!slot->acquired && !slot->submitted && !slot->preparedRead.valid);
    assert(engine.frameIndex == 1 && engine.swapchain != initialSwapchain && ready_internal(&engine));
    assert(!engine.suboptimalLogged && !engine.outputBinding.window);
    assert(idleCalls == 1 && destroyCalls == 7 && createSwapchainCalls == 2);

    slot = next_frame(&engine);
    presentOutcome = VK_SUBOPTIMAL_KHR;
    imageIndex = acquire_for_present(&engine, slot);
    assert(submit_and_present(&engine, slot, imageIndex));
    assert(suboptimalLogs == 2 && wait_retire_frame(&engine, slot, 0));

    slot = next_frame(&engine);
    acquireOutcome = VK_TIMEOUT;
    assert(!acquire_frame(&engine, slot, &imageIndex));
    assert(!slot->acquired && !slot->submitted && slot->preparedRead.valid && ready_internal(&engine));
    assert(engine.frameIndex == 2 && submitCalls == 5 && presentCalls == 5 && createSwapchainCalls == 2);

    acquireOutcome = VK_ERROR_OUT_OF_DATE_KHR;
    assert(!acquire_frame(&engine, slot, &imageIndex));
    assert(!slot->acquired && !slot->submitted && slot->preparedRead.valid && ready_internal(&engine));
    assert(engine.frameIndex == 2 && idleCalls == 2 && destroyCalls == 14 && createSwapchainCalls == 3);

    acquireOutcome = VK_SUCCESS;
    imageIndex = acquire_for_present(&engine, slot);
    submitOutcome = VK_ERROR_OUT_OF_DEVICE_MEMORY;
    submitFailureOnce = true;
    assert(!submit_and_present(&engine, slot, imageIndex));
    assert(!slot->acquired && !slot->submitted && slot->preparedRead.valid && ready_internal(&engine));
    assert(engine.frameIndex == 2 && submitCalls == 7 && presentCalls == 5);
    assert(idleCalls == 3 && destroyCalls == 21 && createSwapchainCalls == 4);
    drainExpected = false;

    ktx_output_binding_record_success(&engine.outputBinding, engine.window, 64, 32);
    slot = next_frame(&engine);
    presentOutcome = VK_ERROR_DEVICE_LOST;
    imageIndex = acquire_for_present(&engine, slot);
    assert(!submit_and_present(&engine, slot, imageIndex));
    assert(!slot->acquired && slot->submitted && !slot->preparedRead.valid);
    assert(engine.frameIndex == 0 && engine.outputInvalid && !ready_internal(&engine) && !engine.outputBinding.window);
    assert(idleCalls == 3 && destroyCalls == 21 && createSwapchainCalls == 4 && presentCalls == 6);

    waitOutcome = idleOutcome = VK_ERROR_DEVICE_LOST;
    assert(destroy_swapchain(&engine, false));
    assert(!slot->submitted && !engine.swapchain && idleCalls == 4 && destroyCalls == 28);
    waitOutcome = idleOutcome = VK_SUCCESS;
    assert(create_swapchain(&engine, 64, 32));
    ktx_output_binding_record_success(&engine.outputBinding, engine.window, 64, 32);
    slot = next_frame(&engine);
    acquireOutcome = VK_ERROR_DEVICE_LOST;
    assert(!acquire_frame(&engine, slot, &imageIndex));
    assert(!slot->acquired && !slot->submitted && slot->preparedRead.valid && engine.outputInvalid);
    assert(!engine.outputBinding.window && engine.frameIndex == 0 && createSwapchainCalls == 5);
    assert(destroy_swapchain(&engine, false));

    assert(create_swapchain(&engine, 64, 32));
    ktx_output_binding_record_success(&engine.outputBinding, engine.window, 64, 32);
    acquireOutcome = VK_SUCCESS;
    presentOutcome = VK_ERROR_OUT_OF_DATE_KHR;
    swapchainOutcome = VK_ERROR_SURFACE_LOST_KHR;
    imageIndex = acquire_for_present(&engine, slot);
    assert(!submit_and_present(&engine, slot, imageIndex));
    assert(!slot->acquired && !slot->submitted && !slot->preparedRead.valid);
    assert(!engine.swapchain && engine.outputInvalid && !engine.outputBinding.window && !ready_internal(&engine));
    assert(createSwapchainCalls == 7);
    pthread_mutex_destroy(&shared.queueMutex);
}

VKAPI_ATTR VkResult VKAPI_CALL vkGetFenceStatus(VkDevice device, VkFence fence) {
    assert(device == shared.device && fence);
    check_queue_lock(false);
    return pendingFenceOutcome;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyFence(VkDevice device, VkFence fence,
                                         const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && fence && !allocator);
    ++destroyedUploadFences;
}

VKAPI_ATTR void VKAPI_CALL vkFreeCommandBuffers(VkDevice device, VkCommandPool pool,
                                               uint32_t count, const VkCommandBuffer *commands) {
    assert(device == shared.device && pool && count == 1 && commands[0]);
    ++freedUploadCommands;
}

VKAPI_ATTR void VKAPI_CALL vkUnmapMemory(VkDevice device, VkDeviceMemory memory) {
    assert(device == shared.device && memory);
    ++unmappedUploadMemory;
}

VKAPI_ATTR void VKAPI_CALL vkDestroyBuffer(VkDevice device, VkBuffer buffer,
                                          const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && buffer && !allocator);
    ++destroyedUploadBuffers;
}

VKAPI_ATTR void VKAPI_CALL vkFreeMemory(VkDevice device, VkDeviceMemory memory,
                                       const VkAllocationCallbacks *allocator) {
    assert(device == shared.device && memory && !allocator);
    ++freedUploadMemory;
}

static void check_pool_accounting(void) {
    assert(pthread_mutex_init(&shared.queueMutex, NULL) == 0);
    ktx_engine engine = {
        .shared = &shared,
        .seqAllocationBytes = 32 * 1024,
        .vertexAllocationBytes = 256,
        .cmdPool = (VkCommandPool)(uintptr_t)1,
    };
    FrameSlot *slot = &engine.frames[0];
    activeSlot = slot;
    *slot = (FrameSlot) {
        .fence = (VkFence)(uintptr_t)2,
        .acquireFence = (VkFence)(uintptr_t)3,
        .uploadBuffer = (VkBuffer)(uintptr_t)4,
        .uploadMemory = (VkDeviceMemory)(uintptr_t)5,
        .uploadMapped = (void *)(uintptr_t)6,
        .uploadAllocationBytes = 4096,
    };
    const uint64_t textureBytes = engine.seqAllocationBytes + engine.vertexAllocationBytes;
    assert(ktx_engine_resident_bytes(NULL) == 0);
    assert(ktx_engine_resident_bytes(&engine) == textureBytes + 4096);
    engine.swapchain = (VkSwapchainKHR)(uintptr_t)7;
    assert(!ktx_engine_trim_upload_resources(&engine));
    engine.swapchain = VK_NULL_HANDLE;
    slot->acquired = true;
    assert(!ktx_engine_trim_upload_resources(&engine));
    slot->acquired = false;
    slot->submitted = true;
    waitOutcome = VK_ERROR_OUT_OF_HOST_MEMORY;
    assert(!ktx_engine_trim_upload_resources(&engine));
    assert(destroyedUploadBuffers == 0 && ktx_engine_resident_bytes(&engine) == textureBytes + 4096);
    waitOutcome = VK_SUCCESS;
    assert(ktx_engine_trim_upload_resources(&engine));
    assert(destroyedUploadBuffers == 1 && freedUploadMemory == 1 && unmappedUploadMemory == 1);
    assert(ktx_engine_resident_bytes(&engine) == textureBytes);

    bool completed;
    const unsigned previousIdle = idleCalls;
    assert(initial_submission_retired(&engine, VK_SUCCESS, &completed) && completed);
    assert(initial_submission_retired(&engine, VK_ERROR_DEVICE_LOST, &completed) && !completed);
    assert(idleCalls == previousIdle);
    engine.pendingUploadStaging = (ktx_vk_staging_resource) {
        .buffer = (VkBuffer)(uintptr_t)8,
        .memory = (VkDeviceMemory)(uintptr_t)9,
        .mapped = (void *)(uintptr_t)10,
        .allocationBytes = 8192,
    };
    engine.pendingUploadFence = (VkFence)(uintptr_t)11;
    engine.pendingUploadCommand = (VkCommandBuffer)(uintptr_t)12;
    pendingFenceOutcome = VK_NOT_READY;
    idleOutcome = VK_ERROR_OUT_OF_DEVICE_MEMORY;
    assert(!ktx_engine_trim_upload_resources(&engine));
    assert(engine.pendingUploadFence && destroyedUploadFences == 0 && freedUploadCommands == 0);
    assert(ktx_engine_resident_bytes(&engine) == textureBytes + 8192);
    idleOutcome = VK_SUCCESS;
    assert(ktx_engine_trim_upload_resources(&engine));
    assert(!engine.pendingUploadFence && destroyedUploadFences == 1 && freedUploadCommands == 1);
    assert(destroyedUploadBuffers == 2 && freedUploadMemory == 2 && unmappedUploadMemory == 2);
    assert(ktx_engine_resident_bytes(&engine) == textureBytes);
    engine.seqAllocationBytes = UINT64_MAX;
    assert(ktx_engine_resident_bytes(&engine) == UINT64_MAX);
    pthread_mutex_destroy(&shared.queueMutex);
}

static void check_pipeline_bindings(void) {
    assert(pthread_mutex_init(&shared.queueMutex, NULL) == 0);
    renderPassLookups = pipelineLookups = 0;
    ktx_engine engine = {.shared = &shared, .seqPipelineLayout = (VkPipelineLayout)(uintptr_t)1};
    assert(!ensure_pipeline(&engine));
    assert(ensure_render_pass(&engine, VK_FORMAT_R8G8B8A8_UNORM));
    assert(ensure_pipeline(&engine));
    const VkPipeline first = engine.seqPipeline;
    assert(pipelineLookups == 1 && renderPassLookups == 1);
    assert(lastPipelineFormat == VK_FORMAT_R8G8B8A8_UNORM && !lastPipelineColor);
    assert(ensure_render_pass(&engine, VK_FORMAT_R8G8B8A8_UNORM));
    assert(ensure_pipeline(&engine) && engine.seqPipeline == first);
    assert(pipelineLookups == 1 && renderPassLookups == 1);
    assert(ensure_render_pass(&engine, VK_FORMAT_B8G8R8A8_UNORM) && !engine.seqPipeline);
    assert(ensure_pipeline(&engine) && engine.seqPipeline != first);
    assert(lastPipelineFormat == VK_FORMAT_B8G8R8A8_UNORM && !lastPipelineColor);
    ktx_engine tinted = {.shared = &shared, .colorEnabled = true,
                         .seqPipelineLayout = (VkPipelineLayout)(uintptr_t)2};
    assert(ensure_render_pass(&tinted, VK_FORMAT_R8G8B8A8_UNORM));
    assert(ensure_pipeline(&tinted) && tinted.seqPipeline != first);
    assert(lastPipelineFormat == VK_FORMAT_R8G8B8A8_UNORM && lastPipelineColor);
    assert(renderPassLookups == 3 && pipelineLookups == 3);
    pthread_mutex_destroy(&shared.queueMutex);
}

static void put_u32(uint8_t *data, size_t offset, uint32_t value) {
    for (size_t i = 0; i < 4; i++) data[offset + i] = (uint8_t) (value >> (i * 8));
}

static void put_u64(uint8_t *data, size_t offset, uint64_t value) {
    put_u32(data, offset, (uint32_t) value);
    put_u32(data, offset + 4, (uint32_t) (value >> 32));
}

int main(void) {
    assert(layerBytesForFormat(VK_FORMAT_ASTC_4x4_UNORM_BLOCK, 13, 9) == 192);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_6x6_UNORM_BLOCK, 13, 9) == 96);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_8x8_UNORM_BLOCK, 13, 9) == 64);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_10x10_UNORM_BLOCK, 13, 9) == 32);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_12x12_UNORM_BLOCK, 13, 9) == 32);
    assert(layerBytesForFormat(VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK, 13, 9) == 192);
    assert(layerBytesForFormat(VK_FORMAT_R8G8B8A8_UNORM, 13, 9) == 468);
    assert(layerBytesForFormat(VK_FORMAT_UNDEFINED, 13, 9) == 0);
    assert(layerBytesForFormat(VK_FORMAT_R8G8B8A8_UNORM, UINT32_MAX, UINT32_MAX) == 0);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_4x4_UNORM_BLOCK, UINT32_MAX, UINT32_MAX) == 0);
    assert(layerBytesForFormat(VK_FORMAT_ASTC_4x4_UNORM_BLOCK, UINT32_MAX, 1) == UINT64_C(17179869184));

    uint8_t ktx[136] = {0xAB, 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, 0xBB, 0x0D, 0x0A, 0x1A, 0x0A};
    put_u32(ktx, 12, VK_FORMAT_ASTC_4x4_UNORM_BLOCK);
    put_u32(ktx, 20, 4);
    put_u32(ktx, 24, 4);
    put_u32(ktx, 32, 2);
    put_u32(ktx, 36, 1);
    put_u32(ktx, 40, 1);
    put_u64(ktx, 80, 104);
    put_u64(ktx, 88, 32);
    put_u64(ktx, 96, 32);
    KtxHeader header;
    assert(parseKtx2(ktx, sizeof(ktx), &header));
    assert(header.format == VK_FORMAT_ASTC_4x4_UNORM_BLOCK && header.width == 4 && header.height == 4);
    assert(header.layers == 2 && header.levelOffset == 104 && header.levelLength == 32);
    assert(!parseKtx2(NULL, sizeof(ktx), &header));
    assert(!parseKtx2(ktx, 103, &header));
    assert(!parseKtx2(ktx, sizeof(ktx) - 1, &header));
    put_u64(ktx, 80, UINT64_MAX - 15);
    assert(!parseKtx2(ktx, sizeof(ktx), &header));
    put_u64(ktx, 80, 104);
    put_u64(ktx, 88, UINT64_MAX - 1);
    put_u64(ktx, 96, UINT64_MAX - 1);
    assert(!parseKtx2(ktx, sizeof(ktx), &header));
    put_u64(ktx, 88, 32);
    put_u64(ktx, 96, 32);
    put_u32(ktx, 44, 2);
    assert(!parseKtx2(ktx, sizeof(ktx), &header));
    put_u32(ktx, 44, 0);
    put_u32(ktx, 32, 0);
    assert(!parseKtx2(ktx, sizeof(ktx), &header));

    ktx_engine engine = {0};
    const float rows[12] = {1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f, 7.0f, 8.0f, 9.0f, 10.0f, 11.0f, 12.0f};
    assert(!ktx_engine_set_hue_rows(&engine, rows, 11));
    assert(!engine.colorEnabled);
    assert(ktx_engine_set_hue_rows(&engine, rows, 12));
    assert(engine.colorEnabled && memcmp(engine.colorPush.rows, rows, sizeof(rows)) == 0);
    assert(engine.colorPush.layer == 0 && engine.colorPush.padding[0] == 0 &&
           engine.colorPush.padding[1] == 0 && engine.colorPush.padding[2] == 0);
    assert(offsetof(ColorPush, rows) == 16 && sizeof(ColorPush) == 64);
    check_submission_and_retirement();
    check_present_results();
    check_pool_accounting();
    check_pipeline_bindings();
    puts("engine geometry, KTX2 bounds, color push, queue scope, WSI retirement, pool accounting and pipeline bindings passed");
    return 0;
}
