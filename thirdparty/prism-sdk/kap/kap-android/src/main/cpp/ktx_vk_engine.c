#include "ktx_vk_engine.h"

#include "ktx_queue_guard.h"
#include "ktx_output_binding.h"
#include "ktx_vk_shared_device.h"
#include "ktx_frame_read.h"

#include <android/log.h>
#include <android/native_window.h>
#include <vulkan/vulkan.h>
#include <zstd.h>

#include <stdlib.h>
#include <string.h>
#include <time.h>

#define KTX_VK_LOG_TAG "KtxAnimVk"
#define KTX_LOGI(...) __android_log_print(ANDROID_LOG_INFO, KTX_VK_LOG_TAG, __VA_ARGS__)
#define KTX_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, KTX_VK_LOG_TAG, __VA_ARGS__)

enum { kFramesInFlight = 3 };
// Bound acquire so a lost / occluded Surface cannot hold the queue lock forever.
// 限制 acquire 等待，避免丢失 / 被遮挡的 Surface 永久占住队列锁。
// Never hold the shared queue lock waiting for a compositor buffer.
static const uint64_t kAcquireTimeoutNanos = 0;

static bool check(VkResult result, const char *what) {
    if (result == VK_SUCCESS) return true;
    KTX_LOGE("%s failed: %d", what, (int) result);
    return false;
}

static uint32_t findMemoryType(
        const VkPhysicalDeviceMemoryProperties *props,
        uint32_t typeBits,
        VkMemoryPropertyFlags required) {
    for (uint32_t index = 0; index < props->memoryTypeCount; index++) {
        if ((typeBits & (1u << index)) == 0) continue;
        if ((props->memoryTypes[index].propertyFlags & required) == required) {
            return index;
        }
    }
    return UINT32_MAX;
}

static uint32_t readU32(const uint8_t *data, size_t offset) {
    return (uint32_t) data[offset] | ((uint32_t) data[offset + 1] << 8) |
           ((uint32_t) data[offset + 2] << 16) | ((uint32_t) data[offset + 3] << 24);
}

static uint64_t readU64(const uint8_t *data, size_t offset) {
    return (uint64_t) readU32(data, offset) |
           ((uint64_t) readU32(data, offset + 4) << 32);
}

typedef struct KtxHeader {
    VkFormat format;
    uint32_t width;
    uint32_t height;
    uint32_t layers;
    uint64_t levelOffset;
    uint64_t levelLength;
} KtxHeader;

static bool parseKtx2(const uint8_t *data, size_t length, KtxHeader *out) {
    static const uint8_t kMagic[12] = {
            0xAB, 0x4B, 0x54, 0x58, 0x20, 0x32,
            0x30, 0xBB, 0x0D, 0x0A, 0x1A, 0x0A,
    };
    if (!data || length < 104 || memcmp(data, kMagic, sizeof(kMagic)) != 0) {
        KTX_LOGE("not a KTX2 file");
        return false;
    }
    const uint32_t vkFormat = readU32(data, 12);
    const uint32_t width = readU32(data, 20);
    const uint32_t height = readU32(data, 24);
    const uint32_t depth = readU32(data, 28);
    const uint32_t layers = readU32(data, 32);
    const uint32_t faces = readU32(data, 36);
    const uint32_t levels = readU32(data, 40);
    const uint32_t supercompression = readU32(data, 44);
    const uint64_t levelOffset = readU64(data, 80);
    const uint64_t levelLength = readU64(data, 88);
    const uint64_t uncompressedLength = readU64(data, 96);
    if (width == 0 || height == 0 || layers == 0 || faces != 1 || levels != 1 ||
        (depth != 0 && depth != 1) || supercompression != 0 ||
        levelLength == 0 || levelLength % layers != 0 ||
        (uncompressedLength != 0 && uncompressedLength != levelLength) ||
        levelOffset < 104 || levelOffset > length || levelLength > length - levelOffset) {
        KTX_LOGE("unsupported KTX2 geometry/format");
        return false;
    }
    out->format = (VkFormat)(vkFormat);
    out->width = width;
    out->height = height;
    out->layers = layers;
    out->levelOffset = levelOffset;
    out->levelLength = levelLength;
    return true;
}

static bool formatSupported(VkFormat format, const ktx_shared_device *shared) {
    switch (format) {
        case VK_FORMAT_ASTC_4x4_UNORM_BLOCK:
        case VK_FORMAT_ASTC_6x6_UNORM_BLOCK:
        case VK_FORMAT_ASTC_8x8_UNORM_BLOCK:
        case VK_FORMAT_ASTC_10x10_UNORM_BLOCK:
        case VK_FORMAT_ASTC_12x12_UNORM_BLOCK:
            return shared->astcSupported;
        case VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK:
            return shared->etc2Supported;
        case VK_FORMAT_R8G8B8A8_UNORM:
            return true;
        default:
            return false;
    }
}

static uint64_t layerBytesForFormat(VkFormat format, uint32_t width, uint32_t height) {
    uint32_t blockWidth = 1;
    uint32_t blockHeight = 1;
    uint32_t blockBytes = 4;
    switch (format) {
        case VK_FORMAT_ASTC_4x4_UNORM_BLOCK:
            blockWidth = blockHeight = 4;
            blockBytes = 16;
            break;
        case VK_FORMAT_ASTC_6x6_UNORM_BLOCK:
            blockWidth = blockHeight = 6;
            blockBytes = 16;
            break;
        case VK_FORMAT_ASTC_8x8_UNORM_BLOCK:
            blockWidth = blockHeight = 8;
            blockBytes = 16;
            break;
        case VK_FORMAT_ASTC_10x10_UNORM_BLOCK:
            blockWidth = blockHeight = 10;
            blockBytes = 16;
            break;
        case VK_FORMAT_ASTC_12x12_UNORM_BLOCK:
            blockWidth = blockHeight = 12;
            blockBytes = 16;
            break;
        case VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK:
            blockWidth = blockHeight = 4;
            blockBytes = 16;
            break;
        case VK_FORMAT_R8G8B8A8_UNORM:
            break;
        default:
            return 0;
    }
    const uint64_t blocksX = ((uint64_t) width + blockWidth - 1) / blockWidth;
    const uint64_t blocksY = ((uint64_t) height + blockHeight - 1) / blockHeight;
    if (!blocksX || blocksY > UINT64_MAX / blocksX / blockBytes) return 0;
    return blocksX * blocksY * blockBytes;
}

typedef struct FrameSlot {
    VkCommandBuffer cmd;
    VkSemaphore imageAvailable;
    VkFence acquireFence;
    VkFence fence;
    bool acquired;
    bool submitted;

    VkBuffer uploadBuffer;
    VkDeviceMemory uploadMemory;
    void *uploadMapped;
    size_t uploadCapacity;
    VkDeviceSize uploadAllocationBytes;
    ktx_prepared_frame preparedRead;
} FrameSlot;

struct ktx_engine {
    ktx_shared_device *shared;
    bool narrowTeardown;
    bool colorEnabled;
    ColorPush colorPush;
    VkSurfaceKHR surface;
    ANativeWindow *window;
    ktx_output_binding outputBinding;
    VkSwapchainKHR swapchain;
    VkFormat swapFormat;
    VkExtent2D swapExtent;
    VkImage *swapImages;
    VkImageView *swapViews;
    VkFramebuffer *framebuffers;
    VkSemaphore *swapRenderFinished;
    uint32_t swapImageCount;
    bool swapchainWork;
    bool suboptimalLogged;
    bool outputInvalid;
    VkRenderPass renderPass;
    VkCommandPool cmdPool;
    FrameSlot frames[kFramesInFlight];
    uint32_t frameIndex;

    VkPipelineLayout seqPipelineLayout;
    VkPipeline seqPipeline;
    VkDescriptorPool seqDescPool;
    VkDescriptorSet seqDescSet;
    VkImageView seqView;
    VkImage seqImage;
    VkDeviceMemory seqMemory;
    VkDeviceSize seqAllocationBytes;
    ktx_vk_texture_lease *seqLease;
    bool seqImmutable;
    ktx_vk_staging_resource pendingUploadStaging;
    VkCommandBuffer pendingUploadCommand;
    VkFence pendingUploadFence;
    uint32_t seqLayers;
    uint32_t seqWidth;
    uint32_t seqHeight;
    size_t seqLayerBytes;

