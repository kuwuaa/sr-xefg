package local.srxefg.mixin;

import local.srxefg.compat.PresentPacerClamp;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandles;

/**
 * Re-anchors {@code PresentPacer.nextDeadlineNanos} whenever a GPU-synchronized wait causes
 * the carried-over deadline to fall behind wall-clock time, preventing burst catch-up presents
 * that collapse generated frames under {@code VK_PRESENT_MODE_IMMEDIATE_KHR}.
 */
@Mixin(targets = "io.homo.superresolution.common.presentation.vulkan.PresentPacer", remap = false)
public abstract class PresentPacerMixin {
    @Shadow
    private long nextDeadlineNanos;

    @Unique
    private static volatile boolean srXefg$clockAttempted;

    @Unique
    private static volatile PresentPacerClamp.ClockReader srXefg$clockReader;

    @Inject(method = "beginBatch", at = @At("RETURN"), remap = false, require = 0)
    private void srXefg$clampDeadlineOnBeginBatch(boolean waited, boolean pacingEnabled, int generatedCount, CallbackInfo ci) {
        if (this.nextDeadlineNanos == 0L) {
            return;
        }
        this.nextDeadlineNanos = PresentPacerClamp.clampBeginBatchDeadline(
                this.nextDeadlineNanos,
                this.srXefg$nowNanos()
        );
    }

    @Inject(method = "advance", at = @At("RETURN"), remap = false, require = 0)
    private void srXefg$clampDeadlineOnAdvance(long intervalNanos, CallbackInfo ci) {
        if (this.nextDeadlineNanos == 0L || intervalNanos <= 0L) {
            return;
        }
        this.nextDeadlineNanos = PresentPacerClamp.clampAdvanceDeadline(
                this.nextDeadlineNanos,
                intervalNanos,
                this.srXefg$nowNanos()
        );
    }

    @Unique
    private long srXefg$nowNanos() {
        PresentPacerClamp.ClockReader reader = srXefg$clockReader;
        if (reader == null && !srXefg$clockAttempted) {
            srXefg$clockAttempted = true;
            try {
                reader = PresentPacerClamp.bindClockReader(MethodHandles.lookup());
                srXefg$clockReader = reader;
            } catch (Throwable t) {
                LoggerFactory.getLogger("SR-XeFG").warn(
                        "SR-XeFG could not bind PresentPacer.clock; falling back to System.nanoTime()",
                        t
                );
                return System.nanoTime();
            }
        }
        if (reader != null) {
            try {
                return reader.nanoTime(this);
            } catch (Throwable ignored) {
            }
        }
        return System.nanoTime();
    }
}
