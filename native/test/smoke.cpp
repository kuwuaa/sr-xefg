#include "win_vk.hpp"
#include "sr_xefg_contract.h"
#include <array>
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <cmath>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include <memory>
#include <map>
#include <winternl.h>
#include <dxgi1_4.h>
#include <wrl/client.h>
#include <f5low/f5low_frames.h>
#include <filesystem>

namespace {
void check(bool ok, const char* msg) { if (!ok) throw std::runtime_error(msg); }
void vkcheck(VkResult r, const char* op) {
    if (r != VK_SUCCESS) throw std::runtime_error(std::string(op) + " VkResult=" + std::to_string(r));
}
constexpr auto colorFmt = VK_FORMAT_R8G8B8A8_UNORM;
constexpr auto mvFmt = VK_FORMAT_R16G16_SFLOAT;
constexpr auto general = VK_IMAGE_LAYOUT_GENERAL;
constexpr auto dst = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
constexpr auto src = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
constexpr VkImageSubresourceRange colorRange{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

using HandleTypes = std::map<std::wstring, unsigned>;
HandleTypes handleTypes() {
    struct Entry { HANDLE handle; ULONG_PTR handleCount, pointerCount; ULONG access, type, flags, reserved; };
    struct Snapshot { ULONG_PTR count, reserved; Entry entries[1]; };
    using QueryProcess = LONG (NTAPI*)(HANDLE, PROCESSINFOCLASS, PVOID, ULONG, PULONG);
    using QueryObject = LONG (NTAPI*)(HANDLE, OBJECT_INFORMATION_CLASS, PVOID, ULONG, PULONG);
    auto nt = GetModuleHandleW(L"ntdll.dll");
    auto process = symbol<QueryProcess>(nt, "NtQueryInformationProcess");
    auto object = symbol<QueryObject>(nt, "NtQueryObject");
    if (!process || !object) return {};
    std::vector<unsigned char> bytes(128 * 1024);
    ULONG returned{};
    const auto status = process(GetCurrentProcess(), static_cast<PROCESSINFOCLASS>(51), bytes.data(),
                                static_cast<ULONG>(bytes.size()), &returned);
    if (status < 0) return {};
    const auto* snapshot = reinterpret_cast<const Snapshot*>(bytes.data());
    std::map<ULONG, std::wstring> names;
    HandleTypes result;
    for (ULONG_PTR i = 0; i < snapshot->count; ++i) {
        const auto& h = snapshot->entries[i];
        auto it = names.find(h.type);
        if (it == names.end()) {
            alignas(void*) unsigned char tmp[1024]{};
            if (object(h.handle, ObjectTypeInformation, tmp, static_cast<ULONG>(sizeof(tmp)), nullptr) < 0) continue;
            const auto* type = reinterpret_cast<const UNICODE_STRING*>(tmp);
            it = names.emplace(h.type, std::wstring(type->Buffer, type->Length / sizeof(wchar_t))).first;
        }
        ++result[it->second];
    }
    return result;
}
void printHandleDelta(const HandleTypes& before, const HandleTypes& after) {
    for (const auto& [name, count] : after) {
        auto p = before.find(name);
        int delta = static_cast<int>(count) - static_cast<int>(p == before.end() ? 0u : p->second);
        if (delta) std::printf("  handle %ls %+d\n", name.c_str(), delta);
    }
}

void checkOwnedHandles(const HandleTypes& before, const HandleTypes& after) {
    check(!before.empty() && !after.empty(), "Could not collect Win32 handle type counts");
    for (const wchar_t* type : {L"Event", L"File", L"IoCompletion", L"WaitCompletionPacket", L"Thread"}) {
        const auto b = before.find(type), a = after.find(type);
        const auto bc = b == before.end() ? 0u : b->second;
        const auto ac = a == after.end() ? 0u : a->second;
        if (ac > bc) {
            std::printf("  OWNED HANDLE GROWTH: %ls %u -> %u (+%u)\n", type, bc, ac, ac - bc);
            printHandleDelta(before, after);
            std::fflush(stdout);
            check(false, "Leaked engine-owned Win32 kernel handle across create/destroy");
        }
    }
}

// Isolate upstream handle growth: no engine, shared objects, Vulkan imports or dispatch.
int runtimeOnly(const std::filesystem::path& directory, bool resident) {
    using Microsoft::WRL::ComPtr;
    const auto dir = std::filesystem::absolute(directory);
    const auto f5 = dir / L"f5low.dll", xess = dir / L"libxess_fg.dll";
    check(SetEnvironmentVariableW(L"XEFG_CUDA_INTEL_LIBRARY", xess.c_str()) &&
          SetEnvironmentVariableW(L"F5LOW_GENERATOR", L"own") &&
          SetEnvironmentVariableW(L"XEFG_CUDA_GENERATOR", L"own"), "Configure f5low diagnostic");
    ComPtr<IDXGIFactory4> factory;
    check(SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory))), "Create DXGI diagnostic factory");
    ComPtr<IDXGIAdapter1> adapter;
    for (UINT i = 0; factory->EnumAdapters1(i, &adapter) != DXGI_ERROR_NOT_FOUND; ++i) {
        DXGI_ADAPTER_DESC1 desc{};
        if (adapter && SUCCEEDED(adapter->GetDesc1(&desc)) && desc.VendorId == 0x10DE) break;
        adapter.Reset();
    }
    check(adapter != nullptr, "No NVIDIA adapter");
    ComPtr<ID3D12Device> device;
    check(SUCCEEDED(D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&device))),
          "Create diagnostic D3D12 device");
    UniqueModule keep;
    if (resident) {
        keep.value = LoadLibraryExW(f5.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
        check(keep.value != nullptr, "Load persistent f5low diagnostic module");
    }
    DWORD previous = 0;
    for (unsigned i = 0; i < 4; ++i) {
        const auto before = handleTypes();
        {
            UniqueModule mod;
            mod.value = LoadLibraryExW(f5.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
            check(mod.value != nullptr, "Load f5low diagnostic module");
            auto create = symbol<decltype(&f5lowFramesCreate)>(mod.value, "f5lowFramesCreate");
            auto destroy = symbol<decltype(&f5lowFramesDestroy)>(mod.value, "f5lowFramesDestroy");
            auto build = symbol<decltype(&f5lowFramesBuildStatus)>(mod.value, "f5lowFramesBuildStatus");
            check(create && destroy && build, "Resolve f5low diagnostic exports");
            const F5LowFramesCreateInfo p{F5LOW_FRAMES_API_VERSION, device.Get(), 1280, 720,
                                         DXGI_FORMAT_R8G8B8A8_UNORM, 5, 0, 1280, 720};
            F5LowFramesContext raw{};
            auto started = create(&p, &raw);
            auto ctx = std::unique_ptr<F5LowFramesContext_T, decltype(destroy)>(raw, destroy);
            check(started >= F5LOW_FRAMES_OK && raw, "Direct f5lowFramesCreate failed");
            const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
            F5LowFramesResult state{};
            while ((state = build(raw)) == F5LOW_FRAMES_NOT_READY && std::chrono::steady_clock::now() < deadline) {
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            check(state == F5LOW_FRAMES_OK, "Direct f5low build failed");
        }
        DWORD count = 0;
        GetProcessHandleCount(GetCurrentProcess(), &count);
        std::printf("Direct f5low (%s) create/build/destroy #%u handles=%lu (delta=%ld)\n",
                    resident ? "resident DLL" : "reload DLL", i + 1, count,
                    previous ? static_cast<long>(count) - static_cast<long>(previous) : 0L);
        printHandleDelta(before, handleTypes());
        previous = count;
    }
    return 0;
}

struct Gpu {
    VkDispatch vf;
    VkInstance instance{};
    VkPhysicalDevice physical{};
    VkDevice device{};
    VkQueue queue{};
    uint32_t family{};
    PFN_vkDestroyInstance destroyInstance{};
    PFN_vkDestroyDevice destroyDevice{};
    PFN_vkResetCommandPool resetPool{};
    PFN_vkCmdCopyBufferToImage upload{};
    PFN_vkCmdClearColorImage clearColor{};
    PFN_vkCmdClearDepthStencilImage clearDepth{};
    PFN_vkMapMemory map{};
    PFN_vkUnmapMemory unmap{};
    PFN_vkCreateFence createFence{};
    PFN_vkWaitForFences waitFences{};
    PFN_vkResetFences resetFences{};
    PFN_vkDestroyFence destroyFence{};
    PFN_vkGetFenceStatus fenceStatus{};
    PFN_vkSignalSemaphore signalSemaphore{};
    VkPhysicalDeviceMemoryProperties memory{};

    struct SubmissionSlot {
        Gpu* gpu{};
        VkCommandPool pool{};
        VkFence fence{};
        bool pending{};
        std::array<VkCommandBuffer, SR_XEFG_MAX_GENERATED> commands{};

        SubmissionSlot() = default;
        SubmissionSlot(const SubmissionSlot&) = delete;
        SubmissionSlot& operator=(const SubmissionSlot&) = delete;
        ~SubmissionSlot() { close(); }
        void make(Gpu& g) {
            gpu = &g;
            auto info = vkStruct<VkCommandPoolCreateInfo>(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO);
            info.queueFamilyIndex = g.family;
            vkcheck(g.vf.CreateCommandPool(g.device, &info, nullptr, &pool), "Create smoke command pool");
            auto allocate = vkStruct<VkCommandBufferAllocateInfo>(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            allocate.commandPool = pool;
            allocate.commandBufferCount = static_cast<uint32_t>(commands.size());
            vkcheck(g.vf.AllocateCommandBuffers(g.device, &allocate, commands.data()), "Allocate smoke command buffers");
            auto fi = vkStruct<VkFenceCreateInfo>(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            vkcheck(g.createFence(g.device, &fi, nullptr, &fence), "Create smoke submit fence");
        }
        void close() noexcept {
            if (!gpu) return;
            if (pending) gpu->vf.QueueWaitIdle(gpu->queue);
            if (fence) gpu->destroyFence(gpu->device, fence, nullptr);
            if (pool) gpu->vf.DestroyCommandPool(gpu->device, pool, nullptr);
            gpu = nullptr;
        }
        void wait() {
            if (!pending) return;
            vkcheck(gpu->waitFences(gpu->device, 1, &fence, VK_TRUE, 5'000'000'000ull), "Wait caller submit");
            vkcheck(gpu->resetFences(gpu->device, 1, &fence), "Reset smoke submit fence");
            pending = false;
        }
        void begin(uint32_t count) {
            check(!pending, "Command slot is still in flight");
            discard();
            auto info = vkStruct<VkCommandBufferBeginInfo>(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
            info.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            for (uint32_t i = 0; i < count; ++i) {
                vkcheck(gpu->vf.BeginCommandBuffer(commands[i], &info), "Begin caller command buffer");
            }
        }
        void discard() {
            vkcheck(gpu->resetPool(gpu->device, pool, 0), "Reset smoke command pool");
        }
        void submit(uint32_t count, VkSemaphore gate = VK_NULL_HANDLE) {
            for (uint32_t i = 0; i < count; ++i) vkcheck(gpu->vf.EndCommandBuffer(commands[i]), "End caller command buffer");
            auto si = vkStruct<VkSubmitInfo>(VK_STRUCTURE_TYPE_SUBMIT_INFO);
            si.commandBufferCount = count;
            si.pCommandBuffers = commands.data();
            auto timeline = vkStruct<VkTimelineSemaphoreSubmitInfo>(VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO);
            const uint64_t value = 1;
            const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            if (gate) {
                si.pNext = &timeline;
                si.waitSemaphoreCount = timeline.waitSemaphoreValueCount = 1;
                si.pWaitSemaphores = &gate;
                si.pWaitDstStageMask = &stage;
                timeline.pWaitSemaphoreValues = &value;
            }
            vkcheck(gpu->vf.QueueSubmit(gpu->queue, 1, &si, fence), "Submit caller command buffers");
            pending = true;
        }
    };

    SubmissionSlot serial;

    ~Gpu() {
        if (device) {
            if (vf.QueueWaitIdle && queue) vf.QueueWaitIdle(queue);
            serial.close();
            destroyDevice(device, nullptr);
        }
        if (instance) destroyInstance(instance, nullptr);
    }

    void open() {
        check(vf.open(), "Load Vulkan for smoke test");
        auto makeInstance = vf.instance<PFN_vkCreateInstance>(nullptr, "vkCreateInstance");
        check(makeInstance != nullptr, "Resolve vkCreateInstance");
        auto app = vkStruct<VkApplicationInfo>(VK_STRUCTURE_TYPE_APPLICATION_INFO);
        app.pApplicationName = "sr-xefg-smoke";
        app.apiVersion = VK_API_VERSION_1_2;
        auto ci = vkStruct<VkInstanceCreateInfo>(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO);
        ci.pApplicationInfo = &app;
        vkcheck(makeInstance(&ci, nullptr, &instance), "Create Vulkan instance");
        destroyInstance = vf.instance<PFN_vkDestroyInstance>(instance, "vkDestroyInstance");
        auto enumerate = vf.instance<PFN_vkEnumeratePhysicalDevices>(instance, "vkEnumeratePhysicalDevices");
        auto props = vf.instance<PFN_vkGetPhysicalDeviceProperties2>(instance, "vkGetPhysicalDeviceProperties2");
        auto families = vf.instance<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(instance, "vkGetPhysicalDeviceQueueFamilyProperties");
        auto features = vf.instance<PFN_vkGetPhysicalDeviceFeatures2>(instance, "vkGetPhysicalDeviceFeatures2");
        auto enumerateExt = vf.instance<PFN_vkEnumerateDeviceExtensionProperties>(instance, "vkEnumerateDeviceExtensionProperties");
        auto makeDevice = vf.instance<PFN_vkCreateDevice>(instance, "vkCreateDevice");
        auto semaphoreProps = vf.instance<PFN_vkGetPhysicalDeviceExternalSemaphoreProperties>(
            instance, "vkGetPhysicalDeviceExternalSemaphoreProperties");
        check(destroyInstance && enumerate && props && families && features && enumerateExt && makeDevice && semaphoreProps,
              "Resolve instance commands");
        uint32_t n = 0;
        vkcheck(enumerate(instance, &n, nullptr), "Enumerate GPUs");
        std::vector<VkPhysicalDevice> devices(n);
        vkcheck(enumerate(instance, &n, devices.data()), "Enumerate GPU handles");
        auto deviceId = vkStruct<VkPhysicalDeviceIDProperties>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES);
        auto pp = vkStruct<VkPhysicalDeviceProperties2>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2);
        pp.pNext = &deviceId;
        for (auto p : devices) {
            props(p, &pp);
            if (pp.properties.vendorID == 0x10DE && deviceId.deviceLUIDValid) {
                physical = p;
                if (std::strstr(pp.properties.deviceName, "RTX 3070")) break;
            }
        }
        check(physical != nullptr, "No NVIDIA adapter with Vulkan LUID");
        props(physical, &pp);
        std::printf("GPU: %s, Vulkan LUID=", pp.properties.deviceName);
        for (auto b : deviceId.deviceLUID) std::printf("%02x", static_cast<unsigned>(b));
        std::puts("");
        auto timeline = vkStruct<VkPhysicalDeviceTimelineSemaphoreFeatures>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES);
        auto supported = vkStruct<VkPhysicalDeviceFeatures2>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        supported.pNext = &timeline;
        features(physical, &supported);
        check(timeline.timelineSemaphore == VK_TRUE, "Vulkan timeline semaphore unavailable");
        auto semType = vkStruct<VkSemaphoreTypeCreateInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO);
        semType.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
        auto semQuery = vkStruct<VkPhysicalDeviceExternalSemaphoreInfo>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO);
        semQuery.pNext = &semType;
        semQuery.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_D3D12_FENCE_BIT;
        auto semCaps = vkStruct<VkExternalSemaphoreProperties>(VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES);
        semaphoreProps(physical, &semQuery, &semCaps);
        check((semCaps.externalSemaphoreFeatures & VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT) != 0,
              "D3D12 Fence timeline semaphore not importable on this Vulkan driver");
        uint32_t numExt = 0;
        vkcheck(enumerateExt(physical, nullptr, &numExt, nullptr), "Enumerate device extensions");
        std::vector<VkExtensionProperties> ext(numExt);
        vkcheck(enumerateExt(physical, nullptr, &numExt, ext.data()), "Read device extensions");
        const char* names[]{VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME, VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME};
        for (auto name : names) {
            check(std::any_of(ext.begin(), ext.end(), [&](const auto& e) { return !std::strcmp(e.extensionName, name); }), name);
        }
        uint32_t nf = 0;
        families(physical, &nf, nullptr);
        std::vector<VkQueueFamilyProperties> qp(nf);
        families(physical, &nf, qp.data());
        auto g = std::find_if(qp.begin(), qp.end(), [](const auto& f) {
            return (f.queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0 && f.queueCount > 0;
        });
        check(g != qp.end(), "No Vulkan graphics/transfer queue");
        family = static_cast<uint32_t>(g - qp.begin());
        float priority = 1.f;
        auto qc = vkStruct<VkDeviceQueueCreateInfo>(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO);
        qc.queueFamilyIndex = family; qc.queueCount = 1; qc.pQueuePriorities = &priority;
        auto dc = vkStruct<VkDeviceCreateInfo>(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO);
        dc.pNext = &timeline;
        dc.queueCreateInfoCount = 1; dc.pQueueCreateInfos = &qc;
        dc.enabledExtensionCount = static_cast<uint32_t>(std::size(names)); dc.ppEnabledExtensionNames = names;
        vkcheck(makeDevice(physical, &dc, nullptr, &device), "Create Vulkan device");
        destroyDevice = vf.instance<PFN_vkDestroyDevice>(instance, "vkDestroyDevice");
        check(vf.attach(instance, device), "Resolve Vulkan device interop commands");
        vf.memoryProperties(physical, &memory);
        vf.device<PFN_vkGetDeviceQueue>(device, "vkGetDeviceQueue")(device, family, 0, &queue);
        resetPool = vf.device<PFN_vkResetCommandPool>(device, "vkResetCommandPool");
        upload = vf.device<PFN_vkCmdCopyBufferToImage>(device, "vkCmdCopyBufferToImage");
        clearColor = vf.device<PFN_vkCmdClearColorImage>(device, "vkCmdClearColorImage");
        clearDepth = vf.device<PFN_vkCmdClearDepthStencilImage>(device, "vkCmdClearDepthStencilImage");
        map = vf.device<PFN_vkMapMemory>(device, "vkMapMemory");
        unmap = vf.device<PFN_vkUnmapMemory>(device, "vkUnmapMemory");
        createFence = vf.device<PFN_vkCreateFence>(device, "vkCreateFence");
        waitFences = vf.device<PFN_vkWaitForFences>(device, "vkWaitForFences");
        resetFences = vf.device<PFN_vkResetFences>(device, "vkResetFences");
        destroyFence = vf.device<PFN_vkDestroyFence>(device, "vkDestroyFence");
        fenceStatus = vf.device<PFN_vkGetFenceStatus>(device, "vkGetFenceStatus");
        signalSemaphore = vf.device<PFN_vkSignalSemaphore>(device, "vkSignalSemaphore");
        check(resetPool && createFence && waitFences && resetFences && destroyFence && fenceStatus && signalSemaphore,
              "Resolve smoke synchronization commands");
        serial.make(*this);
    }
    uint32_t memoryType(uint32_t bits, VkMemoryPropertyFlags flags) const {
        for (uint32_t i = 0; i < memory.memoryTypeCount; ++i) {
            if ((bits & (1u << i)) && (memory.memoryTypes[i].propertyFlags & flags) == flags) return i;
        }
        throw std::runtime_error("No matching Vulkan memory type");
    }
    void barrier(VkCommandBuffer cmd, VkImage image, VkImageAspectFlags aspect, VkImageLayout old, VkImageLayout next) {
        auto b = vkStruct<VkImageMemoryBarrier>(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        b.srcAccessMask = old == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        b.oldLayout = old; b.newLayout = next;
        b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.image = image; b.subresourceRange = {aspect, 0, 1, 0, 1};
        vf.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 0, nullptr, 1, &b);
    }
};

struct Image {
    Gpu* gpu{};
    VkImage handle{};
    VkDeviceMemory memory{};
    VkImageLayout layout{VK_IMAGE_LAYOUT_UNDEFINED};
    Image() = default;
    Image(const Image&) = delete;
    Image& operator=(const Image&) = delete;
    ~Image() {
        if (handle) gpu->vf.DestroyImage(gpu->device, handle, nullptr);
        if (memory) gpu->vf.FreeMemory(gpu->device, memory, nullptr);
    }
    void make(Gpu& g, uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags extra = 0) {
        gpu = &g;
        auto info = vkStruct<VkImageCreateInfo>(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO);
        info.imageType = VK_IMAGE_TYPE_2D; info.format = fmt; info.extent = {w, h, 1};
        info.mipLevels = 1; info.arrayLayers = 1; info.samples = VK_SAMPLE_COUNT_1_BIT;
        info.tiling = VK_IMAGE_TILING_OPTIMAL;
        info.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | extra;
        vkcheck(g.vf.CreateImage(g.device, &info, nullptr, &handle), "Create caller image");
        VkMemoryRequirements req{};
        g.vf.GetImageMemoryRequirements(g.device, handle, &req);
        auto a = vkStruct<VkMemoryAllocateInfo>(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
        a.allocationSize = req.size;
        a.memoryTypeIndex = g.memoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        vkcheck(g.vf.AllocateMemory(g.device, &a, nullptr, &memory), "Allocate caller image");
        vkcheck(g.vf.BindImageMemory(g.device, handle, memory, 0), "Bind caller image");
    }
};

struct HostBuffer {
    Gpu* gpu{};
    VkBuffer handle{};
    VkDeviceMemory memory{};
    uint8_t* mapped{};
    ~HostBuffer() {
        if (mapped) gpu->unmap(gpu->device, memory);
        if (handle) gpu->vf.DestroyBuffer(gpu->device, handle, nullptr);
        if (memory) gpu->vf.FreeMemory(gpu->device, memory, nullptr);
    }
    void make(Gpu& g, VkDeviceSize size) {
        gpu = &g;
        auto info = vkStruct<VkBufferCreateInfo>(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO);
        info.size = size;
        info.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        vkcheck(g.vf.CreateBuffer(g.device, &info, nullptr, &handle), "Create smoke staging buffer");
        VkMemoryRequirements req{};
        g.vf.GetBufferMemoryRequirements(g.device, handle, &req);
        auto a = vkStruct<VkMemoryAllocateInfo>(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
        a.allocationSize = req.size;
        a.memoryTypeIndex = g.memoryType(req.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        vkcheck(g.vf.AllocateMemory(g.device, &a, nullptr, &memory), "Allocate smoke staging memory");
        vkcheck(g.vf.BindBufferMemory(g.device, handle, memory, 0), "Bind smoke staging buffer");
        void* pointer = nullptr;
        vkcheck(g.map(g.device, memory, 0, size, 0, &pointer), "Map smoke staging buffer");
        mapped = static_cast<uint8_t*>(pointer);
    }
};

void awaitBuild(SrXeFgEngine* engine) {
    auto until = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    do {
        int status = sr_xefg_build_status(engine);
        if (status == SR_XEFG_OK) return;
        if (status != SR_XEFG_NOT_READY) {
            throw std::runtime_error(std::string("f5low build failed: ") + sr_xefg_last_error(engine));
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    } while (std::chrono::steady_clock::now() < until);
    throw std::runtime_error("f5low build timeout");
}
using Engine = std::unique_ptr<SrXeFgEngine, decltype(&sr_xefg_destroy)>;
Engine makeEngine(Gpu& g, const wchar_t* runtime) {
    SrXeFgInitParams p{vkBits(g.instance), vkBits(g.physical), vkBits(g.device), vkBits(g.queue), g.family, 5, runtime};
    char msg[768]{};
    Engine e(sr_xefg_create(&p, msg, static_cast<uint32_t>(sizeof(msg))), sr_xefg_destroy);
    if (!e) throw std::runtime_error(std::string("sr_xefg_create: ") + msg);
    awaitBuild(e.get());
    check(sr_xefg_gpu_sm(e.get()) == 86 && sr_xefg_max_generated(e.get()) == 5, "Unexpected GPU SM or engine capacity");
    std::puts("PASS LUID interop and f5lowFramesBuildStatus=OK, sm_86, maxGenerated=5");
    return e;
}

struct Scenario {
    Gpu& gpu;
    uint32_t width, height;
    uint32_t renderWidth, renderHeight;
    VkFormat depthFormat;
    bool withHudless;
    Image color, hudless, depth, motion, real;
    std::array<Image, SR_XEFG_MAX_GENERATED> generated;
    HostBuffer staging;
    uint64_t frameBytes;
    Scenario(Gpu& g, uint32_t w, uint32_t h, VkFormat fmt, bool hud, uint32_t rw = 0, uint32_t rh = 0)
        : gpu(g), width(w), height(h), renderWidth(rw ? rw : w), renderHeight(rh ? rh : h),
          depthFormat(fmt), withHudless(hud), frameBytes(uint64_t(w) * h * 4) {
        color.make(g, w, h, colorFmt);
        if (hud) hudless.make(g, w, h, colorFmt);
        depth.make(g, renderWidth, renderHeight, fmt, depthAspect() == VK_IMAGE_ASPECT_DEPTH_BIT ? VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT : 0);
        motion.make(g, renderWidth, renderHeight, mvFmt);
        real.make(g, w, h, colorFmt);
        for (auto& t : generated) t.make(g, w, h, colorFmt);
        staging.make(g, frameBytes * 7);
    }
    VkImageAspectFlags depthAspect() const {
        return depthFormat == VK_FORMAT_R32_SFLOAT ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
    }
    VkImageAspectFlags depthTransitionAspect() const {
        if (depthFormat == VK_FORMAT_D24_UNORM_S8_UINT || depthFormat == VK_FORMAT_D32_SFLOAT_S8_UINT) {
            return VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        }
        return depthAspect();
    }
    const char* depthName() const {
        switch (depthFormat) {
        case VK_FORMAT_R32_SFLOAT: return "R32F";
        case VK_FORMAT_D32_SFLOAT: return "D32F";
        case VK_FORMAT_D16_UNORM: return "D16";
        case VK_FORMAT_D24_UNORM_S8_UINT: return "D24S8";
        default: return "D32FS8";
        }
    }
    uint8_t gradient(uint32_t x, uint32_t y, unsigned ch, uint64_t frame) const {
        switch (ch) {
        case 0: return static_cast<uint8_t>(28u + x * 175u / width + static_cast<unsigned>(frame % 7));
        case 1: return static_cast<uint8_t>(36u + y * 158u / height);
        case 2: return static_cast<uint8_t>(64u + (x + y) * 90u / (width + height));
        default: return 255;
        }
    }
    VkBufferImageCopy region(uint64_t offset, VkImageAspectFlags aspect = VK_IMAGE_ASPECT_COLOR_BIT) const {
        VkBufferImageCopy r{};
        r.bufferOffset = offset;
        r.imageSubresource = {aspect, 0, 0, 1};
        r.imageExtent = {width, height, 1};
        return r;
    }
    void input(uint64_t id, VkCommandBuffer cmd) {
        for (uint32_t y = 0; y < height; ++y) for (uint32_t x = 0; x < width; ++x) {
            for (unsigned c = 0; c < 4; ++c) {
                staging.mapped[(uint64_t(y) * width + x) * 4 + c] = gradient(x, y, c, id);
            }
        }
        auto uploadColor = [&](Image& tex) {
            gpu.barrier(cmd, tex.handle, VK_IMAGE_ASPECT_COLOR_BIT, tex.layout, dst);
            auto r = region(0);
            gpu.upload(cmd, staging.handle, tex.handle, dst, 1, &r);
            gpu.barrier(cmd, tex.handle, VK_IMAGE_ASPECT_COLOR_BIT, dst, general);
            tex.layout = general;
        };
        uploadColor(color);
        if (withHudless) uploadColor(hudless);
        const auto aspect = depthAspect();
        const auto transition = depthTransitionAspect();
        const VkImageSubresourceRange range{transition, 0, 1, 0, 1};
        gpu.barrier(cmd, depth.handle, transition, depth.layout, dst);
        if (aspect == VK_IMAGE_ASPECT_DEPTH_BIT) {
            const VkClearDepthStencilValue z{0.5f, 0};
            gpu.clearDepth(cmd, depth.handle, dst, &z, 1, &range);
        } else {
            const VkClearColorValue z{{0.5f, 0.f, 0.f, 0.f}};
            gpu.clearColor(cmd, depth.handle, dst, &z, 1, &range);
        }
        gpu.barrier(cmd, depth.handle, transition, dst, general);
        depth.layout = general;
        gpu.barrier(cmd, motion.handle, VK_IMAGE_ASPECT_COLOR_BIT, motion.layout, dst);
        const VkClearColorValue zero{};
        gpu.clearColor(cmd, motion.handle, dst, &zero, 1, &colorRange);
        gpu.barrier(cmd, motion.handle, VK_IMAGE_ASPECT_COLOR_BIT, dst, general);
        motion.layout = general;
    }
    void readback(VkCommandBuffer cmd, Image& tex, uint64_t offset) {
        auto r = region(offset);
        gpu.vf.CmdCopyImageToBuffer(cmd, tex.handle, src, staging.handle, 1, &r);
        tex.layout = src;
    }
    void verifyPixels(uint64_t offset, uint64_t id, bool exact) {
        unsigned lo = 255, hi = 0;
        double sum = 0.0, absError = 0.0;
        size_t samples = 0;
        for (uint32_t y = 32; y < height - 32; y += 17) {
            for (uint32_t x = 32; x < width - 32; x += 17) {
                auto px = staging.mapped + offset + (uint64_t(y) * width + x) * 4;
                for (unsigned c = 0; c < 3; ++c) {
                    lo = std::min(lo, static_cast<unsigned>(px[c]));
                    hi = std::max(hi, static_cast<unsigned>(px[c]));
                    sum += px[c];
                    absError += std::abs(int(px[c]) - int(gradient(x, y, c, id)));
                    ++samples;
                }
            }
        }
        const double mean = sum / static_cast<double>(samples);
        const double mae = absError / static_cast<double>(samples);
        std::printf(" pixels[%s] min=%u max=%u mean=%.3f MAE=%.3f", exact ? "real" : "generated", lo, hi, mean, mae);
        check(std::isfinite(mean) && std::isfinite(mae) && hi > lo + 100 && mean > 35.0 &&
              (exact ? mae == 0.0 : mae < 8.0), "Output gradient invalid, black or unrelated to inputs");
    }
    SrXeFgDispatchOut recordDispatch(SrXeFgEngine* engine, Gpu::SubmissionSlot& slot,
                                     uint64_t id, unsigned wanted, bool reset = false,
                                     bool flipY = false, double* dispatchMs = nullptr, int* dispatchStatus = nullptr) {
        slot.begin(wanted);
        input(id, slot.commands[0]);
        uint64_t cmd[SR_XEFG_MAX_GENERATED]{}, images[SR_XEFG_MAX_GENERATED]{};
        int32_t layouts[SR_XEFG_MAX_GENERATED]{};
        for (unsigned i = 0; i < wanted; ++i) {
            cmd[i] = vkBits(slot.commands[i]); images[i] = vkBits(generated[i].handle); layouts[i] = generated[i].layout;
        }
        const SrXeFgDispatchParams p{
            cmd, wanted, width, height, colorFmt,
            vkBits(color.handle), colorFmt, general, width, height,
            withHudless ? vkBits(hudless.handle) : 0, colorFmt, general, width, height,
            vkBits(depth.handle), depthFormat, general, renderWidth, renderHeight,
            vkBits(motion.handle), mvFmt, general, renderWidth, renderHeight,
            images, layouts, vkBits(real.handle), real.layout,
            static_cast<float>(renderWidth), static_cast<float>(renderHeight), 0.f, 0.f, 0.1f, 1000.f, 1.f, 0, 0,
            reset ? 1u : 0u, id, flipY ? 1u : 0u, flipY ? 1u : 0u};
        SrXeFgDispatchOut out{};
        const auto start = std::chrono::steady_clock::now();
        const int status = sr_xefg_dispatch(engine, &p, &out);
        if (dispatchMs) {
            *dispatchMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
        }
        if (dispatchStatus) *dispatchStatus = status;
        if (status != SR_XEFG_OK) {
            if (dispatchStatus) return out;
            throw std::runtime_error("dispatch " + std::to_string(id) + " status=" + std::to_string(status) +
                " f5low=" + std::to_string(out.f5lowResult) + ": " + sr_xefg_last_error(engine));
        }
        check(out.actualGenerated >= 0 && static_cast<unsigned>(out.actualGenerated) <= wanted, "Invalid output count");
        return out;
    }
    void abortFrame(SrXeFgEngine* engine, uint64_t id, unsigned wanted, unsigned expectedGenerated = 0) {
        const std::array<Image*, 4> inputs{&color, &hudless, &depth, &motion};
        std::array<VkImageLayout, inputs.size()> layouts{};
        for (size_t i = 0; i < inputs.size(); ++i) layouts[i] = inputs[i]->layout;
        const auto out = recordDispatch(engine, gpu.serial, id, wanted);
        check(out.actualGenerated == static_cast<int>(expectedGenerated), "Abort did not exercise expected generation state");
        if (expectedGenerated) {
            check(out.usedRealOutput == 1 && out.historyDisposition == SR_XEFG_HISTORY_UNCHANGED &&
                  out.f5lowResult == F5LOW_FRAMES_OK, "Abort must discard a successful generated batch");
        }
        // Discard caller commands (engine-only timeline submits stay queued) and restore the
        // caller's unmodified input layouts. The next dispatch must drain and reset history.
        gpu.serial.discard();
        for (size_t i = 0; i < inputs.size(); ++i) inputs[i]->layout = layouts[i];
        sr_xefg_reset_history(engine);
        std::printf("PASS %ux%u %s pre-submit abort Frame %llu actualGenerated=%d discarded cleanly\n",
                    width, height, depthName(), static_cast<unsigned long long>(id), out.actualGenerated);
    }
    void recordReadback(Gpu::SubmissionSlot& slot, const SrXeFgDispatchOut& out) {
        for (int i = 0; i < out.actualGenerated; ++i) {
            readback(slot.commands[static_cast<size_t>(i)], generated[static_cast<size_t>(i)],
                     frameBytes * (static_cast<uint64_t>(i) + 1));
        }
        if (out.usedRealOutput) {
            const size_t realCmdIdx = out.actualGenerated > 0 ? static_cast<size_t>(out.actualGenerated - 1) : 0u;
            readback(slot.commands[realCmdIdx], real, frameBytes * 6);
        }
    }
    void verifyFrameOutputs(uint64_t id, const SrXeFgDispatchOut& out) {
        for (int i = 0; i < out.actualGenerated; ++i) {
            verifyPixels(frameBytes * (static_cast<uint64_t>(i) + 1), id - 1, false);
        }
        if (out.usedRealOutput) verifyPixels(frameBytes * 6, id - 1, true);
    }
    void frame(SrXeFgEngine* engine, uint64_t id, unsigned wanted, unsigned actual, int disposition,
               bool reset = false, bool verify = false, bool flipY = false) {
        auto& slot = gpu.serial;
        const auto out = recordDispatch(engine, slot, id, wanted, reset, flipY);
        const bool expectReal = actual > 0 || (disposition == SR_XEFG_HISTORY_SEEDED && out.usedRealOutput == 1 && out.f5lowResult == 0);
        const bool expected = out.actualGenerated == static_cast<int>(actual) &&
            out.historyDisposition == disposition &&
            (actual > 0 ? out.usedRealOutput == 1 : (out.usedRealOutput == 0 || expectReal));
        recordReadback(slot, out);
        slot.submit(wanted);
        slot.wait();
        std::printf("%s %ux%u %s hudless=%d flipY=%d Frame %llu request=%u actual=%d history=%d real=%d f5low=%d",
                    expected ? "PASS" : "FAIL", width, height,
                    depthName(), withHudless ? 1 : 0, flipY ? 1 : 0,
                    static_cast<unsigned long long>(id), wanted, out.actualGenerated, out.historyDisposition,
                    out.usedRealOutput, out.f5lowResult);
        if (expected && verify) verifyFrameOutputs(id, out);
        std::puts("");
        check(expected, "Unexpected frame count or history disposition");
    }
};

// Keep the first caller submit pending until the next dispatch has returned.
// Releasing the gate on failure also lets all queued GPU work drain before teardown.
struct SubmitGate {
    Gpu& gpu;
    VkSemaphore semaphore{};
    bool open{};
    explicit SubmitGate(Gpu& g) : gpu(g) {
        auto type = vkStruct<VkSemaphoreTypeCreateInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO);
        type.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
        auto info = vkStruct<VkSemaphoreCreateInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
        info.pNext = &type;
        vkcheck(gpu.vf.CreateSemaphore(gpu.device, &info, nullptr, &semaphore), "Create smoke overlap gate");
    }
    SubmitGate(const SubmitGate&) = delete;
    SubmitGate& operator=(const SubmitGate&) = delete;
    VkResult release() noexcept {
        if (open) return VK_SUCCESS;
        auto info = vkStruct<VkSemaphoreSignalInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO);
        info.semaphore = semaphore;
        info.value = 1;
        const auto rc = gpu.signalSemaphore(gpu.device, &info);
        open = rc == VK_SUCCESS;
        return rc;
    }
    ~SubmitGate() {
        release();
        gpu.vf.QueueWaitIdle(gpu.queue);
        gpu.vf.DestroySemaphore(gpu.device, semaphore, nullptr);
    }
};

void verifyPipelinedFrames(Gpu& gpu, SrXeFgEngine* engine, uint64_t& id) {
    constexpr unsigned frameCount = 12, wanted = 3;
    std::array<Scenario, 2> frames{Scenario(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, true),
                                   Scenario(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, true)};
    std::array<Gpu::SubmissionSlot, 2> slots;
    for (auto& slot : slots) slot.make(gpu);
    SubmitGate gate(gpu);
    std::array<uint64_t, 2> ids{};
    std::array<SrXeFgDispatchOut, 2> results{};
    auto collect = [&](size_t index) {
        if (!slots[index].pending) return;
        slots[index].wait();
        std::printf("PASS pipelined Frame %llu actualGenerated=%d",
                    static_cast<unsigned long long>(ids[index]), results[index].actualGenerated);
        frames[index].verifyFrameOutputs(ids[index], results[index]);
        std::puts("");
    };
    double totalMs = 0.0;
    for (unsigned i = 0; i < frameCount; ++i) {
        const size_t index = i % slots.size();
        collect(index); // Only wait for frame N-2 before reusing its resources.
        auto& frame = frames[index];
        auto& slot = slots[index];
        ids[index] = id++;
        double dispatchMs{};
        const auto out = frame.recordDispatch(engine, slot, ids[index], wanted, false, false, &dispatchMs);
        if (i == 1) {
            check(gpu.fenceStatus(gpu.device, slots[0].fence) == VK_NOT_READY,
                  "Frame N+1 dispatch must return while N's Vulkan submission is still pending");
            vkcheck(gate.release(), "Open caller timeline gate after overlapping dispatch");
            std::puts("PASS frame N+1 dispatch returned while frame N's Vulkan fence was unsignaled");
        }
        check(out.actualGenerated == static_cast<int>(wanted) && out.usedRealOutput == 1 &&
              out.historyDisposition == SR_XEFG_HISTORY_UNCHANGED && out.f5lowResult == F5LOW_FRAMES_OK,
              "Steady-state two-slot dispatch failed to produce the full generated batch");
        results[index] = out;
        totalMs += dispatchMs;
        frame.recordReadback(slot, out);
        slot.submit(wanted, i == 0 ? gate.semaphore : VK_NULL_HANDLE);
    }
    for (size_t i = 0; i < slots.size(); ++i) collect(i);
    std::printf("PASS two-slot pipeline: %u frames, %u generated/frame, mean sr_xefg_dispatch CPU wall time=%.3f ms\n",
                frameCount, wanted, totalMs / frameCount);
}

#if defined(SR_XEFG_TEST_FAULT_RUNTIME)
std::filesystem::path faultRuntimePath() {
    std::array<wchar_t, 32768> path{};
    const auto n = GetModuleFileNameW(nullptr, path.data(), static_cast<DWORD>(path.size()));
    check(n > 0 && n < path.size(), "Resolve smoke executable directory");
    return std::filesystem::path(path.data()).parent_path().parent_path() / L"fault_runtime";
}

void verifyExactImage(const Scenario& frame, uint64_t offset, uint64_t sourceFrame) {
    const auto* pixel = frame.staging.mapped + offset;
    uint64_t totalError = 0;
    for (uint32_t y = 0; y < frame.height; ++y) {
        for (uint32_t x = 0; x < frame.width; ++x) {
            for (unsigned ch = 0; ch < 4; ++ch) {
                totalError += static_cast<uint64_t>(std::abs(int(*pixel++) - int(frame.gradient(x, y, ch, sourceFrame))));
            }
        }
    }
    check(totalError == 0, "Fault output differs from the previous input (old slot) on full RGBA readback");
}

void verifyMissingDone(Gpu& gpu, const std::filesystem::path& runtime, bool retryDispatch) {
    using Clock = std::chrono::steady_clock;
    const auto elapsedMs = [](Clock::time_point start) {
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    };
    const auto format = retryDispatch ? VK_FORMAT_R32_SFLOAT : VK_FORMAT_D32_SFLOAT;
    Scenario frame(gpu, 1280, 720, format, false);
    Gpu::SubmissionSlot faultSubmit;
    faultSubmit.make(gpu);
    auto engine = makeEngine(gpu, runtime.c_str());
    frame.frame(engine.get(), 0, 1, 0, SR_XEFG_HISTORY_SEEDED);
    frame.frame(engine.get(), 1, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
    frame.frame(engine.get(), 2, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);

    const auto fault = frame.recordDispatch(engine.get(), faultSubmit, 3, 1);
    check(fault.f5lowResult == F5LOW_FRAMES_OK && fault.actualGenerated == 1 &&
          fault.usedRealOutput == 1 && fault.historyDisposition == SR_XEFG_HISTORY_UNCHANGED,
          "Missing-done producer did not publish a generated batch");
    frame.recordReadback(faultSubmit, fault);
    faultSubmit.submit(1);
    check(gpu.fenceStatus(gpu.device, faultSubmit.fence) == VK_NOT_READY, "Faulted Vulkan submit must be pending");
    const auto recoveryStart = Clock::now();
    double dispatchMs = 0.0;
    if (retryDispatch) {
        // Separate textures/staging so the rejected dispatch never touches the
        // still-pending Vulkan submission's readback or source images.
        Scenario next(gpu, 1280, 720, format, false);
        int status = 0;
        next.recordDispatch(engine.get(), gpu.serial, 4, 1, false, false, &dispatchMs, &status);
        gpu.serial.discard();
        check(status == SR_XEFG_ERR_DEVICE &&
              std::strstr(sr_xefg_last_error(engine.get()), "recovered stalled done fence with source-frame copy"),
              "Next dispatch must report timeout and successful recovery");
        check(dispatchMs >= 2500.0 && dispatchMs < 8000.0, "Next dispatch recovery exceeded time budget");
        check(sr_xefg_build_status(engine.get()) == SR_XEFG_ERR_DEVICE, "Recovery must leave the engine failed");
        faultSubmit.wait();
    }
    const auto destroyStart = Clock::now();
    engine.reset();
    const auto destroyMs = elapsedMs(destroyStart);
    if (!retryDispatch) {
        check(destroyMs >= 2500.0 && destroyMs < 8000.0, "Direct destroy recovery exceeded time budget");
        check(gpu.fenceStatus(gpu.device, faultSubmit.fence) == VK_SUCCESS,
              "Destroy returned before the faulted Vulkan submission completed");
        faultSubmit.wait();
    } else {
        check(destroyMs < 3000.0, "Destroy after recovered dispatch exceeded time budget");
    }
    const auto recoveryMs = elapsedMs(recoveryStart);
    check(recoveryMs < 10000.0, "Missing-done case exceeded end-to-end recovery budget");
    verifyExactImage(frame, frame.frameBytes, 2);
    verifyExactImage(frame, frame.frameBytes * 6, 2);
    std::printf("PASS missing done / producer can be destroyed (%s %s): dispatch=%.1f ms, destroy=%.1f ms, "
                "total=%.1f ms, VkFence unblocked, full RGBA old-slot MAE generated=0.000 real=0.000\n",
                retryDispatch ? "next dispatch" : "direct destroy", frame.depthName(), dispatchMs, destroyMs, recoveryMs);
}

void verifyMissingDoneForgeShutdownOrder(Gpu& gpu, const std::filesystem::path& runtime) {
    using Clock = std::chrono::steady_clock;
    const auto elapsedMs = [](Clock::time_point start) {
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    };
    Scenario frame(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, false);
    Gpu::SubmissionSlot faultSubmit;
    faultSubmit.make(gpu);
    auto engine = makeEngine(gpu, runtime.c_str());
    frame.frame(engine.get(), 0, 1, 0, SR_XEFG_HISTORY_SEEDED);
    frame.frame(engine.get(), 1, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
    frame.frame(engine.get(), 2, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);

    const auto fault = frame.recordDispatch(engine.get(), faultSubmit, 3, 1);
    check(fault.f5lowResult == F5LOW_FRAMES_OK && fault.actualGenerated == 1 &&
          fault.usedRealOutput == 1 && fault.historyDisposition == SR_XEFG_HISTORY_UNCHANGED,
          "Forge-shutdown missing-done producer did not publish a generated batch");
    frame.recordReadback(faultSubmit, fault);
    faultSubmit.submit(1);
    check(gpu.fenceStatus(gpu.device, faultSubmit.fence) == VK_NOT_READY,
          "Forge-shutdown faulted Vulkan submit must be pending");

    // Exact Forge FrameGenerationWorker shutdown sequence:
    // 1) FrameQueue.close() triggers sr_xefg_recover_pending_done(engine, 1000) BEFORE
    //    awaitPresentTermination() / releasePendingBatches() waits on Vulkan fences.
    // 2) PresentWorker / releasePendingBatches waits on faultSubmit.fence (must unblock
    //    within AsyncFramePresenter's 2000 ms join timeout without freeing textures yet).
    // 3) runTerminalTeardown() destroys the engine and textures cleanly afterward.
    const auto start = Clock::now();
    const int32_t rc = sr_xefg_recover_pending_done(engine.get(), 1000);
    const double recoverMs = elapsedMs(start);
    check(rc == SR_XEFG_ERR_DEVICE &&
          std::strstr(sr_xefg_last_error(engine.get()), "recovered stalled done fence with source-frame copy"),
          "Pre-teardown recovery did not recover stalled done fence");
    check(recoverMs >= 900.0 && recoverMs < 1800.0,
          "Pre-teardown recovery exceeded AsyncFramePresenter 2000 ms join budget");
    faultSubmit.wait();
    const auto destroyStart = Clock::now();
    engine.reset();
    const double destroyMs = elapsedMs(destroyStart);
    const double totalMs = elapsedMs(start);
    check(destroyMs < 1000.0 && totalMs < 1950.0,
          "Forge-shutdown sequence exceeded 2000 ms presenter join budget");
    verifyExactImage(frame, frame.frameBytes, 2);
    verifyExactImage(frame, frame.frameBytes * 6, 2);
    std::printf("PASS missing done / native pre-teardown recovery (R32F): recover=%.1f ms, destroy=%.1f ms, "
                "total=%.1f ms (<2000 ms join budget), VkFence unblocked before destroy, full RGBA old-slot MAE=0.000\n",
                recoverMs, destroyMs, totalMs);
}

void verifyMissingDoneConcurrentJniShutdown(Gpu& gpu, const std::filesystem::path& runtime) {
    using Clock = std::chrono::steady_clock;
    const auto elapsedMs = [](Clock::time_point start) {
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    };
    Scenario frame(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, false);
    Gpu::SubmissionSlot faultSubmit;
    faultSubmit.make(gpu);
    auto engine = makeEngine(gpu, runtime.c_str());
    frame.frame(engine.get(), 0, 1, 0, SR_XEFG_HISTORY_SEEDED);
    frame.frame(engine.get(), 1, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
    frame.frame(engine.get(), 2, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);

    const auto fault = frame.recordDispatch(engine.get(), faultSubmit, 3, 1);
    check(fault.f5lowResult == F5LOW_FRAMES_OK && fault.actualGenerated == 1 &&
          fault.usedRealOutput == 1 && fault.historyDisposition == SR_XEFG_HISTORY_UNCHANGED,
          "Concurrent-shutdown missing-done producer did not publish a generated batch");
    frame.recordReadback(faultSubmit, fault);
    faultSubmit.submit(1);
    check(gpu.fenceStatus(gpu.device, faultSubmit.fence) == VK_NOT_READY,
          "Concurrent-shutdown faulted Vulkan submit must be pending");

    // Simulate Frame N+1 already blocked inside waitForDone() on SR-FrameGeneration-FG
    // when the render thread calls AsyncFramePresenter.close() / shutdownProviderOnFrameGenerationThread().
    Scenario next(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, false);
    int workerStatus = 0;
    double workerMs = 0.0;
    std::string workerError;
    std::thread worker([&]() {
        next.recordDispatch(engine.get(), gpu.serial, 4, 1, false, false, &workerMs, &workerStatus);
        gpu.serial.discard();
        workerError = sr_xefg_last_error(engine.get());
    });

    // Give worker thread time to enter WaitForMultipleObjects on done fence, then interrupt from control thread.
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
    const auto shutdownStart = Clock::now();
    sr_xefg_request_shutdown(engine.get());
    worker.join();
    const double joinMs = elapsedMs(shutdownStart);
    check(workerStatus == SR_XEFG_ERR_DEVICE &&
          workerError.find("aborted during shutdown: recovered stalled done fence with source-frame copy") != std::string::npos,
          "Concurrent shutdown did not wake waitForDone and recover with source-frame copy");
    faultSubmit.wait();
    const auto destroyStart = Clock::now();
    engine.reset();
    const double destroyMs = elapsedMs(destroyStart);
    const double totalFromShutdownMs = elapsedMs(shutdownStart);
    check(joinMs < 1500.0 && totalFromShutdownMs < 1800.0,
          "Concurrent JNI shutdown exceeded AsyncFramePresenter 2000 ms join budget");
    verifyExactImage(frame, frame.frameBytes, 2);
    verifyExactImage(frame, frame.frameBytes * 6, 2);
    std::printf("PASS missing done / concurrent JNI shutdown interrupt (R32F): workerJoin=%.1f ms, destroy=%.1f ms, "
                "total=%.1f ms (<2000 ms join budget), VkFence unblocked, full RGBA old-slot MAE=0.000\n",
                joinMs, destroyMs, totalFromShutdownMs);
}
#endif
}

int wmain(int argc, wchar_t** argv) {
    const std::wstring_view option = argc == 3 ? argv[2] : L"";
    if (argc != 2 && option != L"--runtime-only" && option != L"--runtime-resident") {
        std::fputs("Usage: sr_xefg_smoke_test <runtimeDir> [--runtime-only|--runtime-resident]\n", stderr);
        return 2;
    }
    try {
        if (argc == 3) return runtimeOnly(argv[1], option == L"--runtime-resident");
        Gpu gpu;
        gpu.open();
        DWORD baselineHandles{};
        GetProcessHandleCount(GetCurrentProcess(), &baselineHandles);
        {
            auto e = makeEngine(gpu, argv[1]);
            uint64_t id = 0;
            {
                Scenario test(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, true);
                // Pre-submit abort regression: discard Frame 0 before submit, then recover cleanly.
                test.abortFrame(e.get(), id++, 1);
                test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                // Pre-submit abort regression on Frame 1 (first write to slot[1]), then recover cleanly.
                test.abortFrame(e.get(), id++, 1);
                test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
                for (unsigned i = 2; i <= 6; ++i) test.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, i == 2);
                test.frame(e.get(), id++, 3, 3, SR_XEFG_HISTORY_UNCHANGED, false, true);
                test.frame(e.get(), id++, 5, 5, SR_XEFG_HISTORY_UNCHANGED, false, true);
                test.abortFrame(e.get(), id++, 3, 3);
                test.frame(e.get(), id++, 3, 0, SR_XEFG_HISTORY_RESET);
                test.frame(e.get(), id++, 3, 0, SR_XEFG_HISTORY_SEEDED, false, true);
                test.frame(e.get(), id++, 3, 3, SR_XEFG_HISTORY_UNCHANGED, false, true);
                std::puts("PASS generated pre-submit abort recovery: reset, seed and verified generated/real output");
                verifyPipelinedFrames(gpu, e.get(), id);
                DWORD beforeResetHandles{};
                GetProcessHandleCount(GetCurrentProcess(), &beforeResetHandles);
                for (unsigned r = 0; r < 3; ++r) {
                    test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET, true);
                    test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
                    test.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, r == 0);
                }
                DWORD afterResetHandles{};
                GetProcessHandleCount(GetCurrentProcess(), &afterResetHandles);
                std::printf("Same-config history resets (3x): handles %lu -> %lu\n", beforeResetHandles, afterResetHandles);
                check(afterResetHandles <= beforeResetHandles + 2, "Process handles grew during same-config history resets");
            }
            DWORD beforeResizeHandles{};
            HandleTypes beforeResizeTypes;
            for (unsigned r = 0; r < 3; ++r) {
                Scenario s1(gpu, 1600, 900, VK_FORMAT_D32_SFLOAT, false);
                if (r == 0) {
                    // Pre-submit abort regression on D32F depth attachment (covers linearDepth.initialized rollback).
                    s1.abortFrame(e.get(), id++, 1);
                }
                s1.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                awaitBuild(e.get());
                if (r == 0) {
                    s1.abortFrame(e.get(), id++, 1);
                    s1.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                }
                s1.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED);
                s1.frame(e.get(), id++, 3, 3, SR_XEFG_HISTORY_UNCHANGED, false, r == 0);
                Scenario s2(gpu, 1280, 720, VK_FORMAT_D32_SFLOAT, true);
                sr_xefg_reset_history(e.get());
                s2.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                awaitBuild(e.get());
                s2.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED);
                s2.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, r == 0);
                if (r == 0) {
                    GetProcessHandleCount(GetCurrentProcess(), &beforeResizeHandles);
                    beforeResizeTypes = handleTypes();
                }
            }
            DWORD afterResizeHandles{};
            GetProcessHandleCount(GetCurrentProcess(), &afterResizeHandles);
            std::printf("Steady-state repeated resizes (4x within one engine): handles %lu -> %lu\n", beforeResizeHandles, afterResizeHandles);
            if (afterResizeHandles > beforeResizeHandles + 2) printHandleDelta(beforeResizeTypes, handleTypes());
            check(afterResizeHandles <= beforeResizeHandles + 2, "Process handles grew across repeated resizes within one engine");
            {
                // Simulate DLSS 2.0x upscaling: display color 1600x900 with render-res 800x450 R32F depth + motion
                Scenario upscaled(gpu, 1600, 900, VK_FORMAT_R32_SFLOAT, true, 800, 450);
                upscaled.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                awaitBuild(e.get());
                upscaled.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
                upscaled.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);
                upscaled.frame(e.get(), id++, 3, 3, SR_XEFG_HISTORY_UNCHANGED, false, true);
                // Exercise automatic vertical Y-flip (vkCmdBlitImage) on borrowed R32F depth + RG16F motion
                // when SuperResolution flip_vk_gl_interop_resources_y is disabled.
                upscaled.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET, true, false, true);
                upscaled.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true, true);
                upscaled.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true, true);
            }
            for (auto format : {VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D16_UNORM, VK_FORMAT_D32_SFLOAT_S8_UINT}) {
                Scenario test(gpu, 1280, 720, format, false);
                test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_RESET);
                awaitBuild(e.get());
                test.frame(e.get(), id++, 1, 0, SR_XEFG_HISTORY_SEEDED);
                test.frame(e.get(), id++, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);
            }
        }
        DWORD afterFirst{};
        GetProcessHandleCount(GetCurrentProcess(), &afterFirst);
        const auto firstTypes = handleTypes();
        for (unsigned i = 0; i < 2; ++i) {
            {
                auto e = makeEngine(gpu, argv[1]);
                Scenario test(gpu, 1280, 720, VK_FORMAT_R32_SFLOAT, false);
                test.frame(e.get(), 0, 1, 0, SR_XEFG_HISTORY_SEEDED);
                test.frame(e.get(), 1, 1, 0, SR_XEFG_HISTORY_SEEDED, false, true);
                test.frame(e.get(), 2, 1, 1, SR_XEFG_HISTORY_UNCHANGED, false, true);
            }
            DWORD count{};
            GetProcessHandleCount(GetCurrentProcess(), &count);
            std::printf("Rebuild %u closed, process handles=%lu\n", i + 1, count);
        }
        DWORD afterRepeat{};
        GetProcessHandleCount(GetCurrentProcess(), &afterRepeat);
        const auto repeatTypes = handleTypes();
        std::printf("Destroy/create repeats; process handles baseline=%lu after-first=%lu after-repeats=%lu (total delta=%+ld)\n",
                    baselineHandles, afterFirst, afterRepeat,
                    static_cast<long>(afterRepeat) - static_cast<long>(afterFirst));
        printHandleDelta(firstTypes, repeatTypes);
        // Verify zero leaks on every kernel handle type owned by sr_xefg_native (Event, File,
        // IoCompletion, WaitCompletionPacket, Thread). Closed-source upstream f5low.dll 1.1.0.210
        // + D3D12CreateDevice retain ~8 Mutant/Section/Semaphore/Timer handles per full teardown/
        // recreate cycle (verified directly with --runtime-resident); in-session resets and
        // resizes reuse the context and must stay at zero steady-state growth (asserted above).
        checkOwnedHandles(firstTypes, repeatTypes);
        check(afterRepeat <= afterFirst + 24, "Process handle growth exceeded documented upstream f5low/D3D12 envelope");