    VkBuffer vertexBuffer;
    VkDeviceMemory vertexMemory;
    VkDeviceSize vertexAllocationBytes;
};

static uint32_t clamp_u32(uint32_t value, uint32_t min, uint32_t max) {
    return value < min ? min : (value > max ? max : value);
}

static uint64_t monotonic_nanos(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t) now.tv_sec * 1000000000u + now.tv_nsec;
}

static long long milliseconds(uint64_t nanos) {
    return (long long) (nanos / 1000000u);
}

static bool initialize(ktx_engine *engine);
static bool create_command_resources(ktx_engine *engine);
static bool create_vertex_buffer(ktx_engine *engine);
static bool ensure_render_pass(ktx_engine *engine, VkFormat format);
static bool create_swapchain(ktx_engine *engine, int width, int height);
static bool destroy_swapchain(ktx_engine *engine, bool deviceIdle);
static bool retire_output(ktx_engine *engine, bool deviceIdle);
static bool ensure_pipeline(ktx_engine *engine);
static void destroy_upload_buffer(ktx_engine *engine, FrameSlot *slot);
static void destroy_sequence_resources(ktx_engine *engine);
static bool set_texture_array(ktx_engine *engine, const uint8_t *data, size_t length);
static bool set_texture_array_zstd(ktx_engine *engine, VkFormat format,
        uint32_t width,
        uint32_t height,
        uint32_t layers,
        const uint8_t *compressed,
        size_t compressedLength,
        size_t uncompressedLength);
static bool set_texture_array_raw(ktx_engine *engine, VkFormat format,
        uint32_t width,
        uint32_t height,
        uint32_t layers,
        const uint8_t *data,
        size_t length, int fd, int64_t offset, bool immutable);
static bool ensure_upload_buffer(ktx_engine *engine, FrameSlot *slot, size_t size);
static bool record_render_commands(ktx_engine *engine, FrameSlot *slot,
        uint32_t imageIndex,
        uint32_t layer);
static bool record_upload_and_render_commands(ktx_engine *engine, FrameSlot *slot,
        uint32_t imageIndex,
        uint32_t layer);
static void push_layer(ktx_engine *engine, VkCommandBuffer command, uint32_t layer);
static bool submit_and_present(ktx_engine *engine, FrameSlot *slot, uint32_t imageIndex);
static bool present(ktx_engine *engine, uint32_t layer);
static bool present_file(ktx_engine *engine, uint32_t layer, int fd, int64_t offset, size_t length,
                               int *ioError, const void *bytes);
static bool wait_retire_frame(ktx_engine *engine, FrameSlot *slot, uint64_t timeout);
static bool wait_retire_all_frames(ktx_engine *engine, uint64_t timeout);
static bool ready_internal(const ktx_engine *engine);
static bool clear_output_window(ktx_engine *engine);


static bool initialize(ktx_engine *engine) {
    engine->shared = ktx_shared_device_acquire();
    if (!engine->shared) return false;
    ktx_shared_device_consume_prewarm();
    if (!create_command_resources(engine)) return false;
    if (!create_vertex_buffer(engine)) return false;
    return true;
}

static bool ensure_image_available(ktx_engine *engine, FrameSlot *slot) {
    if (slot->imageAvailable) return true;
    const VkSemaphoreCreateInfo info = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    return check(vkCreateSemaphore(engine->shared->device, &info, NULL, &slot->imageAvailable),
                 "imageAvailable");
}

static bool create_command_resources(ktx_engine *engine) {
    VkCommandPoolCreateInfo poolInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
            .pNext = NULL,
            .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
            .queueFamilyIndex = engine->shared->graphicsQueueFamily,
    };
    if (!check(vkCreateCommandPool(engine->shared->device, &poolInfo, NULL, &engine->cmdPool),
               "commandPool")) {
        return false;
    }
    VkCommandBufferAllocateInfo allocInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .pNext = NULL,
            .commandPool = engine->cmdPool,
            .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
            .commandBufferCount = kFramesInFlight,
    };
    VkCommandBuffer buffers[kFramesInFlight] = {0};
    if (!check(vkAllocateCommandBuffers(engine->shared->device, &allocInfo, buffers),
               "commandBuffers")) {
        return false;
    }
    VkFenceCreateInfo fenceInfo = {
            .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
            .pNext = NULL,
            .flags = 0,
    };
    for (uint32_t index = 0; index < kFramesInFlight; index++) {
        FrameSlot *slot = &engine->frames[index];
        slot->cmd = buffers[index];
        if (!ensure_image_available(engine, slot) ||
            !check(vkCreateFence(engine->shared->device, &fenceInfo, NULL, &slot->acquireFence),
                   "acquireFence") ||
            !check(vkCreateFence(engine->shared->device, &fenceInfo, NULL, &slot->fence),
                   "frameFence")) {
            return false;
        }
    }
    return true;
}

static bool create_vertex_buffer(ktx_engine *engine) {
    // Triangle strip in NDC. KTX2 layers are uploaded top-down, but the
    // WindowSurface's V axis is opposite, so the top vertices sample v=1.
    // NDC 三角带；KTX2 layer 按 top-down 上传，但 WindowSurface 的 V 轴方向相反，
    // 因此顶部顶点采样 v=1。
    const float vertices[] = {
            -1.f, 1.f, 0.f, 1.f, 0.f, 1.f,
            -1.f, -1.f, 0.f, 0.f, 0.f, 0.f,
            1.f, 1.f, 1.f, 1.f, 1.f, 1.f,
            1.f, -1.f, 1.f, 0.f, 1.f, 0.f,
    };
    VkBufferCreateInfo bufferInfo = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .pNext = NULL,
            .flags = 0,
            .size = sizeof(vertices),
            .usage = VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            .queueFamilyIndexCount = 0,
            .pQueueFamilyIndices = NULL,
    };
    if (!check(vkCreateBuffer(engine->shared->device, &bufferInfo, NULL, &engine->vertexBuffer),
               "vertexBuffer")) {
        return false;
    }
    VkMemoryRequirements requirements = {0};
    vkGetBufferMemoryRequirements(engine->shared->device, engine->vertexBuffer, &requirements);
    const uint32_t memoryType = findMemoryType(
            &engine->shared->memoryProps, requirements.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (memoryType == UINT32_MAX) return false;
    VkMemoryAllocateInfo allocateInfo = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .pNext = NULL,
            .allocationSize = requirements.size,
            .memoryTypeIndex = memoryType,
    };
    if (!check(vkAllocateMemory(engine->shared->device, &allocateInfo, NULL, &engine->vertexMemory),
               "vertexMemory") ||
        !check(vkBindBufferMemory(engine->shared->device, engine->vertexBuffer, engine->vertexMemory, 0),
               "bindVertexBuffer")) {
        return false;
    }
    void *mapped = NULL;
    if (!check(vkMapMemory(engine->shared->device, engine->vertexMemory, 0, sizeof(vertices), 0, &mapped),
               "mapVertexBuffer")) {
        return false;
    }
    memcpy(mapped, vertices, sizeof(vertices));
    vkUnmapMemory(engine->shared->device, engine->vertexMemory);
    engine->vertexAllocationBytes = requirements.size;
    return true;
}

static bool ensure_render_pass(ktx_engine *engine, VkFormat format) {
    if (engine->renderPass && engine->swapFormat == format) return true;
    engine->seqPipeline = VK_NULL_HANDLE;
    engine->swapFormat = format;
    engine->renderPass = ktx_vk_pipeline_pool_render_pass(&engine->shared->pipelinePool, format);
    return engine->renderPass != VK_NULL_HANDLE;
}

