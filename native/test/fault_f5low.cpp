#include <windows.h>
#include <wrl/client.h>
#include <f5low/f5low_frames.h>
#include <new>

using Microsoft::WRL::ComPtr;

// Test-only producer. It exercises the real D3D12 queue, imported fences and
// textures without using the real XeFG generator or altering the production DLL.
struct F5LowFramesContext_T {
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12CommandAllocator> allocator;
    ComPtr<ID3D12GraphicsCommandList> list;
    ComPtr<ID3D12Fence> retired;
    uint64_t submissions{};

    void waitIdle() noexcept {
        while (retired && retired->GetCompletedValue() < submissions &&
               device->GetDeviceRemovedReason() == S_OK) Sleep(1);
    }
};

extern "C" F5LowFramesResult f5lowFramesCreate(const F5LowFramesCreateInfo* info, F5LowFramesContext* out) {
    if (!out) return F5LOW_FRAMES_ERROR_ARGUMENT;
    *out = nullptr;
    if (!info || !info->device || info->apiVersion != F5LOW_FRAMES_API_VERSION) return F5LOW_FRAMES_ERROR_ARGUMENT;
    auto* ctx = new (std::nothrow) F5LowFramesContext_T;
    if (!ctx) return F5LOW_FRAMES_ERROR_INTERNAL;
    ctx->device = info->device;
    D3D12_COMMAND_QUEUE_DESC queue{};
    queue.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(ctx->device->CreateCommandQueue(&queue, IID_PPV_ARGS(&ctx->queue))) ||
        FAILED(ctx->device->CreateCommandAllocator(queue.Type, IID_PPV_ARGS(&ctx->allocator))) ||
        FAILED(ctx->device->CreateCommandList(0, queue.Type, ctx->allocator.Get(), nullptr, IID_PPV_ARGS(&ctx->list))) ||
        FAILED(ctx->list->Close()) ||
        FAILED(ctx->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&ctx->retired)))) {
        delete ctx;
        return F5LOW_FRAMES_ERROR_DEVICE;
    }
    *out = ctx;
    return F5LOW_FRAMES_OK;
}

extern "C" F5LowFramesResult f5lowFramesBuildStatus(F5LowFramesContext ctx) {
    return ctx ? F5LOW_FRAMES_OK : F5LOW_FRAMES_ERROR_ARGUMENT;
}

extern "C" F5LowFramesResult f5lowFramesGenerate(F5LowFramesContext ctx, const F5LowFramesInput* in,
                                                F5LowFramesOutput* out) {
    if (!ctx || !in || !out || !in->consumedFence || !out->doneFence) return F5LOW_FRAMES_ERROR_ARGUMENT;
    out->generated = 0;
    auto finish = [&](F5LowFramesResult result, bool signalDone) {
        const auto consumed = ctx->queue->Signal(in->consumedFence, in->consumedValue);
        const auto done = signalDone ? ctx->queue->Signal(out->doneFence, out->doneValue) : S_OK;
        if (FAILED(ctx->queue->Signal(ctx->retired.Get(), ctx->submissions + 1))) return F5LOW_FRAMES_ERROR_DEVICE;
        ++ctx->submissions;
        return FAILED(consumed) || FAILED(done) ? F5LOW_FRAMES_ERROR_DEVICE : result;
    };
    if (out->count > 1 || (out->count && (!in->color || !out->targets[0]))) {
        return finish(F5LOW_FRAMES_ERROR_ARGUMENT, true);
    }
    if (in->readyFence && FAILED(ctx->queue->Wait(in->readyFence, in->readyValue))) {
        return finish(F5LOW_FRAMES_ERROR_DEVICE, true);
    }
    if (ctx->submissions == 2 && out->count == 1) {
        // Leave the earlier, different frame in the target. The host must
        // copy this frame's actual input to recover, not just release the gate.
        const auto rc = finish(F5LOW_FRAMES_OK, false);
        if (rc == F5LOW_FRAMES_OK) out->generated = 1;
        return rc;
    }
    if (out->count) {
        if (FAILED(ctx->allocator->Reset()) || FAILED(ctx->list->Reset(ctx->allocator.Get(), nullptr))) {
            return finish(F5LOW_FRAMES_ERROR_DEVICE, true);
        }
        D3D12_RESOURCE_BARRIER b[2]{};
        b[0].Transition = {in->color, D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                           D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE};
        b[1].Transition = {out->targets[0], D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES,
                           D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST};
        ctx->list->ResourceBarrier(2, b);
        ctx->list->CopyResource(out->targets[0], in->color);
        for (auto& barrier : b) {
            const auto before = barrier.Transition.StateBefore;
            barrier.Transition.StateBefore = barrier.Transition.StateAfter;
            barrier.Transition.StateAfter = before;
        }
        ctx->list->ResourceBarrier(2, b);
        if (FAILED(ctx->list->Close())) return finish(F5LOW_FRAMES_ERROR_DEVICE, true);
        ID3D12CommandList* lists[] = {ctx->list.Get()};
        ctx->queue->ExecuteCommandLists(1, lists);
    }
    const auto rc = finish(F5LOW_FRAMES_OK, true);
    if (rc == F5LOW_FRAMES_OK) out->generated = out->count;
    return rc;
}

extern "C" F5LowFramesResult f5lowFramesResize(F5LowFramesContext ctx, uint32_t, uint32_t, DXGI_FORMAT, uint32_t) {
    if (!ctx) return F5LOW_FRAMES_ERROR_ARGUMENT;
    ctx->waitIdle();
    ctx->submissions = 0;
    return ctx->device->GetDeviceRemovedReason() == S_OK &&
           SUCCEEDED(ctx->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(ctx->retired.ReleaseAndGetAddressOf())))
        ? F5LOW_FRAMES_OK : F5LOW_FRAMES_ERROR_DEVICE;
}

extern "C" void f5lowFramesDestroy(F5LowFramesContext ctx) {
    if (ctx) ctx->waitIdle();
    delete ctx;
}

extern "C" int32_t f5lowFramesGpuSm(F5LowFramesContext ctx) { return ctx ? 86 : 0; }

extern "C" const char* f5lowFramesLastError(F5LowFramesContext) { return "test f5low producer error"; }
