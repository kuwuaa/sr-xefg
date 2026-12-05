package local.srxefg.mixin;

import io.homo.superresolution.core.graphics.vulkan.VulkanCommandBufferRing;
import local.srxefg.compat.CommandBufferRingCleanup;
import local.srxefg.compat.FrameGenerationWorkerHandles;
import local.srxefg.compat.NonBlockingBatchReclaimer;
import local.srxefg.provider.XeFgFrameGenerationProvider;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Prevents SuperResolution's {@code FrameGenerationWorker.runLoop()} from blocking on
 * in-flight {@code PresentBlitSubmission} fences at the top of every iteration, which
 * otherwise serializes the 3-stage async presentation pipeline for both FG=OFF and FG=ON.
 *
 * <p>On shutdown ({@code FrameQueue.close()}), triggers pre-teardown native {@code done}
 * recovery before {@code awaitPresentTermination()} / {@code releasePendingBatches()},
 * drains every deferred and pending batch without skipping entries on failure, preserves
 * {@code runTerminalTeardown()}, and isolates {@code VulkanCommandBufferRing.destroy()}
 * failures so {@code semaphorePool} cleanup still runs.
 */
@Mixin(targets = "io.homo.superresolution.common.presentation.vulkan.FrameGenerationWorker", remap = false)
public abstract class FrameGenerationWorkerMixin {
    @Shadow
    @Final
    private ConcurrentLinkedQueue<Object> pendingReleases;

    @Unique
    private volatile boolean srXefg$pauseRequested;

    @Unique
    private boolean srXefg$loopTopNonBlocking;

    @Unique
    private boolean srXefg$terminalRelease;

    @Unique
    private boolean srXefg$handlesAttempted;

    @Unique
    private FrameGenerationWorkerHandles srXefg$handles;

    @Unique
    private NonBlockingBatchReclaimer<Object> srXefg$reclaimer;

    @Inject(method = "pause", at = @At("HEAD"), remap = false, require = 0)
    private void srXefg$onPause(CallbackInfo ci) {
        this.srXefg$pauseRequested = true;
    }

    @Inject(method = "resume", at = @At("HEAD"), remap = false, require = 0)
    private void srXefg$onResume(CallbackInfo ci) {
        this.srXefg$pauseRequested = false;
    }

    @Inject(
            method = "runLoop",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/FrameGenerationWorker;releasePendingBatches()V",
                    ordinal = 0,
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$markLoopTopRelease(CallbackInfo ci) {
        this.srXefg$loopTopNonBlocking = true;
    }

    @Inject(
            method = "runLoop",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/FrameQueue;close()V",
                    shift = At.Shift.AFTER
            ),
            remap = false,
            require = 0
    )
    private void srXefg$markTerminalShutdown(CallbackInfo ci) {
        this.srXefg$terminalRelease = true;
        // Unblock any stalled cross-API D3D12 done fence BEFORE awaitPresentTermination()
        // and releasePendingBatches() wait on Vulkan fences (without freeing textures yet).
        XeFgFrameGenerationProvider.recoverPendingGpuWorkBeforeShutdown();
    }

    @Inject(method = "releasePendingBatches", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void srXefg$interceptReleasePendingBatches(CallbackInfo ci) {
        boolean nonBlocking = this.srXefg$loopTopNonBlocking;
        this.srXefg$loopTopNonBlocking = false;

        NonBlockingBatchReclaimer<Object> reclaimer = this.srXefg$ensureReclaimer();
        if (reclaimer == null) {
            return;
        }

        if (nonBlocking && !this.srXefg$pauseRequested && !this.srXefg$terminalRelease) {
            reclaimer.pollAndReclaimNonBlocking(this.pendingReleases);
            ci.cancel();
            return;
        }

        // Pause, shutdown, or awaitPresentTermination: drain every deferred and pending
        // batch blockingly without skipping remaining entries if one release throws.
        Throwable firstFailure = reclaimer.drainAllBlocking(this.pendingReleases);
        ci.cancel();
        if (firstFailure != null) {
            if (this.srXefg$terminalRelease && this.srXefg$handles != null) {
                // Record failure on AsyncFramePresenter while allowing awaitPresentTermination,
                // runTerminalTeardown(), commandBuffers.destroy(), and semaphore cleanup to run.
                this.srXefg$handles.failPresenter(this, firstFailure);
            } else {
                FrameGenerationWorkerHandles.rethrow(firstFailure);
            }
        }
    }

    @Redirect(
            method = "runLoop",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/core/graphics/vulkan/VulkanCommandBufferRing;destroy()V"
            ),
            remap = false,
            require = 0
    )
    private void srXefg$destroyCommandBuffersSafe(VulkanCommandBufferRing ring) {
        try {
            ring.destroy();
        } catch (Throwable t) {
            this.srXefg$ensureReclaimer();
            if (this.srXefg$handles != null) {
                this.srXefg$handles.failPresenter(this, t);
                CommandBufferRingCleanup.cleanupIfDeviceLost(this.srXefg$handles.getDevice(this), ring);
            } else {
                FrameGenerationWorkerHandles.rethrow(t);
            }
        }
    }

    @Unique
    private NonBlockingBatchReclaimer<Object> srXefg$ensureReclaimer() {
        if (this.srXefg$handlesAttempted) {
            return this.srXefg$reclaimer;
        }
        this.srXefg$handlesAttempted = true;
        try {
            FrameGenerationWorkerHandles handles = FrameGenerationWorkerHandles.resolve(MethodHandles.lookup());
            this.srXefg$handles = handles;
            this.srXefg$reclaimer = handles.createReclaimer(this);
            LoggerFactory.getLogger("SR-XeFG").info(
                    "SR-XeFG FrameGenerationWorker non-blocking retirement patch active (maxDeferredOutput={}, maxDeferredTotal={})",
                    NonBlockingBatchReclaimer.DEFAULT_MAX_DEFERRED_WITH_OUTPUT,
                    NonBlockingBatchReclaimer.DEFAULT_MAX_DEFERRED_TOTAL
            );
        } catch (Throwable t) {
            LoggerFactory.getLogger("SR-XeFG").warn(
                    "SR-XeFG could not bind FrameGenerationWorker handles; falling back to default blocking release",
                    t
            );
            this.srXefg$handles = null;
            this.srXefg$reclaimer = null;
        }
        return this.srXefg$reclaimer;
    }
}