static bool create_swapchain(ktx_engine *engine, int width, int height) {
    if (!destroy_swapchain(engine, false)) return false;
    if (!engine->surface || !engine->window) return false;

    VkSurfaceCapabilitiesKHR caps = {0};
    if (!check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(engine->shared->physical, engine->surface, &caps),
               "surfaceCapabilities")) return false;
    uint32_t formatCount = 0;
    if (!check(vkGetPhysicalDeviceSurfaceFormatsKHR(engine->shared->physical, engine->surface, &formatCount, NULL),
               "surfaceFormatCount")) return false;
    if (formatCount == 0) {
        KTX_LOGE("swapchain: no surface formats");
        return false;
    }
    VkSurfaceFormatKHR *formats = calloc(formatCount, sizeof(*formats));
    if (!formats) return false;
    if (!check(vkGetPhysicalDeviceSurfaceFormatsKHR(engine->shared->physical, engine->surface, &formatCount,
                                                    formats), "surfaceFormats") || !formatCount) {
        free(formats);
        return false;
    }
    VkSurfaceFormatKHR chosen = formats[0];
    for (uint32_t index = 0; index < formatCount; index++) {
        const VkSurfaceFormatKHR format = formats[index];
        if (format.format == VK_FORMAT_R8G8B8A8_UNORM ||
            format.format == VK_FORMAT_B8G8R8A8_UNORM) {
            chosen = format;
            break;
        }
    }
    free(formats);
    if (!ensure_render_pass(engine, chosen.format)) return false;

    engine->swapExtent.width = (uint32_t) (width > 1 ? width : 1);
    engine->swapExtent.height = (uint32_t) (height > 1 ? height : 1);
    if (caps.currentExtent.width != UINT32_MAX) {
        engine->swapExtent = caps.currentExtent;
    } else {
        engine->swapExtent.width = clamp_u32(engine->swapExtent.width, caps.minImageExtent.width,
                                      caps.maxImageExtent.width);
        engine->swapExtent.height = clamp_u32(engine->swapExtent.height, caps.minImageExtent.height,
                                       caps.maxImageExtent.height);
    }
    uint32_t imageCount = caps.minImageCount + 1;
    if (caps.maxImageCount > 0 && imageCount > caps.maxImageCount) {
        imageCount = caps.maxImageCount;
    }
    VkSwapchainCreateInfoKHR swapInfo = {
            .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
            .pNext = NULL,
            .flags = 0,
            .surface = engine->surface,
            .minImageCount = imageCount,
            .imageFormat = chosen.format,
            .imageColorSpace = chosen.colorSpace,
            .imageExtent = engine->swapExtent,
            .imageArrayLayers = 1,
            .imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
            .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE,
            .queueFamilyIndexCount = 0,
            .pQueueFamilyIndices = NULL,
            .preTransform = ((caps.supportedTransforms &
                              VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR) != 0)
                    ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
                    : caps.currentTransform,
            .compositeAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
            .presentMode = VK_PRESENT_MODE_FIFO_KHR,
            .clipped = VK_TRUE,
            .oldSwapchain = VK_NULL_HANDLE,
    };
    if ((caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR) == 0) {
        if ((caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR) != 0) {
            swapInfo.compositeAlpha = VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR;
        } else if ((caps.supportedCompositeAlpha &
                    VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR) != 0) {
            swapInfo.compositeAlpha = VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR;
        } else {
            swapInfo.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        }
    }
    if (!check(vkCreateSwapchainKHR(engine->shared->device, &swapInfo, NULL, &engine->swapchain),
               "swapchain")) {
        return false;
    }
    uint32_t imageTotal = 0;
    if (!check(vkGetSwapchainImagesKHR(engine->shared->device, engine->swapchain, &imageTotal, NULL),
               "swapchainImageCount") || !imageTotal) goto fail;
    engine->swapImages = calloc(imageTotal, sizeof(*engine->swapImages));
    if (!engine->swapImages) goto fail;
    if (!check(vkGetSwapchainImagesKHR(engine->shared->device, engine->swapchain, &imageTotal, engine->swapImages),
               "swapchainImages") || !imageTotal) goto fail;
    engine->swapViews = calloc(imageTotal, sizeof(*engine->swapViews));
    engine->framebuffers = calloc(imageTotal, sizeof(*engine->framebuffers));
    engine->swapRenderFinished = calloc(imageTotal, sizeof(*engine->swapRenderFinished));
    if (!engine->swapViews || !engine->framebuffers || !engine->swapRenderFinished) goto fail;
    engine->swapImageCount = imageTotal;
    const VkSemaphoreCreateInfo semaphoreInfo = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (uint32_t index = 0; index < imageTotal; index++) {
        // Reacquiring the same image guarantees its previous presentation has consumed this semaphore.
        if (!check(vkCreateSemaphore(engine->shared->device, &semaphoreInfo, NULL,
                                     &engine->swapRenderFinished[index]), "renderFinished")) goto fail;
        VkImageViewCreateInfo viewInfo = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
                .pNext = NULL,
                .flags = 0,
                .image = engine->swapImages[index],
                .viewType = VK_IMAGE_VIEW_TYPE_2D,
                .format = chosen.format,
                .components = {0},
                .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
        };
        if (!check(vkCreateImageView(engine->shared->device, &viewInfo, NULL, &engine->swapViews[index]),
                   "swapView")) {
            goto fail;
        }
        VkFramebufferCreateInfo framebufferInfo = {
                .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,
                .pNext = NULL,
                .flags = 0,
                .renderPass = engine->renderPass,
                .attachmentCount = 1,
                .pAttachments = &engine->swapViews[index],
                .width = engine->swapExtent.width,
                .height = engine->swapExtent.height,
                .layers = 1,
        };
        if (!check(vkCreateFramebuffer(engine->shared->device, &framebufferInfo, NULL,
                                       &engine->framebuffers[index]), "framebuffer")) {
            goto fail;
        }
    }
    KTX_LOGI("Swapchain %ux%u format=%d images=%u", engine->swapExtent.width, engine->swapExtent.height,
             (int) chosen.format, imageTotal);
    engine->suboptimalLogged = false;
    engine->outputInvalid = false;
    return true;

fail:
    destroy_swapchain(engine, false);
    return false;
}

static bool destroy_swapchain(ktx_engine *engine, bool deviceIdle) {
    ktx_output_binding_invalidate(&engine->outputBinding);
    engine->outputInvalid = true;
    if (!retire_output(engine, deviceIdle)) return false;
    for (uint32_t index = 0; index < engine->swapImageCount; index++) {
        if (engine->swapRenderFinished[index]) {
            vkDestroySemaphore(engine->shared->device, engine->swapRenderFinished[index], NULL);
        }
    }
    free(engine->swapRenderFinished);
    engine->swapRenderFinished = NULL;
    for (uint32_t index = 0; index < engine->swapImageCount; index++) {
        if (engine->framebuffers[index]) {
            vkDestroyFramebuffer(engine->shared->device, engine->framebuffers[index], NULL);
        }
    }
    free(engine->framebuffers);
    engine->framebuffers = NULL;
    for (uint32_t index = 0; index < engine->swapImageCount; index++) {
        if (engine->swapViews[index]) {
            vkDestroyImageView(engine->shared->device, engine->swapViews[index], NULL);
        }
    }
    free(engine->swapViews);
    engine->swapViews = NULL;
    free(engine->swapImages);
    engine->swapImages = NULL;
    engine->swapImageCount = 0;
    if (engine->swapchain) {
        vkDestroySwapchainKHR(engine->shared->device, engine->swapchain, NULL);
        engine->swapchain = VK_NULL_HANDLE;
    }
    // Keep renderPass / pipeline hot: they depend only on the swapchain format,
    // not on the Surface. Recreating the Surface (Idle/Think/Speech switch)
    // should not recompile shaders. ensureRenderPass() rebuilds them if the
    // format actually changes.
    // 保留 renderPass / pipeline：它们只依赖交换链格式，与 Surface 无关；
    // 切换球重建 Surface 时不再重新编译着色器。格式真的变化时由
    // ensureRenderPass() 重建。
    engine->swapExtent = (VkExtent2D){0, 0};
    engine->swapchainWork = false;
    return true;
}

static bool ensure_pipeline(ktx_engine *engine) {
    if (engine->seqPipeline) return true;
    if (!engine->renderPass || !engine->seqPipelineLayout) return false;
    engine->seqPipeline = ktx_vk_pipeline_pool_pipeline(&engine->shared->pipelinePool,
                                                        engine->swapFormat, engine->colorEnabled);
    return engine->seqPipeline != VK_NULL_HANDLE;
}

static void destroy_upload_buffer(ktx_engine *engine, FrameSlot *slot) {
    if (slot->uploadMapped) {
        vkUnmapMemory(engine->shared->device, slot->uploadMemory);
        slot->uploadMapped = NULL;
    }
    if (slot->uploadBuffer) {
        vkDestroyBuffer(engine->shared->device, slot->uploadBuffer, NULL);
        slot->uploadBuffer = VK_NULL_HANDLE;
    }
    if (slot->uploadMemory) {
        vkFreeMemory(engine->shared->device, slot->uploadMemory, NULL);
        slot->uploadMemory = VK_NULL_HANDLE;
    }
    slot->uploadCapacity = 0;
    slot->uploadAllocationBytes = 0;
    slot->preparedRead.valid = false;
}