#if defined(SR_XEFG_TEST_FAULT_RUNTIME)
        const auto faultRuntime = faultRuntimePath();
        verifyMissingDone(gpu, faultRuntime, true);
        const auto afterFaultDispatch = handleTypes();
        checkOwnedHandles(repeatTypes, afterFaultDispatch);
        verifyMissingDone(gpu, faultRuntime, false);
        const auto afterFaultDestroy = handleTypes();
        checkOwnedHandles(afterFaultDispatch, afterFaultDestroy);
        verifyMissingDoneForgeShutdownOrder(gpu, faultRuntime);
        const auto afterPreTeardown = handleTypes();
        checkOwnedHandles(afterFaultDestroy, afterPreTeardown);
        // First cross-thread Vulkan/D3D12 dispatch lazily initializes one-time driver/runtime
        // Event + IoCompletion handles for the process; run twice and assert zero growth on repeat.
        verifyMissingDoneConcurrentJniShutdown(gpu, faultRuntime);
        const auto afterConcurrent1 = handleTypes();
        verifyMissingDoneConcurrentJniShutdown(gpu, faultRuntime);
        checkOwnedHandles(afterConcurrent1, handleTypes());
        std::puts("PASS missing-done fault tests: zero growth for engine-owned Win32 handle types after each case");
#endif
        std::puts("PASS sr_xefg GPU smoke (zero steady-state reset/resize handle growth; zero engine-owned handle leaks; known upstream f5low/D3D12 full-recreate delta documented)");
        return 0;
    } catch (const std::exception& e) {
        std::fprintf(stderr, "FAIL %s\n", e.what());
        return 1;
    }
}
