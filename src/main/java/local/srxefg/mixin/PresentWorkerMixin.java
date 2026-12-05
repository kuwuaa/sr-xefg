package local.srxefg.mixin;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchCompletion;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Ensures generated-frame blits have completed on the GPU before {@code PresentPacer}
 * meters out {@code vkQueuePresentKHR} calls under {@code VK_PRESENT_MODE_IMMEDIATE_KHR}.
 *
 * <p>With non-blocking batch retirement, {@code FrameGenerationWorker} dispatches ahead of
 * OpenGL/DLSS completion on the GPU. Without awaiting GPU readiness for generated batches,
 * {@code PresentPacer} finishes its CPU sleeps while every blit is still waiting on the GPU,
 * causing all generated frames and the trailing real frame to become ready in a {@code < 0.5 ms}
 * burst where {@code IMMEDIATE} mode overwrites the generated frames with the real frame.
 *
 * <p>No-op for real-only batches ({@code FG=OFF}, single image per batch).
 */
@Mixin(targets = "io.homo.superresolution.common.presentation.vulkan.PresentWorker", remap = false)
public abstract class PresentWorkerMixin {
    @Unique
    private static volatile boolean srXefg$loggedPatch;

    @Unique
    private final ArrayDeque<FrameGenerationDispatchCompletion> srXefg$batchCompletions = new ArrayDeque<>(8);

    @Unique
    private boolean srXefg$awaitGeneratedBlits;

    @Unique
    private boolean srXefg$firstAlreadyAwaited;

    @Shadow
    private boolean isPaused() {
        return false;
    }

    @Inject(method = "presentBatch", at = @At("HEAD"), remap = false, require = 0)
    private void srXefg$resetBatchCompletions(CallbackInfo ci) {
        this.srXefg$batchCompletions.clear();
        this.srXefg$awaitGeneratedBlits = false;
        this.srXefg$firstAlreadyAwaited = false;
    }

    @Redirect(
            method = "presentBatch",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;add(Ljava/lang/Object;)Z",
                    ordinal = 1
            ),
            remap = false,
            require = 0
    )
    private boolean srXefg$captureBlitCompletion(List<Object> list, Object item) {
        if (item instanceof FrameGenerationDispatchCompletion completion) {
            this.srXefg$batchCompletions.addLast(completion);
        }
        return list.add(item);
    }

    @Inject(
            method = "presentBatch",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/PresentPacer;beginPresentFrameBatch(ZZIJ)V",
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$awaitFirstGeneratedBlitBeforePacing(CallbackInfo ci) {
        if (this.srXefg$batchCompletions.size() <= 1 || this.isPaused()) {
            this.srXefg$awaitGeneratedBlits = false;
            this.srXefg$firstAlreadyAwaited = false;
            return;
        }
        this.srXefg$awaitGeneratedBlits = true;
        if (!srXefg$loggedPatch) {
            srXefg$loggedPatch = true;
            LoggerFactory.getLogger("SR-XeFG").info(
                    "SR-XeFG PresentWorker GPU-ready pacing sync active for generated batches"
            );
        }
        FrameGenerationDispatchCompletion first = this.srXefg$batchCompletions.pollFirst();
        if (first != null) {
            first.awaitCompletion();
            this.srXefg$firstAlreadyAwaited = true;
        }
    }

    @Inject(
            method = "presentBatch",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/PresentPacer;beginPresentFrame()V",
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$awaitCurrentBlitBeforePresent(CallbackInfo ci) {
        if (!this.srXefg$awaitGeneratedBlits) {
            return;
        }
        if (this.srXefg$firstAlreadyAwaited) {
            this.srXefg$firstAlreadyAwaited = false;
            return;
        }
        FrameGenerationDispatchCompletion completion = this.srXefg$batchCompletions.pollFirst();
        if (completion != null) {
            completion.awaitCompletion();
        }
    }

    @Inject(
            method = "presentBatch",
            at = @At(
                    value = "INVOKE",
                    target = "Lio/homo/superresolution/common/presentation/vulkan/PresentWorker;releaseBatch(Lio/homo/superresolution/common/presentation/vulkan/PresentImageBatch;Ljava/util/List;Ljava/util/List;Z)V",
                    shift = At.Shift.BEFORE
            ),
            remap = false,
            require = 0
    )
    private void srXefg$clearBatchCompletions(CallbackInfo ci) {
        this.srXefg$batchCompletions.clear();
        this.srXefg$awaitGeneratedBlits = false;
        this.srXefg$firstAlreadyAwaited = false;
    }
}
