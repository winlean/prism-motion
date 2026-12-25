#include "ktx_vk_shared_device.h"
#include "ktx_queue_guard.h"

#include "shaders/ktx_seq_frag_spv.h"
#include "shaders/ktx_vert_spv.h"

#include <android/log.h>
#include <stdlib.h>

#define KTX_VK_LOG_TAG "KtxAnimVk"
#define KTX_LOGI(...) __android_log_print(ANDROID_LOG_INFO, KTX_VK_LOG_TAG, __VA_ARGS__)
#define KTX_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, KTX_VK_LOG_TAG, __VA_ARGS__)

static const uint32_t kApiVersion = VK_API_VERSION_1_1;
static ktx_shared_device *gSharedDevice;
static pthread_mutex_t gSharedDeviceMutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t gPrewarmMutex = PTHREAD_MUTEX_INITIALIZER;
static int gPrewarmRefs;

static bool check(VkResult result, const char *what) {
    if (result == VK_SUCCESS) return true;
    KTX_LOGE("%s failed: %d", what, (int) result);
    return false;
}

static VkShaderModule makeShaderModule(VkDevice device, const uint32_t *words, size_t count) {
    VkShaderModuleCreateInfo info = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = count * sizeof(uint32_t),
            .pCode = words,
    };
    VkShaderModule module = VK_NULL_HANDLE;
    if (vkCreateShaderModule(device, &info, NULL, &module) != VK_SUCCESS) {
        return VK_NULL_HANDLE;
    }
    return module;
}

static bool init_device(ktx_shared_device *shared) {
    uint32_t instanceApi = 0;
    vkEnumerateInstanceVersion(&instanceApi);
    if (instanceApi < kApiVersion) {
        KTX_LOGE("Instance Vulkan %u.%u < 1.1", VK_VERSION_MAJOR(instanceApi),
                 VK_VERSION_MINOR(instanceApi));
        return false;
    }

    const char *instanceExtensions[] = {
            VK_KHR_SURFACE_EXTENSION_NAME,
            VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
    };
    VkApplicationInfo app = {
            .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
            .pApplicationName = "kap",
            .applicationVersion = 1,
            .pEngineName = "kap",
            .engineVersion = 1,
            .apiVersion = kApiVersion,
    };
    VkInstanceCreateInfo instanceInfo = {
            .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
            .pApplicationInfo = &app,
            .enabledExtensionCount = sizeof(instanceExtensions) / sizeof(instanceExtensions[0]),
            .ppEnabledExtensionNames = instanceExtensions,
    };
    if (!check(vkCreateInstance(&instanceInfo, NULL, &shared->instance), "vkCreateInstance")) {
        return false;
    }

    uint32_t count = 0;
    if (!check(vkEnumeratePhysicalDevices(shared->instance, &count, NULL),
               "vkEnumeratePhysicalDevices") || count == 0) return false;
    VkPhysicalDevice *devices = calloc(count, sizeof(*devices));
    if (!devices) return false;
    VkResult enumerated = vkEnumeratePhysicalDevices(shared->instance, &count, devices);
    if (enumerated != VK_INCOMPLETE && !check(enumerated, "vkEnumeratePhysicalDevices")) {
        free(devices);
        return false;
    }
    bool found = false;
    for (uint32_t deviceIndex = 0; deviceIndex < count && !found; ++deviceIndex) {
        VkPhysicalDevice physicalDevice = devices[deviceIndex];
        VkPhysicalDeviceProperties props = {0};
        vkGetPhysicalDeviceProperties(physicalDevice, &props);
        if (props.apiVersion < kApiVersion) continue;
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, &queueCount, NULL);
        if (queueCount == 0) continue;
        VkQueueFamilyProperties *queues = calloc(queueCount, sizeof(*queues));
        if (!queues) {
            free(devices);
            return false;
        }
        vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, &queueCount, queues);
        for (uint32_t index = 0; index < queueCount; index++) {
            if ((queues[index].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0) continue;
            shared->physical = physicalDevice;
            shared->graphicsQueueFamily = index;
            KTX_LOGI("Shared VkDevice GPU: %s (api %u.%u)", props.deviceName,
                     VK_VERSION_MAJOR(props.apiVersion),
                     VK_VERSION_MINOR(props.apiVersion));
            found = true;
            break;
        }
        free(queues);
    }
    free(devices);
    if (!found) {
        KTX_LOGE("No Vulkan 1.1 graphics device");
        return false;
    }

    const char *deviceExtensions[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    float priority = 1.f;
    VkDeviceQueueCreateInfo queueInfo = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
            .queueFamilyIndex = shared->graphicsQueueFamily,
            .queueCount = 1,
            .pQueuePriorities = &priority,
    };
    VkPhysicalDeviceFeatures supported = {0};
    vkGetPhysicalDeviceFeatures(shared->physical, &supported);
    shared->astcSupported = supported.textureCompressionASTC_LDR == VK_TRUE;
    shared->etc2Supported = supported.textureCompressionETC2 == VK_TRUE;
    VkPhysicalDeviceFeatures enabled = {0};
    enabled.textureCompressionASTC_LDR = shared->astcSupported ? VK_TRUE : VK_FALSE;
    enabled.textureCompressionETC2 = shared->etc2Supported ? VK_TRUE : VK_FALSE;
    VkDeviceCreateInfo deviceInfo = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
            .queueCreateInfoCount = 1,
            .pQueueCreateInfos = &queueInfo,
            .enabledExtensionCount = sizeof(deviceExtensions) / sizeof(deviceExtensions[0]),
            .ppEnabledExtensionNames = deviceExtensions,
            .pEnabledFeatures = &enabled,
    };
    if (!check(vkCreateDevice(shared->physical, &deviceInfo, NULL, &shared->device),
               "vkCreateDevice")) {
        return false;
    }
    vkGetDeviceQueue(shared->device, shared->graphicsQueueFamily, 0, &shared->graphicsQueue);

    shared->vertModule = makeShaderModule(shared->device, ktxVertSpv, ktxVertSpv_WORDS);
    shared->fragModule = makeShaderModule(shared->device, ktxSeqFragSpv, ktxSeqFragSpv_WORDS);
    if (!shared->vertModule || !shared->fragModule) return false;
    vkGetPhysicalDeviceMemoryProperties(shared->physical, &shared->memoryProps);
    if (!ktx_vk_resource_pool_init(&shared->resourcePool, shared->device)) return false;
    if (!ktx_vk_pipeline_pool_init(&shared->pipelinePool, shared->device,
                                   shared->vertModule, shared->fragModule)) return false;
    KTX_LOGI("Shared VkDevice ready (ASTC=%d ETC2=%d)", (int) shared->astcSupported,
             (int) shared->etc2Supported);
    return true;
}