static void destroy_sequence_resources(ktx_engine *engine) {
    engine->seqPipeline = VK_NULL_HANDLE;
    engine->seqPipelineLayout = VK_NULL_HANDLE;
    if (engine->seqDescPool) {
        vkDestroyDescriptorPool(engine->shared->device, engine->seqDescPool, NULL);
        engine->seqDescPool = VK_NULL_HANDLE;
        engine->seqDescSet = VK_NULL_HANDLE;
    }
    if (engine->seqLease) {
        ktx_vk_texture_release(&engine->shared->resourcePool, engine->seqLease);
    } else {
        ktx_vk_texture_resource texture = {
            .image = engine->seqImage,
            .view = engine->seqView,
            .memory = engine->seqMemory,
            .allocationBytes = engine->seqAllocationBytes,
        };
        ktx_vk_texture_destroy(engine->shared->device, &texture);
    }
    engine->seqLease = NULL;
    engine->seqImmutable = false;
    engine->seqImage = VK_NULL_HANDLE;
    engine->seqView = VK_NULL_HANDLE;
    engine->seqMemory = VK_NULL_HANDLE;
    engine->seqAllocationBytes = 0;
    engine->seqLayers = 0;
    engine->seqWidth = 0;
    engine->seqHeight = 0;
    engine->seqLayerBytes = 0;
    for (uint32_t index = 0; index < kFramesInFlight; ++index) {
        engine->frames[index].preparedRead.valid = false;
    }
}

static bool set_texture_array(ktx_engine *engine, const uint8_t *data, size_t length) {
    KtxHeader header = {0};
    if (!parseKtx2(data, length, &header)) return false;
    return set_texture_array_raw(engine,
            header.format, header.width, header.height, header.layers,
            data + header.levelOffset, header.levelLength, -1, 0, false);
}

static bool set_texture_array_zstd(ktx_engine *engine, VkFormat format,
        uint32_t width,
        uint32_t height,
        uint32_t layers,
        const uint8_t *compressed,
        size_t compressedLength,
        size_t uncompressedLength) {
    if (!compressed || compressedLength == 0 || uncompressedLength == 0) return false;
    const uint64_t decompressStart = monotonic_nanos();
    uint8_t *raw = malloc(uncompressedLength);
    if (!raw) return false;
    const size_t decoded = ZSTD_decompress(
            raw, uncompressedLength, compressed, compressedLength);
    const uint64_t decompressEnd = monotonic_nanos();
    if (ZSTD_isError(decoded) || decoded != uncompressedLength) {
        KTX_LOGE("ZSTD_decompress failed: %s", ZSTD_getErrorName(decoded));
        free(raw);
        return false;
    }
    const bool ok = set_texture_array_raw(engine,
            format, width, height, layers, raw, uncompressedLength, -1, 0, false);
    free(raw);
    const uint64_t uploadEnd = monotonic_nanos();
    KTX_LOGI(
            "zstd level decompress=%lldms upload=%lldms stored=%zu decoded=%zu",
            milliseconds(decompressEnd - decompressStart),
            milliseconds(uploadEnd - decompressEnd),
            compressedLength, uncompressedLength);
    return ok;
}

static void adopt_texture(ktx_engine *engine, ktx_vk_texture_lease *lease) {
    const ktx_vk_texture_resource *texture = ktx_vk_texture_get(lease);
    engine->seqLease = lease;
    engine->seqImage = texture->image;
    engine->seqView = texture->view;
    engine->seqMemory = texture->memory;
    engine->seqAllocationBytes = texture->allocationBytes;
}

static bool source_version_matches(int fd, const ktx_vk_texture_key *key) {
    ktx_vk_texture_key current;
    return ktx_vk_texture_key_read(fd, key->offset, (size_t) key->length,
                                   key->format, key->width, key->height, key->layers, &current) &&
           ktx_vk_texture_key_equal(key, &current);
}

static bool create_sequence_image(ktx_engine *engine, VkFormat format, uint32_t width,
                                  uint32_t height, uint32_t layers) {
    VkImageCreateInfo imageInfo = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
            .imageType = VK_IMAGE_TYPE_2D,
            .format = format,
            .extent = {width, height, 1},
            .mipLevels = 1,
            .arrayLayers = layers,
            .samples = VK_SAMPLE_COUNT_1_BIT,
            .tiling = VK_IMAGE_TILING_OPTIMAL,
            .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkDevice device = engine->shared->device;
    if (!check(vkCreateImage(device, &imageInfo, NULL, &engine->seqImage), "seqImage")) return false;
    VkMemoryRequirements requirements = {0};
    vkGetImageMemoryRequirements(device, engine->seqImage, &requirements);
    const uint32_t memoryType = findMemoryType(
            &engine->shared->memoryProps, requirements.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (memoryType == UINT32_MAX) return false;
    VkMemoryAllocateInfo memoryInfo = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = requirements.size,
            .memoryTypeIndex = memoryType,
    };
    if (!check(vkAllocateMemory(device, &memoryInfo, NULL, &engine->seqMemory), "seqMemory")) return false;
    engine->seqAllocationBytes = requirements.size;
    if (!check(vkBindImageMemory(device, engine->seqImage, engine->seqMemory, 0), "bindSeqImage")) return false;
    VkImageViewCreateInfo viewInfo = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
            .image = engine->seqImage,
            .viewType = VK_IMAGE_VIEW_TYPE_2D_ARRAY,
            .format = format,
            .components = {VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY,
                           VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY},
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, layers},
    };
    return check(vkCreateImageView(device, &viewInfo, NULL, &engine->seqView), "seqView");
}

static bool create_staging(ktx_engine *engine, size_t length, ktx_vk_staging_resource *staging) {
    VkDevice device = engine->shared->device;
    VkBufferCreateInfo info = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .size = length,
            .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (!check(vkCreateBuffer(device, &info, NULL, &staging->buffer), "stagingBuffer")) goto fail;
    VkMemoryRequirements requirements = {0};
    vkGetBufferMemoryRequirements(device, staging->buffer, &requirements);
    const uint32_t memoryType = findMemoryType(
            &engine->shared->memoryProps, requirements.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (memoryType == UINT32_MAX) goto fail;
    VkMemoryAllocateInfo memoryInfo = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = requirements.size,
            .memoryTypeIndex = memoryType,
    };
    if (!check(vkAllocateMemory(device, &memoryInfo, NULL, &staging->memory), "stagingMemory") ||
        !check(vkBindBufferMemory(device, staging->buffer, staging->memory, 0), "bindStaging") ||
        !check(vkMapMemory(device, staging->memory, 0, length, 0, &staging->mapped), "mapStaging")) {
        goto fail;
    }
    staging->allocationBytes = requirements.size;
    staging->capacity = length;
    return true;

fail:
    ktx_vk_staging_destroy(device, staging);
    return false;
}

static bool initial_submission_retired(ktx_engine *engine, VkResult fenceResult, bool *completed) {
    if (fenceResult != VK_SUCCESS && fenceResult != VK_ERROR_DEVICE_LOST) {
        KTX_LOGE("Initial upload fence not retired: %d", (int) fenceResult);
        ktx_queue_lock(&engine->shared->queueMutex);
        fenceResult = vkQueueWaitIdle(engine->shared->graphicsQueue);
        ktx_queue_unlock(&engine->shared->queueMutex);
    }
    *completed = fenceResult == VK_SUCCESS;
    return *completed || fenceResult == VK_ERROR_DEVICE_LOST;
}

static bool retire_initial_upload(ktx_engine *engine) {
    if (!engine->pendingUploadFence) return true;
    VkDevice device = engine->shared->device;
    bool completed;
    if (!initial_submission_retired(engine, vkGetFenceStatus(device, engine->pendingUploadFence), &completed)) {
        return false;
    }
    vkDestroyFence(device, engine->pendingUploadFence, NULL);
    vkFreeCommandBuffers(device, engine->cmdPool, 1, &engine->pendingUploadCommand);
    ktx_vk_staging_destroy(device, &engine->pendingUploadStaging);
    engine->pendingUploadFence = VK_NULL_HANDLE;
    engine->pendingUploadCommand = VK_NULL_HANDLE;
    return true;
}

typedef struct InitialUploadTiming {
    uint64_t prepareEnd;
    uint64_t queueAcquired;
    uint64_t uploadEnd;
} InitialUploadTiming;

