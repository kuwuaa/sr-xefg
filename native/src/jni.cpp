#include <windows.h>
#include <jni.h>
#include "sr_xefg_contract.h"
#include <array>
#include <cstdio>
#include <mutex>
#include <string>
#include <vector>

namespace {
std::mutex initMutex;
char initError[768]{};

void setInitError(const char* text) {
    std::lock_guard<std::mutex> lock(initMutex);
    std::snprintf(initError, sizeof(initError), "%s", text ? text : "");
}
SrXeFgEngine* engine(jlong h) noexcept {
    return reinterpret_cast<SrXeFgEngine*>(static_cast<uintptr_t>(h));
}
jstring javaString(JNIEnv* env, const char* utf8) {
    const int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, nullptr, 0);
    if (n <= 0) return env->NewStringUTF("Invalid UTF-8 in XeFG diagnostic");
    wchar_t tmp[768]{};
    if (n > static_cast<int>(std::size(tmp)) || !MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, tmp, n)) {
        return env->NewStringUTF("XeFG diagnostic too long");
    }
    static_assert(sizeof(wchar_t) == sizeof(jchar));
    std::array<jchar, 768> chars{};
    for (int i = 0; i < n - 1; ++i) chars[static_cast<size_t>(i)] = static_cast<jchar>(tmp[i]);
    return env->NewString(chars.data(), n - 1);
}
}

