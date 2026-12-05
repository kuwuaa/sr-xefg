#pragma once

// ============================================================================
// sr-xefg Locked C / JNI Contract (v1)
// Shared between Java (local.srxefg.nativebridge.XeFgNativeBridge)
// and C++ (sr_xefg_native.dll).
// DO NOT modify function names, parameter order, or status codes without
// updating both sides in lockstep.
// ============================================================================

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Status codes returned by native functions
#define SR_XEFG_OK              0
#define SR_XEFG_NOT_READY       1   // f5low still building generator or pipeline warming up
#define SR_XEFG_ERR_ARGUMENT   -1
#define SR_XEFG_ERR_UNSUPPORTED -2
#define SR_XEFG_ERR_LOAD       -3
#define SR_XEFG_ERR_INTEROP    -4
#define SR_XEFG_ERR_DEVICE     -5
#define SR_XEFG_ERR_INTERNAL   -6

// HistoryDisposition enum ordinals (must match Java XeFgNativeBridge mapping)
#define SR_XEFG_HISTORY_UNCHANGED 0
#define SR_XEFG_HISTORY_SEEDED    1
#define SR_XEFG_HISTORY_RESET     2

// Maximum interpolated frames supported by f5low_frames.h (1..5 => 2x..6x)
#define SR_XEFG_MAX_GENERATED 5

// Output array indices for nativeDispatchFrame(..., int[] outResult)
// outResult must have length >= 4.
#define SR_XEFG_OUT_ACTUAL_GENERATED    0
#define SR_XEFG_OUT_USED_REAL_OUTPUT    1
#define SR_XEFG_OUT_HISTORY_DISPOSITION 2
#define SR_XEFG_OUT_F5LOW_RESULT        3
#define SR_XEFG_OUT_ARRAY_LEN           4

// C-level engine API (used by both JNI wrapper and standalone C++ smoke test)
typedef struct SrXeFgEngine SrXeFgEngine;

typedef struct SrXeFgInitParams {
    uint64_t vkInstance;
    uint64_t vkPhysicalDevice;
    uint64_t vkDevice;
    uint64_t vkFgQueue;
    uint32_t fgQueueFamilyIndex;
    uint32_t maxGenerated;      // 1..5
    const wchar_t* runtimeDir;  // directory containing f5low.dll and libxess_fg.dll
} SrXeFgInitParams;

typedef struct SrXeFgDispatchParams {
    const uint64_t* cmdBuffers; // array of requestedGenerated VkCommandBuffers (already begun)
    uint32_t requestedGenerated;// 1..maxGenerated

    uint32_t outputWidth;
    uint32_t outputHeight;
    int32_t  outputVkFormat;    // VkFormat of genOutImages / realOutImage (e.g. VK_FORMAT_R8G8B8A8_UNORM = 37)

    // Input finalColor (required, with HUD)
    uint64_t finalColorImage;
    int32_t  finalColorVkFormat;
    int32_t  finalColorLayout;
    uint32_t finalColorWidth;
    uint32_t finalColorHeight;

    // Input hudlessColor (optional: image == 0 if unavailable)
    uint64_t hudlessImage;
    int32_t  hudlessVkFormat;
    int32_t  hudlessLayout;
    uint32_t hudlessWidth;
    uint32_t hudlessHeight;

    // Input depth (required for generation)
    uint64_t depthImage;
    int32_t  depthVkFormat;
    int32_t  depthLayout;
    uint32_t depthWidth;
    uint32_t depthHeight;

    // Input motion vectors (required for generation)
    uint64_t motionImage;
    int32_t  motionVkFormat;
    int32_t  motionLayout;
    uint32_t motionWidth;
    uint32_t motionHeight;

    // Output textures owned by SuperResolution / Java lease pool
    const uint64_t* genOutImages;   // length >= requestedGenerated
    const int32_t*  genOutLayouts;  // current VkImageLayout of each genOutImage
    uint64_t realOutImage;          // may be 0 if caller does not provide one
    int32_t  realOutLayout;

    // Camera / motion constants
    float    motionScaleX;
    float    motionScaleY;
    float    jitterX;
    float    jitterY;
    float    cameraNear;
    float    cameraFar;
    float    cameraFovY;            // radians
    uint32_t depthInverted;         // 0 or 1
    uint32_t motionJittered;        // 0 or 1
    uint32_t resetHistory;          // 0 or 1
    uint64_t frameId;
    uint32_t flipDepthY;            // 0 or 1: flip input depth vertically (top<->bottom)
    uint32_t flipMotionY;           // 0 or 1: flip input motion vertically and negate motionScaleY
} SrXeFgDispatchParams;

typedef struct SrXeFgDispatchOut {
    int32_t actualGenerated;
    int32_t usedRealOutput;
    int32_t historyDisposition;
    int32_t f5lowResult;
} SrXeFgDispatchOut;

SrXeFgEngine* sr_xefg_create(const SrXeFgInitParams* params, char* errBuf, uint32_t errBufSize);
int32_t       sr_xefg_build_status(SrXeFgEngine* engine);
int32_t       sr_xefg_gpu_sm(SrXeFgEngine* engine);
int32_t       sr_xefg_max_generated(SrXeFgEngine* engine);
int32_t       sr_xefg_dispatch(SrXeFgEngine* engine, const SrXeFgDispatchParams* params, SrXeFgDispatchOut* out);
void          sr_xefg_reset_history(SrXeFgEngine* engine);
void          sr_xefg_request_shutdown(SrXeFgEngine* engine);
int32_t       sr_xefg_recover_pending_done(SrXeFgEngine* engine, uint32_t timeoutMs);
const char*   sr_xefg_last_error(SrXeFgEngine* engine);
void          sr_xefg_destroy(SrXeFgEngine* engine);

#ifdef __cplusplus
}
#endif