static bool upload_initial_texture(ktx_engine *engine, uint32_t width, uint32_t height,
                                   uint32_t layers, const uint8_t *data, size_t length,
                                   int fd, int64_t offset, InitialUploadTiming *timing) {
    VkDevice device = engine->shared->device;
    ktx_vk_staging_resource staging = {0};
    const bool reused = ktx_vk_staging_take(&engine->shared->resourcePool, length, &staging);
    if (!reused && !create_staging(engine, length, &staging)) return false;
    if (reused) KTX_LOGI("staging_pool hit capacity=%zu allocation=%llu", staging.capacity,
                        (unsigned long long) staging.allocationBytes);
    VkCommandBuffer command = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    bool completed = false;
    const int readError = data ? 0 : ktx_read_frame_at(fd, offset, staging.mapped, length);
    if (data) memcpy(staging.mapped, data, length);
    if (readError != 0) {
        KTX_LOGE("initial staging read failed: errno=%d", readError);
        goto done;
    }
    VkCommandBufferAllocateInfo commandInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = engine->cmdPool,
            .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
            .commandBufferCount = 1,
    };
    if (!check(vkAllocateCommandBuffers(device, &commandInfo, &command), "uploadCommand")) goto done;
    VkCommandBufferBeginInfo beginInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (!check(vkBeginCommandBuffer(command, &beginInfo), "beginUploadCommand")) goto done;
    VkImageMemoryBarrier toTransfer = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = engine->seqImage,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, layers},
    };
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &toTransfer);
    VkBufferImageCopy copyRegion = {
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, layers},
            .imageExtent = {width, height, 1},
    };
    vkCmdCopyBufferToImage(command, staging.buffer, engine->seqImage,
                           VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copyRegion);
    VkImageMemoryBarrier toSample = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = engine->seqImage,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, layers},
    };
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, NULL, 0, NULL, 1, &toSample);
    if (!check(vkEndCommandBuffer(command), "endUploadCommand")) goto done;
    VkFenceCreateInfo fenceInfo = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    if (!check(vkCreateFence(device, &fenceInfo, NULL, &fence), "uploadFence")) goto done;
    VkSubmitInfo submitInfo = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .commandBufferCount = 1,
            .pCommandBuffers = &command,
    };
    timing->prepareEnd = monotonic_nanos();
    ktx_queue_lock(&engine->shared->queueMutex);
    timing->queueAcquired = monotonic_nanos();
    const VkResult submitResult = vkQueueSubmit(engine->shared->graphicsQueue, 1, &submitInfo, fence);
    ktx_queue_unlock(&engine->shared->queueMutex);
    if (check(submitResult, "uploadSubmit")) {
        const VkResult waited = vkWaitForFences(device, 1, &fence, VK_TRUE, UINT64_MAX);
        if (!initial_submission_retired(engine, waited, &completed)) {
            // A reported fence error does not prove submitted GPU work is retired.
            engine->pendingUploadStaging = staging;
            engine->pendingUploadCommand = command;
            engine->pendingUploadFence = fence;
            return false;
        }
    }

done:
    if (fence) vkDestroyFence(device, fence, NULL);
    if (command) vkFreeCommandBuffers(device, engine->cmdPool, 1, &command);
    if (completed) ktx_vk_staging_return(&engine->shared->resourcePool, &staging);
    else ktx_vk_staging_destroy(device, &staging);
    timing->uploadEnd = monotonic_nanos();
    return completed;
}

static bool set_texture_array_raw(ktx_engine *engine, VkFormat format,
        uint32_t width,
        uint32_t height,
        uint32_t layers,
        const uint8_t *data,
        size_t length, int fd, int64_t offset, bool immutable) {
    if (!engine->shared || (!data && fd < 0) || width == 0 || height == 0 || layers == 0) return false;
    // KtxSurfacePlayer serializes attach/upload/present/close for this engine.
    // These resources and the command pool are instance-owned: preparation and
    // pipeline compilation must not block other players' shared queue.
    const uint64_t prepareStart = monotonic_nanos();
    if (!formatSupported(format, engine->shared)) {
        KTX_LOGE("unsupported texture format %d", (int) format);
        return false;
    }
    const uint64_t expectedLayerBytes = layerBytesForFormat(format, width, height);
    if (expectedLayerBytes == 0 || expectedLayerBytes > SIZE_MAX / layers ||
        length != expectedLayerBytes * layers) {
        KTX_LOGE("raw texture length %zu does not match %ux%u x %u layers", length,
                 width, height, layers);
        return false;
    }
    for (uint32_t index = 0; index < kFramesInFlight; ++index) {
        if (engine->frames[index].acquired) return false;
    }
    if (!retire_initial_upload(engine) || !wait_retire_all_frames(engine, UINT64_MAX)) return false;
    destroy_sequence_resources(engine);

    VkDescriptorPoolSize poolSize = {
            .type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .descriptorCount = 1,
    };
    VkDescriptorPoolCreateInfo poolInfo = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
            .pNext = NULL,
            .flags = 0,
            .maxSets = 1,
            .poolSizeCount = 1,
            .pPoolSizes = &poolSize,
    };
    if (!check(vkCreateDescriptorPool(engine->shared->device, &poolInfo, NULL, &engine->seqDescPool),
               "seqDescPool")) {
        destroy_sequence_resources(engine);
        return false;
    }
    VkDescriptorSetAllocateInfo setInfo = {
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
            .pNext = NULL,
            .descriptorPool = engine->seqDescPool,
            .descriptorSetCount = 1,
            .pSetLayouts = &engine->shared->pipelinePool.setLayout,
    };
    if (!check(vkAllocateDescriptorSets(engine->shared->device, &setInfo, &engine->seqDescSet),
               "seqDescSet")) {
        destroy_sequence_resources(engine);
        return false;
    }
    engine->seqPipelineLayout = engine->shared->pipelinePool.layouts[engine->colorEnabled];

    engine->seqImmutable = immutable;
    ktx_vk_texture_key key;
    const bool hasKey = immutable && ktx_vk_texture_key_read(fd, offset, length, format,
                                                             width, height, layers, &key);
    ktx_vk_texture_lease *lease = hasKey ? ktx_vk_texture_acquire(&engine->shared->resourcePool, &key) : NULL;
    const bool poolHit = lease != NULL;
    if (lease) {
        adopt_texture(engine, lease);
        if (!source_version_matches(fd, &key)) {
            destroy_sequence_resources(engine);
            return false;
        }
    } else if (!create_sequence_image(engine, format, width, height, layers)) {
        destroy_sequence_resources(engine);
        return false;
    }
    VkDescriptorImageInfo descriptorImage = {
            .sampler = engine->shared->pipelinePool.sampler,
            .imageView = engine->seqView,
            .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
    };
    VkWriteDescriptorSet descriptorWrite = {
            .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
            .pNext = NULL,
            .dstSet = engine->seqDescSet,
            .dstBinding = 0,
            .dstArrayElement = 0,
            .descriptorCount = 1,
            .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
            .pImageInfo = &descriptorImage,
            .pBufferInfo = NULL,
            .pTexelBufferView = NULL,
    };

    InitialUploadTiming timing;
    if (poolHit) {
        timing.prepareEnd = timing.queueAcquired = timing.uploadEnd = monotonic_nanos();
        KTX_LOGI("texture_pool hit allocation=%llu", (unsigned long long) engine->seqAllocationBytes);
    } else {
        if (!upload_initial_texture(engine, width, height, layers, data, length, fd, offset, &timing)) {
            if (!engine->pendingUploadFence) destroy_sequence_resources(engine);
            return false;
        }
        if (hasKey) {
            if (!source_version_matches(fd, &key)) {
                destroy_sequence_resources(engine);
                return false;
            }
            ktx_vk_texture_resource candidate = {
                .image = engine->seqImage,
                .view = engine->seqView,
                .memory = engine->seqMemory,
                .allocationBytes = engine->seqAllocationBytes,
            };
            lease = ktx_vk_texture_publish(&engine->shared->resourcePool, &key, fd, &candidate);
            if (lease) {
                adopt_texture(engine, lease);
                KTX_LOGI("texture_pool publish allocation=%llu", (unsigned long long) engine->seqAllocationBytes);
            }
        }
    }

    descriptorImage.imageView = engine->seqView;
    vkUpdateDescriptorSets(engine->shared->device, 1, &descriptorWrite, 0, NULL);
    engine->seqLayers = layers;
    engine->seqWidth = width;
    engine->seqHeight = height;
    engine->seqLayerBytes = length / layers;
    if (engine->renderPass && !ensure_pipeline(engine)) {
        destroy_sequence_resources(engine);
        return false;
    }
    const uint64_t pipelineEnd = monotonic_nanos();
    KTX_LOGI("upload timing prepare=%lldms queue_wait=%lldms submit_and_gpu=%lldms pipeline=%lldms",
             milliseconds(timing.prepareEnd - prepareStart), milliseconds(timing.queueAcquired - timing.prepareEnd),
             milliseconds(timing.uploadEnd - timing.queueAcquired), milliseconds(pipelineEnd - timing.uploadEnd));
    KTX_LOGI("Texture array ready: %ux%u layers=%u format=%d layerBytes=%zu",
             engine->seqWidth, engine->seqHeight, engine->seqLayers, (int) format, engine->seqLayerBytes);
    return true;
}

