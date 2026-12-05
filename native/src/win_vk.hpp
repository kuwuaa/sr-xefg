#pragma once

#include <windows.h>
#include <vulkan/vulkan.h>
#include <cstdint>

template<class T> T vkHandle(uint64_t value) noexcept { return reinterpret_cast<T>(static_cast<uintptr_t>(value)); }
template<class T> uint64_t vkBits(T value) noexcept { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(value)); }

template<class T> T vkStruct(VkStructureType type) noexcept {
    T result{};
    result.sType = type;
    return result;
}

template<class T> T symbol(HMODULE lib, const char* name) noexcept {
    // Win32 explicitly permits FARPROC to be converted to the exported signature.
#pragma warning(suppress: 4191)
    return reinterpret_cast<T>(GetProcAddress(lib, name));
}

struct UniqueModule {
    HMODULE value{};
    ~UniqueModule() { if (value) FreeLibrary(value); }
    UniqueModule() = default;
    UniqueModule(const UniqueModule&) = delete;
    UniqueModule& operator=(const UniqueModule&) = delete;
};

struct UniqueHandle {
    HANDLE value{};
    void reset() noexcept {
        if (value) CloseHandle(value);
        value = nullptr;
    }
    ~UniqueHandle() { reset(); }
    UniqueHandle() = default;
    UniqueHandle(const UniqueHandle&) = delete;
    UniqueHandle& operator=(const UniqueHandle&) = delete;
};

#define SR_VK_DEVICE_COMMANDS(X) \
    X(CreateImage) X(DestroyImage) X(GetImageMemoryRequirements) X(BindImageMemory) \
    X(CreateBuffer) X(DestroyBuffer) X(GetBufferMemoryRequirements) X(BindBufferMemory) \
    X(AllocateMemory) X(FreeMemory) X(GetMemoryWin32HandlePropertiesKHR) \
    X(CreateSemaphore) X(DestroySemaphore) X(ImportSemaphoreWin32HandleKHR) \
    X(CreateCommandPool) X(DestroyCommandPool) X(AllocateCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) \
    X(QueueSubmit) X(QueueWaitIdle) X(CmdPipelineBarrier) X(CmdCopyImage) \
    X(CmdBlitImage) X(CmdCopyImageToBuffer)

struct VkDispatch {
    UniqueModule loader;
    PFN_vkGetInstanceProcAddr getInstance{};
    PFN_vkGetDeviceProcAddr getDevice{};
    PFN_vkGetPhysicalDeviceProperties2 properties2{};
    PFN_vkGetPhysicalDeviceMemoryProperties memoryProperties{};
    PFN_vkGetPhysicalDeviceFormatProperties formatProperties{};
    PFN_vkGetPhysicalDeviceImageFormatProperties2 imageFormatProperties2{};
#define SR_VK_MEMBER(name) PFN_vk##name name{};
    SR_VK_DEVICE_COMMANDS(SR_VK_MEMBER)
#undef SR_VK_MEMBER

    bool open() noexcept {
        if (!GetModuleHandleExW(0, L"vulkan-1.dll", &loader.value)) {
            loader.value = LoadLibraryExW(L"vulkan-1.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        }
        if (!loader.value) return false;
        getInstance = symbol<PFN_vkGetInstanceProcAddr>(loader.value, "vkGetInstanceProcAddr");
        return getInstance != nullptr;
    }
    template<class T> T instance(VkInstance inst, const char* name) const noexcept {
        return reinterpret_cast<T>(getInstance(inst, name));
    }
    template<class T> T device(VkDevice dev, const char* name) const noexcept {
        return reinterpret_cast<T>(getDevice(dev, name));
    }
    bool attach(VkInstance inst, VkDevice dev) noexcept {
        getDevice = instance<PFN_vkGetDeviceProcAddr>(inst, "vkGetDeviceProcAddr");
        if (!getDevice) return false;
        properties2 = instance<PFN_vkGetPhysicalDeviceProperties2>(inst, "vkGetPhysicalDeviceProperties2");
        memoryProperties = instance<PFN_vkGetPhysicalDeviceMemoryProperties>(inst, "vkGetPhysicalDeviceMemoryProperties");
        formatProperties = instance<PFN_vkGetPhysicalDeviceFormatProperties>(inst, "vkGetPhysicalDeviceFormatProperties");
        imageFormatProperties2 = instance<PFN_vkGetPhysicalDeviceImageFormatProperties2>(inst, "vkGetPhysicalDeviceImageFormatProperties2");
        if (!properties2 || !memoryProperties || !formatProperties || !imageFormatProperties2) return false;
#define SR_VK_LOAD(name) name = device<PFN_vk##name>(dev, "vk" #name); if (!name) return false;
        SR_VK_DEVICE_COMMANDS(SR_VK_LOAD)
#undef SR_VK_LOAD
        return true;
    }
};