extern "C" {
JNIEXPORT jlong JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeInit(
    JNIEnv* env, jclass, jlong instance, jlong physical, jlong device, jlong queue, jint family,
    jstring runtimeDir, jint maxGenerated) {
    try {
        if (!runtimeDir || family < 0 || maxGenerated < 1 || maxGenerated > SR_XEFG_MAX_GENERATED) {
            setInitError("Invalid runtime directory, queue family or maximum generation count");
            return 0;
        }
        const auto size = env->GetStringLength(runtimeDir);
        std::vector<jchar> chars(static_cast<size_t>(size));
        if (size) env->GetStringRegion(runtimeDir, 0, size, chars.data());
        if (env->ExceptionCheck()) { setInitError("Could not read runtimeDir as UTF-16"); return 0; }
        const std::wstring path(chars.begin(), chars.end());
        if (path.find(L'\0') != std::wstring::npos) {
            setInitError("Runtime directory contains a NUL character");
            return 0;
        }
        const SrXeFgInitParams params{static_cast<uint64_t>(instance), static_cast<uint64_t>(physical),
            static_cast<uint64_t>(device), static_cast<uint64_t>(queue), static_cast<uint32_t>(family),
            static_cast<uint32_t>(maxGenerated), path.c_str()};
        char error[768]{};
        SrXeFgEngine* result = sr_xefg_create(&params, error, sizeof(error));
        setInitError(result ? "" : error);
        return static_cast<jlong>(reinterpret_cast<uintptr_t>(result));
    } catch (...) {
        setInitError("Unexpected JNI initialization error");
        return 0;
    }
}
JNIEXPORT jstring JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeGetLastInitError(JNIEnv* env, jclass) {
    char error[768]{};
    {
        std::lock_guard<std::mutex> lock(initMutex);
        std::snprintf(error, sizeof(error), "%s", initError);
    }
    return javaString(env, error);
}
JNIEXPORT jint JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeGetBuildStatus(JNIEnv*, jclass, jlong h) {
    return sr_xefg_build_status(engine(h));
}
JNIEXPORT jint JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeGetGpuSm(JNIEnv*, jclass, jlong h) {
    return sr_xefg_gpu_sm(engine(h));
}
JNIEXPORT jint JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeGetMaxGenerated(JNIEnv*, jclass, jlong h) {
    return sr_xefg_max_generated(engine(h));
}
JNIEXPORT jint JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeDispatchFrame(
    JNIEnv* env, jclass, jlong h, jlongArray commands, jint requested, jint outWidth, jint outHeight, jint outFormat,
    jlong color, jint colorFormat, jint colorLayout, jint colorWidth, jint colorHeight,
    jlong hudless, jint hudlessFormat, jint hudlessLayout, jint hudlessWidth, jint hudlessHeight,
    jlong depth, jint depthFormat, jint depthLayout, jint depthWidth, jint depthHeight,
    jlong motion, jint motionFormat, jint motionLayout, jint motionWidth, jint motionHeight,
    jlongArray outImages, jintArray outLayouts, jlong realOut, jint realLayout,
    jfloat scaleX, jfloat scaleY, jfloat jitterX, jfloat jitterY, jfloat cameraNear, jfloat cameraFar,
    jfloat cameraFovY, jboolean depthInverted, jboolean motionJittered, jboolean reset, jlong frameId,
    jboolean flipDepthY, jboolean flipMotionY, jintArray result) {
    if (!result || env->GetArrayLength(result) < SR_XEFG_OUT_ARRAY_LEN) return SR_XEFG_ERR_ARGUMENT;
    jint ret = SR_XEFG_ERR_ARGUMENT;
    SrXeFgDispatchOut out{0, 0, SR_XEFG_HISTORY_SEEDED, 0};
    if (h && requested >= 1 && requested <= SR_XEFG_MAX_GENERATED && commands && outImages && outLayouts &&
        env->GetArrayLength(commands) >= requested && env->GetArrayLength(outImages) >= requested &&
        env->GetArrayLength(outLayouts) >= requested) {
        jlong jCommands[SR_XEFG_MAX_GENERATED]{}, jImages[SR_XEFG_MAX_GENERATED]{};
        jint jLayouts[SR_XEFG_MAX_GENERATED]{};
        env->GetLongArrayRegion(commands, 0, requested, jCommands);
        env->GetLongArrayRegion(outImages, 0, requested, jImages);
        env->GetIntArrayRegion(outLayouts, 0, requested, jLayouts);
        if (env->ExceptionCheck()) return SR_XEFG_ERR_ARGUMENT;
        uint64_t cmd[SR_XEFG_MAX_GENERATED]{}, images[SR_XEFG_MAX_GENERATED]{};
        int32_t layouts[SR_XEFG_MAX_GENERATED]{};
        for (int i = 0; i < requested; ++i) {
            cmd[i] = static_cast<uint64_t>(jCommands[i]);
            images[i] = static_cast<uint64_t>(jImages[i]);
            layouts[i] = static_cast<int32_t>(jLayouts[i]);
        }
        const SrXeFgDispatchParams p{
            cmd, static_cast<uint32_t>(requested), static_cast<uint32_t>(outWidth), static_cast<uint32_t>(outHeight), outFormat,
            static_cast<uint64_t>(color), colorFormat, colorLayout, static_cast<uint32_t>(colorWidth), static_cast<uint32_t>(colorHeight),
            static_cast<uint64_t>(hudless), hudlessFormat, hudlessLayout, static_cast<uint32_t>(hudlessWidth), static_cast<uint32_t>(hudlessHeight),
            static_cast<uint64_t>(depth), depthFormat, depthLayout, static_cast<uint32_t>(depthWidth), static_cast<uint32_t>(depthHeight),
            static_cast<uint64_t>(motion), motionFormat, motionLayout, static_cast<uint32_t>(motionWidth), static_cast<uint32_t>(motionHeight),
            images, layouts, static_cast<uint64_t>(realOut), realLayout, scaleX, scaleY, jitterX, jitterY,
            cameraNear, cameraFar, cameraFovY, depthInverted ? 1u : 0u, motionJittered ? 1u : 0u,
            reset ? 1u : 0u, static_cast<uint64_t>(frameId),
            flipDepthY ? 1u : 0u, flipMotionY ? 1u : 0u};
        ret = sr_xefg_dispatch(engine(h), &p, &out);
    }
    const jint values[]{out.actualGenerated, out.usedRealOutput, out.historyDisposition, out.f5lowResult};
    env->SetIntArrayRegion(result, 0, SR_XEFG_OUT_ARRAY_LEN, values);
    return ret;
}
JNIEXPORT jstring JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeGetLastError(JNIEnv* env, jclass, jlong h) {
    return javaString(env, sr_xefg_last_error(engine(h)));
}
JNIEXPORT void JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeResetHistory(JNIEnv*, jclass, jlong h) {
    sr_xefg_reset_history(engine(h));
}
JNIEXPORT void JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeRequestShutdown(JNIEnv*, jclass, jlong h) {
    sr_xefg_request_shutdown(engine(h));
}
JNIEXPORT jint JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeRecoverPendingDone(JNIEnv*, jclass, jlong h, jint timeoutMs) {
    return sr_xefg_recover_pending_done(engine(h), timeoutMs > 0 ? static_cast<uint32_t>(timeoutMs) : 0u);
}
JNIEXPORT void JNICALL Java_local_srxefg_nativebridge_XeFgNativeBridge_nativeDestroy(JNIEnv*, jclass, jlong h) {
    sr_xefg_destroy(engine(h));
}
}
