package local.srxefg.provider;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchInput;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchResult;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationExecutionModel;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationProvider;
import io.homo.superresolution.api.registry.framegeneration.ProviderInputSnapshot;
import io.homo.superresolution.common.config.SuperResolutionConfig;
import io.homo.superresolution.common.framegeneration.FrameGenerationMode;
import io.homo.superresolution.common.framegeneration.constants.FrameGenerationConstants;
import io.homo.superresolution.common.presentation.capture.FrameResources;
import io.homo.superresolution.core.graphics.vulkan.VulkanDevice;
import io.homo.superresolution.core.graphics.vulkan.VulkanQueue;
import io.homo.superresolution.core.graphics.vulkan.VulkanTexture;
import local.srxefg.nativebridge.XeFgNativeBridge;
import local.srxefg.nativebridge.XeFgRuntimeExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native {@link FrameGenerationProvider} implementing SuperResolution's
 * {@link FrameGenerationExecutionModel#APPLICATION_MANAGED_ASYNC} pipeline
 * backed by TensorCore XeFG ({@code f5low.dll} frames-only API).
 */
public final class XeFgFrameGenerationProvider implements FrameGenerationProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger("SR-XeFG");

    // VK_IMAGE_LAYOUT_UNDEFINED / SHADER_READ_ONLY_OPTIMAL / TRANSFER_SRC_OPTIMAL
    private static final int VK_IMAGE_LAYOUT_UNDEFINED = 0;
    private static final int VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL = 5;
    private static final int VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL = 6;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;
    private static final int SHUTDOWN_RECOVERY_TIMEOUT_MS = 1000;
    private static final long SLOW_DISPATCH_WARN_NANOS = 20_000_000L;
    private static final long SLOW_DISPATCH_LOG_INTERVAL_NANOS = 5_000_000_000L;

    private static final Set<XeFgFrameGenerationProvider> ACTIVE_PROVIDERS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private final XeFgTexturePool texturePool = new XeFgTexturePool();
    private final int[] nativeOut = new int[XeFgNativeBridge.OUT_ARRAY_LEN];
    private final AtomicBoolean pendingHistoryReset = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();

    private volatile boolean permanentlyUnavailable;
    private volatile int maxGenerated = XeFgNativeBridge.MAX_GENERATED;

    private long nativeHandle;
    private VulkanDevice boundDevice;
    private long nextFrameId = 1L;
    private int consecutiveErrors;
    private boolean loggedReady;
    private boolean loggedHudlessState;
    private long steadyDispatchCount;
    private long lastSlowDispatchLogNanos;

    @Override
    public FrameGenerationExecutionModel executionModel() {
        return FrameGenerationExecutionModel.APPLICATION_MANAGED_ASYNC;
    }

    @Override
    public void initialize() {
        texturePool.resetForReinit();
        if (!XeFgRuntimeExtractor.ensureLoaded()) {
            permanentlyUnavailable = true;
            LOGGER.warn("SR-XeFG runtime unavailable during initialize(): {}", XeFgRuntimeExtractor.getFailureReason());
        } else {
            LOGGER.info("SR-XeFG provider initialized (native engine will bind lazily to SuperResolution VulkanDevice)");
        }
    }

    @Override
    public boolean isDependenciesSatisfied() {
        return XeFgRuntimeExtractor.isWindowsX64() && XeFgRuntimeExtractor.ensureLoaded();
    }

    @Override
    public boolean isAvailable() {
        return !permanentlyUnavailable && isDependenciesSatisfied();
    }

    @Override
    public int supportedGeneratedFrameCount() {
        return isAvailable() ? maxGenerated : 0;
    }

    @Override
    public int presentationManagedGeneratedFrameCount(FrameGenerationMode mode) {
        if (mode == null || !mode.isEnabled() || !isAvailable()) {
            return 0;
        }
        int cap = supportedGeneratedFrameCount();
        if (mode == FrameGenerationMode.AUTO) {
            return Math.min(1, cap);
        }
        return Math.min(Math.max(mode.generatedFrameCount(), 0), cap);
    }

    @Override
    public ProviderInputSnapshot captureInputSnapshot(
            String providerId,
            FrameResources frameResources,
            FrameGenerationConstants constants,
            FrameGenerationMode mode
    ) {
        boolean reset = constants == null || constants.reset() != 0;
        return ProviderInputSnapshot.of(
                providerId,
                frameResources != null ? frameResources.logicalFrameIndex() : 0,
                mode != null ? mode : FrameGenerationMode.OFF,
                constants,
                reset
        );
    }

    @Override
    public FrameGenerationDispatchResult dispatchAsync(FrameGenerationDispatchInput input) {
        if (input == null) {
            return FrameGenerationDispatchResult.failed("Dispatch input is null");
        }
        if (permanentlyUnavailable) {
            return FrameGenerationDispatchResult.failed("SR-XeFG provider permanently unavailable");
        }

        int outW = input.outputWidth();
        int outH = input.outputHeight();
        if (outW <= 0 || outH <= 0) {
            return FrameGenerationDispatchResult.failed("Invalid output extent " + outW + "x" + outH);
        }

        FrameResources resources = input.frameResources();
        ProviderInputSnapshot snapshot = input.providerInputSnapshot();
        FrameGenerationConstants constants = snapshot != null ? snapshot.constants() : null;
        if (resources == null || !resources.hasFinalColor() || !resources.hasDepth() || !resources.hasMotionVector() || constants == null) {
            pendingHistoryReset.set(true);
            return FrameGenerationDispatchResult.failed("Missing required color/depth/motion/constants for XeFG");
        }

        VulkanDevice device = input.device();
        if (device == null) {
            return FrameGenerationDispatchResult.failed("VulkanDevice is null");
        }

        if (!ensureNativeEngine(device)) {
            return FrameGenerationDispatchResult.failed("Failed to initialize SR-XeFG native engine");
        }

        int requested = Math.min(input.requestedGeneratedFrameCount(), maxGenerated);
        long[] cmdBuffers = input.dispatchCommandBuffers();
        if (requested <= 0 || cmdBuffers == null || cmdBuffers.length < requested) {
            return FrameGenerationDispatchResult.failed("Invalid requested generated frame count or command buffers");
        }

        VulkanTexture finalColor = resources.finalColorVulkanTexture();
        VulkanTexture hudless = resources.hasHudlessColor() ? resources.hudlessColorVulkanTexture() : null;
        VulkanTexture depth = resources.depthVulkanTexture();
        VulkanTexture motion = resources.motionVectorVulkanTexture();
        if (finalColor == null || depth == null || motion == null) {
            return FrameGenerationDispatchResult.failed("Null VulkanTexture in FrameResources");
        }

        // FrameTextureResource.copyFrom() always flips Y and sets TRANSFER_SRC_OPTIMAL(6),
        // whereas FrameTextureResource.borrow() (borrowing DLSS's R32F depth and RG16F motion)
        // leaves VulkanTexture.currentLayout at 0 and only flips Y when SuperResolutionConfig's
        // flip_vk_gl_interop_resources_y is enabled. When disabled, auto-flip borrowed depth &
        // motion in sr_xefg_native so they stay aligned with top-down finalColor/hudless.
        int rawDepthLayout = depth.getCurrentLayout();
        int rawMotionLayout = motion.getCurrentLayout();
        int finalColorLayout = resolveInputLayout(finalColor.getCurrentLayout(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        int hudlessLayout = hudless != null
                ? resolveInputLayout(hudless.getCurrentLayout(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                : 0;
        int depthLayout = resolveInputLayout(rawDepthLayout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        int motionLayout = resolveInputLayout(rawMotionLayout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        boolean interopFlippedY = SuperResolutionConfig.isFlipVkGlInteropResourcesY();
        boolean flipDepthY = shouldFlipBorrowedInputY(rawDepthLayout, interopFlippedY)
                && depth.getTextureFormat().vk() == 100; // VK_FORMAT_R32_SFLOAT
        boolean flipMotionY = shouldFlipBorrowedInputY(rawMotionLayout, interopFlippedY);

        if (!loggedHudlessState) {
            loggedHudlessState = true;
            LOGGER.info(
                    "SR-XeFG first frame inputs: color={}x{} fmt={} layout={} (raw={}), hudless={}, depth={}x{} fmt={} layout={} (raw={}, flipY={}), motion={}x{} fmt={} layout={} (raw={}, flipY={}), interopFlipY={}, output={}x{}",
                    finalColor.getWidth(), finalColor.getHeight(), finalColor.getTextureFormat(), finalColorLayout, finalColor.getCurrentLayout(),
                    hudless != null ? (hudless.getWidth() + "x" + hudless.getHeight() + " fmt=" + hudless.getTextureFormat() + " layout=" + hudlessLayout + " (raw=" + hudless.getCurrentLayout() + ")") : "none",
                    depth.getWidth(), depth.getHeight(), depth.getTextureFormat(), depthLayout, rawDepthLayout, flipDepthY,
                    motion.getWidth(), motion.getHeight(), motion.getTextureFormat(), motionLayout, rawMotionLayout, flipMotionY,
                    interopFlippedY, outW, outH
            );
        }

        XeFgTexturePool.Slot slot = texturePool.acquire(device, outW, outH);
        slot.snapshotLayouts();
        int realLayout = slot.real.getCurrentLayout();

        // Convert SuperResolution's normalized UV motionVectorScale (1.0f) to pixel-space scale
        // expected by f5low_frames.h ("pixels = value * scale in motion's own size").
        float mvScaleX = resolveMotionScale(constants.motionVectorScaleX(), motion.getWidth());
        float mvScaleY = resolveMotionScale(constants.motionVectorScaleY(), motion.getHeight());
        boolean depthInverted = constants.depthInverted() != 0;
        boolean motionJittered = constants.motionVectorsJittered() != 0;
        boolean resetHistory = pendingHistoryReset.getAndSet(false)
                || snapshot.historyResetRequested()
                || constants.reset() != 0;
        long frameId = nextFrameId++;

        VulkanQueue fgQueue = device.requireFgQueue();
        int rc;
        long dispatchStartNs = System.nanoTime();
        long lockAcquiredNs;
        long nativeEndNs;
        synchronized (fgQueue.submitLock()) {
            lockAcquiredNs = System.nanoTime();
            rc = XeFgNativeBridge.nativeDispatchFrame(
                    nativeHandle,
                    cmdBuffers,
                    requested,
                    outW,
                    outH,
                    XeFgTexturePool.OUTPUT_TEXTURE_FORMAT.vk(),
                    finalColor.handle(),
                    finalColor.getTextureFormat().vk(),
                    finalColorLayout,
                    finalColor.getWidth(),
                    finalColor.getHeight(),
                    hudless != null ? hudless.handle() : 0L,
                    hudless != null ? hudless.getTextureFormat().vk() : 0,
                    hudlessLayout,
                    hudless != null ? hudless.getWidth() : 0,
                    hudless != null ? hudless.getHeight() : 0,
                    depth.handle(),
                    depth.getTextureFormat().vk(),
                    depthLayout,
                    depth.getWidth(),
                    depth.getHeight(),
                    motion.handle(),
                    motion.getTextureFormat().vk(),
                    motionLayout,
                    motion.getWidth(),
                    motion.getHeight(),
                    slot.genHandles,
                    slot.genLayouts,
                    slot.real.handle(),
                    realLayout,
                    mvScaleX,
                    mvScaleY,
                    constants.jitterOffsetX(),
                    constants.jitterOffsetY(),
                    constants.cameraNear(),
                    constants.cameraFar(),
                    constants.cameraFov(),
                    depthInverted,
                    motionJittered,
                    resetHistory,
                    frameId,
                    flipDepthY,
                    flipMotionY,
                    nativeOut
            );
            nativeEndNs = System.nanoTime();
        }
        long lockWaitNs = lockAcquiredNs - dispatchStartNs;
        long nativeElapsedNs = nativeEndNs - lockAcquiredNs;
        long dispatchElapsedNs = nativeEndNs - dispatchStartNs;

        if (rc < 0) {
            steadyDispatchCount = 0L;
            texturePool.release(slot);
            pendingHistoryReset.set(true);
            consecutiveErrors++;
            String err = XeFgNativeBridge.nativeGetLastError(nativeHandle);
            LOGGER.warn("SR-XeFG nativeDispatchFrame failed (rc={}, count={}): {}", rc, consecutiveErrors, err);
            if (rc == XeFgNativeBridge.SR_XEFG_ERR_UNSUPPORTED
                    || rc == XeFgNativeBridge.SR_XEFG_ERR_DEVICE
                    || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                permanentlyUnavailable = true;
                LOGGER.error("SR-XeFG disabling provider after fatal/repeated native errors: {}", err);
            }
            return FrameGenerationDispatchResult.failed("SR-XeFG native error " + rc + ": " + err);
        }

        consecutiveErrors = 0;
        int actualGenerated = Math.max(0, Math.min(nativeOut[XeFgNativeBridge.OUT_ACTUAL_GENERATED], requested));
        boolean usedReal = nativeOut[XeFgNativeBridge.OUT_USED_REAL_OUTPUT] != 0;
        FrameGenerationDispatchResult.HistoryDisposition disposition =
                mapHistoryDisposition(nativeOut[XeFgNativeBridge.OUT_HISTORY_DISPOSITION]);

        if (resetHistory || disposition != FrameGenerationDispatchResult.HistoryDisposition.UNCHANGED) {
            steadyDispatchCount = 0L;
        } else {
            steadyDispatchCount++;
            if (steadyDispatchCount >= 4L && dispatchElapsedNs >= SLOW_DISPATCH_WARN_NANOS) {
                if (nativeEndNs - lastSlowDispatchLogNanos >= SLOW_DISPATCH_LOG_INTERVAL_NANOS) {
                    lastSlowDispatchLogNanos = nativeEndNs;
                    LOGGER.warn(
                            "SR-XeFG slow steady-state dispatch: total={} ms (lockWait={} ms, native={} ms, frameId={}, requested={}, actual={}, f5lowRc={})",
                            String.format(java.util.Locale.ROOT, "%.2f", dispatchElapsedNs / 1_000_000.0),
                            String.format(java.util.Locale.ROOT, "%.2f", lockWaitNs / 1_000_000.0),
                            String.format(java.util.Locale.ROOT, "%.2f", nativeElapsedNs / 1_000_000.0),
                            frameId,
                            requested,
                            actualGenerated,
                            nativeOut[XeFgNativeBridge.OUT_F5LOW_RESULT]
                    );
                }
            }
        }

        if (!loggedReady && actualGenerated > 0) {
            loggedReady = true;
            LOGGER.info(
                    "SR-XeFG TensorCore generation active: sm_{}, generated={} frame(s)/game frame ({}x{}), f5lowRc={}",
                    XeFgNativeBridge.nativeGetGpuSm(nativeHandle),
                    actualGenerated,
                    outW,
                    outH,
                    nativeOut[XeFgNativeBridge.OUT_F5LOW_RESULT]
            );
        }

        if (actualGenerated == 0 && !usedReal) {
            texturePool.release(slot);
            XeFgOutputLease emptyLease = XeFgOutputLease.empty(
                    outW,
                    outH,
                    XeFgTexturePool.OUTPUT_TEXTURE_FORMAT.vk(),
                    () -> pendingHistoryReset.set(true)
            );
            return FrameGenerationDispatchResult.success(0, emptyLease, disposition);
        }

        slot.markWrittenLayouts(actualGenerated, usedReal, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        List<VulkanTexture> genList = actualGenerated > 0 ? slot.generatedSlice(actualGenerated) : List.of();
        VulkanTexture realTex = usedReal ? slot.real : null;
        XeFgOutputLease lease = new XeFgOutputLease(
                genList,
                realTex,
                slot.outputKey,
                () -> texturePool.release(slot),
                () -> {
                    slot.restorePreDispatchLayouts();
                    texturePool.release(slot);
                    pendingHistoryReset.set(true);
                }
        );
        return FrameGenerationDispatchResult.success(actualGenerated, lease, disposition);
    }

    @Override
    public void disable() {
        // Thread-safe: disable() may be invoked from the render/present thread while
        // SR-FrameGeneration-FG is running dispatchAsync(). Avoid cross-thread JNI calls.
        pendingHistoryReset.set(true);
    }

    @Override
    public void shutdownOnFrameGenerationThread() {
        destroyNativeAndPool();
    }

    @Override
    public void shutdown() {
        destroyNativeAndPool();
    }

    /**
     * Signals any active native engine (wait-free Win32 manual-reset event) so an
     * in-progress JNI {@code waitForDone()} wakes immediately when {@code AsyncFramePresenter}
     * starts closing or shutting down, staying well inside its 2000 ms thread-join budget.
     */
    public static void requestNativeShutdown() {
        for (XeFgFrameGenerationProvider provider : ACTIVE_PROVIDERS) {
            provider.requestShutdownInstance();
        }
    }

    private void requestShutdownInstance() {
        synchronized (lifecycleLock) {
            if (nativeHandle != 0L) {
                try {
                    XeFgNativeBridge.nativeRequestShutdown(nativeHandle);
                } catch (Throwable t) {
                    LOGGER.warn("SR-XeFG nativeRequestShutdown failed", t);
                }
            }
        }
    }

    /**
     * Invoked on {@code SR-FrameGeneration-FG} immediately after {@code presentationQueue.close()}
     * and BEFORE {@code awaitPresentTermination()} / {@code releasePendingBatches()}, ensuring any
     * stalled D3D12 {@code done} fence is recovered without freeing in-use Vulkan textures first.
     */
    public static void recoverPendingGpuWorkBeforeShutdown() {
        for (XeFgFrameGenerationProvider provider : ACTIVE_PROVIDERS) {
            provider.recoverPendingDoneInstance();
        }
    }

    private void recoverPendingDoneInstance() {
        synchronized (lifecycleLock) {
            if (nativeHandle == 0L) {
                return;
            }
            try {
                int rc = XeFgNativeBridge.nativeRecoverPendingDone(nativeHandle, SHUTDOWN_RECOVERY_TIMEOUT_MS);
                if (rc != XeFgNativeBridge.SR_XEFG_OK) {
                    permanentlyUnavailable = true;
                    LOGGER.warn(
                            "SR-XeFG pre-teardown pending done recovery returned rc={}: {}",
                            rc,
                            XeFgNativeBridge.nativeGetLastError(nativeHandle)
                    );
                }
            } catch (Throwable t) {
                LOGGER.warn("SR-XeFG pre-teardown pending done recovery failed", t);
            }
        }
    }

    private boolean ensureNativeEngine(VulkanDevice device) {
        synchronized (lifecycleLock) {
            if (nativeHandle != 0L && boundDevice == device) {
                return true;
            }
            if (nativeHandle != 0L) {
                destroyNativeAndPoolLocked();
                texturePool.resetForReinit();
            }
            if (!XeFgRuntimeExtractor.ensureLoaded()) {
                permanentlyUnavailable = true;
                return false;
            }
            Path runtimeDir = XeFgRuntimeExtractor.getRuntimeDir();
            if (runtimeDir == null) {
                permanentlyUnavailable = true;
                return false;
            }

            VulkanQueue fgQueue = device.requireFgQueue();
            long handle = XeFgNativeBridge.nativeInit(
                    device.getVkInstance().address(),
                    device.getPhysicalDevice().address(),
                    device.getVkDevice().address(),
                    fgQueue.getQueue().address(),
                    fgQueue.getQueueFamilyIndex(),
                    runtimeDir.toString(),
                    XeFgNativeBridge.MAX_GENERATED
            );
            if (handle == 0L) {
                String err = XeFgNativeBridge.nativeGetLastInitError();
                LOGGER.error("SR-XeFG nativeInit failed: {}", err);
                permanentlyUnavailable = true;
                return false;
            }

            nativeHandle = handle;
            boundDevice = device;
            ACTIVE_PROVIDERS.add(this);
            pendingHistoryReset.set(false);
            int reportedMax = XeFgNativeBridge.nativeGetMaxGenerated(handle);
            if (reportedMax >= 1 && reportedMax <= XeFgNativeBridge.MAX_GENERATED) {
                maxGenerated = reportedMax;
            }
            int sm = XeFgNativeBridge.nativeGetGpuSm(handle);
            LOGGER.info("SR-XeFG native engine created on VulkanDevice (sm_{}, maxGenerated={})", sm, maxGenerated);
            return true;
        }
    }

    private void destroyNativeAndPool() {
        synchronized (lifecycleLock) {
            destroyNativeAndPoolLocked();
        }
    }

    private void destroyNativeAndPoolLocked() {
        ACTIVE_PROVIDERS.remove(this);
        long handle = nativeHandle;
        nativeHandle = 0L;
        boundDevice = null;
        loggedReady = false;
        steadyDispatchCount = 0L;
        lastSlowDispatchLogNanos = 0L;
        pendingHistoryReset.set(true);
        if (handle != 0L) {
            try {
                XeFgNativeBridge.nativeDestroy(handle);
            } catch (Throwable t) {
                LOGGER.warn("Error destroying SR-XeFG native engine", t);
            }
        }
        texturePool.destroyAll();
    }

    static int resolveInputLayout(int reportedLayout, int fallbackLayout) {
        return reportedLayout != VK_IMAGE_LAYOUT_UNDEFINED ? reportedLayout : fallbackLayout;
    }

    static boolean shouldFlipBorrowedInputY(int rawReportedLayout, boolean interopFlippedY) {
        return !interopFlippedY && rawReportedLayout != VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    }

    static float resolveMotionScale(float rawScale, int dimensionPx) {
        if (!Float.isFinite(rawScale) || rawScale == 0.0f) {
            return (float) dimensionPx;
        }
        return Math.abs(rawScale) <= 2.0f ? rawScale * (float) dimensionPx : rawScale;
    }

    static FrameGenerationDispatchResult.HistoryDisposition mapHistoryDisposition(int code) {
        return switch (code) {
            case XeFgNativeBridge.HISTORY_SEEDED -> FrameGenerationDispatchResult.HistoryDisposition.SEEDED;
            case XeFgNativeBridge.HISTORY_RESET -> FrameGenerationDispatchResult.HistoryDisposition.RESET;
            default -> FrameGenerationDispatchResult.HistoryDisposition.UNCHANGED;
        };
    }
}
