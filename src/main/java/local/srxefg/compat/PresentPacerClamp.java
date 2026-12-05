package local.srxefg.compat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Pure deadline-clamping helpers for {@link local.srxefg.mixin.PresentPacerMixin}.
 *
 * <p>When a batch's GPU blits finish later than {@code PresentPacer}'s carried-over
 * {@code nextDeadlineNanos}, upstream {@code PresentPacer} only resets its deadline once
 * lag exceeds {@code max(4 * interval, 100 ms)}. For lag between {@code 1 * interval} and
 * {@code 100 ms}, that caused all generated frames in a batch to have zero sleep and fire
 * in a {@code < 0.5 ms} burst under {@code VK_PRESENT_MODE_IMMEDIATE_KHR}, letting the
 * trailing real frame immediately overwrite every generated frame on screen.
 */
public final class PresentPacerClamp {
    private PresentPacerClamp() {
    }

    /**
     * Keeps phase-locked pacing when the GPU finished on time ({@code now <= deadline}),
     * and re-anchors to {@code now} when the GPU finished late so the first generated frame
     * presents immediately while subsequent generated frames still get full spacing.
     */
    public static long clampBeginBatchDeadline(long nextDeadlineNanos, long nowNanos) {
        if (nextDeadlineNanos == 0L) {
            return 0L;
        }
        return nowNanos > nextDeadlineNanos ? nowNanos : nextDeadlineNanos;
    }

    /**
     * Prevents two consecutive frames from collapsing onto each other after a late GPU blit
     * or slow present call: if the advanced deadline leaves less than half an interval after
     * {@code nowNanos}, advances to {@code nowNanos + intervalNanos}. On-time frames (where
     * {@code nextDeadlineNanos - nowNanos >= intervalNanos / 2}) stay phase-locked with zero drift.
     */
    public static long clampAdvanceDeadline(long nextDeadlineNanos, long intervalNanos, long nowNanos) {
        if (nextDeadlineNanos == 0L || intervalNanos <= 0L) {
            return nextDeadlineNanos;
        }
        long remaining = nextDeadlineNanos - nowNanos;
        if (remaining < (intervalNanos >>> 1)) {
            return nowNanos + intervalNanos;
        }
        return nextDeadlineNanos;
    }

    public static ClockReader bindClockReader(MethodHandles.Lookup pacerLookup) throws Throwable {
        Class<?> pacerClass = pacerLookup.lookupClass();
        Field clockField = pacerClass.getDeclaredField("clock");
        MethodHandle clockGetter = pacerLookup.unreflectGetter(clockField)
                .asType(MethodType.methodType(Object.class, Object.class));
        Class<?> clockType = clockField.getType();
        Method nanoTimeMethod = clockType.getDeclaredMethod("nanoTime");
        MethodHandle nanoTimeInvoker = pacerLookup.unreflect(nanoTimeMethod)
                .asType(MethodType.methodType(long.class, Object.class));
        return new ClockReader(clockGetter, nanoTimeInvoker);
    }

    public static final class ClockReader {
        private final MethodHandle clockGetter;
        private final MethodHandle nanoTimeInvoker;

        private ClockReader(MethodHandle clockGetter, MethodHandle nanoTimeInvoker) {
            this.clockGetter = clockGetter;
            this.nanoTimeInvoker = nanoTimeInvoker;
        }

        public long nanoTime(Object pacer) throws Throwable {
            Object clock = this.clockGetter.invokeExact(pacer);
            return (long) this.nanoTimeInvoker.invokeExact(clock);
        }
    }
}