static bool ensure_upload_buffer(ktx_engine *engine, FrameSlot *slot, size_t size) {
    if (slot->uploadCapacity >= size && slot->uploadMapped != NULL) return true;
    destroy_upload_buffer(engine, slot);
    ktx_vk_staging_resource staging = {0};
    if (!create_staging(engine, size, &staging)) return false;
    slot->uploadBuffer = staging.buffer;
    slot->uploadMemory = staging.memory;
    slot->uploadMapped = staging.mapped;
    slot->uploadCapacity = staging.capacity;
    slot->uploadAllocationBytes = staging.allocationBytes;
    return true;
}

static bool record_render_commands(ktx_engine *engine, FrameSlot *slot,
        uint32_t imageIndex,
        uint32_t layer) {
    if (!check(vkResetCommandBuffer(slot->cmd, 0), "resetDrawCommand")) return false;
    VkCommandBufferBeginInfo beginInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .pNext = NULL,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
            .pInheritanceInfo = NULL,
    };
    if (!check(vkBeginCommandBuffer(slot->cmd, &beginInfo), "beginDrawCommand")) return false;
    VkClearValue clear = {.color = {{0.f, 0.f, 0.f, 0.f}}};
    VkRenderPassBeginInfo renderPassInfo = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .pNext = NULL,
            .renderPass = engine->renderPass,
            .framebuffer = engine->framebuffers[imageIndex],
            .renderArea = {{0, 0}, engine->swapExtent},
            .clearValueCount = 1,
            .pClearValues = &clear,
    };
    vkCmdBeginRenderPass(slot->cmd, &renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(slot->cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, engine->seqPipeline);
    VkViewport viewport = {
            0.f,
            0.f,
            (float) engine->swapExtent.width,
            (float) engine->swapExtent.height,
            0.f,
            1.f,
    };
    VkRect2D scissor = {{0, 0}, engine->swapExtent};
    vkCmdSetViewport(slot->cmd, 0, 1, &viewport);
    vkCmdSetScissor(slot->cmd, 0, 1, &scissor);
    VkDeviceSize offset = 0;
    vkCmdBindVertexBuffers(slot->cmd, 0, 1, &engine->vertexBuffer, &offset);
    vkCmdBindDescriptorSets(slot->cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, engine->seqPipelineLayout,
                            0, 1, &engine->seqDescSet, 0, NULL);
    const uint32_t layerIndex = layer % engine->seqLayers;
    push_layer(engine, slot->cmd, layerIndex);
    vkCmdDraw(slot->cmd, 4, 1, 0, 0);
    vkCmdEndRenderPass(slot->cmd);
    return check(vkEndCommandBuffer(slot->cmd), "endDrawCommand");
}

static bool record_upload_and_render_commands(ktx_engine *engine, FrameSlot *slot,
        uint32_t imageIndex,
        uint32_t layer) {
    if (!check(vkResetCommandBuffer(slot->cmd, 0), "resetDrawCommand")) return false;
    VkCommandBufferBeginInfo beginInfo = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
            .pNext = NULL,
            .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
            .pInheritanceInfo = NULL,
    };
    if (!check(vkBeginCommandBuffer(slot->cmd, &beginInfo), "beginDrawCommand")) return false;
    VkImageMemoryBarrier toTransfer = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .pNext = NULL,
            .srcAccessMask = VK_ACCESS_SHADER_READ_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = engine->seqImage,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, layer, 1},
    };
    vkCmdPipelineBarrier(slot->cmd, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1,
                         &toTransfer);
    VkBufferImageCopy copyRegion = {
            .bufferOffset = 0,
            .bufferRowLength = 0,
            .bufferImageHeight = 0,
            .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, layer, 1},
            .imageOffset = {0, 0, 0},
            .imageExtent = {engine->seqWidth, engine->seqHeight, 1},
    };
    vkCmdCopyBufferToImage(slot->cmd, slot->uploadBuffer, engine->seqImage,
                           VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copyRegion);
    VkImageMemoryBarrier toSample = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .pNext = NULL,
            .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
            .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = engine->seqImage,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, layer, 1},
    };
    vkCmdPipelineBarrier(slot->cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, NULL, 0, NULL,
                         1, &toSample);
    VkClearValue clear = {.color = {{0.f, 0.f, 0.f, 0.f}}};
    VkRenderPassBeginInfo renderPassInfo = {
            .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,
            .pNext = NULL,
            .renderPass = engine->renderPass,
            .framebuffer = engine->framebuffers[imageIndex],
            .renderArea = {{0, 0}, engine->swapExtent},
            .clearValueCount = 1,
            .pClearValues = &clear,
    };
    vkCmdBeginRenderPass(slot->cmd, &renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(slot->cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, engine->seqPipeline);
    VkViewport viewport = {
            0.f,
            0.f,
            (float) engine->swapExtent.width,
            (float) engine->swapExtent.height,
            0.f,
            1.f,
    };
    VkRect2D scissor = {{0, 0}, engine->swapExtent};
    vkCmdSetViewport(slot->cmd, 0, 1, &viewport);
    vkCmdSetScissor(slot->cmd, 0, 1, &scissor);
    VkDeviceSize offset = 0;
    vkCmdBindVertexBuffers(slot->cmd, 0, 1, &engine->vertexBuffer, &offset);
    vkCmdBindDescriptorSets(slot->cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, engine->seqPipelineLayout,
                            0, 1, &engine->seqDescSet, 0, NULL);
    const uint32_t layerIndex = layer;
    push_layer(engine, slot->cmd, layerIndex);
    vkCmdDraw(slot->cmd, 4, 1, 0, 0);
    vkCmdEndRenderPass(slot->cmd);
    return check(vkEndCommandBuffer(slot->cmd), "endDrawCommand");
}

static void push_layer(ktx_engine *engine, VkCommandBuffer command, uint32_t layer) {
    if (engine->colorEnabled) {
        engine->colorPush.layer = layer;
        vkCmdPushConstants(command, engine->seqPipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                           sizeof(engine->colorPush), &engine->colorPush);
    } else {
        vkCmdPushConstants(command, engine->seqPipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                           sizeof(layer), &layer);
    }
}

static VkResult submit_present_pair(ktx_engine *engine, FrameSlot *slot, uint32_t imageIndex,
                                    VkResult *presentResult) {
    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSemaphore *finished = &engine->swapRenderFinished[imageIndex];
    VkSubmitInfo submitInfo = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = &slot->imageAvailable,
            .pWaitDstStageMask = &waitStage,
            .commandBufferCount = 1,
            .pCommandBuffers = &slot->cmd,
            .signalSemaphoreCount = 1,
            .pSignalSemaphores = finished,
    };
    VkPresentInfoKHR presentInfo = {
            .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = finished,
            .swapchainCount = 1,
            .pSwapchains = &engine->swapchain,
            .pImageIndices = &imageIndex,
    };
    ktx_queue_lock(&engine->shared->queueMutex);
    const VkResult submitted = vkQueueSubmit(engine->shared->graphicsQueue, 1, &submitInfo, slot->fence);
    if (submitted == VK_SUCCESS) {
        *presentResult = vkQueuePresentKHR(engine->shared->graphicsQueue, &presentInfo);
    }
    ktx_queue_unlock(&engine->shared->queueMutex);
    return submitted;
}

