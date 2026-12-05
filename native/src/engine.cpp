#include "win_vk.hpp"
#include "sr_xefg_contract.h"
#include <f5low/f5low_frames.h>
#include <d3dcompiler.h>
#include <dxgi1_4.h>
#include <wrl/client.h>
#include <array>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <cmath>
#include <filesystem>
#include <memory>
#include <mutex>
#include <string>

using Microsoft::WRL::ComPtr;
namespace {
constexpr auto kColor = VK_FORMAT_R8G8B8A8_UNORM;
constexpr auto kMotion = VK_FORMAT_R16G16_SFLOAT;
constexpr uint32_t kExternal = VK_QUEUE_FAMILY_EXTERNAL;
constexpr DWORD kTimeout = 3000;
constexpr DWORD kShutdownGraceMs = 500;
constexpr auto kSrc = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
constexpr auto kDst = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
constexpr auto kShared = VK_IMAGE_LAYOUT_GENERAL;
constexpr VkAccessFlags kAllAccess = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;

struct Error { int code; char text[768]; };
template<class... A> [[noreturn]] void fail(int code, const char* format, A... args) {
    Error e{code, {}};
    std::snprintf(e.text, sizeof(e.text), format, args...);
    throw e;
}
void vkCheck(VkResult r, const char* op, int code = SR_XEFG_ERR_INTEROP) {
    if (r != VK_SUCCESS) fail(code, "%s: VkResult %d", op, static_cast<int>(r));
}
void hrCheck(HRESULT r, const char* op, int code = SR_XEFG_ERR_INTEROP) {
    if (FAILED(r)) fail(code, "%s: HRESULT 0x%08lX", op, static_cast<unsigned long>(r));
}
void copyError(char* dst, size_t length, const char* message) noexcept {
    if (dst && length) std::snprintf(dst, length, "%s", message ? message : "");
}
int f5Status(F5LowFramesResult status) noexcept {
    switch (status) {
    case F5LOW_FRAMES_OK: return SR_XEFG_OK;
    case F5LOW_FRAMES_NOT_READY: return SR_XEFG_NOT_READY;
    case F5LOW_FRAMES_ERROR_ARGUMENT: return SR_XEFG_ERR_ARGUMENT;
    case F5LOW_FRAMES_ERROR_UNSUPPORTED: return SR_XEFG_ERR_UNSUPPORTED;
    case F5LOW_FRAMES_ERROR_BUILD: return SR_XEFG_ERR_LOAD;
    case F5LOW_FRAMES_ERROR_DEVICE: return SR_XEFG_ERR_DEVICE;
    default: return SR_XEFG_ERR_INTERNAL;
    }
}

struct SharedImage {
    ComPtr<ID3D12Resource> d3d;
    VkImage vk{};
    VkDeviceMemory memory{};
    bool initialized{};
};
struct SharedBuffer {
    ComPtr<ID3D12Resource> d3d;
    VkBuffer vk{};
    VkDeviceMemory memory{};
    bool initialized{};
};
struct Slot {
    SharedImage color, hudless, motion, depth;
    SharedBuffer linearDepth;
    ComPtr<ID3D12Resource> convertedDepth;
    F5LowFramesInput meta{};
    uint64_t consumed{};
};
struct Configuration {
    uint32_t width{}, height{}, motionWidth{}, motionHeight{}, depthWidth{}, depthHeight{}, flags{};
    VkFormat depthFormat{};
    bool operator==(const Configuration& a) const noexcept {
        return width == a.width && height == a.height && motionWidth == a.motionWidth &&
            motionHeight == a.motionHeight && depthWidth == a.depthWidth && depthHeight == a.depthHeight &&
            flags == a.flags && depthFormat == a.depthFormat;
    }
};
struct DepthFormat {
    VkImageAspectFlags aspect;
    VkFormat vkColor;
    DXGI_FORMAT dxgi;
    uint32_t bytes;
    bool unpack24{};
};
DepthFormat depthInfo(VkFormat f) {
    switch (f) {
    case VK_FORMAT_R32_SFLOAT: return {VK_IMAGE_ASPECT_COLOR_BIT, f, DXGI_FORMAT_R32_FLOAT, 4};
    case VK_FORMAT_D32_SFLOAT:
    case VK_FORMAT_D32_SFLOAT_S8_UINT:
        return {VK_IMAGE_ASPECT_DEPTH_BIT, VK_FORMAT_R32_SFLOAT, DXGI_FORMAT_R32_FLOAT, 4};
    case VK_FORMAT_D16_UNORM:
        return {VK_IMAGE_ASPECT_DEPTH_BIT, VK_FORMAT_R16_UNORM, DXGI_FORMAT_R16_UNORM, 2};
    case VK_FORMAT_D24_UNORM_S8_UINT:
        return {VK_IMAGE_ASPECT_DEPTH_BIT, VK_FORMAT_R32_SFLOAT, DXGI_FORMAT_R32_FLOAT, 4, true};
    default: fail(SR_XEFG_ERR_UNSUPPORTED, "Unsupported depth VkFormat %d", static_cast<int>(f));
    }
}
uint32_t rowPitch(uint32_t width, uint32_t bytes) noexcept {
    return (width * bytes + 255u) & ~255u;
}
std::mutex runtimeMutex;
std::wstring currentRuntime;
unsigned runtimeRefs{};
constexpr const wchar_t* kEnvKeys[] = {L"XEFG_CUDA_INTEL_LIBRARY", L"F5LOW_GENERATOR", L"XEFG_CUDA_GENERATOR"};
struct RuntimeLease {
    bool held{};
    static std::wstring previous[3];
    static bool existed[3];
    void acquire(const std::filesystem::path& dir) {
        std::lock_guard<std::mutex> lock(runtimeMutex);
        if (runtimeRefs && _wcsicmp(currentRuntime.c_str(), dir.c_str()) != 0) {
            fail(SR_XEFG_ERR_LOAD, "A different f5low runtime directory is already active in this process");
        }
        if (!runtimeRefs) {
            currentRuntime = dir.native();
            const auto intel = dir / L"libxess_fg.dll";
            const wchar_t* desired[] = {intel.c_str(), L"own", L"own"};
            unsigned changed = 0;
            try {
                for (; changed < 3; ++changed) {
                    SetLastError(ERROR_SUCCESS);
                    DWORD length = GetEnvironmentVariableW(kEnvKeys[changed], nullptr, 0);
                    existed[changed] = length != 0 || GetLastError() == ERROR_SUCCESS;
                    previous[changed].assign(length, L'\0');
                    if (length) {
                        DWORD copied = GetEnvironmentVariableW(kEnvKeys[changed], previous[changed].data(), length);
                        previous[changed].resize(copied < length ? copied : 0);
                    }
                    if (!SetEnvironmentVariableW(kEnvKeys[changed], desired[changed])) {
                        fail(SR_XEFG_ERR_LOAD, "SetEnvironmentVariableW failed: %lu", GetLastError());
                    }
                }
            } catch (...) {
                while (changed) {
                    --changed;
                    SetEnvironmentVariableW(kEnvKeys[changed], existed[changed] ? previous[changed].c_str() : nullptr);
                }
                currentRuntime.clear();
                throw;
            }
        }
        held = true;
        ++runtimeRefs;
    }
    ~RuntimeLease() {
        if (!held) return;
        std::lock_guard<std::mutex> lock(runtimeMutex);
        if (!--runtimeRefs) {
            for (unsigned i = 0; i < 3; ++i) {
                SetEnvironmentVariableW(kEnvKeys[i], existed[i] ? previous[i].c_str() : nullptr);
            }
            currentRuntime.clear();
        }
    }
};
std::wstring RuntimeLease::previous[3];
bool RuntimeLease::existed[3]{};
}

