#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#include <android/hardware_buffer.h>
#include <sys/socket.h>
#include <unistd.h>
#include <algorithm>
#include <cstring>
#include <sstream>
#include <string>
#include <vector>

static std::string clean(const char* value) {
    std::string out = value ? value : "";
    for (char& c : out) if (c == ';' || c == ',' || c == '\n' || c == '\r') c = '_';
    return out;
}
static std::string version(uint32_t v) {
    std::ostringstream s; s << VK_VERSION_MAJOR(v) << "." << VK_VERSION_MINOR(v) << "." << VK_VERSION_PATCH(v); return s.str();
}
static std::string join(const std::vector<std::string>& values) {
    std::ostringstream s; for (size_t i=0;i<values.size();i++){ if(i) s << ","; s << values[i]; } return s.str();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dnctf_movingout2_graphics_VulkanNativeProbe_probeNative(JNIEnv* env, jobject) {
    uint32_t loaderVersion = VK_API_VERSION_1_0;
    auto enumerateVersion = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion"));
    VkResult versionResult = enumerateVersion ? enumerateVersion(&loaderVersion) : VK_ERROR_EXTENSION_NOT_PRESENT;
    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "Moving Out 2 Android Diagnostics";
    app.applicationVersion = 1;
    app.pEngineName = "Diagnostics";
    app.engineVersion = 1;
    if (versionResult != VK_SUCCESS) loaderVersion = VK_API_VERSION_1_0;
    const uint32_t instanceApiVersion = std::min(loaderVersion, VK_API_VERSION_1_3);
    app.apiVersion = instanceApiVersion;
    VkInstanceCreateInfo create{};
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &app;
    VkInstance instance = VK_NULL_HANDLE;
    VkResult created = vkCreateInstance(&create, nullptr, &instance);
    std::ostringstream out;
    out << "loaderApi=" << version(loaderVersion)
        << ";instanceApi=" << version(instanceApiVersion) << ";";
    if (created != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        out << "status=instance_create_failed;vkResult=" << static_cast<int>(created);
        return env->NewStringUTF(out.str().c_str());
    }
    uint32_t count = 0;
    VkResult enumeration = vkEnumeratePhysicalDevices(instance, &count, nullptr);
    if (enumeration != VK_SUCCESS || count == 0) {
        out << "status=no_physical_device;vkResult=" << static_cast<int>(enumeration);
        vkDestroyInstance(instance, nullptr);
        return env->NewStringUTF(out.str().c_str());
    }
    std::vector<VkPhysicalDevice> devices(count);
    enumeration = vkEnumeratePhysicalDevices(instance, &count, devices.data());
    if (enumeration != VK_SUCCESS || count == 0) {
        out << "status=device_enumeration_failed;vkResult=" << static_cast<int>(enumeration);
        vkDestroyInstance(instance, nullptr);
        return env->NewStringUTF(out.str().c_str());
    }
    VkPhysicalDeviceProperties props{};
    vkGetPhysicalDeviceProperties(devices[0], &props);
    uint32_t extCount = 0;
    VkResult extResult = vkEnumerateDeviceExtensionProperties(devices[0], nullptr, &extCount, nullptr);
    if (extResult != VK_SUCCESS) {
        out << "status=device_extension_enumeration_failed;vkResult=" << static_cast<int>(extResult);
        vkDestroyInstance(instance, nullptr);
        return env->NewStringUTF(out.str().c_str());
    }
    std::vector<VkExtensionProperties> ext(extCount);
    if (extCount) {
        extResult = vkEnumerateDeviceExtensionProperties(devices[0], nullptr, &extCount, ext.data());
        if (extResult != VK_SUCCESS) {
            out << "status=device_extension_enumeration_failed;vkResult=" << static_cast<int>(extResult);
            vkDestroyInstance(instance, nullptr);
            return env->NewStringUTF(out.str().c_str());
        }
    }
    std::vector<std::string> names;
    names.reserve(extCount);
    for (const auto& e : ext) names.emplace_back(e.extensionName);
    out << "status=ok;device=" << clean(props.deviceName)
        << ";vendorId=" << props.vendorID << ";deviceId=" << props.deviceID
        << ";deviceApi=" << version(props.apiVersion)
        << ";driverVersionRaw=0x" << std::hex << props.driverVersion << std::dec
        << ";deviceType=" << static_cast<int>(props.deviceType)
        << ";deviceExtensions=" << join(names)
        << ";physicalDeviceCount=" << count;
    // Report AHardwareBuffer-related extension availability for every enumerated
    // device. This is discovery only: it does not enable the extension, query
    // import properties, create an external image, or prove that import works.
    for (uint32_t i = 0; i < count; ++i) {
        VkPhysicalDeviceProperties deviceProps{};
        vkGetPhysicalDeviceProperties(devices[i], &deviceProps);
        uint32_t deviceExtCount = 0;
        VkResult deviceExtResult =
            vkEnumerateDeviceExtensionProperties(devices[i], nullptr, &deviceExtCount, nullptr);
        if (deviceExtResult != VK_SUCCESS) {
            out << ";device" << i << "ExtensionQuery=error_" << static_cast<int>(deviceExtResult);
            continue;
        }
        std::vector<VkExtensionProperties> deviceExts(deviceExtCount);
        if (deviceExtCount > 0) {
            deviceExtResult = vkEnumerateDeviceExtensionProperties(
                devices[i], nullptr, &deviceExtCount, deviceExts.data());
            if (deviceExtResult != VK_SUCCESS) {
                out << ";device" << i << "ExtensionQuery=error_" << static_cast<int>(deviceExtResult);
                continue;
            }
        }
        const auto hasExtension = [&deviceExts](const char* requested) {
            return std::any_of(deviceExts.begin(), deviceExts.end(),
                [requested](const VkExtensionProperties& extension) {
                    return std::strcmp(extension.extensionName, requested) == 0;
                });
        };
        const bool hasAhbImport =
            hasExtension("VK_ANDROID_external_memory_android_hardware_buffer");
        const bool hasExternalMemoryExtension = hasExtension("VK_KHR_external_memory");
        const bool hasDedicatedAllocationExtension = hasExtension("VK_KHR_dedicated_allocation");
        const bool hasMaintenance5Extension = hasExtension("VK_KHR_maintenance5");
        const bool hasRobustness2Extension = hasExtension("VK_EXT_robustness2");
        const bool hasTransformFeedbackExtension = hasExtension("VK_EXT_transform_feedback");

        // These KHR extensions are promoted to Vulkan 1.1 core. Report the
        // advertised names separately from the effective core-or-extension support.
        const bool externalMemoryAvailable =
            deviceProps.apiVersion >= VK_API_VERSION_1_1 || hasExternalMemoryExtension;
        const bool dedicatedAllocationAvailable =
            deviceProps.apiVersion >= VK_API_VERSION_1_1 || hasDedicatedAllocationExtension;

        // DXVK 2.7.1 profile discovery. This mirrors the pinned upstream
        // VP_DXVK_requirements.json D3D11 FL10.1 baseline; it is not a runtime
        // DXVK launch test and must not be treated as mobile-driver certification.
        VkPhysicalDeviceFeatures2 features2{};
        features2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
        VkPhysicalDeviceVulkan11Features vulkan11{};
        vulkan11.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES;
        VkPhysicalDeviceVulkan12Features vulkan12{};
        vulkan12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
        VkPhysicalDeviceVulkan13Features vulkan13{};
        vulkan13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
        VkPhysicalDeviceRobustness2FeaturesEXT robustness2{};
        robustness2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
        VkPhysicalDeviceTransformFeedbackFeaturesEXT transformFeedback{};
        transformFeedback.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TRANSFORM_FEEDBACK_FEATURES_EXT;
        VkPhysicalDeviceMaintenance5FeaturesKHR maintenance5{};
        maintenance5.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_5_FEATURES_KHR;

        void* featureChain = nullptr;
        void** featureChainTail = &featureChain;
        // Resolve Vulkan 1.1 query entry points through the instance. Android's
        // loader exports vkGetInstanceProcAddr, but does not guarantee direct
        // linkable symbols for promoted device-query commands.
        auto getPhysicalDeviceFeatures2 =
            reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
                vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2"));
        auto getPhysicalDeviceProperties2 =
            reinterpret_cast<PFN_vkGetPhysicalDeviceProperties2>(
                vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceProperties2"));
        const bool features2Queryable =
            instanceApiVersion >= VK_API_VERSION_1_1 &&
            getPhysicalDeviceFeatures2 != nullptr &&
            getPhysicalDeviceProperties2 != nullptr;
        const bool vulkan11Queryable =
            instanceApiVersion >= VK_API_VERSION_1_1 &&
            deviceProps.apiVersion >= VK_API_VERSION_1_1;
        const bool vulkan12Queryable =
            instanceApiVersion >= VK_API_VERSION_1_2 &&
            deviceProps.apiVersion >= VK_API_VERSION_1_2;
        const bool vulkan13Queryable =
            instanceApiVersion >= VK_API_VERSION_1_3 &&
            deviceProps.apiVersion >= VK_API_VERSION_1_3;
        if (vulkan11Queryable) {
            *featureChainTail = &vulkan11;
            featureChainTail = &vulkan11.pNext;
        }
        if (vulkan12Queryable) {
            *featureChainTail = &vulkan12;
            featureChainTail = &vulkan12.pNext;
        }
        if (vulkan13Queryable) {
            *featureChainTail = &vulkan13;
            featureChainTail = &vulkan13.pNext;
        }
        if (hasRobustness2Extension) {
            *featureChainTail = &robustness2;
            featureChainTail = &robustness2.pNext;
        }
        if (hasTransformFeedbackExtension) {
            *featureChainTail = &transformFeedback;
            featureChainTail = &transformFeedback.pNext;
        }
        const bool maintenance5Queryable =
            features2Queryable && hasMaintenance5Extension;
        if (maintenance5Queryable) {
            *featureChainTail = &maintenance5;
            featureChainTail = &maintenance5.pNext;
        }
        features2.pNext = featureChain;

        if (features2Queryable) {
            getPhysicalDeviceFeatures2(devices[i], &features2);
        }

        VkPhysicalDeviceProperties2 properties2{};
        properties2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
        VkPhysicalDeviceVulkan11Properties vulkan11Properties{};
        vulkan11Properties.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_PROPERTIES;
        VkPhysicalDeviceVulkan12Properties vulkan12Properties{};
        vulkan12Properties.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_PROPERTIES;
        VkPhysicalDeviceVulkan13Properties vulkan13Properties{};
        vulkan13Properties.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_PROPERTIES;
        void* propertiesChain = nullptr;
        void** propertiesChainTail = &propertiesChain;
        if (vulkan11Queryable) {
            *propertiesChainTail = &vulkan11Properties;
            propertiesChainTail = &vulkan11Properties.pNext;
        }
        if (vulkan12Queryable) {
            *propertiesChainTail = &vulkan12Properties;
            propertiesChainTail = &vulkan12Properties.pNext;
        }
        if (vulkan13Queryable) {
            *propertiesChainTail = &vulkan13Properties;
            propertiesChainTail = &vulkan13Properties.pNext;
        }
        properties2.pNext = propertiesChain;
        if (features2Queryable) {
            getPhysicalDeviceProperties2(devices[i], &properties2);
        }

        const bool maintenance5Available =
            maintenance5Queryable && maintenance5.maintenance5;
        const bool dxvk271ProfileQueryable =
            vulkan13Queryable &&
            (deviceProps.apiVersion < VK_MAKE_API_VERSION(0, 1, 4, 0) ||
             hasMaintenance5Extension);
        const VkPhysicalDeviceFeatures& coreFeatures = features2.features;
        const bool vulkan10Requirements = coreFeatures.robustBufferAccess;
        const bool vulkan11Requirements =
            vulkan11Queryable &&
            vulkan11.multiview && vulkan11.shaderDrawParameters &&
            vulkan11Properties.maxMultiviewViewCount >= 6 &&
            vulkan11Properties.maxMultiviewInstanceIndex >= 134217727;
        const bool vulkan12Requirements =
            vulkan12Queryable &&
            vulkan12.uniformBufferStandardLayout &&
            vulkan12.subgroupBroadcastDynamicId &&
            vulkan12.imagelessFramebuffer &&
            vulkan12.separateDepthStencilLayouts &&
            vulkan12.hostQueryReset &&
            vulkan12.timelineSemaphore &&
            vulkan12.shaderSubgroupExtendedTypes &&
            vulkan12Properties.maxTimelineSemaphoreValueDifference >= 2147483647ULL;
        const bool vulkan13Requirements =
            vulkan13Queryable &&
            vulkan12.vulkanMemoryModel &&
            vulkan12.vulkanMemoryModelDeviceScope &&
            vulkan12.bufferDeviceAddress &&
            vulkan13.robustImageAccess &&
            vulkan13.shaderTerminateInvocation &&
            vulkan13.shaderZeroInitializeWorkgroupMemory &&
            vulkan13.synchronization2 &&
            vulkan13.shaderIntegerDotProduct &&
            vulkan13.maintenance4 &&
            vulkan13.pipelineCreationCacheControl &&
            vulkan13.subgroupSizeControl &&
            vulkan13.computeFullSubgroups &&
            vulkan13.shaderDemoteToHelperInvocation &&
            vulkan13.inlineUniformBlock &&
            vulkan13.dynamicRendering;
        const bool dxvkCommonFeatures =
            coreFeatures.shaderSampledImageArrayDynamicIndexing &&
            vulkan12Queryable &&
            vulkan12.descriptorIndexing &&
            vulkan12.descriptorBindingSampledImageUpdateAfterBind &&
            vulkan12.descriptorBindingUpdateUnusedWhilePending &&
            vulkan12.descriptorBindingPartiallyBound &&
            vulkan12.runtimeDescriptorArray;
        const bool dxvkD3d11CoreBaseline =
            coreFeatures.depthBiasClamp &&
            coreFeatures.depthClamp &&
            coreFeatures.dualSrcBlend &&
            coreFeatures.fillModeNonSolid &&
            coreFeatures.fullDrawIndexUint32 &&
            coreFeatures.geometryShader &&
            coreFeatures.imageCubeArray &&
            coreFeatures.independentBlend &&
            coreFeatures.multiViewport &&
            coreFeatures.occlusionQueryPrecise &&
            coreFeatures.sampleRateShading &&
            coreFeatures.shaderClipDistance &&
            coreFeatures.shaderCullDistance &&
            coreFeatures.shaderImageGatherExtended &&
            coreFeatures.textureCompressionBC &&
            vulkan12.samplerMirrorClampToEdge;
        const bool robustness2Features =
            hasRobustness2Extension &&
            robustness2.nullDescriptor && robustness2.robustBufferAccess2;
        const bool transformFeedbackFeatures =
            hasTransformFeedbackExtension &&
            transformFeedback.transformFeedback && transformFeedback.geometryStreams;
        const bool pushConstantsSufficient = deviceProps.limits.maxPushConstantsSize >= 256;
        const bool dxvk271Properties =
            vulkan13Properties.maxBufferSize >= 1073741824ULL &&
            vulkan13Properties.maxInlineUniformBlockSize >= 256 &&
            vulkan13Properties.maxPerStageDescriptorInlineUniformBlocks >= 4 &&
            vulkan13Properties.maxPerStageDescriptorUpdateAfterBindInlineUniformBlocks >= 4 &&
            vulkan13Properties.maxDescriptorSetInlineUniformBlocks >= 4 &&
            vulkan13Properties.maxDescriptorSetUpdateAfterBindInlineUniformBlocks >= 4 &&
            vulkan13Properties.maxInlineUniformTotalSize >= 4;
        const bool dxvk271Eligible =
            dxvk271ProfileQueryable &&
            vulkan10Requirements && vulkan11Requirements &&
            vulkan12Requirements && vulkan13Requirements &&
            dxvkCommonFeatures && dxvkD3d11CoreBaseline &&
            maintenance5Available && robustness2Features &&
            transformFeedbackFeatures && pushConstantsSufficient &&
            dxvk271Properties;
        const bool dxvk1103Candidate = deviceProps.apiVersion >= VK_API_VERSION_1_1;

        out << ";device" << i << "Name=" << clean(deviceProps.deviceName)
            << ";device" << i << "Api=" << version(deviceProps.apiVersion)
            << ";device" << i << "AhbImportExtension=" << (hasAhbImport ? 1 : 0)
            << ";device" << i << "ExternalMemoryExtension=" << (hasExternalMemoryExtension ? 1 : 0)
            << ";device" << i << "DedicatedAllocationExtension=" << (hasDedicatedAllocationExtension ? 1 : 0)
            << ";device" << i << "ExternalMemoryAvailable=" << (externalMemoryAvailable ? 1 : 0)
            << ";device" << i << "DedicatedAllocationAvailable=" << (dedicatedAllocationAvailable ? 1 : 0)
            << ";device" << i << "Maintenance5Extension=" << (hasMaintenance5Extension ? 1 : 0)
            << ";device" << i << "Maintenance5Available=" << (maintenance5Available ? 1 : 0)
            << ";device" << i << "Robustness2Extension=" << (hasRobustness2Extension ? 1 : 0)
            << ";device" << i << "NullDescriptor=" << (features2Queryable && robustness2.nullDescriptor ? 1 : 0)
            << ";device" << i << "RobustBufferAccess2=" << (features2Queryable && robustness2.robustBufferAccess2 ? 1 : 0)
            << ";device" << i << "TransformFeedbackExtension=" << (hasTransformFeedbackExtension ? 1 : 0)
            << ";device" << i << "TransformFeedback=" << (features2Queryable && transformFeedback.transformFeedback ? 1 : 0)
            << ";device" << i << "GeometryStreams=" << (features2Queryable && transformFeedback.geometryStreams ? 1 : 0)
            << ";device" << i << "Maintenance5Feature=" << (features2Queryable && maintenance5.maintenance5 ? 1 : 0)
            << ";device" << i << "Vulkan10Requirements=" << (features2Queryable && vulkan10Requirements ? 1 : 0)
            << ";device" << i << "Vulkan11Requirements=" << (features2Queryable && vulkan11Requirements ? 1 : 0)
            << ";device" << i << "Vulkan12Requirements=" << (features2Queryable && vulkan12Requirements ? 1 : 0)
            << ";device" << i << "Vulkan13Requirements=" << (features2Queryable && vulkan13Requirements ? 1 : 0)
            << ";device" << i << "DxvkCommonFeatures=" << (features2Queryable && dxvkCommonFeatures ? 1 : 0)
            << ";device" << i << "DxvkD3d11CoreBaseline=" << (features2Queryable && dxvkD3d11CoreBaseline ? 1 : 0)
            << ";device" << i << "MaxPushConstantsSize=" << deviceProps.limits.maxPushConstantsSize
            << ";device" << i << "Dxvk271Properties=" << (features2Queryable && dxvk271Properties ? 1 : 0)
            << ";device" << i << "MaxMultiviewViewCount=" << vulkan11Properties.maxMultiviewViewCount
            << ";device" << i << "MaxMultiviewInstanceIndex=" << vulkan11Properties.maxMultiviewInstanceIndex
            << ";device" << i << "MaxTimelineSemaphoreValueDifference=" << vulkan12Properties.maxTimelineSemaphoreValueDifference
            << ";device" << i << "MaxBufferSize=" << vulkan13Properties.maxBufferSize
            << ";device" << i << "MaxInlineUniformBlockSize=" << vulkan13Properties.maxInlineUniformBlockSize
            << ";device" << i << "Features2Status=" << (features2Queryable ? "queried" : "unavailable_instance_api_1_0")
            << ";device" << i << "Dxvk271Profile=" << (dxvk271ProfileQueryable ? (dxvk271Eligible ? "eligible" : "unsupported") : "not_verified")
            << ";device" << i << "Dxvk1103VulkanCandidate=" << (dxvk1103Candidate ? 1 : 0);
    }
    vkDestroyInstance(instance, nullptr);
    return env->NewStringUTF(out.str().c_str());
}


static bool renderAndPresentClearFrame(
    VkDevice device, VkQueue queue, uint32_t queueFamily, VkSwapchainKHR swapchain,
    VkImage image, VkFormat format, VkExtent2D extent, VkSemaphore imageAvailable,
    PFN_vkQueuePresentKHR queuePresent, uint32_t imageIndex) {
    VkImageView imageView = VK_NULL_HANDLE;
    VkRenderPass renderPass = VK_NULL_HANDLE;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;
    VkCommandPool commandPool = VK_NULL_HANDLE;
    VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
    VkSemaphore renderFinished = VK_NULL_HANDLE;
    bool submitted = false;
    bool presented = false;

    VkImageViewCreateInfo viewInfo{};
    viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    viewInfo.image = image;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = format;
    viewInfo.components = {VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY,
                           VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY};
    viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    viewInfo.subresourceRange.levelCount = 1;
    viewInfo.subresourceRange.layerCount = 1;
    if (vkCreateImageView(device, &viewInfo, nullptr, &imageView) != VK_SUCCESS) goto cleanup;

    {
        VkAttachmentDescription attachment{};
        attachment.format = format;
        attachment.samples = VK_SAMPLE_COUNT_1_BIT;
        attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        attachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        attachment.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

        VkAttachmentReference colorReference{};
        colorReference.attachment = 0;
        colorReference.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

        VkSubpassDescription subpass{};
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &colorReference;

        VkSubpassDependency dependency{};
        dependency.srcSubpass = VK_SUBPASS_EXTERNAL;
        dependency.dstSubpass = 0;
        dependency.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependency.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependency.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;

        VkRenderPassCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        info.attachmentCount = 1;
        info.pAttachments = &attachment;
        info.subpassCount = 1;
        info.pSubpasses = &subpass;
        info.dependencyCount = 1;
        info.pDependencies = &dependency;
        if (vkCreateRenderPass(device, &info, nullptr, &renderPass) != VK_SUCCESS) goto cleanup;
    }

    {
        VkFramebufferCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        info.renderPass = renderPass;
        info.attachmentCount = 1;
        info.pAttachments = &imageView;
        info.width = extent.width;
        info.height = extent.height;
        info.layers = 1;
        if (vkCreateFramebuffer(device, &info, nullptr, &framebuffer) != VK_SUCCESS) goto cleanup;
    }

    {
        VkCommandPoolCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
        info.queueFamilyIndex = queueFamily;
        if (vkCreateCommandPool(device, &info, nullptr, &commandPool) != VK_SUCCESS) goto cleanup;
    }

    {
        VkCommandBufferAllocateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        info.commandPool = commandPool;
        info.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        info.commandBufferCount = 1;
        if (vkAllocateCommandBuffers(device, &info, &commandBuffer) != VK_SUCCESS) goto cleanup;
    }

    {
        VkCommandBufferBeginInfo begin{};
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vkBeginCommandBuffer(commandBuffer, &begin) != VK_SUCCESS) goto cleanup;

        VkClearValue clear{};
        clear.color.float32[0] = 0.04f;
        clear.color.float32[1] = 0.28f;
        clear.color.float32[2] = 0.78f;
        clear.color.float32[3] = 1.0f;

        VkRenderPassBeginInfo render{};
        render.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
        render.renderPass = renderPass;
        render.framebuffer = framebuffer;
        render.renderArea.extent = extent;
        render.clearValueCount = 1;
        render.pClearValues = &clear;
        vkCmdBeginRenderPass(commandBuffer, &render, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdEndRenderPass(commandBuffer);
        if (vkEndCommandBuffer(commandBuffer) != VK_SUCCESS) goto cleanup;
    }

    {
        VkSemaphoreCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        if (vkCreateSemaphore(device, &info, nullptr, &renderFinished) != VK_SUCCESS) goto cleanup;

        const VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.waitSemaphoreCount = 1;
        submit.pWaitSemaphores = &imageAvailable;
        submit.pWaitDstStageMask = &waitStage;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &commandBuffer;
        submit.signalSemaphoreCount = 1;
        submit.pSignalSemaphores = &renderFinished;
        if (vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE) != VK_SUCCESS) goto cleanup;
        submitted = true;

        VkPresentInfoKHR present{};
        present.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
        present.waitSemaphoreCount = 1;
        present.pWaitSemaphores = &renderFinished;
        present.swapchainCount = 1;
        present.pSwapchains = &swapchain;
        present.pImageIndices = &imageIndex;
        const VkResult result = queuePresent(queue, &present);
        presented = result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR;
    }

    if (vkQueueWaitIdle(queue) != VK_SUCCESS) presented = false;

cleanup:
    if (renderFinished != VK_NULL_HANDLE) vkDestroySemaphore(device, renderFinished, nullptr);
    if (commandPool != VK_NULL_HANDLE) vkDestroyCommandPool(device, commandPool, nullptr);
    if (framebuffer != VK_NULL_HANDLE) vkDestroyFramebuffer(device, framebuffer, nullptr);
    if (renderPass != VK_NULL_HANDLE) vkDestroyRenderPass(device, renderPass, nullptr);
    if (imageView != VK_NULL_HANDLE) vkDestroyImageView(device, imageView, nullptr);
    return submitted && presented;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dnctf_movingout2_graphics_VulkanNativeProbe_probeSwapchainNative(JNIEnv* env, jobject, jobject surface) {
    if (!surface) {
        return env->NewStringUTF("status=error;detail=surface_null");
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) {
        return env->NewStringUTF("status=error;detail=native_window_null");
    }
    const int windowWidth = ANativeWindow_getWidth(window);
    const int windowHeight = ANativeWindow_getHeight(window);

    // 1. Enumerate and verify instance extensions
    uint32_t instExtCount = 0;
    vkEnumerateInstanceExtensionProperties(nullptr, &instExtCount, nullptr);
    std::vector<VkExtensionProperties> availableInstExts(instExtCount);
    if (instExtCount > 0) {
        vkEnumerateInstanceExtensionProperties(nullptr, &instExtCount, availableInstExts.data());
    }

    bool hasSurfaceExt = false;
    bool hasAndroidSurfaceExt = false;
    for (const auto& e : availableInstExts) {
        if (std::strcmp(e.extensionName, VK_KHR_SURFACE_EXTENSION_NAME) == 0) hasSurfaceExt = true;
        if (std::strcmp(e.extensionName, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME) == 0) hasAndroidSurfaceExt = true;
    }
    if (!hasSurfaceExt || !hasAndroidSurfaceExt) {
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=missing_instance_extensions;surface=" << hasSurfaceExt << ";android_surface=" << hasAndroidSurfaceExt;
        return env->NewStringUTF(err.str().c_str());
    }

    const char* enabledInstExts[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME
    };

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "Moving Out 2 Swapchain Probe";
    appInfo.applicationVersion = 1;
    appInfo.pEngineName = "SwapchainProbe";
    appInfo.engineVersion = 1;
    appInfo.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo instCreate{};
    instCreate.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCreate.pApplicationInfo = &appInfo;
    instCreate.enabledExtensionCount = 2;
    instCreate.ppEnabledExtensionNames = enabledInstExts;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult res = vkCreateInstance(&instCreate, nullptr, &instance);
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=instance_create_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    // 2. Load Surface function pointers
    auto vkCreateAndroidSurfaceKHR = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(
        vkGetInstanceProcAddr(instance, "vkCreateAndroidSurfaceKHR"));
    auto vkDestroySurfaceKHR = reinterpret_cast<PFN_vkDestroySurfaceKHR>(
        vkGetInstanceProcAddr(instance, "vkDestroySurfaceKHR"));
    auto vkGetPhysicalDeviceSurfaceSupportKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceSupportKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceSupportKHR"));
    auto vkGetPhysicalDeviceSurfaceCapabilitiesKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"));
    auto vkGetPhysicalDeviceSurfaceFormatsKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceFormatsKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfaceFormatsKHR"));
    auto vkGetPhysicalDeviceSurfacePresentModesKHR = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfacePresentModesKHR>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceSurfacePresentModesKHR"));

    if (!vkCreateAndroidSurfaceKHR || !vkDestroySurfaceKHR || !vkGetPhysicalDeviceSurfaceSupportKHR ||
        !vkGetPhysicalDeviceSurfaceCapabilitiesKHR || !vkGetPhysicalDeviceSurfaceFormatsKHR ||
        !vkGetPhysicalDeviceSurfacePresentModesKHR) {
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=missing_surface_function_pointers");
    }

    // 3. Create Android Surface
    VkAndroidSurfaceCreateInfoKHR surfaceCreate{};
    surfaceCreate.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
    surfaceCreate.window = window;

    VkSurfaceKHR surfaceKHR = VK_NULL_HANDLE;
    res = vkCreateAndroidSurfaceKHR(instance, &surfaceCreate, nullptr, &surfaceKHR);
    if (res != VK_SUCCESS || surfaceKHR == VK_NULL_HANDLE) {
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=surface_create_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    // 4. Select physical device and check queue family support
    uint32_t devCount = 0;
    vkEnumeratePhysicalDevices(instance, &devCount, nullptr);
    if (devCount == 0) {
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=no_physical_device");
    }
    std::vector<VkPhysicalDevice> physicalDevices(devCount);
    vkEnumeratePhysicalDevices(instance, &devCount, physicalDevices.data());

    VkPhysicalDevice chosenPhysDev = VK_NULL_HANDLE;
    uint32_t chosenQueueFamily = UINT32_MAX;
    bool sawGraphicsPresentQueue = false;
    bool sawSwapchainExtension = false;

    // A device is usable for this Surface only when the same physical device
    // exposes both a graphics+present queue and VK_KHR_swapchain. Do not assume
    // the first enumerated device is the one Android can present to.
    for (const VkPhysicalDevice candidate : physicalDevices) {
        uint32_t qfCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qfCount, nullptr);
        if (qfCount == 0) continue;

        std::vector<VkQueueFamilyProperties> qfProps(qfCount);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qfCount, qfProps.data());
        uint32_t candidateQueueFamily = UINT32_MAX;
        for (uint32_t i = 0; i < qfCount; ++i) {
            if ((qfProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0) continue;
            VkBool32 presentSupport = VK_FALSE;
            const VkResult supportResult =
                vkGetPhysicalDeviceSurfaceSupportKHR(candidate, i, surfaceKHR, &presentSupport);
            if (supportResult == VK_SUCCESS && presentSupport == VK_TRUE) {
                candidateQueueFamily = i;
                break;
            }
        }
        if (candidateQueueFamily == UINT32_MAX) continue;
        sawGraphicsPresentQueue = true;

        uint32_t devExtCount = 0;
        VkResult extResult =
            vkEnumerateDeviceExtensionProperties(candidate, nullptr, &devExtCount, nullptr);
        if (extResult != VK_SUCCESS) continue;
        std::vector<VkExtensionProperties> devExts(devExtCount);
        if (devExtCount > 0) {
            extResult = vkEnumerateDeviceExtensionProperties(
                candidate, nullptr, &devExtCount, devExts.data());
            if (extResult != VK_SUCCESS) continue;
        }
        const bool hasSwapchainExt = std::any_of(
            devExts.begin(), devExts.end(), [](const VkExtensionProperties& extension) {
                return std::strcmp(extension.extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0;
            });
        if (!hasSwapchainExt) continue;
        sawSwapchainExtension = true;

        chosenPhysDev = candidate;
        chosenQueueFamily = candidateQueueFamily;
        break;
    }

    if (chosenPhysDev == VK_NULL_HANDLE) {
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        if (!sawGraphicsPresentQueue) {
            return env->NewStringUTF("status=error;detail=no_graphics_present_queue_family");
        }
        if (!sawSwapchainExtension) {
            return env->NewStringUTF("status=error;detail=device_missing_swapchain_extension");
        }
        return env->NewStringUTF("status=error;detail=no_surface_compatible_device");
    }

    // 6. Create VkDevice
    float queuePriority = 1.0f;
    VkDeviceQueueCreateInfo queueCreate{};
    queueCreate.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueCreate.queueFamilyIndex = chosenQueueFamily;
    queueCreate.queueCount = 1;
    queueCreate.pQueuePriorities = &queuePriority;

    const char* enabledDevExts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
    VkDeviceCreateInfo devCreate{};
    devCreate.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    devCreate.queueCreateInfoCount = 1;
    devCreate.pQueueCreateInfos = &queueCreate;
    devCreate.enabledExtensionCount = 1;
    devCreate.ppEnabledExtensionNames = enabledDevExts;

    VkDevice device = VK_NULL_HANDLE;
    res = vkCreateDevice(chosenPhysDev, &devCreate, nullptr, &device);
    if (res != VK_SUCCESS || device == VK_NULL_HANDLE) {
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=device_create_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, chosenQueueFamily, 0, &queue);

    // 7. Surface capabilities, formats, and extent
    VkSurfaceCapabilitiesKHR caps{};
    res = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(chosenPhysDev, surfaceKHR, &caps);
    if (res != VK_SUCCESS) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=surface_capabilities_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }
    if ((caps.supportedUsageFlags & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) == 0) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=color_attachment_usage_unsupported");
    }

    uint32_t formatCount = 0;
    res = vkGetPhysicalDeviceSurfaceFormatsKHR(chosenPhysDev, surfaceKHR, &formatCount, nullptr);
    if (res != VK_SUCCESS || formatCount == 0) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=no_surface_formats");
    }
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    res = vkGetPhysicalDeviceSurfaceFormatsKHR(chosenPhysDev, surfaceKHR, &formatCount, formats.data());
    if (res != VK_SUCCESS || formatCount == 0) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=surface_format_query_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    VkSurfaceFormatKHR chosenFormat = formats[0];
    if (formatCount == 1 && formats[0].format == VK_FORMAT_UNDEFINED) {
        chosenFormat.format = VK_FORMAT_R8G8B8A8_UNORM;
        chosenFormat.colorSpace = formats[0].colorSpace;
    } else {
        for (const auto& f : formats) {
            if (f.format == VK_FORMAT_R8G8B8A8_UNORM && f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                chosenFormat = f;
                break;
            }
            if (f.format == VK_FORMAT_B8G8R8A8_UNORM && f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                chosenFormat = f;
            }
        }
    }

    VkExtent2D extent;
    if (caps.currentExtent.width != 0xFFFFFFFF) {
        extent = caps.currentExtent;
    } else {
        extent.width = std::max(caps.minImageExtent.width, std::min(caps.maxImageExtent.width, static_cast<uint32_t>(windowWidth > 0 ? windowWidth : 1280)));
        extent.height = std::max(caps.minImageExtent.height, std::min(caps.maxImageExtent.height, static_cast<uint32_t>(windowHeight > 0 ? windowHeight : 720)));
    }

    if (extent.width == 0 || extent.height == 0 || caps.minImageCount == 0) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=invalid_surface_extent_or_image_count");
    }

    uint32_t minImageCount = caps.minImageCount + 1;
    if (caps.maxImageCount > 0 && minImageCount > caps.maxImageCount) {
        minImageCount = caps.maxImageCount;
    }

    VkCompositeAlphaFlagBitsKHR compositeAlpha = static_cast<VkCompositeAlphaFlagBitsKHR>(0);
    const VkCompositeAlphaFlagBitsKHR alphaCandidates[] = {
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
        VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR
    };
    for (const auto candidate : alphaCandidates) {
        if ((caps.supportedCompositeAlpha & candidate) != 0) {
            compositeAlpha = candidate;
            break;
        }
    }
    if (compositeAlpha == 0) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=no_supported_composite_alpha");
    }

    // 8. Create Swapchain
    auto vkCreateSwapchainKHR = reinterpret_cast<PFN_vkCreateSwapchainKHR>(
        vkGetDeviceProcAddr(device, "vkCreateSwapchainKHR"));
    auto vkDestroySwapchainKHR = reinterpret_cast<PFN_vkDestroySwapchainKHR>(
        vkGetDeviceProcAddr(device, "vkDestroySwapchainKHR"));
    auto vkGetSwapchainImagesKHR = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(
        vkGetDeviceProcAddr(device, "vkGetSwapchainImagesKHR"));
    auto vkAcquireNextImageKHR = reinterpret_cast<PFN_vkAcquireNextImageKHR>(
        vkGetDeviceProcAddr(device, "vkAcquireNextImageKHR"));
    auto vkQueuePresentKHR = reinterpret_cast<PFN_vkQueuePresentKHR>(
        vkGetDeviceProcAddr(device, "vkQueuePresentKHR"));

    if (!vkCreateSwapchainKHR || !vkDestroySwapchainKHR || !vkGetSwapchainImagesKHR ||
        !vkAcquireNextImageKHR || !vkQueuePresentKHR) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        return env->NewStringUTF("status=error;detail=missing_device_proc_addr");
    }

    VkSwapchainCreateInfoKHR swapCreate{};
    swapCreate.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    swapCreate.surface = surfaceKHR;
    swapCreate.minImageCount = minImageCount;
    swapCreate.imageFormat = chosenFormat.format;
    swapCreate.imageColorSpace = chosenFormat.colorSpace;
    swapCreate.imageExtent = extent;
    swapCreate.imageArrayLayers = 1;
    swapCreate.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    swapCreate.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    swapCreate.preTransform = caps.currentTransform;
    swapCreate.compositeAlpha = compositeAlpha;
    swapCreate.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    swapCreate.clipped = VK_TRUE;

    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    res = vkCreateSwapchainKHR(device, &swapCreate, nullptr, &swapchain);
    if (res != VK_SUCCESS || swapchain == VK_NULL_HANDLE) {
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=swapchain_create_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    uint32_t actualImageCount = 0;
    res = vkGetSwapchainImagesKHR(device, swapchain, &actualImageCount, nullptr);
    if (res != VK_SUCCESS || actualImageCount == 0) {
        vkDestroySwapchainKHR(device, swapchain, nullptr);
        vkDestroyDevice(device, nullptr);
        vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
        vkDestroyInstance(instance, nullptr);
        ANativeWindow_release(window);
        std::ostringstream err;
        err << "status=error;detail=swapchain_image_count_failed;vkResult=" << static_cast<int>(res);
        return env->NewStringUTF(err.str().c_str());
    }

    // 9. Acquire, clear a visible test pattern, and present it.
    VkSemaphore imageAvailable = VK_NULL_HANDLE;
    VkSemaphoreCreateInfo semInfo{};
    semInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    const VkResult semaphoreResult = vkCreateSemaphore(device, &semInfo, nullptr, &imageAvailable);

    uint32_t imageIndex = 0;
    const bool semaphoreCreated = semaphoreResult == VK_SUCCESS && imageAvailable != VK_NULL_HANDLE;
    res = semaphoreCreated
        ? vkAcquireNextImageKHR(device, swapchain, 2000000000ULL /* 2s */, imageAvailable, VK_NULL_HANDLE, &imageIndex)
        : semaphoreResult;
    const bool acquireSuccess = semaphoreCreated && (res == VK_SUCCESS || res == VK_SUBOPTIMAL_KHR);

    bool frameRendered = false;
    bool presentSuccess = false;
    if (acquireSuccess && imageIndex < actualImageCount) {
        uint32_t swapImageCount = actualImageCount;
        std::vector<VkImage> swapImages(swapImageCount);
        const VkResult imagesResult = vkGetSwapchainImagesKHR(device, swapchain, &swapImageCount, swapImages.data());
        if (imagesResult == VK_SUCCESS && imageIndex < swapImageCount) {
            frameRendered = renderAndPresentClearFrame(
                device, queue, chosenQueueFamily, swapchain, swapImages[imageIndex],
                chosenFormat.format, extent, imageAvailable, vkQueuePresentKHR, imageIndex);
            presentSuccess = frameRendered;
        }
    }

    // 10. Clean up resources in reverse order
    if (imageAvailable != VK_NULL_HANDLE) {
        vkDestroySemaphore(device, imageAvailable, nullptr);
    }
    vkDestroySwapchainKHR(device, swapchain, nullptr);
    vkDestroyDevice(device, nullptr);
    vkDestroySurfaceKHR(instance, surfaceKHR, nullptr);
    vkDestroyInstance(instance, nullptr);
    ANativeWindow_release(window);

    std::ostringstream out;
    out << "status=ok;swapchain=created;images=" << actualImageCount
        << ";width=" << extent.width << ";height=" << extent.height
        << ";format=" << static_cast<int>(chosenFormat.format)
        << ";colorSpace=" << static_cast<int>(chosenFormat.colorSpace)
        << ";supportedUsageFlags=" << caps.supportedUsageFlags
        << ";compositeAlpha=" << static_cast<uint32_t>(compositeAlpha)
        << ";currentTransform=" << static_cast<uint32_t>(caps.currentTransform)
        << ";acquire=" << (acquireSuccess ? "success" : "failed")
        << ";present=" << (presentSuccess ? "success" : "failed")
        << ";frame=" << (frameRendered ? "cleared" : "failed");
    return env->NewStringUTF(out.str().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dnctf_movingout2_graphics_VulkanNativeProbe_probeHardwareBufferTransportNative(JNIEnv* env, jobject) {
    int sockets[2] = {-1, -1};
    AHardwareBuffer* source = nullptr;
    AHardwareBuffer* received = nullptr;
    auto finish = [&](const std::string& result) -> jstring {
        if (received) AHardwareBuffer_release(received);
        if (source) AHardwareBuffer_release(source);
        if (sockets[0] >= 0) close(sockets[0]);
        if (sockets[1] >= 0) close(sockets[1]);
        return env->NewStringUTF(result.c_str());
    };

    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sockets) != 0) {
        return finish("status=error;detail=unix_socketpair_failed");
    }

    AHardwareBuffer_Desc requested{};
    requested.width = 16;
    requested.height = 16;
    requested.layers = 1;
    requested.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    requested.usage = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    const int allocationResult = AHardwareBuffer_allocate(&requested, &source);
    if (allocationResult != 0 || !source) {
        std::ostringstream err;
        err << "status=error;detail=ahardwarebuffer_allocate_failed;result=" << allocationResult;
        return finish(err.str());
    }

    const int sendResult = AHardwareBuffer_sendHandleToUnixSocket(source, sockets[0]);
    if (sendResult != 0) {
        std::ostringstream err;
        err << "status=error;detail=ahardwarebuffer_send_failed;result=" << sendResult;
        return finish(err.str());
    }

    const int receiveResult = AHardwareBuffer_recvHandleFromUnixSocket(sockets[1], &received);
    if (receiveResult != 0 || !received) {
        std::ostringstream err;
        err << "status=error;detail=ahardwarebuffer_receive_failed;result=" << receiveResult;
        return finish(err.str());
    }

    AHardwareBuffer_Desc actual{};
    AHardwareBuffer_describe(received, &actual);
    const bool descriptionMatches =
        actual.width == requested.width && actual.height == requested.height &&
        actual.layers == requested.layers && actual.format == requested.format;
    if (!descriptionMatches) {
        return finish("status=error;detail=received_description_mismatch");
    }

    void* pixels = nullptr;
    const int lockResult = AHardwareBuffer_lock(
        received, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pixels);
    if (lockResult != 0 || !pixels) {
        std::ostringstream err;
        err << "status=error;detail=received_buffer_lock_failed;result=" << lockResult;
        return finish(err.str());
    }
    const size_t rowBytes = static_cast<size_t>(actual.stride) * 4U;
    std::memset(pixels, 0x5A, rowBytes * actual.height);
    const int unlockResult = AHardwareBuffer_unlock(received, nullptr);
    if (unlockResult != 0) {
        std::ostringstream err;
        err << "status=error;detail=received_buffer_unlock_failed;result=" << unlockResult;
        return finish(err.str());
    }

    return finish("status=ok;transport=unix_scm_rights;description=match;cpuLock=success;cpuUnlock=success");
}




