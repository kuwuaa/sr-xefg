package local.srxefg.mixin;

import local.srxefg.compat.PresentationQueueShutdown;
import local.srxefg.compat.ShutdownAwareQueue;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Makes {@code FrameQueue} aware of:
 * <ul>
 *   <li>External shutdown wakes signaled by {@link AsyncFramePresenterMixin} so
 *       capacity waits never stall past the 2000 ms teardown join budget.</li>
 *   <li>Low-latency generated-batch depth tightening: for {@code FG=ON}
 *       ({@code requiredCapacity > 1}), caps {@code presentationQueue} to 1 in-flight
 *       batch across X2/X3/X4/X6 while keeping {@code FG=OFF} untouched.</li>
 *   <li>Low-latency empty-drain waits on {@code generationQueue} so the render thread
 *       samples fresh mouse input instead of queuing extra stale frames while FG is active.</li>
 * </ul>
 */
@Mixin(targets = "io.homo.superresolution.common.presentation.vulkan.FrameQueue", remap = false)
public abstract class FrameQueueMixin implements ShutdownAwareQueue {
    @Unique
    private static volatile boolean srXefg$loggedLowLatencyQueuePatch;

    @Shadow
    @Final
    private int capacity;

    @Shadow
    @Final
    private ReentrantLock lock;

    @Shadow
    @Final
    private Condition hasCapacity;

    @Shadow
    private boolean closed;

    @Shadow
    private int queuedWeight;

    @Unique
    private boolean srXefg$shutdownRequested;

    @Unique
    private long srXefg$shutdownRequestedNanos;

    @Override
    public void srXefg$requestShutdownWake() {
        this.lock.lock();
        try {
            if (!this.srXefg$shutdownRequested) {
                this.srXefg$shutdownRequestedNanos = System.nanoTime();
                this.srXefg$shutdownRequested = true;
            }
            this.hasCapacity.signalAll();
        } finally {
            this.lock.unlock();
        }
    }

    @Override
    public long srXefg$awaitEmptyForLowLatency() throws InterruptedException {
        long waitedNanos = 0L;
        this.lock.lockInterruptibly();
        try {
            while (!this.closed && this.queuedWeight > 0) {
                long start = System.nanoTime();
                try {
                    this.hasCapacity.await();
                } finally {
                    waitedNanos += Math.max(0L, System.nanoTime() - start);
                }
            }
        } finally {
            this.lock.unlock();
        }
        return waitedNanos;
    }

    @ModifyVariable(
            method = "awaitCapacityFor",
            at = @At("HEAD"),
            argsOnly = true,
            remap = false,
            require = 0
    )
    private int srXefg$tightenGeneratedBatchCapacity(int requiredCapacity) {
        int tightened = PresentationQueueShutdown.effectiveAwaitCapacity(requiredCapacity, this.capacity);
        if (tightened != requiredCapacity && !srXefg$loggedLowLatencyQueuePatch) {
            srXefg$loggedLowLatencyQueuePatch = true;
            LoggerFactory.getLogger("SR-XeFG").info(
                    "SR-XeFG FG low-latency queue tightening active (presentationQueue=1 batch, generationQueue=1 frame)"
            );
        }
        return tightened;
    }

    @Redirect(
            method = {"awaitCapacityFor", "putBatch"},
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/locks/Condition;await()V"
            ),
            remap = false,
            require = 0
    )
    private void srXefg$awaitCapacityWithShutdown(Condition condition) throws InterruptedException {
        if (!this.srXefg$shutdownRequested) {
            condition.await();
            return;
        }
        PresentationQueueShutdown.awaitCapacityDuringShutdown(
                condition,
                this.srXefg$shutdownRequestedNanos,
                PresentationQueueShutdown.DEFAULT_SHUTDOWN_GRACE_NANOS
        );
    }
}
