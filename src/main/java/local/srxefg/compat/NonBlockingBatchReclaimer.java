package local.srxefg.compat;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Objects;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Single-threaded non-blocking retirement controller for SuperResolution's
 * {@code FrameGenerationWorker}.
 *
 * <p>Drains incoming retired batches out of {@code pendingReleases} immediately so
 * {@code FrameQueue.awaitHead(() -> !pendingReleases.isEmpty())} never busy-spins,
 * releases every batch whose GPU fences have already completed, defers still-in-flight
 * batches, and bounds peak deferred memory without serializing the pipeline on every frame.
 */
public final class NonBlockingBatchReclaimer<T> {
    public static final int DEFAULT_MAX_DEFERRED_WITH_OUTPUT = 4;
    public static final int DEFAULT_MAX_DEFERRED_TOTAL = 6;

    private final ArrayDeque<T> deferred = new ArrayDeque<>();
    private final Predicate<T> isComplete;
    private final Predicate<T> holdsProviderOutput;
    private final Consumer<T> releaseAction;
    private final int maxDeferredWithOutput;
    private final int maxDeferredTotal;

    public NonBlockingBatchReclaimer(
            Predicate<T> isComplete,
            Predicate<T> holdsProviderOutput,
            Consumer<T> releaseAction
    ) {
        this(isComplete, holdsProviderOutput, releaseAction, DEFAULT_MAX_DEFERRED_WITH_OUTPUT, DEFAULT_MAX_DEFERRED_TOTAL);
    }

    public NonBlockingBatchReclaimer(
            Predicate<T> isComplete,
            Predicate<T> holdsProviderOutput,
            Consumer<T> releaseAction,
            int maxDeferredWithOutput,
            int maxDeferredTotal
    ) {
        if (maxDeferredWithOutput < 1 || maxDeferredTotal < maxDeferredWithOutput) {
            throw new IllegalArgumentException("Invalid deferred batch caps");
        }
        this.isComplete = Objects.requireNonNull(isComplete, "isComplete");
        this.holdsProviderOutput = Objects.requireNonNull(holdsProviderOutput, "holdsProviderOutput");
        this.releaseAction = Objects.requireNonNull(releaseAction, "releaseAction");
        this.maxDeferredWithOutput = maxDeferredWithOutput;
        this.maxDeferredTotal = maxDeferredTotal;
    }

    /**
     * Moves all newly retired batches out of {@code pendingReleases}, releases every
     * GPU-completed batch without blocking, and only blocks on the oldest deferred batch
     * if deferred depth exceeds the configured safety cap.
     */
    public void pollAndReclaimNonBlocking(Queue<T> pendingReleases) {
        if (pendingReleases != null) {
            T incoming;
            while ((incoming = pendingReleases.poll()) != null) {
                deferred.addLast(incoming);
            }
        }

        int withOutputCount = 0;
        Iterator<T> it = deferred.iterator();
        while (it.hasNext()) {
            T batch = it.next();
            if (isComplete.test(batch)) {
                it.remove();
                releaseAction.accept(batch);
            } else if (holdsProviderOutput.test(batch)) {
                withOutputCount++;
            }
        }

        while (deferred.size() > maxDeferredTotal) {
            T oldest = deferred.removeFirst();
            if (holdsProviderOutput.test(oldest)) {
                withOutputCount--;
            }
            releaseAction.accept(oldest);
        }

        if (withOutputCount > maxDeferredWithOutput) {
            Iterator<T> capIt = deferred.iterator();
            while (withOutputCount > maxDeferredWithOutput && capIt.hasNext()) {
                T candidate = capIt.next();
                if (holdsProviderOutput.test(candidate)) {
                    capIt.remove();
                    withOutputCount--;
                    releaseAction.accept(candidate);
                }
            }
        }
    }

    /**
     * Synchronously drains every deferred batch and every remaining entry in
     * {@code pendingReleases}. Continues draining remaining batches even if an
     * individual release throws so healthy output leases and handoff semaphores
     * are never skipped; returns the first failure (with subsequent failures
     * attached via {@link Throwable#addSuppressed(Throwable)}) or {@code null}.
     */
    public Throwable drainAllBlocking(Queue<T> pendingReleases) {
        Throwable firstFailure = null;
        while (!deferred.isEmpty()) {
            T oldest = deferred.removeFirst();
            firstFailure = runReleaseCollectingFailure(oldest, firstFailure);
        }
        if (pendingReleases != null) {
            T incoming;
            while ((incoming = pendingReleases.poll()) != null) {
                firstFailure = runReleaseCollectingFailure(incoming, firstFailure);
            }
        }
        return firstFailure;
    }

    private Throwable runReleaseCollectingFailure(T batch, Throwable firstFailure) {
        try {
            releaseAction.accept(batch);
            return firstFailure;
        } catch (Throwable t) {
            if (firstFailure == null) {
                return t;
            }
            if (t != firstFailure) {
                firstFailure.addSuppressed(t);
            }
            return firstFailure;
        }
    }

    public int deferredCount() {
        return deferred.size();
    }
}