static bool executeAhbColorClear(
    VkDevice device, VkQueue queue, uint32_t queueFamily, VkImage image,
    VkFormat format, uint32_t width, uint32_t height) {
    VkImageView view = VK_NULL_HANDLE;
    VkRenderPass renderPass = VK_NULL_HANDLE;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer command = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    bool success = false;

    VkImageViewCreateInfo viewInfo{};
    viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    viewInfo.image = image;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = format;
    viewInfo.components = {VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY,
                           VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY};
    viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    viewInfo.subresourceRange.levelCount = 1;
    viewInfo.subresourceRange.layerCount = 1;
    if (vkCreateImageView(device, &viewInfo, nullptr, &view) != VK_SUCCESS) goto cleanup;

    {
        VkAttachmentDescription attachment{};
        attachment.format = format;
        attachment.samples = VK_SAMPLE_COUNT_1_BIT;
        attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        attachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        attachment.finalLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        VkAttachmentReference color{};
        color.attachment = 0;
        color.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        VkSubpassDescription subpass{};
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &color;
        VkSubpassDependency dependencies[2]{};
        dependencies[0].srcSubpass = VK_SUBPASS_EXTERNAL;
        dependencies[0].dstSubpass = 0;
        dependencies[0].srcStageMask = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
        dependencies[0].dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependencies[0].dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        dependencies[1].srcSubpass = 0;
        dependencies[1].dstSubpass = VK_SUBPASS_EXTERNAL;
        dependencies[1].srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dependencies[1].dstStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        dependencies[1].srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
        dependencies[1].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        VkRenderPassCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        info.attachmentCount = 1;
        info.pAttachments = &attachment;
        info.subpassCount = 1;
        info.pSubpasses = &subpass;
        info.dependencyCount = 2;
        info.pDependencies = dependencies;
        if (vkCreateRenderPass(device, &info, nullptr, &renderPass) != VK_SUCCESS) goto cleanup;
    }
    {
        VkFramebufferCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        info.renderPass = renderPass;
        info.attachmentCount = 1;
        info.pAttachments = &view;
        info.width = width;
        info.height = height;
        info.layers = 1;
        if (vkCreateFramebuffer(device, &info, nullptr, &framebuffer) != VK_SUCCESS) goto cleanup;
    }
    {
        VkCommandPoolCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        info.flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
        info.queueFamilyIndex = queueFamily;
        if (vkCreateCommandPool(device, &info, nullptr, &pool) != VK_SUCCESS) goto cleanup;
    }
    {
        VkCommandBufferAllocateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        info.commandPool = pool;
        info.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        info.commandBufferCount = 1;
        if (vkAllocateCommandBuffers(device, &info, &command) != VK_SUCCESS) goto cleanup;
    }
    {
        VkCommandBufferBeginInfo begin{};
        begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        if (vkBeginCommandBuffer(command, &begin) != VK_SUCCESS) goto cleanup;
        VkClearValue clear{};
        clear.color.float32[0] = 0.04f;
        clear.color.float32[1] = 0.72f;
        clear.color.float32[2] = 0.24f;
        clear.color.float32[3] = 1.0f;
        VkRenderPassBeginInfo render{};
        render.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
        render.renderPass = renderPass;
        render.framebuffer = framebuffer;
        render.renderArea.extent = {width, height};
        render.clearValueCount = 1;
        render.pClearValues = &clear;
        vkCmdBeginRenderPass(command, &render, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdEndRenderPass(command);
        if (vkEndCommandBuffer(command) != VK_SUCCESS) goto cleanup;
    }
    {
        VkFenceCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        if (vkCreateFence(device, &info, nullptr, &fence) != VK_SUCCESS) goto cleanup;
        VkSubmitInfo submit{};
        submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &command;
        if (vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) goto cleanup;
        success = vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ULL) == VK_SUCCESS;
        // A timeout does not cancel submitted work. Keep the command pool,
        // framebuffer and image view alive until the queue has stopped using
        // the command buffer and its attachments.
        if (!success) {
            (void)vkQueueWaitIdle(queue);
        }
    }

cleanup:
    if (fence != VK_NULL_HANDLE) vkDestroyFence(device, fence, nullptr);
    if (pool != VK_NULL_HANDLE) vkDestroyCommandPool(device, pool, nullptr);
    if (framebuffer != VK_NULL_HANDLE) vkDestroyFramebuffer(device, framebuffer, nullptr);
    if (renderPass != VK_NULL_HANDLE) vkDestroyRenderPass(device, renderPass, nullptr);
    if (view != VK_NULL_HANDLE) vkDestroyImageView(device, view, nullptr);
    return success;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dnctf_movingout2_graphics_VulkanNativeProbe_probeHardwareBufferVulkanImportNative(JNIEnv* env, jobject) {
    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    AHardwareBuffer* buffer = nullptr;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    auto finish = [&](const std::string& result) -> jstring {
        if (device != VK_NULL_HANDLE) {
            if (image != VK_NULL_HANDLE) vkDestroyImage(device, image, nullptr);
            if (memory != VK_NULL_HANDLE) vkFreeMemory(device, memory, nullptr);
            vkDestroyDevice(device, nullptr);
        }
        if (buffer) AHardwareBuffer_release(buffer);
        if (instance != VK_NULL_HANDLE) vkDestroyInstance(instance, nullptr);
        return env->NewStringUTF(result.c_str());
    };

    uint32_t loaderApiVersion = VK_API_VERSION_1_0;
    auto enumerateInstanceVersion = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion"));
    if (enumerateInstanceVersion) enumerateInstanceVersion(&loaderApiVersion);
    const uint32_t requestedApiVersion =
        loaderApiVersion >= VK_API_VERSION_1_1 ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;

    std::vector<const char*> instanceExtensions;
    if (requestedApiVersion < VK_API_VERSION_1_1) {
        uint32_t extensionCount = 0;
        VkResult extensionResult =
            vkEnumerateInstanceExtensionProperties(nullptr, &extensionCount, nullptr);
        if (extensionResult != VK_SUCCESS)
            return finish("status=unsupported;stage=instance_extension_enumeration");
        std::vector<VkExtensionProperties> availableExtensions(extensionCount);
        if (extensionCount > 0) {
            extensionResult = vkEnumerateInstanceExtensionProperties(
                nullptr, &extensionCount, availableExtensions.data());
            if (extensionResult != VK_SUCCESS)
                return finish("status=unsupported;stage=instance_extension_enumeration");
        }
        const bool hasProperties2 = std::any_of(
            availableExtensions.begin(), availableExtensions.end(),
            [](const VkExtensionProperties& extension) {
                return std::strcmp(extension.extensionName,
                    VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME) == 0;
            });
        if (!hasProperties2)
            return finish("status=unsupported;stage=physical_device_properties2_unavailable");
        instanceExtensions.push_back(VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME);
    }

    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "MO2 AHardwareBuffer Vulkan Import Probe";
    app.apiVersion = requestedApiVersion;
    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &app;
    instanceInfo.enabledExtensionCount = static_cast<uint32_t>(instanceExtensions.size());
    instanceInfo.ppEnabledExtensionNames = instanceExtensions.data();
    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &instance);
    if (result != VK_SUCCESS) {
        return finish("status=unsupported;stage=instance_create;vkResult=" + std::to_string(result));
    }

    uint32_t deviceCount = 0;
    result = vkEnumeratePhysicalDevices(instance, &deviceCount, nullptr);
    if (result != VK_SUCCESS || deviceCount == 0)
        return finish("status=unsupported;stage=physical_device_enumeration");

    std::vector<VkPhysicalDevice> physicalDevices(deviceCount);
    result = vkEnumeratePhysicalDevices(instance, &deviceCount, physicalDevices.data());
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=physical_device_enumeration");

    VkPhysicalDevice physical = VK_NULL_HANDLE;
    uint32_t queueFamily = UINT32_MAX;
    uint32_t physicalApiVersion = VK_API_VERSION_1_0;
    std::vector<const char*> requiredDeviceExtensions;
    for (VkPhysicalDevice candidate : physicalDevices) {
        VkPhysicalDeviceProperties candidateProperties{};
        vkGetPhysicalDeviceProperties(candidate, &candidateProperties);
        // Core promotion is usable only up to the API version requested
        // when creating this instance, not merely the driver's advertised version.
        const uint32_t effectiveDeviceApiVersion =
            std::min(requestedApiVersion, candidateProperties.apiVersion);
        const bool hasCore11MemoryDependencies =
            effectiveDeviceApiVersion >= VK_API_VERSION_1_1;

        uint32_t extensionCount = 0;
        if (vkEnumerateDeviceExtensionProperties(candidate, nullptr, &extensionCount, nullptr) != VK_SUCCESS)
            continue;
        std::vector<VkExtensionProperties> extensions(extensionCount);
        if (extensionCount && vkEnumerateDeviceExtensionProperties(
                candidate, nullptr, &extensionCount, extensions.data()) != VK_SUCCESS)
            continue;
        const auto hasExtension = [&extensions](const char* name) {
            return std::any_of(extensions.begin(), extensions.end(),
                [name](const VkExtensionProperties& extension) {
                    return std::strcmp(extension.extensionName, name) == 0;
                });
        };
        if (!hasExtension(VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME))
            continue;

        // VK_ANDROID_external_memory_android_hardware_buffer depends on the
        // Vulkan 1.1 core promotions plus VK_EXT_queue_family_foreign, or on
        // the corresponding KHR extensions when the physical device is 1.0.
        std::vector<const char*> candidateDependencies;
        if (!hasCore11MemoryDependencies) {
            const char* api10Dependencies[] = {
                "VK_KHR_sampler_ycbcr_conversion",
                "VK_KHR_external_memory",
                "VK_KHR_dedicated_allocation"
            };
            bool dependenciesAvailable = true;
            for (const char* dependency : api10Dependencies) {
                if (!hasExtension(dependency)) {
                    dependenciesAvailable = false;
                    break;
                }
                candidateDependencies.push_back(dependency);
            }
            if (!dependenciesAvailable) continue;
        }
        if (!hasExtension("VK_EXT_queue_family_foreign")) continue;
        candidateDependencies.push_back("VK_EXT_queue_family_foreign");

        uint32_t familyCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &familyCount, nullptr);
        std::vector<VkQueueFamilyProperties> families(familyCount);
        if (familyCount) vkGetPhysicalDeviceQueueFamilyProperties(candidate, &familyCount, families.data());
        for (uint32_t i = 0; i < familyCount; ++i) {
            if (families[i].queueCount > 0 &&
                (families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0) {
                physical = candidate;
                queueFamily = i;
                physicalApiVersion = candidateProperties.apiVersion;
                requiredDeviceExtensions = std::move(candidateDependencies);
                break;
            }
        }
        if (physical != VK_NULL_HANDLE) break;
    }
    if (physical == VK_NULL_HANDLE)
        return finish("status=unsupported;stage=ahb_extension_dependencies_or_queue_missing");

    const float priority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = queueFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    std::vector<const char*> enabledExtensions = {
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME
    };
    enabledExtensions.insert(enabledExtensions.end(),
        requiredDeviceExtensions.begin(), requiredDeviceExtensions.end());
    VkDeviceCreateInfo deviceInfo{};
    deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = static_cast<uint32_t>(enabledExtensions.size());
    deviceInfo.ppEnabledExtensionNames = enabledExtensions.data();
    result = vkCreateDevice(physical, &deviceInfo, nullptr, &device);
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=device_create;vkResult=" + std::to_string(result));

    auto getAhbProperties = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
        vkGetDeviceProcAddr(device, "vkGetAndroidHardwareBufferPropertiesANDROID"));
    if (!getAhbProperties)
        return finish("status=unsupported;stage=ahb_properties_entrypoint_missing");

    AHardwareBuffer_Desc description{};
    description.width = 16;
    description.height = 16;
    description.layers = 1;
    description.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    description.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                        AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT;
    VkPhysicalDeviceExternalImageFormatInfo externalInfo{};
    externalInfo.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO;
    externalInfo.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkPhysicalDeviceImageFormatInfo2 formatInfo{};
    formatInfo.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2;
    formatInfo.pNext = &externalInfo;
    formatInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    formatInfo.type = VK_IMAGE_TYPE_2D;
    formatInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    formatInfo.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    formatInfo.flags = 0;
    VkAndroidHardwareBufferUsageANDROID androidBufferUsage{};
    androidBufferUsage.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID;
    VkExternalImageFormatProperties externalProperties{};
    externalProperties.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES;
    externalProperties.pNext = &androidBufferUsage;
    VkImageFormatProperties2 imageFormatProperties{};
    imageFormatProperties.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2;
    imageFormatProperties.pNext = &externalProperties;
    auto getImageFormatProperties2 =
        reinterpret_cast<PFN_vkGetPhysicalDeviceImageFormatProperties2>(
            vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceImageFormatProperties2"));
    if (!getImageFormatProperties2) {
        getImageFormatProperties2 =
            reinterpret_cast<PFN_vkGetPhysicalDeviceImageFormatProperties2>(
                vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceImageFormatProperties2KHR"));
    }
    if (!getImageFormatProperties2)
        return finish("status=unsupported;stage=image_format_properties2_entrypoint_missing");
    result = getImageFormatProperties2(physical, &formatInfo, &imageFormatProperties);
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=external_image_format_query;vkResult=" + std::to_string(result));
    if ((externalProperties.externalMemoryProperties.externalMemoryFeatures &
         VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) == 0)
        return finish("status=unsupported;stage=ahb_format_not_importable");
    if ((externalProperties.externalMemoryProperties.compatibleHandleTypes &
         VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID) == 0)
        return finish("status=unsupported;stage=ahb_handle_type_incompatible");
    if (imageFormatProperties.imageFormatProperties.maxExtent.width < description.width ||
        imageFormatProperties.imageFormatProperties.maxExtent.height < description.height)
        return finish("status=unsupported;stage=ahb_extent_not_supported");
    const uint64_t requiredAhbUsage =
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT;
    if ((androidBufferUsage.androidHardwareBufferUsage & requiredAhbUsage) != requiredAhbUsage)
        return finish("status=unsupported;stage=ahb_recommended_gpu_usage_missing");

    // Use the Android-native usage mask returned for this exact Vulkan
    // format/tiling/usage tuple. Do not assume generic GPU usage bits are
    // optimal or sufficient on every Android Vulkan implementation.
    description.usage = androidBufferUsage.androidHardwareBufferUsage;
    const int allocationResult = AHardwareBuffer_allocate(&description, &buffer);
    if (allocationResult != 0 || !buffer)
        return finish("status=unsupported;stage=ahb_allocate;result=" + std::to_string(allocationResult));

    VkAndroidHardwareBufferFormatPropertiesANDROID ahbFormatProperties{};
    ahbFormatProperties.sType =
        VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;
    VkAndroidHardwareBufferPropertiesANDROID ahbProperties{};
    ahbProperties.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    ahbProperties.pNext = &ahbFormatProperties;
    result = getAhbProperties(device, buffer, &ahbProperties);
    if (result != VK_SUCCESS || ahbProperties.memoryTypeBits == 0)
        return finish("status=unsupported;stage=ahb_memory_properties;vkResult=" + std::to_string(result));
    if (ahbFormatProperties.format != VK_FORMAT_R8G8B8A8_UNORM)
        return finish("status=unsupported;stage=ahb_vk_format_mismatch;format=" +
            std::to_string(static_cast<int>(ahbFormatProperties.format)));
    const VkFormatFeatureFlags requiredFormatFeatures =
        VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT;
    if ((ahbFormatProperties.formatFeatures & requiredFormatFeatures) != requiredFormatFeatures)
        return finish("status=unsupported;stage=ahb_format_features_missing;features=" +
            std::to_string(ahbFormatProperties.formatFeatures));

    VkExternalMemoryImageCreateInfo externalImageInfo{};
    externalImageInfo.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    externalImageInfo.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkImageCreateInfo imageInfo{};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.pNext = &externalImageInfo;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    imageInfo.extent = {description.width, description.height, 1};
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    result = vkCreateImage(device, &imageInfo, nullptr, &image);
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=external_image_create;vkResult=" + std::to_string(result));

    VkMemoryRequirements requirements{};
    vkGetImageMemoryRequirements(device, image, &requirements);
    const uint32_t compatibleTypes = requirements.memoryTypeBits & ahbProperties.memoryTypeBits;
    if (compatibleTypes == 0)
        return finish("status=unsupported;stage=memory_type_intersection_empty");

    VkPhysicalDeviceMemoryProperties memoryProperties{};
    vkGetPhysicalDeviceMemoryProperties(physical, &memoryProperties);
    uint32_t memoryType = UINT32_MAX;
    for (uint32_t i = 0; i < memoryProperties.memoryTypeCount; ++i) {
        if ((compatibleTypes & (1U << i)) != 0) { memoryType = i; break; }
    }
    if (memoryType == UINT32_MAX)
        return finish("status=unsupported;stage=no_compatible_memory_type");

    VkImportAndroidHardwareBufferInfoANDROID importInfo{};
    importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
    importInfo.buffer = buffer;
    VkMemoryDedicatedAllocateInfo dedicatedInfo{};
    dedicatedInfo.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    dedicatedInfo.pNext = &importInfo;
    dedicatedInfo.image = image;
    VkMemoryAllocateInfo memoryInfo{};
    memoryInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    memoryInfo.pNext = &dedicatedInfo;
    memoryInfo.allocationSize = ahbProperties.allocationSize;
    memoryInfo.memoryTypeIndex = memoryType;
    result = vkAllocateMemory(device, &memoryInfo, nullptr, &memory);
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=ahb_memory_import;vkResult=" + std::to_string(result));
    result = vkBindImageMemory(device, image, memory, 0);
    if (result != VK_SUCCESS)
        return finish("status=unsupported;stage=image_memory_bind;vkResult=" + std::to_string(result));

    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, queueFamily, 0, &queue);
    if (queue == VK_NULL_HANDLE)
        return finish("status=unsupported;stage=graphics_queue_unavailable");
    if (!executeAhbColorClear(device, queue, queueFamily, image,
            VK_FORMAT_R8G8B8A8_UNORM, description.width, description.height))
        return finish("status=unsupported;stage=ahb_gpu_clear_or_fence_failed");

    return finish("status=ok;ahbImport=success;imageCreate=success;memoryBind=success;gpuClear=success;layout=shader_read_only_optimal;fence=signaled;deviceApi=" +
        version(physicalApiVersion) + ";enabledDependencyCount=" + std::to_string(requiredDeviceExtensions.size()) + ";vkFormat=" +
        std::to_string(static_cast<int>(ahbFormatProperties.format)) + ";formatFeatures=" +
        std::to_string(ahbFormatProperties.formatFeatures) + ";allocationSize=" +
        std::to_string(ahbProperties.allocationSize) + ";memoryTypeBits=" +
        std::to_string(ahbProperties.memoryTypeBits) + ";recommendedAhbUsage=" +
        std::to_string(androidBufferUsage.androidHardwareBufferUsage));
}
