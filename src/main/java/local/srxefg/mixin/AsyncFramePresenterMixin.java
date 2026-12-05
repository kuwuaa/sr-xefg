package local.srxefg.mixin;

import io.homo.superresolution.common.framegeneration.FrameGeneration;
import io.homo.superresolution.common.presentation.capture.FrameResources;
import io.homo.superresolution.common.presentation.vulkan.FramePacingTiming;
import local.srxefg.compat.PresentationQueueShutdown;
import local.srxefg.provider.XeFgFrameGenerationProvider;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;

/**
 * Coordinates shutdown signaling and low-latency queue depth bounds on
 * {@code AsyncFramePresenter}:
 * <ul>
 *   <li>Signals both native {@code abortEvent} and {@code presentationQueue} capacity wake
 *       on {@code close()}, {@code shutdownProviderOnFrameGenerationThread()}, and {@code fail()}.</li>
 *   <li>When frame generation is active ({@code plannedGeneratedFrameCount() > 0}), drains
 *       {@code generationQueue} after {@code enqueue()} before returning to the next frame's
 *       input polling, eliminating 1–2 extra frames of stale-input queuing while recording the
 *       wait in {@link FramePacingTiming#recordExcludedWait(long)}.</li>
 * </ul>
 */
@Mixin(targets = "io.homo.superresolution.common.presentation.vulkan.AsyncFramePresenter", remap = false)
public abstract class AsyncFramePresenterMixin {
    @Shadow
    @Final
    private FramePacingTiming framePacingTiming;

    @Unique
    private static volatile boolean srXefg$queueGettersAttempted;

    @Unique
    private static volatile MethodHandle srXefg$presentationQueueGetter;

    @Unique
    private static volatile MethodHandle srXefg$generationQueueGetter;

    @Inject(
            method = "enqueue",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/FramePacingTiming;recordExcludedWait(J)V",
                    shift = At.Shift.AFTER
            ),
            remap = false,
            require = 0
    )
    private void srXefg$awaitGenerationDrainForLowLatency(
            FrameResources frameResources,
            boolean presentAllowed,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!presentAllowed || FrameGeneration.plannedGeneratedFrameCount() <= 0) {
            return;
        }
        Object genQueue = this.srXefg$getGenerationQueue();
        if (genQueue == null) {
            return;
        }
        long waitNanos = PresentationQueueShutdown.awaitEmptyForLowLatency(genQueue);
        if (waitNanos > 0L) {
            this.framePacingTiming.recordExcludedWait(waitNanos);
        }
    }

    @Inject(
            method = "close",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/AsyncFramePresenter;join(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                    ordinal = 0,
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$onClose(CallbackInfo ci) {
        this.srXefg$signalShutdown();
    }

    @Inject(
            method = "shutdownProviderOnFrameGenerationThread",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/AsyncFramePresenter;join(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                    ordinal = 0,
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$onShutdownProvider(String providerId, Runnable teardownAction, CallbackInfo ci) {
        this.srXefg$signalShutdown();
    }

    @Inject(method = "fail", at = @At("HEAD"), remap = false, require = 0)
    private void srXefg$onFail(Throwable failure, CallbackInfo ci) {
        this.srXefg$signalShutdown();
    }

    @Unique
    private void srXefg$signalShutdown() {
        XeFgFrameGenerationProvider.requestNativeShutdown();
        Object queue = this.srXefg$getPresentationQueue();
        if (queue != null) {
            PresentationQueueShutdown.requestShutdown(queue);
        }
    }

    @Unique
    private static void srXefg$ensureQueueGetters() {
        if (srXefg$queueGettersAttempted) {
            return;
        }
        synchronized (PresentationQueueShutdown.class) {
            if (srXefg$queueGettersAttempted) {
                return;
            }
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                srXefg$presentationQueueGetter = PresentationQueueShutdown.bindPresentationQueueGetter(lookup);
                srXefg$generationQueueGetter = PresentationQueueShutdown.bindGenerationQueueGetter(lookup);
            } catch (Throwable t) {
                LoggerFactory.getLogger("SR-XeFG").warn(
                        "SR-XeFG could not bind AsyncFramePresenter queue getters",
                        t
                );
            } finally {
                srXefg$queueGettersAttempted = true;
            }
        }
    }

    @Unique
    private Object srXefg$getPresentationQueue() {
        srXefg$ensureQueueGetters();
        MethodHandle getter = srXefg$presentationQueueGetter;
        if (getter == null) {
            return null;
        }
        try {
            return getter.invokeExact((Object) this);
        } catch (Throwable t) {
            LoggerFactory.getLogger("SR-XeFG").warn(
                    "SR-XeFG failed to read AsyncFramePresenter.presentationQueue",
                    t
            );
            return null;
        }
    }

    @Unique
    private Object srXefg$getGenerationQueue() {
        srXefg$ensureQueueGetters();
        MethodHandle getter = srXefg$generationQueueGetter;
        if (getter == null) {
            return null;
        }
        try {
            return getter.invokeExact((Object) this);
        } catch (Throwable t) {
            LoggerFactory.getLogger("SR-XeFG").warn(
                    "SR-XeFG failed to read AsyncFramePresenter.generationQueue",
                    t
            );
            return null;
        }
    }
}