struct SrXeFgEngine {
    RuntimeLease runtime;
    UniqueModule dll;
    VkDispatch vf;
    VkPhysicalDevice phys{};
    VkDevice dev{};
    VkQueue queue{};
    uint32_t family{}, maxGenerated{};
    VkPhysicalDeviceMemoryProperties memoryProperties{};
    UniqueHandle event, abortEvent;
    ComPtr<ID3D12Device> d3d;
    ComPtr<ID3D12CommandQueue> copyQueue;
    ComPtr<ID3D12CommandAllocator> copyAllocator;
    ComPtr<ID3D12GraphicsCommandList> copyList;
    ComPtr<ID3D12RootSignature> unpackRoot;
    ComPtr<ID3D12PipelineState> unpackPipeline;
    ComPtr<ID3D12DescriptorHeap> unpackUavs;
    uint32_t unpackStride{};
    ComPtr<ID3D12Fence> ready, consumed, done, converted;
    VkSemaphore readySem{}, doneSem{};
    VkCommandPool doneWaitPool{};
    VkCommandBuffer doneWaitCmd{};
    uint64_t readyValue{}, consumedValue{}, doneValue{}, copyValue{};
    int lastGpuWaitSlot{-1};
    uint64_t lastGpuWaitReadyValue{}, lastGpuWaitDoneValue{};
    bool copyNeedsFence{}, recoveryCopySubmitted{};
    F5LowFramesContext context{};
    decltype(&f5lowFramesCreate) create{};
    decltype(&f5lowFramesBuildStatus) build{};
    decltype(&f5lowFramesGenerate) generate{};
    decltype(&f5lowFramesResize) resize{};
    decltype(&f5lowFramesDestroy) destroy{};
    decltype(&f5lowFramesGpuSm) gpuSm{};
    decltype(&f5lowFramesLastError) last{};
    std::array<Slot, 2> slots{};
    std::array<SharedImage, SR_XEFG_MAX_GENERATED> outputs{};
    Configuration config{};
    int previous{-1};
    bool seeded{}, failed{};
    std::atomic<bool> resetPending{false};
    std::atomic<bool> shutdownRequested{false};
    char error[768]{};

    ~SrXeFgEngine() {
        const DWORD teardownWaitMs = shutdownRequested.load(std::memory_order_acquire) ? kShutdownGraceMs : kTimeout;
        if (pollFence(done.Get(), doneValue, teardownWaitMs) == FenceStatus::timeout && lastGpuWaitDoneValue == doneValue) {
            OutputDebugStringA(recoverStalledDone(teardownWaitMs));
        }
        if (queue && vf.QueueWaitIdle) {
            // Only Vulkan can confirm its device is lost. If the external wait
            // is unresolved, never let the caller free its still-pending images.
            VkResult rc;
            do {
                rc = vf.QueueWaitIdle(queue);
                if (rc != VK_SUCCESS && rc != VK_ERROR_DEVICE_LOST) Sleep(1);
            } while (rc != VK_SUCCESS && rc != VK_ERROR_DEVICE_LOST);
        }
        // A failed Vulkan device does not by itself retire D3D12 copy work.
        // If the copy never completes and D3D12 is still alive, retain it until TDR.
        while (pollCopyFence() == FenceStatus::timeout) {}
        if (context && destroy) destroy(context);
        releaseTextures();
        if (doneWaitPool) vf.DestroyCommandPool(dev, doneWaitPool, nullptr);
        if (doneSem) vf.DestroySemaphore(dev, doneSem, nullptr);
        if (readySem) vf.DestroySemaphore(dev, readySem, nullptr);
    }

    void release(SharedImage& img) noexcept {
        if (img.vk) vf.DestroyImage(dev, img.vk, nullptr);
        if (img.memory) vf.FreeMemory(dev, img.memory, nullptr);
        img = {};
    }
    void release(SharedBuffer& buf) noexcept {
        if (buf.vk) vf.DestroyBuffer(dev, buf.vk, nullptr);
        if (buf.memory) vf.FreeMemory(dev, buf.memory, nullptr);
        buf = {};
    }
    void releaseTextures() noexcept {
        for (auto& s : slots) {
            release(s.color); release(s.hudless); release(s.motion); release(s.depth);
            release(s.linearDepth);
            s.convertedDepth.Reset();
            s.meta = {};
            s.consumed = 0;
        }
        for (auto& t : outputs) release(t);
    }