static bool submit_and_present(ktx_engine *engine, FrameSlot *slot, uint32_t imageIndex) {
    VkResult presentResult = VK_SUCCESS;
    if (!check(submit_present_pair(engine, slot, imageIndex, &presentResult), "queueSubmit")) {
        // An accepted acquire must retire before its semaphore or swapchain can be reused.
        create_swapchain(engine, (int) engine->swapExtent.width, (int) engine->swapExtent.height);
        return false;
    }
    slot->acquired = false;
    slot->submitted = true;
    slot->preparedRead.valid = false;
    engine->frameIndex = (engine->frameIndex + 1) % kFramesInFlight;
    if (presentResult == VK_SUCCESS) return true;
    if (presentResult == VK_SUBOPTIMAL_KHR) {
        // SUBOPTIMAL successfully presents; identity preTransform can remain usable on a rotated SurfaceView.
        if (!engine->suboptimalLogged) {
            KTX_LOGI("vkQueuePresentKHR returned VK_SUBOPTIMAL_KHR; retaining usable swapchain");
            engine->suboptimalLogged = true;
        }
        return true;
    }
    if (presentResult == VK_ERROR_OUT_OF_DATE_KHR) {
        create_swapchain(engine, (int) engine->swapExtent.width, (int) engine->swapExtent.height);
        return false;
    }
    engine->outputInvalid = true;
    ktx_output_binding_invalidate(&engine->outputBinding);
    KTX_LOGE("vkQueuePresentKHR failed: %d", (int) presentResult);
    return false;
}

static bool acquire_frame(ktx_engine *engine, FrameSlot *slot, uint32_t *imageIndex) {
    if (!ensure_image_available(engine, slot)) return false;
    const VkFence fences[] = {slot->fence, slot->acquireFence};
    if (!check(vkResetFences(engine->shared->device, 2, fences), "resetFrameFences")) {
        ktx_output_binding_invalidate(&engine->outputBinding);
        return false;
    }
    const VkResult acquire = vkAcquireNextImageKHR(
            engine->shared->device, engine->swapchain, kAcquireTimeoutNanos, slot->imageAvailable,
            slot->acquireFence, imageIndex);
    if (acquire == VK_SUCCESS || acquire == VK_SUBOPTIMAL_KHR) {
        slot->acquired = true;
        engine->swapchainWork = true;
        return true;
    }
    if (acquire == VK_ERROR_OUT_OF_DATE_KHR) {
        create_swapchain(engine, (int) engine->swapExtent.width, (int) engine->swapExtent.height);
    } else if (acquire != VK_TIMEOUT && acquire != VK_NOT_READY) {
        ktx_output_binding_invalidate(&engine->outputBinding);
        engine->outputInvalid = true;
        KTX_LOGE("vkAcquireNextImageKHR failed: %d", (int) acquire);
    }
    return false;
}

static bool present(ktx_engine *engine, uint32_t layer) {
    if (!ready_internal(engine) || !ensure_pipeline(engine)) return false;
    FrameSlot *slot = &engine->frames[engine->frameIndex];
    if (!wait_retire_frame(engine, slot, 0)) return false;
    uint32_t imageIndex = 0;
    if (!acquire_frame(engine, slot, &imageIndex)) return false;
    if (!record_render_commands(engine, slot, imageIndex, layer)) {
        create_swapchain(engine, (int) engine->swapExtent.width, (int) engine->swapExtent.height);
        return false;
    }
    return submit_and_present(engine, slot, imageIndex);
}

static bool present_file(ktx_engine *engine, uint32_t layer, int fd, int64_t offset, size_t length,
                               int *ioError, const void *bytes) {
    if (engine->seqImmutable || length != engine->seqLayerBytes || layer >= engine->seqLayers) return false;
    if (!ready_internal(engine) || !ensure_pipeline(engine)) return false;
    FrameSlot *slot = &engine->frames[engine->frameIndex];
    if (!wait_retire_frame(engine, slot, 0)) return false;
    // Rewriting a ring layer while an older frame in another slot still samples it
    // would be a GPU read/write race. Wait for every slot when the ring is tiny.
    // ring 很小时，覆盖某层可能与其他槽位在途帧冲突；先等所有槽位。
    if (engine->seqLayers < kFramesInFlight && !wait_retire_all_frames(engine, 0)) return false;
    if (!ensure_upload_buffer(engine, slot, length)) return false;
    // File I/O must stay outside the process-wide queue lock. The owner
    // serializes this engine, and the slot fence has retired its last use.
    if (bytes) {
        slot->preparedRead.valid = false;
        memcpy(slot->uploadMapped, bytes, length);
    } else {
        *ioError = ktx_prepare_frame_at(&slot->preparedRead, fd, offset, slot->uploadMapped, length);
    }
    if (*ioError != 0) return false;
    uint32_t imageIndex = 0;
    if (!acquire_frame(engine, slot, &imageIndex)) return false;
    if (!record_upload_and_render_commands(engine, slot, imageIndex, layer)) {
        create_swapchain(engine, (int) engine->swapExtent.width, (int) engine->swapExtent.height);
        return false;
    }
    return submit_and_present(engine, slot, imageIndex);
}

static bool wait_retire_frame(ktx_engine *engine, FrameSlot *slot, uint64_t timeout) {
    if (!slot->submitted) return true;
    const VkFence fences[] = {slot->fence, slot->acquireFence};
    const VkResult result = vkWaitForFences(
            engine->shared->device, 2, fences, VK_TRUE, timeout);
    if (result == VK_TIMEOUT) return false;
    if (result != VK_SUCCESS) {
        KTX_LOGE("vkWaitForFences failed: %d", (int) result);
        return false;
    }
    slot->submitted = false;
    return true;
}

static bool wait_retire_all_frames(ktx_engine *engine, uint64_t timeout) {
    for (uint32_t index = 0; index < kFramesInFlight; index++) {
        FrameSlot *slot = &engine->frames[index];
        if (!wait_retire_frame(engine, slot, timeout)) return false;
    }
    return true;
}

static bool retire_abandoned_acquire(ktx_engine *engine, FrameSlot *slot) {
    if (!slot->acquired) return true;
    const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
    const VkSubmitInfo drain = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = &slot->imageAvailable,
            .pWaitDstStageMask = &stage,
    };
    ktx_queue_lock(&engine->shared->queueMutex);
    const VkResult submitted = vkQueueSubmit(engine->shared->graphicsQueue, 1, &drain, slot->fence);
    ktx_queue_unlock(&engine->shared->queueMutex);
    if (submitted == VK_SUCCESS) {
        slot->acquired = false;
        slot->submitted = true;
        return true;
    }
    // If even the empty submit fails, the acquire fence retires the WSI signal before disposal.
    const VkResult acquired = vkWaitForFences(engine->shared->device, 1, &slot->acquireFence,
                                              VK_TRUE, UINT64_MAX);
    if (acquired != VK_SUCCESS && acquired != VK_ERROR_DEVICE_LOST) return check(acquired, "retireAcquire");
    vkDestroySemaphore(engine->shared->device, slot->imageAvailable, NULL);
    slot->imageAvailable = VK_NULL_HANDLE;
    slot->acquired = false;
    return true;
}

static bool retire_output(ktx_engine *engine, bool deviceIdle) {
    if (!engine->swapchainWork) return true;
    for (uint32_t index = 0; index < kFramesInFlight; index++) {
        if (!retire_abandoned_acquire(engine, &engine->frames[index])) return false;
    }
    const bool framesRetired = wait_retire_all_frames(engine, UINT64_MAX);
    // Submission fences do not retire the WSI waits on presentation semaphores.
    ktx_queue_lock(&engine->shared->queueMutex);
    VkResult retired = deviceIdle ? vkDeviceWaitIdle(engine->shared->device) :
                                    vkQueueWaitIdle(engine->shared->graphicsQueue);
    if (retired != VK_SUCCESS && retired != VK_ERROR_DEVICE_LOST) {
        retired = deviceIdle ? vkQueueWaitIdle(engine->shared->graphicsQueue) :
                               vkDeviceWaitIdle(engine->shared->device);
    }
    ktx_queue_unlock(&engine->shared->queueMutex);
    if (retired != VK_SUCCESS && retired != VK_ERROR_DEVICE_LOST) return check(retired, "outputIdle");
    if (retired == VK_SUCCESS && !framesRetired && !wait_retire_all_frames(engine, UINT64_MAX)) return false;
    for (uint32_t index = 0; index < kFramesInFlight; index++) {
        engine->frames[index].submitted = false;
    }
    return true;
}

