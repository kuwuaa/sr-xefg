package local.srxefg.nativebridge;

/**
 * Locked JNI bridge matching {@code native/include/sr_xefg_contract.h}.
 * Do not rename this class, package, or any native method signature without
 * updating {@code sr_xefg_native.dll} in lockstep.
 */
public final class XeFgNativeBridge {
    public static final int SR_XEFG_OK = 0;
    public static final int SR_XEFG_NOT_READY = 1;
    public static final int SR_XEFG_ERR_ARGUMENT = -1;
    public static final int SR_XEFG_ERR_UNSUPPORTED = -2;
    public static final int SR_XEFG_ERR_LOAD = -3;
    public static final int SR_XEFG_ERR_INTEROP = -4;
    public static final int SR_XEFG_ERR_DEVICE = -5;
    public static final int SR_XEFG_ERR_INTERNAL = -6;

    public static final int HISTORY_UNCHANGED = 0;
    public static final int HISTORY_SEEDED = 1;
    public static final int HISTORY_RESET = 2;

    public static final int MAX_GENERATED = 5;

    public static final int OUT_ACTUAL_GENERATED = 0;
    public static final int OUT_USED_REAL_OUTPUT = 1;
    public static final int OUT_HISTORY_DISPOSITION = 2;
    public static final int OUT_F5LOW_RESULT = 3;
    public static final int OUT_ARRAY_LEN = 4;

    private XeFgNativeBridge() {
    }

    public static native long nativeInit(
            long vkInstance,
            long vkPhysicalDevice,
            long vkDevice,
            long vkFgQueue,
            int fgQueueFamilyIndex,
            String runtimeDir,
            int maxGenerated
    );

    public static native String nativeGetLastInitError();

    public static native int nativeGetBuildStatus(long handle);

    public static native int nativeGetGpuSm(long handle);

    public static native int nativeGetMaxGenerated(long handle);

    public static native int nativeDispatchFrame(
            long handle,
            long[] cmdBuffers,
            int requestedGenerated,
            int outputWidth,
            int outputHeight,
            int outputVkFormat,
            long finalColorImage,
            int finalColorVkFormat,
            int finalColorLayout,
            int finalColorWidth,
            int finalColorHeight,
            long hudlessImage,
            int hudlessVkFormat,
            int hudlessLayout,
            int hudlessWidth,
            int hudlessHeight,
            long depthImage,
            int depthVkFormat,
            int depthLayout,
            int depthWidth,
            int depthHeight,
            long motionImage,
            int motionVkFormat,
            int motionLayout,
            int motionWidth,
            int motionHeight,
            long[] genOutImages,
            int[] genOutLayouts,
            long realOutImage,
            int realOutLayout,
            float motionScaleX,
            float motionScaleY,
            float jitterX,
            float jitterY,
            float cameraNear,
            float cameraFar,
            float cameraFovY,
            boolean depthInverted,
            boolean motionJittered,
            boolean resetHistory,
            long frameId,
            boolean flipDepthY,
            boolean flipMotionY,
            int[] outResult
    );

    public static native String nativeGetLastError(long handle);

    public static native void nativeResetHistory(long handle);

    public static native void nativeRequestShutdown(long handle);

    public static native int nativeRecoverPendingDone(long handle, int timeoutMs);

    public static native void nativeDestroy(long handle);
}