    void initialize(const SrXeFgInitParams& p) {
        if (!p.runtimeDir || !*p.runtimeDir || !p.vkInstance || !p.vkPhysicalDevice || !p.vkDevice ||
            !p.vkFgQueue || p.maxGenerated < 1 || p.maxGenerated > SR_XEFG_MAX_GENERATED) {
            fail(SR_XEFG_ERR_ARGUMENT, "Invalid Vulkan handles, runtime directory or maxGenerated");
        }
        const auto dir = std::filesystem::absolute(p.runtimeDir).lexically_normal();
        const auto f5File = dir / L"f5low.dll";
        if (!std::filesystem::is_regular_file(f5File) || !std::filesystem::is_regular_file(dir / L"libxess_fg.dll")) {
            fail(SR_XEFG_ERR_LOAD, "Both f5low.dll and libxess_fg.dll must exist in runtimeDir");
        }
        phys = vkHandle<VkPhysicalDevice>(p.vkPhysicalDevice);
        dev = vkHandle<VkDevice>(p.vkDevice);
        family = p.fgQueueFamilyIndex;
        maxGenerated = p.maxGenerated;
        if (!vf.open()) fail(SR_XEFG_ERR_LOAD, "Failed to load system vulkan-1.dll");
        if (!vf.attach(vkHandle<VkInstance>(p.vkInstance), dev)) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "Host Vulkan device must enable Win32 external memory and semaphore support");
        }
        const auto q = vkHandle<VkQueue>(p.vkFgQueue);
        auto id = vkStruct<VkPhysicalDeviceIDProperties>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES);
        auto props = vkStruct<VkPhysicalDeviceProperties2>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2);
        props.pNext = &id;
        vf.properties2(phys, &props);
        if (props.properties.vendorID != 0x10DE || !id.deviceLUIDValid) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "XeFG requires an NVIDIA Vulkan device with a valid Windows LUID");
        }
        static_assert(sizeof(LUID) == VK_LUID_SIZE);
        LUID luid{};
        std::memcpy(&luid, id.deviceLUID, sizeof(luid));
        ComPtr<IDXGIFactory4> factory;
        hrCheck(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "CreateDXGIFactory1");
        ComPtr<IDXGIAdapter1> adapter;
        hrCheck(factory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&adapter)), "Vulkan LUID not found in DXGI",
                SR_XEFG_ERR_UNSUPPORTED);
        DXGI_ADAPTER_DESC1 desc{};
        hrCheck(adapter->GetDesc1(&desc), "IDXGIAdapter1::GetDesc1");
        if (desc.VendorId != 0x10DE || std::memcmp(&desc.AdapterLuid, &luid, sizeof(luid))) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "Vulkan/DXGI adapter LUID mismatch");
        }
        hrCheck(D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&d3d)), "D3D12CreateDevice",
                SR_XEFG_ERR_UNSUPPORTED);
        vf.memoryProperties(phys, &memoryProperties);
        D3D12_COMMAND_QUEUE_DESC queueDesc{};
        queueDesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
        hrCheck(d3d->CreateCommandQueue(&queueDesc, IID_PPV_ARGS(&copyQueue)), "Create depth copy queue");
        hrCheck(d3d->CreateCommandAllocator(queueDesc.Type, IID_PPV_ARGS(&copyAllocator)), "Create depth copy allocator");
        hrCheck(d3d->CreateCommandList(0, queueDesc.Type, copyAllocator.Get(), nullptr,
                                       IID_PPV_ARGS(&copyList)), "Create depth copy list");
        hrCheck(copyList->Close(), "Close initial depth copy list");
        hrCheck(d3d->CreateFence(0, D3D12_FENCE_FLAG_SHARED, IID_PPV_ARGS(&ready)), "Create shared ready fence");
        hrCheck(d3d->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&consumed)), "Create consumed fence");
        hrCheck(d3d->CreateFence(0, D3D12_FENCE_FLAG_SHARED, IID_PPV_ARGS(&done)), "Create shared done fence");
        hrCheck(d3d->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&converted)), "Create depth copy fence");
        event.value = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!event.value) fail(SR_XEFG_ERR_INTEROP, "CreateEventW failed: %lu", GetLastError());
        abortEvent.value = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!abortEvent.value) fail(SR_XEFG_ERR_INTEROP, "CreateEventW(abort) failed: %lu", GetLastError());
        importFence(ready.Get(), readySem, "Import shared D3D12 ready fence");
        importFence(done.Get(), doneSem, "Import shared D3D12 done fence");
        initDoneWaitCommand();
        runtime.acquire(dir);
        dll.value = LoadLibraryExW(f5File.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
        if (!dll.value) fail(SR_XEFG_ERR_LOAD, "LoadLibraryExW(f5low.dll) failed: %lu", GetLastError());
#define SR_F5(member, name) member = symbol<decltype(member)>(dll.value, #name); \
    if (!member) fail(SR_XEFG_ERR_LOAD, "Missing f5low export: %s", #name)
        SR_F5(create, f5lowFramesCreate); SR_F5(build, f5lowFramesBuildStatus);
        SR_F5(generate, f5lowFramesGenerate); SR_F5(resize, f5lowFramesResize);
        SR_F5(destroy, f5lowFramesDestroy); SR_F5(gpuSm, f5lowFramesGpuSm);
        SR_F5(last, f5lowFramesLastError);
#undef SR_F5
        // v1 create has no dimensions. Bootstrap the build so the host can poll
        // before its first Dispatch. Dispatch applies the actual sizes/flags.
        createContext(1280, 720, 1280, 720, 0);
        if (gpuSm(context) <= 0) fail(SR_XEFG_ERR_UNSUPPORTED, "f5low did not identify an NVIDIA compute capability");
        queue = q;
    }

    const char* f5Error() const noexcept {
        const char* message = last ? last(context) : nullptr;
        return message && *message ? message : "no runtime diagnostic";
    }

    void createContext(uint32_t w, uint32_t h, uint32_t rw, uint32_t rh, uint32_t flags) {
        const F5LowFramesCreateInfo init{F5LOW_FRAMES_API_VERSION, d3d.Get(), w, h,
                                        DXGI_FORMAT_R8G8B8A8_UNORM, maxGenerated, flags, rw, rh};
        const auto r = create(&init, &context);
        if (r != F5LOW_FRAMES_OK && (r != F5LOW_FRAMES_NOT_READY || !context)) {
            fail(f5Status(r), "f5lowFramesCreate: %s", f5Error());
        }
    }

    void makeHandle(ID3D12DeviceChild* object, UniqueHandle& handle) {
        hrCheck(d3d->CreateSharedHandle(object, nullptr, GENERIC_ALL, nullptr, &handle.value), "CreateSharedHandle");
    }

    void allocateImport(HANDLE handle, const VkMemoryRequirements& req,
                        VkImage img, VkBuffer buf, VkDeviceMemory& out) {
        auto properties = vkStruct<VkMemoryWin32HandlePropertiesKHR>(VK_STRUCTURE_TYPE_MEMORY_WIN32_HANDLE_PROPERTIES_KHR);
        vkCheck(vf.GetMemoryWin32HandlePropertiesKHR(dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT,
                                                    handle, &properties), "Get D3D12 resource memory types");
        const uint32_t compatible = properties.memoryTypeBits & req.memoryTypeBits;
        uint32_t type = UINT32_MAX;
        for (uint32_t i = 0; i < memoryProperties.memoryTypeCount; ++i) {
            if (!(compatible & (1u << i))) continue;
            if (type == UINT32_MAX) type = i;
            if (memoryProperties.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) { type = i; break; }
        }
        if (type == UINT32_MAX) fail(SR_XEFG_ERR_INTEROP, "No compatible Vulkan memory type for D3D12 resource");
        auto dedicated = vkStruct<VkMemoryDedicatedAllocateInfo>(VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO);
        dedicated.image = img;
        dedicated.buffer = buf;
        auto win = vkStruct<VkImportMemoryWin32HandleInfoKHR>(VK_STRUCTURE_TYPE_IMPORT_MEMORY_WIN32_HANDLE_INFO_KHR);
        win.pNext = &dedicated;
        win.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT;
        win.handle = handle;
        auto info = vkStruct<VkMemoryAllocateInfo>(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
        info.pNext = &win;
        info.allocationSize = req.size;
        info.memoryTypeIndex = type;
        vkCheck(vf.AllocateMemory(dev, &info, nullptr, &out), "vkAllocateMemory (D3D12_RESOURCE import)");
    }

    D3D12_RESOURCE_DESC textureDesc(uint32_t w, uint32_t h, DXGI_FORMAT format, D3D12_RESOURCE_FLAGS flags) {
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        desc.Width = w; desc.Height = h; desc.DepthOrArraySize = 1; desc.MipLevels = 1;
        desc.Format = format; desc.SampleDesc.Count = 1;
        desc.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN; desc.Flags = flags;
        return desc;
    }

    void committed(const D3D12_RESOURCE_DESC& desc, D3D12_HEAP_FLAGS shared, ComPtr<ID3D12Resource>& dst) {
        D3D12_HEAP_PROPERTIES heap{};
        heap.Type = D3D12_HEAP_TYPE_DEFAULT;
        heap.CreationNodeMask = 1;
        heap.VisibleNodeMask = 1;
        hrCheck(d3d->CreateCommittedResource(&heap, shared, &desc, D3D12_RESOURCE_STATE_COMMON,
                                             nullptr, IID_PPV_ARGS(&dst)), "CreateCommittedResource");
    }

    void makeSharedImage(SharedImage& dst, uint32_t w, uint32_t h, VkFormat fmt, DXGI_FORMAT dxgi, bool output) {
        constexpr VkImageUsageFlags usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        auto extProps = vkStruct<VkExternalImageFormatProperties>(VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES);
        auto props = vkStruct<VkImageFormatProperties2>(VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2);
        props.pNext = &extProps;
        auto extQuery = vkStruct<VkPhysicalDeviceExternalImageFormatInfo>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO);
        extQuery.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT;
        auto query = vkStruct<VkPhysicalDeviceImageFormatInfo2>(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2);
        query.pNext = &extQuery;
        query.format = fmt; query.type = VK_IMAGE_TYPE_2D; query.tiling = VK_IMAGE_TILING_OPTIMAL; query.usage = usage;
        vkCheck(vf.imageFormatProperties2(phys, &query, &props), "Query D3D12 shared image format", SR_XEFG_ERR_UNSUPPORTED);
        if (!(extProps.externalMemoryProperties.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT)) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "VkFormat %d does not support D3D12 resource import", fmt);
        }
        auto flags = D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS;
        if (output) flags |= D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;
        committed(textureDesc(w, h, dxgi, flags), D3D12_HEAP_FLAG_SHARED, dst.d3d);
        auto ext = vkStruct<VkExternalMemoryImageCreateInfo>(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO);
        ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT;
        auto createImage = vkStruct<VkImageCreateInfo>(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO);
        createImage.pNext = &ext;
        createImage.imageType = VK_IMAGE_TYPE_2D; createImage.format = fmt; createImage.extent = {w, h, 1};
        createImage.mipLevels = 1; createImage.arrayLayers = 1; createImage.samples = VK_SAMPLE_COUNT_1_BIT;
        createImage.tiling = VK_IMAGE_TILING_OPTIMAL; createImage.usage = usage;
        vkCheck(vf.CreateImage(dev, &createImage, nullptr, &dst.vk), "Create Vulkan shared image");
        UniqueHandle handle;
        makeHandle(dst.d3d.Get(), handle);
        VkMemoryRequirements req{};
        vf.GetImageMemoryRequirements(dev, dst.vk, &req);
        allocateImport(handle.value, req, dst.vk, VK_NULL_HANDLE, dst.memory);
        handle.reset();
        vkCheck(vf.BindImageMemory(dev, dst.vk, dst.memory, 0), "Bind imported image memory");
    }

    void makeDepthBuffer(SharedBuffer& dst, uint64_t size) {
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        desc.Width = size; desc.Height = 1; desc.DepthOrArraySize = 1; desc.MipLevels = 1;
        desc.SampleDesc.Count = 1; desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        committed(desc, D3D12_HEAP_FLAG_SHARED, dst.d3d);
        auto ext = vkStruct<VkExternalMemoryBufferCreateInfo>(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO);
        ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D12_RESOURCE_BIT;
        auto info = vkStruct<VkBufferCreateInfo>(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO);
        info.pNext = &ext; info.size = size; info.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        vkCheck(vf.CreateBuffer(dev, &info, nullptr, &dst.vk), "Create Vulkan shared depth buffer");
        UniqueHandle handle;
        makeHandle(dst.d3d.Get(), handle);
        VkMemoryRequirements req{};
        vf.GetBufferMemoryRequirements(dev, dst.vk, &req);
        allocateImport(handle.value, req, VK_NULL_HANDLE, dst.vk, dst.memory);
        handle.reset();
        vkCheck(vf.BindBufferMemory(dev, dst.vk, dst.memory, 0), "Bind imported depth-buffer memory");
    }

    void importFence(ID3D12Fence* fence, VkSemaphore& sem, const char* name) {
        UniqueHandle handle;
        makeHandle(fence, handle);
        auto type = vkStruct<VkSemaphoreTypeCreateInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO);
        type.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
        auto semInfo = vkStruct<VkSemaphoreCreateInfo>(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
        semInfo.pNext = &type;
        vkCheck(vf.CreateSemaphore(dev, &semInfo, nullptr, &sem), "vkCreateSemaphore (shared timeline)");
        auto import = vkStruct<VkImportSemaphoreWin32HandleInfoKHR>(VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_WIN32_HANDLE_INFO_KHR);
        import.semaphore = sem;
        import.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_D3D12_FENCE_BIT;
        import.handle = handle.value;
        vkCheck(vf.ImportSemaphoreWin32HandleKHR(dev, &import), name);
    }

    void initDoneWaitCommand() {
        auto pool = vkStruct<VkCommandPoolCreateInfo>(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO);
        pool.queueFamilyIndex = family;
        vkCheck(vf.CreateCommandPool(dev, &pool, nullptr, &doneWaitPool), "Create XeFG done-wait command pool");
        auto allocate = vkStruct<VkCommandBufferAllocateInfo>(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
        allocate.commandPool = doneWaitPool;
        allocate.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        allocate.commandBufferCount = 1;
        vkCheck(vf.AllocateCommandBuffers(dev, &allocate, &doneWaitCmd), "Allocate XeFG done-wait command buffer");
        auto begin = vkStruct<VkCommandBufferBeginInfo>(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
        begin.flags = VK_COMMAND_BUFFER_USAGE_SIMULTANEOUS_USE_BIT;
        vkCheck(vf.BeginCommandBuffer(doneWaitCmd, &begin), "Begin XeFG done-wait command buffer");
        // Chain the timeline wait to the external ownership acquires in the caller's next submit.
        vf.CmdPipelineBarrier(doneWaitCmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 0, nullptr, 0, nullptr);
        vkCheck(vf.EndCommandBuffer(doneWaitCmd), "End XeFG done-wait command buffer");
    }

    enum class FenceStatus { complete, timeout, removed };

    bool d3dRemoved() const noexcept {
        return d3d && d3d->GetDeviceRemovedReason() != S_OK;
    }

    FenceStatus pollFence(ID3D12Fence* fence, uint64_t value, DWORD timeoutMs = kTimeout) const noexcept {
        if (!value || !fence) return FenceStatus::complete;
        const auto start = GetTickCount64();
        for (;;) {
            const auto completed = fence->GetCompletedValue();
            if (completed == UINT64_MAX) return FenceStatus::removed;
            if (completed >= value) return FenceStatus::complete;
            if (d3dRemoved()) return FenceStatus::removed;
            if (GetTickCount64() - start >= timeoutMs) return FenceStatus::timeout;
            Sleep(1);
        }
    }

    HRESULT fenceCopyQueue() noexcept {
        const auto hr = copyQueue->Signal(converted.Get(), copyValue + 1);
        if (SUCCEEDED(hr)) {
            ++copyValue;
            copyNeedsFence = false;
        }
        return hr;
    }

    HRESULT submitCopyList() noexcept {
        ID3D12CommandList* lists[] = {copyList.Get()};
        copyNeedsFence = true;
        copyQueue->ExecuteCommandLists(1, lists);
        return fenceCopyQueue();
    }

    FenceStatus pollCopyFence(DWORD timeoutMs = kTimeout) noexcept {
        if (copyNeedsFence && FAILED(fenceCopyQueue())) {
            if (d3dRemoved()) return FenceStatus::removed;
            Sleep(1);
            return FenceStatus::timeout;
        }
        return pollFence(converted.Get(), copyValue, timeoutMs);
    }

    void clearGpuWait() noexcept {
        lastGpuWaitSlot = -1;
        lastGpuWaitReadyValue = lastGpuWaitDoneValue = 0;
        recoveryCopySubmitted = false;
    }

    bool recordFallbackCopy(ID3D12Resource* source) noexcept {
        if (FAILED(copyAllocator->Reset()) || FAILED(copyList->Reset(copyAllocator.Get(), nullptr))) return false;
        for (uint32_t i = 0; i < maxGenerated; ++i) {
            auto* target = outputs[i].d3d.Get();
            if (!target) continue;
            D3D12_RESOURCE_BARRIER barriers[2]{};
            barriers[0].Transition = {source, D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                                     D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE};
            barriers[1].Transition = {target, D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                                     D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST};
            copyList->ResourceBarrier(2, barriers);
            copyList->CopyResource(target, source);
            for (auto& b : barriers) std::swap(b.Transition.StateBefore, b.Transition.StateAfter);
            copyList->ResourceBarrier(2, barriers);
        }
        return SUCCEEDED(copyList->Close());
    }

    const char* recoverStalledDone(DWORD copyTimeoutMs = kTimeout) noexcept {
        failed = true;
        if (d3dRemoved()) return "D3D12 device removed; deferred to Vulkan device-loss handling";
        const uint64_t target = lastGpuWaitDoneValue;
        if (!target || done->GetCompletedValue() >= target) return "f5low fence already completed";

        // Destroy is synchronous. Only the producer-stopped fault has a host
        // time bound; a genuine D3D12 hang requires driver recovery/TDR.
        if (context && destroy) {
            destroy(context);
            context = nullptr;
        }

        if (d3dRemoved()) return "D3D12 device removed during f5low teardown";
        // A late genuine signal lets Vulkan start reading. Recheck after the
        // producer is gone so we cannot overwrite output Vulkan now owns.
        if (done->GetCompletedValue() >= target) return "f5low completed during teardown";
        const auto readyCompleted = ready->GetCompletedValue();
        if (!recoveryCopySubmitted && lastGpuWaitSlot >= 0 && copyQueue &&
            readyCompleted != UINT64_MAX && readyCompleted >= lastGpuWaitReadyValue &&
            pollCopyFence(copyTimeoutMs) == FenceStatus::complete && !d3dRemoved()) {
            auto* source = slots[static_cast<size_t>(lastGpuWaitSlot)].color.d3d.Get();
            if (source && recordFallbackCopy(source)) {
                recoveryCopySubmitted = true;
                submitCopyList();
            }
        }
        if (recoveryCopySubmitted && pollCopyFence(copyTimeoutMs) != FenceStatus::complete) {
            return "fallback D3D12 copy did not retire; Vulkan wait intentionally not signalled";
        }
        if (d3dRemoved()) return "D3D12 device removed before recovery signal";
        if (FAILED(done->Signal(target))) return "failed to signal recovered D3D12 done fence";
        const bool copied = recoveryCopySubmitted;
        clearGpuWait();
        return copied ? "recovered stalled done fence with source-frame copy"
                      : "recovered stalled done fence without a fallback copy";
    }

    void requestShutdown() noexcept {
        shutdownRequested.store(true, std::memory_order_release);
        if (abortEvent.value) SetEvent(abortEvent.value);
    }

    int32_t recoverPendingDone(uint32_t timeoutMs) noexcept {
        if (!doneValue || !done) return SR_XEFG_OK;
        const DWORD totalBudget = timeoutMs ? static_cast<DWORD>(timeoutMs) : kTimeout;
        const DWORD pollLimit = shutdownRequested.load(std::memory_order_acquire)
            ? (totalBudget < kShutdownGraceMs ? totalBudget : kShutdownGraceMs)
            : totalBudget;
        const auto start = GetTickCount64();
        const auto status = pollFence(done.Get(), doneValue, pollLimit);
        if (status == FenceStatus::complete) {
            clearGpuWait();
            return SR_XEFG_OK;
        }
        if (status == FenceStatus::removed) {
            failed = true;
            copyError(error, sizeof(error), "Pending f5low done wait: D3D12 device removed");
            return SR_XEFG_ERR_DEVICE;
        }
        const auto elapsed = GetTickCount64() - start;
        const DWORD copyBudget = elapsed < totalBudget ? static_cast<DWORD>(totalBudget - elapsed) : 100u;
        const DWORD effectiveCopyBudget = copyBudget < 100u ? 100u : copyBudget;
        if (lastGpuWaitDoneValue == doneValue) {
            const char* recovery = recoverStalledDone(effectiveCopyBudget);
            std::snprintf(error, sizeof(error), "Pending f5low done timed out after %lu ms: %s", pollLimit, recovery);
        } else {
            failed = true;
            std::snprintf(error, sizeof(error), "Pending f5low done timed out after %lu ms", pollLimit);
        }
        return SR_XEFG_ERR_DEVICE;
    }

    void wait(ID3D12Fence* fence, uint64_t value, const char* name) {
        if (!value) return;
        const auto completed = fence->GetCompletedValue();
        if (completed == UINT64_MAX) fail(SR_XEFG_ERR_DEVICE, "%s: D3D12 device removed", name);
        if (completed >= value) return;
        // A timeout or shutdown abort leaves a fence notification registered. Never reuse
        // that event for a different wait: this engine is failed after such an interruption.
        // The engine's event stays alive through queue/context teardown.
        ResetEvent(event.value);
        hrCheck(fence->SetEventOnCompletion(value, event.value), name, SR_XEFG_ERR_DEVICE);
        HANDLE handles[2] = {event.value, abortEvent.value};
        const DWORD handleCount = abortEvent.value ? 2u : 1u;
        DWORD r = WaitForMultipleObjects(handleCount, handles, FALSE, kTimeout);
        if (r == WAIT_OBJECT_0 + 1) {
            const auto status = pollFence(fence, value, kShutdownGraceMs);
            if (status == FenceStatus::complete) return;
            if (fence == done.Get() && value == lastGpuWaitDoneValue) {
                const char* recovery = recoverStalledDone(kShutdownGraceMs);
                fail(SR_XEFG_ERR_DEVICE, "%s aborted during shutdown: %s", name, recovery);
            }
            fail(SR_XEFG_ERR_DEVICE, "%s aborted during shutdown", name);
        }
        if (r == WAIT_TIMEOUT && fence == done.Get() && value == lastGpuWaitDoneValue) {
            const char* recovery = recoverStalledDone();
            fail(SR_XEFG_ERR_DEVICE, "%s timed out after %lu ms: %s", name, kTimeout, recovery);
        }
        if (r != WAIT_OBJECT_0 || fence->GetCompletedValue() < value ||
            fence->GetCompletedValue() == UINT64_MAX) {
            fail(SR_XEFG_ERR_DEVICE, "%s did not complete within %lu ms (wait=%lu)", name, kTimeout, r);
        }
    }

    void waitForDone(const char* name) {
        wait(done.Get(), doneValue, name);
        clearGpuWait();
    }

    void signalReady() {
        ++readyValue;
        auto timeline = vkStruct<VkTimelineSemaphoreSubmitInfo>(VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO);
        timeline.signalSemaphoreValueCount = 1;
        timeline.pSignalSemaphoreValues = &readyValue;
        auto submit = vkStruct<VkSubmitInfo>(VK_STRUCTURE_TYPE_SUBMIT_INFO);
        submit.pNext = &timeline;
        submit.signalSemaphoreCount = 1;
        submit.pSignalSemaphores = &readySem;
        vkCheck(vf.QueueSubmit(queue, 1, &submit, VK_NULL_HANDLE), "Signal shared ready fence", SR_XEFG_ERR_DEVICE);
    }

    void waitDoneOnGpu(uint64_t value) {
        auto timeline = vkStruct<VkTimelineSemaphoreSubmitInfo>(VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO);
        timeline.waitSemaphoreValueCount = 1;
        timeline.pWaitSemaphoreValues = &value;
        const VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        auto submit = vkStruct<VkSubmitInfo>(VK_STRUCTURE_TYPE_SUBMIT_INFO);
        submit.pNext = &timeline;
        submit.waitSemaphoreCount = 1;
        submit.pWaitSemaphores = &doneSem;
        submit.pWaitDstStageMask = &stage;
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &doneWaitCmd;
        vkCheck(vf.QueueSubmit(queue, 1, &submit, VK_NULL_HANDLE), "Wait for shared f5low done fence", SR_XEFG_ERR_DEVICE);
    }

    void drainPipeline() {
        if (previous >= 0 || config.width) {
            // The prior done wait can hold the new ready signal behind it.
            waitForDone("Drain f5low work");
            signalReady();
            wait(ready.Get(), readyValue, "Drain Vulkan before pipeline reset");
            wait(converted.Get(), copyValue, "Drain D3D12 depth queue");
        }
    }

    void configure(const Configuration& next, const DepthFormat& depth) {
        drainPipeline();
        previous = -1;
        seeded = false;
        if (!context) {
            createContext(next.width, next.height, next.motionWidth, next.motionHeight, next.flags);
        } else if (!config.width && next.width == 1280 && next.height == 720 &&
                   next.motionWidth == 1280 && next.motionHeight == 720 && next.flags == 0) {
            // Bootstrapped context already matches initial size and flags.
        } else {
            auto r = resize(context, next.width, next.height, DXGI_FORMAT_R8G8B8A8_UNORM, next.flags);
            if (r != F5LOW_FRAMES_OK && r != F5LOW_FRAMES_NOT_READY) {
                fail(f5Status(r), "f5lowFramesResize: %s", f5Error());
            }
        }
        releaseTextures();
        if (depth.unpack24) prepareDepthUnpack();
        for (auto& s : slots) {
            makeSharedImage(s.color, next.width, next.height, kColor, DXGI_FORMAT_R8G8B8A8_UNORM, false);
            makeSharedImage(s.hudless, next.width, next.height, kColor, DXGI_FORMAT_R8G8B8A8_UNORM, false);
            makeSharedImage(s.motion, next.motionWidth, next.motionHeight, kMotion, DXGI_FORMAT_R16G16_FLOAT, false);
            if (depth.aspect == VK_IMAGE_ASPECT_COLOR_BIT) {
                makeSharedImage(s.depth, next.depthWidth, next.depthHeight, depth.vkColor, depth.dxgi, false);
            } else {
                makeDepthBuffer(s.linearDepth, uint64_t(rowPitch(next.depthWidth, depth.bytes)) * next.depthHeight);
                committed(textureDesc(next.depthWidth, next.depthHeight, depth.dxgi,
                                      depth.unpack24 ? D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS : D3D12_RESOURCE_FLAG_NONE),
                          D3D12_HEAP_FLAG_NONE, s.convertedDepth);
                if (depth.unpack24) {
                    auto descriptor = unpackUavs->GetCPUDescriptorHandleForHeapStart();
                    descriptor.ptr += static_cast<SIZE_T>(&s - slots.data()) * unpackStride;
                    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                    uav.Format = DXGI_FORMAT_R32_FLOAT;
                    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
                    d3d->CreateUnorderedAccessView(s.convertedDepth.Get(), nullptr, &uav, descriptor);
                }
            }
        }
        for (uint32_t i = 0; i < maxGenerated; ++i) {
            makeSharedImage(outputs[i], next.width, next.height, kColor, DXGI_FORMAT_R8G8B8A8_UNORM, true);
        }
        config = next;
    }

    void prepareDepthUnpack() {
        if (unpackPipeline) return;
        constexpr char shader[] = R"hlsl(
ByteAddressBuffer packedDepth : register(t0);
RWTexture2D<float> depthOut : register(u0);
cbuffer Params : register(b0) { uint width; uint height; uint rowBytes; };
[numthreads(8, 8, 1)] void main(uint3 id : SV_DispatchThreadID) {
    if (id.x < width && id.y < height) {
        uint raw = packedDepth.Load(id.y * rowBytes + id.x * 4);
        depthOut[id.xy] = float(raw & 0x00ffffffu) * (1.0 / 16777215.0);
    }
}
)hlsl";
        UniqueModule compiler;
        compiler.value = LoadLibraryExW(L"d3dcompiler_47.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!compiler.value) fail(SR_XEFG_ERR_UNSUPPORTED, "D24 conversion requires system d3dcompiler_47.dll");
        auto compile = symbol<decltype(&D3DCompile)>(compiler.value, "D3DCompile");
        if (!compile) fail(SR_XEFG_ERR_UNSUPPORTED, "The system D3D compiler has no D3DCompile export");
        ComPtr<ID3DBlob> code, errors, sig;
        HRESULT result = compile(shader, sizeof(shader) - 1, "sr-xefg-d24", nullptr, nullptr, "main", "cs_5_0",
                                 D3DCOMPILE_ENABLE_STRICTNESS | D3DCOMPILE_OPTIMIZATION_LEVEL3,
                                 0, &code, &errors);
        if (FAILED(result)) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "D24 GPU unpack compilation: %s",
                 errors ? static_cast<const char*>(errors->GetBufferPointer()) : "no compiler diagnostic");
        }
        D3D12_DESCRIPTOR_RANGE range{D3D12_DESCRIPTOR_RANGE_TYPE_UAV, 1, 0, 0, 0};
        D3D12_ROOT_PARAMETER params[3]{};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_SRV;
        params[0].Descriptor = {0, 0};
        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[1].DescriptorTable = {1, &range};
        params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[2].Constants = {0, 0, 3};
        const D3D12_ROOT_SIGNATURE_DESC signature{3, params, 0, nullptr, D3D12_ROOT_SIGNATURE_FLAG_NONE};
        hrCheck(D3D12SerializeRootSignature(&signature, D3D_ROOT_SIGNATURE_VERSION_1,
                                           &sig, nullptr), "Serialize D24 unpack root signature");
        hrCheck(d3d->CreateRootSignature(0, sig->GetBufferPointer(), sig->GetBufferSize(),
                                        IID_PPV_ARGS(&unpackRoot)), "Create D24 unpack root signature");
        D3D12_COMPUTE_PIPELINE_STATE_DESC pipeline{};
        pipeline.pRootSignature = unpackRoot.Get();
        pipeline.CS = {code->GetBufferPointer(), code->GetBufferSize()};
        hrCheck(d3d->CreateComputePipelineState(&pipeline, IID_PPV_ARGS(&unpackPipeline)), "Create D24 unpack pipeline");
        D3D12_DESCRIPTOR_HEAP_DESC heap{};
        heap.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
        heap.NumDescriptors = static_cast<UINT>(slots.size());
        heap.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
        hrCheck(d3d->CreateDescriptorHeap(&heap, IID_PPV_ARGS(&unpackUavs)), "Create D24 unpack descriptors");
        unpackStride = d3d->GetDescriptorHandleIncrementSize(heap.Type);
    }

    void recordDepthUnpack(Slot& s) {
        D3D12_RESOURCE_BARRIER b[2]{};
        b[0].Transition = {s.linearDepth.d3d.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                           D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE};
        b[1].Transition = {s.convertedDepth.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                           D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_UNORDERED_ACCESS};
        copyList->ResourceBarrier(2, b);
        ID3D12DescriptorHeap* heaps[]{unpackUavs.Get()};
        copyList->SetDescriptorHeaps(1, heaps);
        copyList->SetPipelineState(unpackPipeline.Get());
        copyList->SetComputeRootSignature(unpackRoot.Get());
        copyList->SetComputeRootShaderResourceView(0, s.linearDepth.d3d->GetGPUVirtualAddress());
        auto uav = unpackUavs->GetGPUDescriptorHandleForHeapStart();
        uav.ptr += static_cast<UINT64>(&s - slots.data()) * unpackStride;
        copyList->SetComputeRootDescriptorTable(1, uav);
        const uint32_t constants[]{config.depthWidth, config.depthHeight, rowPitch(config.depthWidth, 4)};
        copyList->SetComputeRoot32BitConstants(2, 3, constants, 0);
        copyList->Dispatch((config.depthWidth + 7) / 8, (config.depthHeight + 7) / 8, 1);
        for (auto& barrier : b) std::swap(barrier.Transition.StateBefore, barrier.Transition.StateAfter);
        copyList->ResourceBarrier(2, b);
    }

    void depthCopy(Slot& s, const DepthFormat& fmt) {
        if (!s.linearDepth.vk) return;
        wait(converted.Get(), copyValue, "Reuse D3D12 depth-copy allocator");
        hrCheck(copyAllocator->Reset(), "Reset depth copy allocator", SR_XEFG_ERR_DEVICE);
        hrCheck(copyList->Reset(copyAllocator.Get(), nullptr), "Reset depth copy list", SR_XEFG_ERR_DEVICE);
        if (fmt.unpack24) {
            recordDepthUnpack(s);
        } else {
            D3D12_RESOURCE_BARRIER b[2]{};
            b[0].Transition = {s.linearDepth.d3d.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                               D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE};
            b[1].Transition = {s.convertedDepth.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                               D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST};
            copyList->ResourceBarrier(2, b);
            D3D12_TEXTURE_COPY_LOCATION src{};
            src.pResource = s.linearDepth.d3d.Get(); src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
            src.PlacedFootprint.Footprint = {fmt.dxgi, config.depthWidth, config.depthHeight, 1,
                                       rowPitch(config.depthWidth, fmt.bytes)};
            D3D12_TEXTURE_COPY_LOCATION dst{};
            dst.pResource = s.convertedDepth.Get(); dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            copyList->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
            for (auto& barrier : b) std::swap(barrier.Transition.StateBefore, barrier.Transition.StateAfter);
            copyList->ResourceBarrier(2, b);
        }
        hrCheck(copyList->Close(), "Close depth copy list", SR_XEFG_ERR_DEVICE);
        hrCheck(copyQueue->Wait(ready.Get(), readyValue), "Depth queue wait for Vulkan", SR_XEFG_ERR_DEVICE);
        hrCheck(submitCopyList(), "Signal converted depth", SR_XEFG_ERR_DEVICE);
    }

    void imageBarrier(VkCommandBuffer cmd, VkImage img, VkImageAspectFlags aspect, VkImageLayout old,
                      VkImageLayout next, VkAccessFlags src, VkAccessFlags dst,
                      uint32_t srcQueue = VK_QUEUE_FAMILY_IGNORED, uint32_t dstQueue = VK_QUEUE_FAMILY_IGNORED) {
        auto b = vkStruct<VkImageMemoryBarrier>(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        b.srcAccessMask = src;
        b.dstAccessMask = dst;
        b.oldLayout = old;
        b.newLayout = next;
        b.srcQueueFamilyIndex = srcQueue;
        b.dstQueueFamilyIndex = dstQueue;
        b.image = img;
        b.subresourceRange = {aspect, 0, 1, 0, 1};
        vf.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 0, nullptr, 1, &b);
    }
    void bufferBarrier(VkCommandBuffer cmd, VkBuffer buf, bool acquire) {
        auto b = vkStruct<VkBufferMemoryBarrier>(VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER);
        b.srcAccessMask = acquire ? 0u : VK_ACCESS_TRANSFER_WRITE_BIT;
        b.dstAccessMask = acquire ? VK_ACCESS_TRANSFER_WRITE_BIT : 0u;
        b.srcQueueFamilyIndex = acquire ? kExternal : family;
        b.dstQueueFamilyIndex = acquire ? family : kExternal;
        b.buffer = buf;
        b.size = VK_WHOLE_SIZE;
        vf.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 1, &b, 0, nullptr);
    }

    void transfer(VkCommandBuffer cmd, VkImage src, VkImage dst, uint32_t sw, uint32_t sh,
                  uint32_t dw, uint32_t dh, VkFormat sf, VkFormat df, bool flipY = false) {
        constexpr VkImageSubresourceLayers layers{VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        if (!flipY && sf == df && sw == dw && sh == dh) {
            const VkImageCopy region{layers, {}, layers, {}, {sw, sh, 1}};
            vf.CmdCopyImage(cmd, src, kSrc, dst, kDst, 1, &region);
        } else {
            VkImageBlit region{};
            region.srcSubresource = layers; region.dstSubresource = layers;
            if (flipY) {
                region.srcOffsets[0] = {0, static_cast<int32_t>(sh), 0};
                region.srcOffsets[1] = {static_cast<int32_t>(sw), 0, 1};
            } else {
                region.srcOffsets[1] = {static_cast<int32_t>(sw), static_cast<int32_t>(sh), 1};
            }
            region.dstOffsets[1] = {static_cast<int32_t>(dw), static_cast<int32_t>(dh), 1};
            vf.CmdBlitImage(cmd, src, kSrc, dst, kDst, 1, &region, VK_FILTER_NEAREST);
        }
    }

    void inputImage(VkCommandBuffer cmd, uint64_t image, int layout, int fmt, uint32_t w, uint32_t h,
                    SharedImage& dst, VkFormat df, uint32_t dw, uint32_t dh, bool flipY = false) {
        const auto src = vkHandle<VkImage>(image);
        constexpr auto color = VK_IMAGE_ASPECT_COLOR_BIT;
        const auto callerLayout = static_cast<VkImageLayout>(layout);
        imageBarrier(cmd, src, color, callerLayout, kSrc, kAllAccess, VK_ACCESS_TRANSFER_READ_BIT);
        if (dst.initialized) {
            imageBarrier(cmd, dst.vk, color, kShared, kDst, 0, VK_ACCESS_TRANSFER_WRITE_BIT, kExternal, family);
        } else {
            imageBarrier(cmd, dst.vk, color, VK_IMAGE_LAYOUT_UNDEFINED, kDst, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            dst.initialized = true;
        }
        transfer(cmd, src, dst.vk, w, h, dw, dh, static_cast<VkFormat>(fmt), df, flipY);
        imageBarrier(cmd, dst.vk, color, kDst, kShared, VK_ACCESS_TRANSFER_WRITE_BIT, 0, family, kExternal);
        imageBarrier(cmd, src, color, kSrc, callerLayout, VK_ACCESS_TRANSFER_READ_BIT, kAllAccess);
    }

    void recordInput(const SrXeFgDispatchParams& p, Slot& s, const DepthFormat& depth) {
        const auto cmd = vkHandle<VkCommandBuffer>(p.cmdBuffers[0]);
        inputImage(cmd, p.finalColorImage, p.finalColorLayout, p.finalColorVkFormat,
                   p.finalColorWidth, p.finalColorHeight, s.color, kColor, config.width, config.height);
        if (p.hudlessImage) {
            inputImage(cmd, p.hudlessImage, p.hudlessLayout, p.hudlessVkFormat,
                       p.hudlessWidth, p.hudlessHeight, s.hudless, kColor, config.width, config.height);
        }
        inputImage(cmd, p.motionImage, p.motionLayout, p.motionVkFormat,
                   p.motionWidth, p.motionHeight, s.motion, kMotion, config.motionWidth, config.motionHeight,
                   p.flipMotionY != 0u);
        if (depth.aspect == VK_IMAGE_ASPECT_COLOR_BIT) {
            inputImage(cmd, p.depthImage, p.depthLayout, p.depthVkFormat, p.depthWidth, p.depthHeight,
                       s.depth, depth.vkColor, config.depthWidth, config.depthHeight, p.flipDepthY != 0u);
        } else {
            const auto src = vkHandle<VkImage>(p.depthImage);
            const auto callerLayout = static_cast<VkImageLayout>(p.depthLayout);
            const bool combined = p.depthVkFormat == VK_FORMAT_D32_SFLOAT_S8_UINT ||
                                  p.depthVkFormat == VK_FORMAT_D24_UNORM_S8_UINT;
            const bool separateDepth = callerLayout == VK_IMAGE_LAYOUT_DEPTH_ATTACHMENT_OPTIMAL ||
                                       callerLayout == VK_IMAGE_LAYOUT_DEPTH_READ_ONLY_OPTIMAL;
            const VkImageAspectFlags transitionAspect = combined && !separateDepth
                ? VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT : depth.aspect;
            imageBarrier(cmd, src, transitionAspect, callerLayout, kSrc, kAllAccess, VK_ACCESS_TRANSFER_READ_BIT);
            if (s.linearDepth.initialized) bufferBarrier(cmd, s.linearDepth.vk, true);
            VkBufferImageCopy region{};
            region.bufferRowLength = rowPitch(p.depthWidth, depth.bytes) / depth.bytes;
            region.imageSubresource = {depth.aspect, 0, 0, 1};
            region.imageExtent = {p.depthWidth, p.depthHeight, 1};
            vf.CmdCopyImageToBuffer(cmd, src, kSrc, s.linearDepth.vk, 1, &region);
            bufferBarrier(cmd, s.linearDepth.vk, false);
            s.linearDepth.initialized = true;
            imageBarrier(cmd, src, transitionAspect, kSrc, callerLayout, VK_ACCESS_TRANSFER_READ_BIT, kAllAccess);
        }
        s.meta = {};
        s.meta.color = s.color.d3d.Get();
        s.meta.hudless = p.hudlessImage ? s.hudless.d3d.Get() : nullptr;
        s.meta.motion = s.motion.d3d.Get();
        s.meta.depth = s.convertedDepth ? s.convertedDepth.Get() : s.depth.d3d.Get();
        s.meta.motionWidth = p.motionWidth; s.meta.motionHeight = p.motionHeight;
        s.meta.depthWidth = p.depthWidth; s.meta.depthHeight = p.depthHeight;
        s.meta.motionScale[0] = p.motionScaleX;
        s.meta.motionScale[1] = p.flipMotionY ? -p.motionScaleY : p.motionScaleY;
        s.meta.jitter[0] = p.jitterX;
        s.meta.jitter[1] = p.flipMotionY ? -p.jitterY : p.jitterY;
        s.meta.cameraNear = p.cameraNear; s.meta.cameraFar = p.cameraFar; s.meta.cameraFovY = p.cameraFovY;
        s.meta.depthInverted = p.depthInverted; s.meta.motionJittered = p.motionJittered; s.meta.frameId = p.frameId;
    }

    void recordOutput(VkCommandBuffer cmd, const SharedImage& src, uint64_t dest, int layout, int format) {
        constexpr auto color = VK_IMAGE_ASPECT_COLOR_BIT;
        const auto dst = vkHandle<VkImage>(dest);
        const auto old = static_cast<VkImageLayout>(layout);
        imageBarrier(cmd, src.vk, color, kShared, kSrc, 0, VK_ACCESS_TRANSFER_READ_BIT, kExternal, family);
        imageBarrier(cmd, dst, color, old, kDst, old == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kAllAccess,
                     VK_ACCESS_TRANSFER_WRITE_BIT);
        transfer(cmd, src.vk, dst, config.width, config.height, config.width, config.height,
                 kColor, static_cast<VkFormat>(format));
        imageBarrier(cmd, dst, color, kDst, kSrc, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        imageBarrier(cmd, src.vk, color, kSrc, kShared, VK_ACCESS_TRANSFER_READ_BIT, 0, family, kExternal);
    }

    void validateBlit(int sf, int df, uint32_t w, uint32_t h, uint32_t dw, uint32_t dh, bool flipY = false) {
        if (!flipY && sf == df && w == dw && h == dh) return;
        VkFormatProperties src{}, dst{};
        vf.formatProperties(phys, static_cast<VkFormat>(sf), &src);
        vf.formatProperties(phys, static_cast<VkFormat>(df), &dst);
        if (!(src.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT) ||
            !(dst.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_DST_BIT)) {
            fail(SR_XEFG_ERR_UNSUPPORTED, "Vulkan format conversion %d -> %d does not support blit", sf, df);
        }
    }

    DepthFormat validate(const SrXeFgDispatchParams& p) {
        const auto extent = [](uint32_t w, uint32_t h) { return w > 0 && h > 0 && w <= 16384 && h <= 16384; };
        if (!p.cmdBuffers || !p.genOutImages || !p.genOutLayouts || p.requestedGenerated < 1 ||
            p.requestedGenerated > maxGenerated || !p.finalColorImage || !p.motionImage || !p.depthImage ||
            !extent(p.outputWidth, p.outputHeight) || !extent(p.finalColorWidth, p.finalColorHeight) ||
            !extent(p.depthWidth, p.depthHeight) || !extent(p.motionWidth, p.motionHeight) ||
            p.motionWidth > p.outputWidth || p.motionHeight > p.outputHeight ||
            p.depthWidth > p.outputWidth || p.depthHeight > p.outputHeight ||
            p.finalColorLayout == VK_IMAGE_LAYOUT_UNDEFINED || p.motionLayout == VK_IMAGE_LAYOUT_UNDEFINED ||
            p.depthLayout == VK_IMAGE_LAYOUT_UNDEFINED || p.depthInverted > 1 || p.motionJittered > 1 ||
            p.flipDepthY > 1 || p.flipMotionY > 1 ||
            (p.hudlessImage && (!extent(p.hudlessWidth, p.hudlessHeight) || p.hudlessLayout == VK_IMAGE_LAYOUT_UNDEFINED))) {
            fail(SR_XEFG_ERR_ARGUMENT, "Invalid dispatch image, extent, layout, flags or output count");
        }
        for (uint32_t i = 0; i < p.requestedGenerated; ++i) {
            if (!p.cmdBuffers[i] || !p.genOutImages[i]) fail(SR_XEFG_ERR_ARGUMENT, "Null command buffer/output at index %u", i);
        }
        for (float f : {p.cameraNear, p.cameraFar, p.cameraFovY, p.jitterX, p.jitterY, p.motionScaleX, p.motionScaleY}) {
            if (!std::isfinite(f)) fail(SR_XEFG_ERR_ARGUMENT, "Non-finite camera or motion constants");
        }
        validateBlit(p.finalColorVkFormat, kColor, p.finalColorWidth, p.finalColorHeight, p.outputWidth, p.outputHeight);
        if (p.hudlessImage) validateBlit(p.hudlessVkFormat, kColor, p.hudlessWidth, p.hudlessHeight, p.outputWidth, p.outputHeight);
        validateBlit(p.motionVkFormat, kMotion, p.motionWidth, p.motionHeight, p.motionWidth, p.motionHeight, p.flipMotionY != 0u);
        validateBlit(kColor, p.outputVkFormat, p.outputWidth, p.outputHeight, p.outputWidth, p.outputHeight);
        const auto depthFmt = depthInfo(static_cast<VkFormat>(p.depthVkFormat));
        if (p.flipDepthY) {
            if (depthFmt.aspect != VK_IMAGE_ASPECT_COLOR_BIT) {
                fail(SR_XEFG_ERR_UNSUPPORTED, "Vertical flip is only supported for color-aspect depth formats (R32F)");
            }
            validateBlit(p.depthVkFormat, depthFmt.vkColor, p.depthWidth, p.depthHeight, p.depthWidth, p.depthHeight, true);
        }
        return depthFmt;
    }

    int dispatch(const SrXeFgDispatchParams& p, SrXeFgDispatchOut& out) {
        const auto fmt = validate(p);
        const uint32_t flags = (p.depthInverted ? F5LOW_FRAMES_FLAG_DEPTH_INVERTED : 0u)
            | (p.motionJittered ? F5LOW_FRAMES_FLAG_MOTION_JITTERED : 0u);
        const Configuration next{p.outputWidth, p.outputHeight, p.motionWidth, p.motionHeight,
                                 p.depthWidth, p.depthHeight, flags, static_cast<VkFormat>(p.depthVkFormat)};
        const bool pendingReset = resetPending.exchange(false, std::memory_order_acq_rel);
        const bool configChanged = config.width && !(config == next);
        const bool reconfig = !config.width || configChanged;
        const bool reset = pendingReset || p.resetHistory || configChanged;
        if (reconfig) {
            configure(next, fmt);
        } else if (reset) {
            drainPipeline();
            // A pre-submit abort may have marked slots initialized for an unsubmitted
            // command buffer; reset initialization flags after draining so subsequent
            // input writes re-transition cleanly from UNDEFINED without stale acquires.
            for (auto& s : slots) {
                s.color.initialized = false;
                s.hudless.initialized = false;
                s.motion.initialized = false;
                s.depth.initialized = false;
                s.linearDepth.initialized = false;
                s.consumed = 0;
            }
            previous = -1;
            seeded = false;
        }
        if (previous < 0) {
            recordInput(p, slots[0], fmt);
            previous = 0;
            out.historyDisposition = reset ? SR_XEFG_HISTORY_RESET : SR_XEFG_HISTORY_SEEDED;
            return SR_XEFG_OK;
        }

        const int current = 1 - previous;
        auto& old = slots[previous];
        auto& nextSlot = slots[current];
        // Reclaim f5low's previous command lists before asking it to record again.
        // This waits for D3D12 generation, not for the caller's Vulkan output copy.
        waitForDone("Previous f5low generation");
        wait(consumed.Get(), nextSlot.consumed, "Reuse input slot");
        // The caller submitted last frame on this queue. Ready cannot signal until its
        // output reads/releases are finished, even if its Vulkan fence hasn't fired yet.
        signalReady();
        depthCopy(old, fmt);
        auto input = old.meta;
        input.reset = seeded ? 0u : 1u;
        input.readyFence = old.linearDepth.vk ? converted.Get() : ready.Get();
        input.readyValue = old.linearDepth.vk ? copyValue : readyValue;
        input.consumedFence = consumed.Get();
        input.consumedValue = ++consumedValue;
        old.consumed = consumedValue;
        F5LowFramesOutput result{};
        result.count = seeded ? p.requestedGenerated : 0;
        for (uint32_t i = 0; i < result.count; ++i) result.targets[i] = outputs[i].d3d.Get();
        result.doneFence = done.Get();
        result.doneValue = ++doneValue;
        const auto r = generate(context, &input, &result);
        out.f5lowResult = r;
        if (r != F5LOW_FRAMES_OK && r != F5LOW_FRAMES_NOT_READY) {
            // All pointers are valid here, so even a f5low argument error signals done.
            wait(done.Get(), doneValue, "Failed f5low generation");
            fail(f5Status(r), "f5lowFramesGenerate: %s", f5Error());
        }
        if (result.generated > result.count) fail(SR_XEFG_ERR_INTERNAL, "f5low returned too many outputs");
        seeded = r == F5LOW_FRAMES_OK;
        if (seeded && (result.generated || p.realOutImage)) {
            // The seed-only real output also reads an input still used by f5low.
            waitDoneOnGpu(doneValue);
            lastGpuWaitSlot = previous;
            lastGpuWaitReadyValue = readyValue;
            lastGpuWaitDoneValue = doneValue;
        }
        recordInput(p, nextSlot, fmt);
        if (r == F5LOW_FRAMES_OK && result.generated) {
            for (uint32_t i = 0; i < result.generated; ++i) {
                recordOutput(vkHandle<VkCommandBuffer>(p.cmdBuffers[i]), outputs[i],
                             p.genOutImages[i], p.genOutLayouts[i], p.outputVkFormat);
            }
            if (p.realOutImage) {
                recordOutput(vkHandle<VkCommandBuffer>(p.cmdBuffers[result.generated - 1]), old.color,
                             p.realOutImage, p.realOutLayout, p.outputVkFormat);
                out.usedRealOutput = 1;
            }
            out.actualGenerated = static_cast<int32_t>(result.generated);
            out.historyDisposition = SR_XEFG_HISTORY_UNCHANGED;
        } else if (r == F5LOW_FRAMES_OK && seeded && p.realOutImage) {
            // Frame 1 seeds f5low with Frame 0 while capturing Frame 1; present Frame 0
            // via realOutImage so display order stays strictly monotonic (0, 0, Gen(0->1), 1, ...).
            recordOutput(vkHandle<VkCommandBuffer>(p.cmdBuffers[0]), old.color,
                         p.realOutImage, p.realOutLayout, p.outputVkFormat);
            out.usedRealOutput = 1;
            out.historyDisposition = SR_XEFG_HISTORY_SEEDED;
        }
        previous = current;
        return SR_XEFG_OK;
    }
};

extern "C" SrXeFgEngine* sr_xefg_create(const SrXeFgInitParams* p, char* err, uint32_t length) {
    copyError(err, length, "");
    try {
        if (!p) fail(SR_XEFG_ERR_ARGUMENT, "Null initialization parameters");
        auto engine = std::make_unique<SrXeFgEngine>();
        engine->initialize(*p);
        return engine.release();
    } catch (const Error& e) { copyError(err, length, e.text); }
      catch (const std::exception& e) { copyError(err, length, e.what()); }
      catch (...) { copyError(err, length, "Unexpected XeFG initialization error"); }
    return nullptr;
}
extern "C" int32_t sr_xefg_build_status(SrXeFgEngine* e) {
    if (!e) return SR_XEFG_ERR_ARGUMENT;
    if (e->failed) return SR_XEFG_ERR_DEVICE;
    const auto result = e->build(e->context);
    if (result < 0) copyError(e->error, sizeof(e->error), e->f5Error());
    return f5Status(result);
}
extern "C" int32_t sr_xefg_gpu_sm(SrXeFgEngine* e) { return e && e->context ? e->gpuSm(e->context) : 0; }
extern "C" int32_t sr_xefg_max_generated(SrXeFgEngine* e) { return e ? static_cast<int32_t>(e->maxGenerated) : 0; }
extern "C" int32_t sr_xefg_dispatch(SrXeFgEngine* e, const SrXeFgDispatchParams* p, SrXeFgDispatchOut* out) {
    if (out) *out = {0, 0, SR_XEFG_HISTORY_SEEDED, 0};
    if (!e || !p || !out) return SR_XEFG_ERR_ARGUMENT;
    if (e->failed) return SR_XEFG_ERR_DEVICE;
    e->error[0] = '\0';
    try {
        return e->dispatch(*p, *out);
    } catch (const Error& problem) {
        copyError(e->error, sizeof(e->error), problem.text);
        if (problem.code != SR_XEFG_ERR_ARGUMENT && problem.code != SR_XEFG_ERR_UNSUPPORTED) e->failed = true;
        else e->resetPending.store(true, std::memory_order_release);
        return problem.code;
    } catch (...) {
        copyError(e->error, sizeof(e->error), "Unexpected dispatch error");
        e->failed = true;
        return SR_XEFG_ERR_INTERNAL;
    }
}
extern "C" void sr_xefg_reset_history(SrXeFgEngine* e) {
    if (e) e->resetPending.store(true, std::memory_order_release);
}
extern "C" void sr_xefg_request_shutdown(SrXeFgEngine* e) {
    if (e) e->requestShutdown();
}
extern "C" int32_t sr_xefg_recover_pending_done(SrXeFgEngine* e, uint32_t timeoutMs) {
    if (!e) return SR_XEFG_ERR_ARGUMENT;
    return e->recoverPendingDone(timeoutMs);
}
extern "C" const char* sr_xefg_last_error(SrXeFgEngine* e) { return e ? e->error : "Invalid XeFG engine"; }
extern "C" void sr_xefg_destroy(SrXeFgEngine* e) { delete e; }
