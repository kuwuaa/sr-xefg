package local.srxefg.compat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.concurrent.locks.Condition;

/**
 * Coordinates shutdown-aware capacity waits and low-latency queue depth bounds on
 * SuperResolution's {@code presentationQueue} and {@code generationQueue}.
 *
 * <p>Healthy shutdowns are unaffected: {@code PresentWorker} gets a bounded
 * {@link #DEFAULT_SHUTDOWN_GRACE_NANOS} window (400 ms) to finish retiring the
 * in-flight head batch normally before the capacity wait times out and enters
 * terminal recovery.
 */
public final class PresentationQueueShutdown {
    /**
     * Grace window after shutdown begins before a stalled presentation-queue
     * capacity wait throws so {@code FrameGenerationWorker} can run terminal
     * native recovery ({@code <= 500 ms}) and still finish well inside
     * {@code AsyncFramePresenter}'s 2000 ms join timeout.
     */
    public static final long DEFAULT_SHUTDOWN_GRACE_NANOS = 400_000_000L;

    private PresentationQueueShutdown() {
    }

    /**
     * Tightens {@code presentationQueue.awaitCapacityFor(requiredCapacity)} when frame
     * generation is active ({@code requiredCapacity > 1}): requiring {@code queueCapacity}
     * caps X2 and X3 at 1 in-flight generated batch (matching X4 and X6) while leaving
     * {@code FG=OFF} ({@code requiredCapacity == 1}) untouched.
     */
    public static int effectiveAwaitCapacity(int requiredCapacity, int queueCapacity) {
        if (requiredCapacity > 1 && queueCapacity >= requiredCapacity) {
            return queueCapacity;
        }
        return requiredCapacity;
    }

    public static void requestShutdown(Object queue) {
        if (queue instanceof ShutdownAwareQueue aware) {
            aware.srXefg$requestShutdownWake();
        }
    }

    public static long awaitEmptyForLowLatency(Object queue) {
        if (!(queue instanceof ShutdownAwareQueue aware)) {
            return 0L;
        }
        try {
            return aware.srXefg$awaitEmptyForLowLatency();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0L;
        }
    }

    public static void awaitCapacityDuringShutdown(
            Condition condition,
            long shutdownRequestedNanos,
            long graceNanos
    ) throws InterruptedException {
        long elapsed = System.nanoTime() - shutdownRequestedNanos;
        long remaining = graceNanos - elapsed;
        if (remaining <= 0L) {
            throw new IllegalStateException("Presentation queue capacity wait timed out during shutdown");
        }
        condition.awaitNanos(remaining);
    }

    public static MethodHandle bindPresentationQueueGetter(MethodHandles.Lookup presenterLookup) throws Throwable {
        return bindQueueFieldGetter(presenterLookup, "presentationQueue");
    }

    public static MethodHandle bindGenerationQueueGetter(MethodHandles.Lookup presenterLookup) throws Throwable {
        return bindQueueFieldGetter(presenterLookup, "generationQueue");
    }

    private static MethodHandle bindQueueFieldGetter(MethodHandles.Lookup presenterLookup, String fieldName) throws Throwable {
        Class<?> presenterClass = presenterLookup.lookupClass();
        Field field = presenterClass.getDeclaredField(fieldName);
        return presenterLookup.unreflectGetter(field)
                .asType(MethodType.methodType(Object.class, Object.class));
    }
}