static void destroy_device(ktx_shared_device *shared) {
    if (shared->device) vkDeviceWaitIdle(shared->device);
    ktx_vk_resource_pool_destroy(&shared->resourcePool);
    ktx_vk_pipeline_pool_destroy(&shared->pipelinePool);
    if (shared->vertModule) vkDestroyShaderModule(shared->device, shared->vertModule, NULL);
    if (shared->fragModule) vkDestroyShaderModule(shared->device, shared->fragModule, NULL);
    if (shared->device) vkDestroyDevice(shared->device, NULL);
    if (shared->instance) vkDestroyInstance(shared->instance, NULL);
    pthread_mutex_destroy(&shared->queueMutex);
    free(shared);
}

ktx_shared_device *ktx_shared_device_acquire(void) {
    pthread_mutex_lock(&gSharedDeviceMutex);
    if (!gSharedDevice) {
        ktx_shared_device *created = calloc(1, sizeof(*created));
        if (!created) goto done;
        if (!ktx_queue_init(&created->queueMutex)) {
            free(created);
            goto done;
        }
        if (!init_device(created)) {
            destroy_device(created);
            goto done;
        }
        gSharedDevice = created;
    }
    gSharedDevice->refCount++;
    KTX_LOGI("Shared VkDevice acquire ref=%d", gSharedDevice->refCount);
done: {
        ktx_shared_device *shared = gSharedDevice;
        pthread_mutex_unlock(&gSharedDeviceMutex);
        return shared;
    }
}

void ktx_shared_device_release(void) {
    pthread_mutex_lock(&gSharedDeviceMutex);
    if (gSharedDevice) {
        gSharedDevice->refCount--;
        KTX_LOGI("Shared VkDevice release ref=%d", gSharedDevice->refCount);
        if (gSharedDevice->refCount <= 0) {
            destroy_device(gSharedDevice);
            gSharedDevice = NULL;
        }
    }
    pthread_mutex_unlock(&gSharedDeviceMutex);
}

void ktx_shared_device_prewarm(void) {
    pthread_mutex_lock(&gPrewarmMutex);
    bool already = gPrewarmRefs > 0;
    pthread_mutex_unlock(&gPrewarmMutex);
    if (already || !ktx_shared_device_acquire()) return;

    pthread_mutex_lock(&gPrewarmMutex);
    already = gPrewarmRefs > 0;
    if (!already) gPrewarmRefs++;
    pthread_mutex_unlock(&gPrewarmMutex);
    if (already) {
        ktx_shared_device_release();
        return;
    }
    KTX_LOGI("Shared VkDevice prewarmed");
}

void ktx_shared_device_consume_prewarm(void) {
    pthread_mutex_lock(&gPrewarmMutex);
    bool take = gPrewarmRefs > 0;
    if (take) gPrewarmRefs--;
    pthread_mutex_unlock(&gPrewarmMutex);
    if (take) ktx_shared_device_release();
}
