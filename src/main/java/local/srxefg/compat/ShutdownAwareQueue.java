package local.srxefg.compat;

/**
 * Duck interface implemented on SuperResolution's {@code FrameQueue} via
 * {@link local.srxefg.mixin.FrameQueueMixin} so {@code AsyncFramePresenterMixin}
 * can wake a capacity-blocked {@code FrameGenerationWorker} when shutdown begins
 * and enforce low-latency single-frame pacing on {@code generationQueue} when FG is active.
 */
public interface ShutdownAwareQueue {
    void srXefg$requestShutdownWake();

    long srXefg$awaitEmptyForLowLatency() throws InterruptedException;
}