static bool ready_internal(const ktx_engine *engine) {
    return engine->shared && engine->shared->device && engine->surface && engine->swapchain &&
           !engine->outputInvalid && engine->seqImage && engine->seqLayers > 0;
}

static bool clear_output_window(ktx_engine *engine) {
    if (!engine->shared || !engine->shared->device) return true;
    if (!destroy_swapchain(engine, !engine->narrowTeardown)) return false;
    for (uint32_t index = 0; index < kFramesInFlight; index++) {
        engine->frames[index].preparedRead.valid = false;
    }
    if (engine->surface) {
        vkDestroySurfaceKHR(engine->shared->instance, engine->surface, NULL);
        engine->surface = VK_NULL_HANDLE;
    }
    if (engine->window) {
        ANativeWindow_release(engine->window);
        engine->window = NULL;
    }
    return true;
}

ktx_engine *ktx_engine_create(void) {
    ktx_engine *engine = calloc(1, sizeof(*engine));
    if (!engine) return NULL;
    if (!initialize(engine)) {
        ktx_engine_destroy(engine);
        return NULL;
    }
    return engine;
}

bool ktx_engine_destroy(ktx_engine *engine) {
    if (!engine) return true;
    ktx_shared_device *owned = engine->shared;
    if (!owned) {
        free(engine);
        return true;
    }
    if (owned->device) {
        if (!retire_initial_upload(engine)) return false;
        if (!clear_output_window(engine)) {
            KTX_LOGE("Cannot safely destroy engine: output did not retire");
            return false;
        }
        destroy_sequence_resources(engine);
        for (uint32_t index = 0; index < kFramesInFlight; index++) {
            FrameSlot *slot = &engine->frames[index];
            destroy_upload_buffer(engine, slot);
            if (slot->imageAvailable) {
                vkDestroySemaphore(owned->device, slot->imageAvailable, NULL);
            }
            if (slot->acquireFence) {
                vkDestroyFence(owned->device, slot->acquireFence, NULL);
            }
            if (slot->fence) {
                vkDestroyFence(owned->device, slot->fence, NULL);
            }
        }
        if (engine->cmdPool) {
            vkDestroyCommandPool(owned->device, engine->cmdPool, NULL);
        }
        if (engine->vertexBuffer) {
            vkDestroyBuffer(owned->device, engine->vertexBuffer, NULL);
        }
        if (engine->vertexMemory) {
            vkFreeMemory(owned->device, engine->vertexMemory, NULL);
        }
    }
    ktx_shared_device_release();
    free(engine);
    return true;
}

bool ktx_engine_set_output_window(ktx_engine *engine, ANativeWindow *window, int width, int height) {
    if (!engine) return false;
    // An unchanged successful binding needs neither the queue lock nor WSI rebuild.
    if (ktx_output_binding_can_reuse(&engine->outputBinding, window, width, height,
                                     engine->surface && engine->swapchain)) {
        return true;
    }
    ktx_output_binding_invalidate(&engine->outputBinding);
    if (!window) return false;
    if (!clear_output_window(engine)) return false;
    ANativeWindow_acquire(window);
    engine->window = window;
    VkAndroidSurfaceCreateInfoKHR createInfo = {
            .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR,
            .pNext = NULL,
            .flags = 0,
            .window = window,
    };
    if (!check(vkCreateAndroidSurfaceKHR(engine->shared->instance, &createInfo, NULL,
                                        &engine->surface), "androidSurface")) {
        ANativeWindow_release(window);
        engine->window = NULL;
        return false;
    }
    VkBool32 supported = VK_FALSE;
    vkGetPhysicalDeviceSurfaceSupportKHR(
            engine->shared->physical, engine->shared->graphicsQueueFamily, engine->surface,
            &supported);
    if (!supported) {
        KTX_LOGE("queue family does not support present");
        clear_output_window(engine);
        return false;
    }
    if (!create_swapchain(engine, width, height)) {
        clear_output_window(engine);
        return false;
    }
    ktx_output_binding_record_success(&engine->outputBinding, window, width, height);
    return true;
}

bool ktx_engine_clear_output_window(ktx_engine *engine) {
    return !engine || clear_output_window(engine);
}

void ktx_engine_set_narrow_teardown(ktx_engine *engine, bool enabled) {
    if (engine) engine->narrowTeardown = enabled;
}

bool ktx_engine_set_hue_rows(ktx_engine *engine, const float *rows, size_t length) {
    if (!engine || !rows || length != 12 || engine->seqImage) return false;
    memcpy(engine->colorPush.rows, rows, sizeof(engine->colorPush.rows));
    engine->colorEnabled = true;
    return true;
}

bool ktx_engine_set_texture_array_file(ktx_engine *engine, uint32_t format, uint32_t width,
                                       uint32_t height, uint32_t layers, int fd, int64_t offset,
                                       size_t length) {
    return engine && set_texture_array_raw(engine, (VkFormat) format, width, height, layers,
                                            NULL, length, fd, offset, false);
}

bool ktx_engine_set_immutable_texture_array_file(ktx_engine *engine, uint32_t format, uint32_t width,
                                                 uint32_t height, uint32_t layers, int fd, int64_t offset,
                                                 size_t length) {
    return engine && set_texture_array_raw(engine, (VkFormat) format, width, height, layers,
                                            NULL, length, fd, offset, true);
}

uint64_t ktx_engine_resident_bytes(const ktx_engine *engine) {
    if (!engine) return 0;
    uint64_t bytes = 0;
    const VkDeviceSize allocations[] = {
        engine->seqAllocationBytes,
        engine->vertexAllocationBytes,
        engine->pendingUploadStaging.allocationBytes,
    };
    for (size_t index = 0; index < sizeof(allocations) / sizeof(*allocations); ++index) {
        if (allocations[index] > UINT64_MAX - bytes) return UINT64_MAX;
        bytes += allocations[index];
    }
    for (uint32_t index = 0; index < kFramesInFlight; ++index) {
        const VkDeviceSize allocation = engine->frames[index].uploadAllocationBytes;
        if (allocation > UINT64_MAX - bytes) return UINT64_MAX;
        bytes += allocation;
    }
    return bytes;
}

bool ktx_engine_trim_upload_resources(ktx_engine *engine) {
    if (!engine || !engine->shared) return true;
    if (engine->swapchain || engine->surface || engine->window) return false;
    for (uint32_t index = 0; index < kFramesInFlight; ++index) {
        if (engine->frames[index].acquired) return false;
    }
    if (!retire_initial_upload(engine) || !wait_retire_all_frames(engine, UINT64_MAX)) return false;
    for (uint32_t index = 0; index < kFramesInFlight; ++index) {
        destroy_upload_buffer(engine, &engine->frames[index]);
    }
    return true;
}

bool ktx_engine_set_texture_array(ktx_engine *engine, const uint8_t *data, size_t length) {
    return engine && set_texture_array(engine, data, length);
}

bool ktx_engine_set_texture_array_raw(ktx_engine *engine, uint32_t format, uint32_t width,
                                      uint32_t height, uint32_t layers, const uint8_t *data,
                                      size_t length) {
    return engine && set_texture_array_raw(engine, (VkFormat) format, width, height, layers,
                                            data, length, -1, 0, false);
}

bool ktx_engine_set_texture_array_zstd(ktx_engine *engine, uint32_t format, uint32_t width,
                                       uint32_t height, uint32_t layers, const uint8_t *compressed,
                                       size_t compressedLength, size_t uncompressedLength) {
    return engine && set_texture_array_zstd(engine, (VkFormat) format, width, height, layers,
                                             compressed, compressedLength, uncompressedLength);
}

bool ktx_engine_present_frame(ktx_engine *engine, uint32_t layer) {
    return engine && engine->shared && present(engine, layer);
}

bool ktx_engine_present_frame_file(ktx_engine *engine, uint32_t layer, int fd, int64_t offset,
                                   size_t length, int *ioError) {
    *ioError = 0;
    if (!engine || !engine->shared) return false;
    return present_file(engine, layer, fd, offset, length, ioError, NULL);
}

bool ktx_engine_ready(const ktx_engine *engine) {
    return engine && ready_internal(engine);
}

bool ktx_engine_present_frame_bytes(ktx_engine *engine, uint32_t layer, const void *bytes,
                                    size_t length) {
    if (!engine || !engine->shared || !bytes) return false;
    int ioError = 0;
    return present_file(engine, layer, -1, 0, length, &ioError, bytes);
}
