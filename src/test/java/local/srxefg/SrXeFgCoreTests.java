package local.srxefg;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchResult;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationProviderOutput;
import local.srxefg.compat.AsciiNativePath;
import local.srxefg.compat.CommandBufferRingCleanup;
import local.srxefg.compat.FrameGenerationWorkerHandles;
import local.srxefg.compat.NonBlockingBatchReclaimer;
import local.srxefg.compat.PresentPacerClamp;
import local.srxefg.compat.PresentationQueueShutdown;
import local.srxefg.compat.ShutdownAwareQueue;
import local.srxefg.nativebridge.XeFgNativeBridge;
import local.srxefg.nativebridge.XeFgRuntimeExtractor;
import local.srxefg.provider.XeFgFrameGenerationProvider;
import local.srxefg.provider.XeFgOutputLease;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class SrXeFgCoreTests {
    private static int assertions;

    public static void main(String[] args) throws Throwable {
        testContractConstants();
        testOutputLeaseIdempotentRelease();
        testExtractorAndOverride();
        testExternalRuntime();
        testProviderMotionScaleAndHistoryMapping();
        testNonBlockingBatchReclaimer();
        testFrameGenerationWorkerHandlesResolution();
        testPresentationQueueShutdownBackpressure();
        testAsciiNativePath();
        testPresentPacerClampAndBinding();
        System.out.println("SR-XeFG CoreTests PASS (" + assertions + " assertions)");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
        assertions++;
    }

    private static void testContractConstants() {
        check(XeFgNativeBridge.SR_XEFG_OK == 0, "SR_XEFG_OK == 0");
        check(XeFgNativeBridge.SR_XEFG_NOT_READY == 1, "SR_XEFG_NOT_READY == 1");
        check(XeFgNativeBridge.SR_XEFG_ERR_ARGUMENT == -1, "ERR_ARGUMENT == -1");
        check(XeFgNativeBridge.SR_XEFG_ERR_UNSUPPORTED == -2, "ERR_UNSUPPORTED == -2");
        check(XeFgNativeBridge.SR_XEFG_ERR_LOAD == -3, "ERR_LOAD == -3");
        check(XeFgNativeBridge.SR_XEFG_ERR_INTEROP == -4, "ERR_INTEROP == -4");
        check(XeFgNativeBridge.SR_XEFG_ERR_DEVICE == -5, "ERR_DEVICE == -5");
        check(XeFgNativeBridge.SR_XEFG_ERR_INTERNAL == -6, "ERR_INTERNAL == -6");
        check(XeFgNativeBridge.MAX_GENERATED == 5, "MAX_GENERATED == 5");
        check(XeFgNativeBridge.OUT_ARRAY_LEN == 4, "OUT_ARRAY_LEN == 4");
    }

    private static void testOutputLeaseIdempotentRelease() {
        AtomicInteger releases = new AtomicInteger();
        FrameGenerationProviderOutput.OutputKey key = new FrameGenerationProviderOutput.OutputKey(2560, 1440, 37);
        XeFgOutputLease lease = new XeFgOutputLease(Collections.emptyList(), null, key, releases::incrementAndGet);
        check(!lease.isReleased(), "lease initially unreleased");
        check(lease.outputKey().width() == 2560 && lease.outputKey().height() == 1440, "outputKey extent");
        check(lease.completion().isComplete(), "completion isComplete");
        lease.release();
        check(lease.isReleased(), "lease released");
        check(releases.get() == 1, "release callback runs once");
        lease.release();
        lease.abort();
        lease.close();
        check(releases.get() == 1, "release/abort/close are idempotent");

        AtomicInteger rel2 = new AtomicInteger();
        AtomicInteger abt2 = new AtomicInteger();
        XeFgOutputLease abortLease = new XeFgOutputLease(
                Collections.emptyList(),
                null,
                key,
                rel2::incrementAndGet,
                abt2::incrementAndGet
        );
        abortLease.abort();
        abortLease.release();
        check(abortLease.isReleased(), "aborted lease is marked released");
        check(abt2.get() == 1 && rel2.get() == 0, "abort invokes onAbort exactly once and skips onRelease");

        AtomicInteger emptyAborts = new AtomicInteger();
        XeFgOutputLease empty = XeFgOutputLease.empty(1920, 1080, 37, emptyAborts::incrementAndGet);
        check(empty.generatedOutputs().isEmpty() && empty.realOutput() == null, "empty lease has no textures");
        empty.abort();
        empty.release();
        check(empty.isReleased() && emptyAborts.get() == 1, "empty lease abort callback fires once");
    }

    private static void testExtractorAndOverride() throws Exception {
        Path tempRoot = Files.createTempDirectory("sr-xefg-test-");
        try {
            Path targetDir = tempRoot.resolve("sr_xefg").resolve("natives").resolve("win64");
            byte[] fakeNative = "native-dll-bytes-v1".getBytes(StandardCharsets.UTF_8);
            byte[] fakeF5 = "f5low-dll-bytes-v1".getBytes(StandardCharsets.UTF_8);
            byte[] fakeXe = "xefg-dll-bytes-v1".getBytes(StandardCharsets.UTF_8);

            String manifest = sha256Hex(fakeNative) + "  sr_xefg_native.dll\n"
                    + sha256Hex(fakeF5) + "  f5low.dll\n"
                    + sha256Hex(fakeXe) + "  libxess_fg.dll\n";

            Map<String, byte[]> resources = new HashMap<>();
            resources.put(XeFgRuntimeExtractor.RESOURCE_PREFIX + "sr_xefg_native.dll", fakeNative);
            resources.put(XeFgRuntimeExtractor.RESOURCE_PREFIX + "f5low.dll", fakeF5);
            resources.put(XeFgRuntimeExtractor.RESOURCE_PREFIX + "libxess_fg.dll", fakeXe);
            resources.put(XeFgRuntimeExtractor.RESOURCE_PREFIX + "natives.sha256", manifest.getBytes(StandardCharsets.UTF_8));

            ClassLoader cl = new ClassLoader(null) {
                @Override
                public InputStream getResourceAsStream(String name) {
                    byte[] data = resources.get(name);
                    return data != null ? new ByteArrayInputStream(data) : null;
                }
            };

            Path resolvedV1 = XeFgRuntimeExtractor.extractAllTo(targetDir, cl);
            check(resolvedV1.getParent().equals(targetDir) && resolvedV1.getFileName().toString().startsWith("v-"),
                    "initial extraction uses immutable content-addressed v-<hash> dir");
            check(Files.isRegularFile(resolvedV1.resolve("sr_xefg_native.dll")), "extracted native dll");
            check(Files.isRegularFile(resolvedV1.resolve("f5low.dll")), "extracted f5low dll");
            check(Files.isRegularFile(resolvedV1.resolve("libxess_fg.dll")), "extracted libxess_fg dll");

            // Interleaved multi-instance check: Instance A keeps resolvedV1 while Instance B starts
            // with an override for f5low.dll. Instance B gets its own immutable v-<hash> dir and
            // must NOT modify Instance A's already-verified directory.
            Path overrideDir = XeFgRuntimeExtractor.resolveOverrideDir(targetDir);
            Files.createDirectories(overrideDir);
            byte[] customF5 = "custom-f5low-override-v2".getBytes(StandardCharsets.UTF_8);
            Files.write(overrideDir.resolve("f5low.dll"), customF5);
            Path resolvedV2 = XeFgRuntimeExtractor.extractAllTo(targetDir, cl);
            check(!resolvedV2.equals(resolvedV1) && resolvedV2.getFileName().toString().startsWith("v-"),
                    "override gets distinct immutable content-addressed dir");
            check(new String(Files.readAllBytes(resolvedV2.resolve("f5low.dll")), StandardCharsets.UTF_8)
                    .equals("custom-f5low-override-v2"), "override dir contains v2 f5low.dll");
            check(new String(Files.readAllBytes(resolvedV1.resolve("f5low.dll")), StandardCharsets.UTF_8)
                    .equals("f5low-dll-bytes-v1"), "Instance A dir untouched by Instance B override");

            // Concurrent identical-hash lock check: shared read lock (matching Windows LoadLibrary
            // sharing) while extracting the same v2 override must succeed via SHA-256 verification.
            try (FileChannel lockChannel = FileChannel.open(
                    resolvedV2.resolve("f5low.dll"),
                    StandardOpenOption.READ
            ); var fileLock = lockChannel.lock(0L, Long.MAX_VALUE, true)) {
                Path resolvedV2Again = XeFgRuntimeExtractor.extractAllTo(targetDir, cl);
                check(resolvedV2Again.equals(resolvedV2), "identical locked triplet reuses same immutable dir");
            }

            // Locked-dir update check: lock v2 while Instance C starts with v3 override.
            byte[] customF5v3 = "custom-f5low-override-v3-new".getBytes(StandardCharsets.UTF_8);
            Files.write(overrideDir.resolve("f5low.dll"), customF5v3);
            try (FileChannel lockChannel = FileChannel.open(
                    resolvedV2.resolve("f5low.dll"),
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            ); var fileLock = lockChannel.lock()) {
                Path resolvedV3 = XeFgRuntimeExtractor.extractAllTo(targetDir, cl);
                check(!resolvedV3.equals(resolvedV2) && resolvedV3.getFileName().toString().startsWith("v-"),
                        "v3 override isolates cleanly while v2 is locked");
                check(new String(Files.readAllBytes(resolvedV3.resolve("f5low.dll")), StandardCharsets.UTF_8)
                        .equals("custom-f5low-override-v3-new"), "v3 dir contains verified v3 override");
                check(Files.isRegularFile(resolvedV3.resolve("sr_xefg_native.dll"))
                        && Files.isRegularFile(resolvedV3.resolve("libxess_fg.dll")),
                        "v3 dir contains complete DLL triplet");
            }

            // Controlled mid-flight override mutation race check:
            // Instance A already published verified v2 in resolvedV2/f5low.dll; override now holds v3.
            // Instance B attempting to publish override(v3) into resolvedV2 with expected hash(v2)
            // MUST fail before moving and MUST NOT pollute Instance A's published resolvedV2/f5low.dll.
            var mPublish = XeFgRuntimeExtractor.class.getDeclaredMethod(
                    "publishImmutableFile", Path.class, Path.class, String.class);
            mPublish.setAccessible(true);
            boolean rejectedMutated = false;
            try {
                mPublish.invoke(null, overrideDir.resolve("f5low.dll"), resolvedV2.resolve("f5low.dll"), sha256Hex(customF5));
            } catch (java.lang.reflect.InvocationTargetException ite) {
                rejectedMutated = ite.getCause() instanceof java.io.IOException;
            }
            check(rejectedMutated, "mutated override rejected before publish");
            check(new String(Files.readAllBytes(resolvedV2.resolve("f5low.dll")), StandardCharsets.UTF_8)
                    .equals("custom-f5low-override-v2"), "Instance A immutable v2 file completely untouched");

            // Publishing matching bytes onto an already-published immutable target must succeed cleanly without overwrite.
            Path matchingCopy = tempRoot.resolve("matching-v2.dll");
            Files.write(matchingCopy, customF5);
            mPublish.invoke(null, matchingCopy, resolvedV2.resolve("f5low.dll"), sha256Hex(customF5));
            check(new String(Files.readAllBytes(resolvedV2.resolve("f5low.dll")), StandardCharsets.UTF_8)
                    .equals("custom-f5low-override-v2"), "concurrent matching publish keeps existing verified file");
        } finally {
            deleteTree(tempRoot);
        }
    }

    private static void testExternalRuntime() throws Exception {
        Path tempRoot = Files.createTempDirectory("sr-xefg-external-");
        Path targetDir = null;
        try {
            Path configDir = tempRoot.resolve("\u6d4b\u8bd5\u76ee\u5f55").resolve("config");
            Path base = configDir.resolve("sr_xefg");
            Path runtime = Files.createDirectories(base.resolve("runtime"));
            Path ownNative = tempRoot.resolve("jni-fixture");
            byte[] ownBytes = "jni-bridge".getBytes(StandardCharsets.UTF_8);
            Files.write(ownNative, ownBytes);
            ClassLoader publicJar = new ClassLoader(null) {
                @Override
                public InputStream getResourceAsStream(String name) {
                    return name.equals(XeFgRuntimeExtractor.RESOURCE_PREFIX + XeFgRuntimeExtractor.NATIVE_DLL_NAME)
                            ? new ByteArrayInputStream(ownBytes) : null;
                }
            };
            targetDir = AsciiNativePath.ensureAsciiDirectory(base.resolve("natives").resolve("win64"),
                    "sr-xefg-external-test", false);
            check(AsciiNativePath.isPureAscii(targetDir) && !AsciiNativePath.isPureAscii(runtime),
                    "Chinese config sources stay in place; native load target is ASCII");
            Path f5 = runtime.resolve(XeFgRuntimeExtractor.F5LOW_DLL_NAME);
            Path xefg = runtime.resolve(XeFgRuntimeExtractor.XEFG_DLL_NAME);
            Files.writeString(f5, "runtime-f5");
            try {
                XeFgRuntimeExtractor.extractAllTo(targetDir, configDir, publicJar);
                throw new AssertionError("missing Intel DLL should fail before load");
            } catch (IOException ex) {
                check(ex.getMessage().contains(xefg.getFileName().toString())
                                && !ex.getMessage().contains(f5.getFileName().toString())
                                && ex.getMessage().contains(runtime.toAbsolutePath().toString())
                                && ex.getMessage().contains("restart Minecraft"),
                        "missing DLL names exact file and original game runtime directory");
            }
            Path legacy = Files.createDirectories(base.resolve("override"));
            Files.writeString(legacy.resolve(f5.getFileName()), "legacy-f5");
            Files.writeString(legacy.resolve(xefg.getFileName()), "legacy-intel");
            Path withLegacy = XeFgRuntimeExtractor.extractAllTo(targetDir, configDir, publicJar);
            check(Files.readString(withLegacy.resolve(f5.getFileName())).equals("runtime-f5")
                            && Files.readString(withLegacy.resolve(xefg.getFileName())).equals("legacy-intel"),
                    "original runtime first, original legacy override second");
            Files.writeString(xefg, "runtime-intel");
            Path staged = XeFgRuntimeExtractor.extractAllTo(targetDir, configDir, publicJar);
            check(staged.getParent().equals(targetDir) && staged.getFileName().toString().startsWith("v-")
                            && !staged.equals(withLegacy), "external pair staged in immutable ASCII cache");
            check(Files.mismatch(f5, staged.resolve(f5.getFileName())) == -1
                            && Files.mismatch(xefg, staged.resolve(xefg.getFileName())) == -1
                            && Files.mismatch(ownNative, staged.resolve(XeFgRuntimeExtractor.NATIVE_DLL_NAME)) == -1,
                    "external pair and embedded JNI bridge staged byte-for-byte");
            check(staged.equals(XeFgRuntimeExtractor.extractAllTo(targetDir, configDir, publicJar)),
                    "unchanged external pair reuses the same immutable directory");
            // Give the old ASCII-cache override a private root; production's cache override is shared.
            Path alternateTarget = targetDir.resolve("isolated-cache").resolve("tag").resolve("natives");
            Path asciiOverride = Files.createDirectories(XeFgRuntimeExtractor.resolveOverrideDir(alternateTarget));
            Files.writeString(asciiOverride.resolve(xefg.getFileName()), "ascii-legacy-intel");
            Files.delete(xefg);
            Files.delete(legacy.resolve(xefg.getFileName()));
            Path withAsciiOverride = XeFgRuntimeExtractor.extractAllTo(alternateTarget, configDir, publicJar);
            check(Files.readString(withAsciiOverride.resolve(xefg.getFileName())).equals("ascii-legacy-intel"),
                    "legacy ASCII-cache override is used after the original runtime and override");
            Files.delete(f5);
            Files.delete(legacy.resolve(f5.getFileName()));
            try {
                XeFgRuntimeExtractor.extractAllTo(targetDir, configDir, publicJar);
                throw new AssertionError("an old cached triplet is not a runtime source");
            } catch (IOException ex) {
                check(ex.getMessage().contains("f5low.dll, libxess_fg.dll")
                                && ex.getMessage().contains(runtime.toAbsolutePath().toString()),
                        "both missing DLLs named; stale immutable cache cannot mask missing sources");
            }
        } finally {
            deleteTree(tempRoot);
            if (targetDir != null) {
                deleteTree(targetDir);
                Files.deleteIfExists(targetDir.getParent()); // only this fixture's hash directory
            }
        }
    }

    private static void testProviderMotionScaleAndHistoryMapping() throws Exception {
        var mLayout = XeFgFrameGenerationProvider.class.getDeclaredMethod("resolveInputLayout", int.class, int.class);
        mLayout.setAccessible(true);
        check(((Integer) mLayout.invoke(null, 0, 5)) == 5, "UNDEFINED(0) falls back to SHADER_READ_ONLY_OPTIMAL(5)");
        check(((Integer) mLayout.invoke(null, 0, 6)) == 6, "UNDEFINED(0) falls back to TRANSFER_SRC_OPTIMAL(6)");
        check(((Integer) mLayout.invoke(null, 6, 5)) == 6, "explicit layout(6) preserved");

        var mFlip = XeFgFrameGenerationProvider.class.getDeclaredMethod("shouldFlipBorrowedInputY", int.class, boolean.class);
        mFlip.setAccessible(true);
        check((Boolean) mFlip.invoke(null, 0, false), "borrowed layout(0) + interopFlipY=false -> auto-flip");
        check((Boolean) mFlip.invoke(null, 5, false), "borrowed layout(5) + interopFlipY=false -> auto-flip");
        check(!((Boolean) mFlip.invoke(null, 6, false)), "owned copyFrom layout(6) + interopFlipY=false -> no double-flip");
        check(!((Boolean) mFlip.invoke(null, 0, true)), "borrowed layout(0) + interopFlipY=true -> already flipped by SR");

        var mScale = XeFgFrameGenerationProvider.class.getDeclaredMethod("resolveMotionScale", float.class, int.class);
        mScale.setAccessible(true);
        check(Math.abs(((Float) mScale.invoke(null, 1.0f, 1484)) - 1484.0f) < 1e-3f, "normalized +1.0 -> +1484");
        check(Math.abs(((Float) mScale.invoke(null, -1.0f, 835)) - (-835.0f)) < 1e-3f, "normalized -1.0 -> -835");
        check(Math.abs(((Float) mScale.invoke(null, 1484.0f, 1484)) - 1484.0f) < 1e-3f, "pixel scale preserved");
        check(Math.abs(((Float) mScale.invoke(null, 0.0f, 835)) - 835.0f) < 1e-3f, "zero falls back to dim");

        var mHist = XeFgFrameGenerationProvider.class.getDeclaredMethod("mapHistoryDisposition", int.class);
        mHist.setAccessible(true);
        check(mHist.invoke(null, XeFgNativeBridge.HISTORY_UNCHANGED) == FrameGenerationDispatchResult.HistoryDisposition.UNCHANGED, "UNCHANGED");
        check(mHist.invoke(null, XeFgNativeBridge.HISTORY_SEEDED) == FrameGenerationDispatchResult.HistoryDisposition.SEEDED, "SEEDED");
        check(mHist.invoke(null, XeFgNativeBridge.HISTORY_RESET) == FrameGenerationDispatchResult.HistoryDisposition.RESET, "RESET");

        // Verify disable() marks pendingHistoryReset atomically without cross-thread JNI calls.
        XeFgFrameGenerationProvider provider = new XeFgFrameGenerationProvider();
        var fPending = XeFgFrameGenerationProvider.class.getDeclaredField("pendingHistoryReset");
        fPending.setAccessible(true);
        AtomicBoolean pending = (AtomicBoolean) fPending.get(provider);
        check(!pending.get(), "pendingHistoryReset initially false");
        provider.disable();
        check(pending.get(), "disable() sets pendingHistoryReset atomically");
    }

    private static final class FakeBatch {
        final int id;
        final boolean hasOutput;
        boolean complete;

        FakeBatch(int id, boolean hasOutput, boolean complete) {
            this.id = id;
            this.hasOutput = hasOutput;
            this.complete = complete;
        }
    }

    private static void testNonBlockingBatchReclaimer() throws Exception {
        List<Integer> released = new ArrayList<>();
        NonBlockingBatchReclaimer<FakeBatch> reclaimer = new NonBlockingBatchReclaimer<>(
                b -> b.complete,
                b -> b.hasOutput,
                b -> released.add(b.id),
                2,
                3
        );
        ConcurrentLinkedQueue<FakeBatch> pending = new ConcurrentLinkedQueue<>();

        FakeBatch b1 = new FakeBatch(1, true, false);
        FakeBatch b2 = new FakeBatch(2, false, true);
        pending.add(b1);
        pending.add(b2);

        reclaimer.pollAndReclaimNonBlocking(pending);
        check(pending.isEmpty(), "pendingReleases drained completely to prevent awaitHead busy-spin");
        check(released.equals(List.of(2)), "completed batch released immediately while in-flight stays deferred");
        check(reclaimer.deferredCount() == 1, "1 in-flight batch deferred");

        // Second incomplete output batch stays under maxDeferredWithOutput (2).
        FakeBatch b3 = new FakeBatch(3, true, false);
        pending.add(b3);
        reclaimer.pollAndReclaimNonBlocking(pending);
        check(pending.isEmpty() && released.equals(List.of(2)) && reclaimer.deferredCount() == 2,
                "two in-flight output batches stay non-blocking under cap=2");

        // Third incomplete output batch triggers eviction of oldest output batch (b1) only.
        FakeBatch b4 = new FakeBatch(4, true, false);
        pending.add(b4);
        reclaimer.pollAndReclaimNonBlocking(pending);
        check(released.equals(List.of(2, 1)), "oldest output batch evicted once output cap exceeded");
        check(reclaimer.deferredCount() == 2, "deferred count bounded at output cap=2");

        // Adding 2 real-only batches hits maxDeferredTotal (3) -> oldest remaining (b3) evicted.
        FakeBatch b5 = new FakeBatch(5, false, false);
        FakeBatch b6 = new FakeBatch(6, false, false);
        pending.add(b5);
        pending.add(b6);
        reclaimer.pollAndReclaimNonBlocking(pending);
        check(released.equals(List.of(2, 1, 3)), "total cap evicts oldest deferred batch");
        check(reclaimer.deferredCount() == 3, "deferred count bounded at total cap=3");

        // Completing b5 out-of-order releases only b5 on next poll.
        b5.complete = true;
        reclaimer.pollAndReclaimNonBlocking(pending);
        check(released.equals(List.of(2, 1, 3, 5)), "out-of-order completion released");
        check(reclaimer.deferredCount() == 2, "remaining incomplete batches stay deferred");

        // Blocking drain (pause / shutdown) drains remaining in FIFO order.
        Throwable cleanDrainFailure = reclaimer.drainAllBlocking(pending);
        check(cleanDrainFailure == null, "clean drain returns null failure");
        check(released.equals(List.of(2, 1, 3, 5, 4, 6)), "drainAllBlocking releases FIFO");
        check(reclaimer.deferredCount() == 0, "deferred queue empty after drain");

        // Exception safety across BOTH normal reclaim AND terminal drainAllBlocking:
        // 1) failing batch during normal reclaim is not double-released during teardown;
        // 2) multiple failures during drainAllBlocking across deferred + pendingReleases
        //    do NOT skip healthy remaining batches and preserve all failures via suppressed.
        List<Integer> released2 = new ArrayList<>();
        NonBlockingBatchReclaimer<FakeBatch> throwingReclaimer = new NonBlockingBatchReclaimer<>(
                b -> b.complete,
                b -> b.hasOutput,
                b -> {
                    released2.add(b.id);
                    if (b.id == 10 || b.id == 11 || b.id == 13) {
                        throw new IllegalStateException("simulated fence error #" + b.id);
                    }
                },
                2,
                3
        );
        pending.add(new FakeBatch(10, true, true));
        pending.add(new FakeBatch(11, true, false));
        pending.add(new FakeBatch(12, true, false));
        boolean threw = false;
        try {
            throwingReclaimer.pollAndReclaimNonBlocking(pending);
        } catch (IllegalStateException expected) {
            threw = true;
        }
        check(threw, "release exception propagates to worker fail handler");

        // Simulate PresentWorker retiring two more batches (13 fails, 14 succeeds) before shutdown drain.
        pending.add(new FakeBatch(13, true, false));
        pending.add(new FakeBatch(14, false, false));
        Throwable drainFailure = throwingReclaimer.drainAllBlocking(pending);
        check(released2.equals(List.of(10, 11, 12, 13, 14)),
                "drainAllBlocking drains every remaining deferred and pending batch despite multiple failures");
        check(throwingReclaimer.deferredCount() == 0 && pending.isEmpty(),
                "both deferred and pendingReleases empty after failing drainAllBlocking");
        check(drainFailure instanceof IllegalStateException && drainFailure.getMessage().contains("#11"),
                "first terminal failure preserved");
        check(drainFailure.getSuppressed().length == 1
                && drainFailure.getSuppressed()[0].getMessage().contains("#13"),
                "subsequent terminal failure attached as suppressed");

        // Shared exception instance regression: two batches throwing the exact same Throwable
        // must NOT trigger IllegalArgumentException("Self-suppression not permitted") and must
        // still drain every remaining healthy batch in both deferred and pendingReleases.
        RuntimeException sharedError = new IllegalStateException("shared device-lost exception");
        List<Integer> released3 = new ArrayList<>();
        NonBlockingBatchReclaimer<FakeBatch> sharedErrReclaimer = new NonBlockingBatchReclaimer<>(
                b -> false,
                b -> b.hasOutput,
                b -> {
                    released3.add(b.id);
                    if (b.id == 20 || b.id == 22) {
                        throw sharedError;
                    }
                },
                2,
                3
        );
        pending.add(new FakeBatch(20, true, false));
        pending.add(new FakeBatch(21, true, false));
        sharedErrReclaimer.pollAndReclaimNonBlocking(pending);
        pending.add(new FakeBatch(22, false, false));
        pending.add(new FakeBatch(23, false, false));
        Throwable sharedDrainFailure = sharedErrReclaimer.drainAllBlocking(pending);
        check(sharedDrainFailure == sharedError, "shared exception instance returned cleanly");
        check(sharedDrainFailure.getSuppressed().length == 0, "no self-suppression added");
        check(released3.equals(List.of(20, 21, 22, 23)),
                "remaining healthy batches still drained when two batches share one exception instance");
        check(sharedErrReclaimer.deferredCount() == 0 && pending.isEmpty(),
                "queues empty after shared-exception drainAllBlocking");

        // Pre-teardown recovery & shutdown interrupt hooks are safe no-ops when no native engine is active.
        XeFgFrameGenerationProvider.requestNativeShutdown();
        XeFgFrameGenerationProvider.recoverPendingGpuWorkBeforeShutdown();
        check(true, "requestNativeShutdown and recoverPendingGpuWorkBeforeShutdown no-op without active engine");

        // Verify CommandBufferRingCleanup reflects SuperResolution's real field layout and
        // clears every remaining slot even when individual slot destruction throws.
        CommandBufferRingCleanup.verifyFieldBindings();
        check(true, "CommandBufferRingCleanup field bindings verified against installed SuperResolution JAR");

        String[] fakeSlots = new String[]{null, "cb1", "cb2", "cb3"};
        List<String> destroyedSlots = new ArrayList<>();
        var mForce = CommandBufferRingCleanup.class.getDeclaredMethod("forceDestroySlots", Object[].class, java.util.function.Consumer.class);
        mForce.setAccessible(true);
        Object partialResult = mForce.invoke(null, fakeSlots, (java.util.function.Consumer<String>) s -> {
            destroyedSlots.add(s);
            if ("cb2".equals(s)) {
                throw new IllegalStateException("simulated error on cb2");
            }
        });
        var mCleaned = partialResult.getClass().getDeclaredMethod("cleaned");
        var mFailed = partialResult.getClass().getDeclaredMethod("failed");
        mCleaned.setAccessible(true);
        mFailed.setAccessible(true);
        check((Integer) mCleaned.invoke(partialResult) == 2,
                "forceDestroySlots counts successful cleanups while continuing past errors");
        check((Integer) mFailed.invoke(partialResult) == 1,
                "forceDestroySlots reports failed slot count on partial failure");
        check(destroyedSlots.equals(List.of("cb1", "cb2", "cb3")), "all remaining slots attempted in order");
        check(fakeSlots[1] == null && "cb2".equals(fakeSlots[2]) && fakeSlots[3] == null,
                "succeeded slots cleared while failed slot is preserved for subsequent cleanup");

        Object retryResult = mForce.invoke(null, fakeSlots, (java.util.function.Consumer<String>) s -> {});
        check((Integer) mCleaned.invoke(retryResult) == 1 && (Integer) mFailed.invoke(retryResult) == 0,
                "subsequent pass cleans preserved failed slot with zero remaining failures");
        check(fakeSlots[2] == null, "preserved slot cleared once destroy succeeds");
    }

    private static void testFrameGenerationWorkerHandlesResolution() throws Throwable {
        Class<?> workerClass = Class.forName(
                "io.homo.superresolution.common.presentation.vulkan.FrameGenerationWorker"
        );
        MethodHandles.Lookup workerLookup = MethodHandles.privateLookupIn(workerClass, MethodHandles.lookup());
        FrameGenerationWorkerHandles handles = FrameGenerationWorkerHandles.resolve(workerLookup);
        check(handles != null, "FrameGenerationWorkerHandles resolved cleanly against installed SuperResolution JAR");
        check(handles.createReclaimer(new Object()) != null, "createReclaimer returns valid NonBlockingBatchReclaimer");
    }

    private static final class TestPresentationQueue implements ShutdownAwareQueue {
        private final int capacity;
        private final long graceNanos;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition hasCapacity = lock.newCondition();
        private final java.util.Deque<Integer> weights = new java.util.ArrayDeque<>();
        private boolean closed;
        private int queuedWeight;
        private boolean shutdownRequested;
        private long shutdownRequestedNanos;

        TestPresentationQueue(int capacity, long graceNanos) {
            this.capacity = capacity;
            this.graceNanos = graceNanos;
        }

        void addWeight(int w) {
            lock.lock();
            try {
                weights.addLast(w);
                queuedWeight += w;
            } finally {
                lock.unlock();
            }
        }

        void removeHead() {
            lock.lock();
            try {
                Integer head = weights.pollFirst();
                if (head != null) {
                    queuedWeight -= head;
                    hasCapacity.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        void close() {
            lock.lock();
            try {
                closed = true;
                hasCapacity.signalAll();
            } finally {
                lock.unlock();
            }
        }

        boolean isClosedAndEmpty() {
            lock.lock();
            try {
                return closed && weights.isEmpty() && queuedWeight == 0;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void srXefg$requestShutdownWake() {
            lock.lock();
            try {
                if (!shutdownRequested) {
                    shutdownRequestedNanos = System.nanoTime();
                    shutdownRequested = true;
                }
                hasCapacity.signalAll();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public long srXefg$awaitEmptyForLowLatency() throws InterruptedException {
            long waitedNanos = 0L;
            lock.lockInterruptibly();
            try {
                while (!closed && queuedWeight > 0) {
                    long start = System.nanoTime();
                    try {
                        hasCapacity.await();
                    } finally {
                        waitedNanos += Math.max(0L, System.nanoTime() - start);
                    }
                }
            } finally {
                lock.unlock();
            }
            return waitedNanos;
        }

        void awaitCapacityFor(int requiredCapacity, CountDownLatch enteredWait) throws InterruptedException {
            lock.lockInterruptibly();
            try {
                while (!closed && capacity - queuedWeight < requiredCapacity) {
                    if (enteredWait != null) {
                        enteredWait.countDown();
                    }
                    if (!shutdownRequested) {
                        hasCapacity.await();
                    } else {
                        PresentationQueueShutdown.awaitCapacityDuringShutdown(
                                hasCapacity,
                                shutdownRequestedNanos,
                                graceNanos
                        );
                    }
                }
                if (closed) {
                    throw new IllegalStateException("Frame queue is closed");
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private static void testPresentationQueueShutdownBackpressure() throws Throwable {
        Class<?> presenterClass = Class.forName(
                "io.homo.superresolution.common.presentation.vulkan.AsyncFramePresenter"
        );
        MethodHandles.Lookup presenterLookup = MethodHandles.privateLookupIn(presenterClass, MethodHandles.lookup());
        var pqGetter = PresentationQueueShutdown.bindPresentationQueueGetter(presenterLookup);
        var gqGetter = PresentationQueueShutdown.bindGenerationQueueGetter(presenterLookup);
        check(pqGetter != null, "AsyncFramePresenter.presentationQueue getter bound cleanly against SuperResolution JAR");
        check(gqGetter != null, "AsyncFramePresenter.generationQueue getter bound cleanly against SuperResolution JAR");

        // Verify low-latency presentationQueue capacity tightening:
        // FG=OFF (1) untouched; X2 (2), X3 (3), X4 (4), X6 (6) all require full capacity (6) -> max 1 batch.
        check(PresentationQueueShutdown.effectiveAwaitCapacity(1, 6) == 1, "FG=OFF requiredCapacity=1 untouched");
        check(PresentationQueueShutdown.effectiveAwaitCapacity(2, 6) == 6, "X2 requiredCapacity=2 tightened to 6 (max 1 batch)");
        check(PresentationQueueShutdown.effectiveAwaitCapacity(3, 6) == 6, "X3 requiredCapacity=3 tightened to 6 (max 1 batch)");
        check(PresentationQueueShutdown.effectiveAwaitCapacity(4, 6) == 6, "X4 requiredCapacity=4 tightened to 6 (max 1 batch)");
        check(PresentationQueueShutdown.effectiveAwaitCapacity(6, 6) == 6, "X6 requiredCapacity=6 stays 6");
        check(PresentationQueueShutdown.effectiveAwaitCapacity(0, 6) == 0, "invalid requiredCapacity=0 passes through for validation");

        // Verify generationQueue low-latency empty drain wakes on removeHead AND wakes cleanly on close() without throwing.
        TestPresentationQueue genQueue = new TestPresentationQueue(2, PresentationQueueShutdown.DEFAULT_SHUTDOWN_GRACE_NANOS);
        genQueue.addWeight(1);
        java.util.concurrent.atomic.AtomicLong genWaitNanos = new java.util.concurrent.atomic.AtomicLong(-1L);
        Thread genWaiter = new Thread(() -> genWaitNanos.set(PresentationQueueShutdown.awaitEmptyForLowLatency(genQueue)));
        genWaiter.start();
        Thread.sleep(30L);
        check(genWaiter.isAlive(), "render thread waits for generationQueue to empty under FG=ON low-latency pacing");
        genQueue.removeHead();
        genWaiter.join(1000L);
        check(!genWaiter.isAlive() && genWaitNanos.get() > 0L,
                "awaitEmptyForLowLatency returns positive waited nanos once generationQueue empties");

        TestPresentationQueue closingGenQueue = new TestPresentationQueue(2, PresentationQueueShutdown.DEFAULT_SHUTDOWN_GRACE_NANOS);
        closingGenQueue.addWeight(1);
        Thread closeWaiter = new Thread(() -> PresentationQueueShutdown.awaitEmptyForLowLatency(closingGenQueue));
        closeWaiter.start();
        Thread.sleep(20L);
        closingGenQueue.close();
        closeWaiter.join(1000L);
        check(!closeWaiter.isAlive(), "awaitEmptyForLowLatency unblocks cleanly when generationQueue closes on failure/shutdown");

        // Case 1: Healthy shutdown under X4 backpressure (capacity 6, head batch weight 4).
        // PresentWorker retires the head batch 40 ms after shutdown starts -> FGWorker wakes cleanly with NO exception.
        TestPresentationQueue healthyQueue = new TestPresentationQueue(6, PresentationQueueShutdown.DEFAULT_SHUTDOWN_GRACE_NANOS);
        healthyQueue.addWeight(4);
        CountDownLatch healthyWaiting = new CountDownLatch(1);
        AtomicReference<Throwable> healthyError = new AtomicReference<>();
        Thread healthyFg = new Thread(() -> {
            try {
                healthyQueue.awaitCapacityFor(4, healthyWaiting);
            } catch (Throwable t) {
                healthyError.set(t);
            }
        }, "Test-Healthy-FG");
        healthyFg.start();
        check(healthyWaiting.await(2, TimeUnit.SECONDS), "healthy FG worker entered awaitCapacityFor(4)");
        PresentationQueueShutdown.requestShutdown(healthyQueue);
        Thread.sleep(40L);
        healthyQueue.removeHead();
        healthyFg.join(2000L);
        check(!healthyFg.isAlive() && healthyError.get() == null,
                "healthy shutdown completes awaitCapacityFor without false timeout exception");

        // Case 2: Faulted X4 head batch (weight 4) stays pinned at head of capacity-6 presentationQueue
        // because PresentWorker is blocked waiting on an unsignaled done fence (never entered JNI on Frame N+1).
        // Signaling PresentationQueueShutdown must wake FGWorker out of awaitCapacityFor(4), enter terminal
        // recovery to signal done, unblock PresentWorker to remove the head batch, and join both < 2000 ms.
        TestPresentationQueue faultQueue = new TestPresentationQueue(6, PresentationQueueShutdown.DEFAULT_SHUTDOWN_GRACE_NANOS);
        faultQueue.addWeight(4);
        CountDownLatch doneFence = new CountDownLatch(1);
        CountDownLatch presentBlocked = new CountDownLatch(1);
        CountDownLatch fgBlockedInQueue = new CountDownLatch(1);
        AtomicBoolean recoveryRan = new AtomicBoolean(false);
        AtomicReference<Throwable> fgCaught = new AtomicReference<>();

        Thread presentWorker = new Thread(() -> {
            try {
                presentBlocked.countDown();
                // Simulates PresentWorker.releaseBatch() waiting on uncommitted blit VkFence -> doneSem.
                doneFence.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                faultQueue.removeHead();
            }
        }, "Test-Fault-Present");

        Thread fgWorker = new Thread(() -> {
            try {
                faultQueue.awaitCapacityFor(4, fgBlockedInQueue);
            } catch (Throwable t) {
                fgCaught.set(t);
                // Matches FrameGenerationWorker.runLoop() catch/finally shutdown sequence:
                // presentationQueue.close() -> srXefg$markTerminalShutdown() -> native recovery -> awaitPresentTermination.
                faultQueue.close();
                recoveryRan.set(true);
                doneFence.countDown();
                try {
                    presentWorker.join(1500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "Test-Fault-FG");

        presentWorker.start();
        fgWorker.start();
        check(presentBlocked.await(2, TimeUnit.SECONDS), "faulted PresentWorker blocked on stalled done fence");
        check(fgBlockedInQueue.await(2, TimeUnit.SECONDS), "FGWorker blocked in presentationQueue.awaitCapacityFor(4)");
        Thread.sleep(30L);
        check(fgWorker.isAlive() && presentWorker.isAlive(), "both workers parked before shutdown signal");

        long shutdownStart = System.nanoTime();
        PresentationQueueShutdown.requestShutdown(faultQueue);
        fgWorker.join(2000L);
        presentWorker.join(2000L);
        long shutdownElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - shutdownStart);

        check(!fgWorker.isAlive() && !presentWorker.isAlive(),
                "both FGWorker and PresentWorker terminated after shutdown wake under X4 queue backpressure");
        check(fgCaught.get() instanceof IllegalStateException
                        && fgCaught.get().getMessage().contains("timed out during shutdown"),
                "FGWorker exited awaitCapacityFor via shutdown grace timeout");
        check(recoveryRan.get(), "terminal done recovery ran after waking from presentationQueue backpressure");
        check(faultQueue.isClosedAndEmpty(), "faulted head batch retired and presentationQueue closed/empty");
        check(shutdownElapsedMs < 1500L,
                "stalled X4 presentation-queue shutdown finished within 2000 ms join budget (actual=" + shutdownElapsedMs + " ms)");
    }

    private static void testPresentPacerClampAndBinding() throws Throwable {
        Class<?> pacerClass = Class.forName(
                "io.homo.superresolution.common.presentation.vulkan.PresentPacer"
        );
        MethodHandles.Lookup pacerLookup = MethodHandles.privateLookupIn(pacerClass, MethodHandles.lookup());
        PresentPacerClamp.ClockReader clockReader = PresentPacerClamp.bindClockReader(pacerLookup);
        check(clockReader != null, "PresentPacer.clock reader bound cleanly against installed SuperResolution JAR");

        long interval = 6_000_000L; // 6 ms (X4 at ~42 real FPS)
        // FG=OFF (nextDeadline == 0): always no-op.
        check(PresentPacerClamp.clampBeginBatchDeadline(0L, 100_000_000L) == 0L,
                "clampBeginBatchDeadline leaves FG=OFF deadline=0 untouched");
        check(PresentPacerClamp.clampAdvanceDeadline(0L, interval, 100_000_000L) == 0L,
                "clampAdvanceDeadline leaves FG=OFF deadline=0 untouched");

        // On-time batch (GPU finished before nextDeadline): preserves phase-locked cadence.
        check(PresentPacerClamp.clampBeginBatchDeadline(48_000_000L, 46_000_000L) == 48_000_000L,
                "on-time GPU blit keeps exact phase-locked nextDeadline");

        // Late batch (GPU finished 20 ms after nextDeadline): re-anchors to now to prevent IMMEDIATE burst.
        check(PresentPacerClamp.clampBeginBatchDeadline(24_000_000L, 44_000_000L) == 44_000_000L,
                "late GPU blit re-anchors beginBatch deadline to now instead of bursting");

        // On-time advance: present took 0.2 ms -> remaining 5.8 ms >= 3.0 ms -> exact zero-drift advance.
        check(PresentPacerClamp.clampAdvanceDeadline(56_000_000L, interval, 50_200_000L) == 56_000_000L,
                "on-time advance keeps zero-drift deadline");

        // Late advance: blit/present finished at 55.5 ms -> only 0.5 ms left (< 3.0 ms) -> clamp to now + interval.
        check(PresentPacerClamp.clampAdvanceDeadline(56_000_000L, interval, 55_500_000L) == 61_500_000L,
                "late frame advance restores full interval gap to prevent generated-frame overwrite");
    }

    private static void testAsciiNativePath() throws Exception {
        Path tempRoot = Files.createTempDirectory("sr-xefg-ascii-test");
        Path redirected = null;
        try {
            Path asciiDir = AsciiNativePath.resolveAsciiCacheRoot().resolve("test-instance").resolve("libraries");
            check(AsciiNativePath.isPureAscii(asciiDir), "pure ASCII path detected");
            check(AsciiNativePath.ensureAsciiDirectory(asciiDir, "sr-libraries", false).equals(asciiDir),
                    "pure ASCII path returned untouched");
            Path cnDir = tempRoot.resolve("\u6d4b\u8bd5\u76ee\u5f55").resolve("libraries");
            check(!AsciiNativePath.isPureAscii(cnDir), "Chinese path detected as non-ASCII");
            Files.createDirectories(cnDir);
            byte[] payload = "nvngx-dlss-bytes".getBytes(StandardCharsets.UTF_8);
            Files.write(cnDir.resolve("nvngx_dlss.dll"), payload);

            redirected = AsciiNativePath.ensureAsciiDirectory(cnDir, "sr-libraries", true);
            check(AsciiNativePath.isPureAscii(redirected), "redirected path is strictly pure ASCII: " + redirected);
            check(!redirected.equals(cnDir), "Chinese path redirected away from original");
            check(Files.isRegularFile(redirected.resolve("nvngx_dlss.dll")),
                    "pre-installed DLL mirrored into pure-ASCII cache");
            check(Files.size(redirected.resolve("nvngx_dlss.dll")) == payload.length,
                    "mirrored DLL size matches source");
            check(AsciiNativePath.ensureAsciiDirectory(cnDir, "sr-libraries", true).equals(redirected),
                    "redirection path is deterministic across calls");
        } finally {
            deleteTree(tempRoot);
            if (redirected != null && redirected.getParent() != null) {
                deleteTree(redirected.getParent());
            }
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(bytes);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        }
    }
}
