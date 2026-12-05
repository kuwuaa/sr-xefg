# sr-xefg native (Windows x64)

The locked C ABI lives in `include/sr_xefg_contract.h`. The DLL also
exports the nine JNI methods of `local.srxefg.nativebridge.XeFgNativeBridge`.
No Vulkan or f5low import library is required. JNI headers are read from
`SR_XEFG_JDK` (or `JAVA_HOME`).

From the project root, using VS 2022 Build Tools CMake:

```powershell
cmake -S native -B native/build -G 'Visual Studio 17 2022' -A x64
cmake --build native/build --config Release -- /p:VCToolsVersion=14.44.35207
& .\native\build\Release\sr_xefg_smoke_test.exe (Resolve-Path -LiteralPath native_runtime).Path
```

The locked header snapshot is missing its Vulkan Video codec headers. At
configure time CMake produces a build-local header view without the five
unused codec extension blocks, preserving the original files.

## Host requirements

- The Vulkan device supplies Win32 external memory/semaphore support and
  enables timeline semaphores. The queue must support image transfers/blit and
  be externally synchronized by the caller. End/submit the preceding frame's
  recorded command buffers on that queue before the next dispatch.
- Input images are single-sample, optimal tiling, transfer-source capable,
  and owned by that queue family. Output images must also support transfer
  destination. The caller owns allocation and lifetime of its images and
  command buffers. Dispatch does not begin/end/submit caller command buffers.
- The fixed C/JNI init signature has no dimensions. The asynchronous warmup
  starts at 1280×720; dispatch applies the actual settings and reports
  seeding/reset while it is getting ready.
- D3D12 input resources use EXTERNAL Vulkan queue-family handoffs and a
  shared timeline-ready fence. Depth attachments copy only the depth aspect
  into a 256-byte-pitched shared buffer. D24 is unpacked into R32F on the GPU
  using the Windows system D3D compiler. Other supported depth attachments
  use D3D12 texture copies.
- A context is used by one host thread at a time. The caller must not keep
  unsubmitted command buffers referencing it across resize or destroy.

## Build details and JVM CRT isolation

- `sr_xefg_native.dll` links the MSVC C/C++ runtime statically (`/MT` with
  `_DISABLE_CONSTEXPR_MUTEX_CONSTRUCTOR`) so it depends only on `d3d12.dll`,
  `dxgi.dll`, and `KERNEL32.dll`. This prevents `msvcp140.dll` ABI crashes when
  loaded inside Java 17/21 JREs that bundle older `msvcp140.dll` binaries.
- Window resizes use `f5lowFramesResize(...)` to reuse the existing `f5low`
  context without tearing down D3D12/f5low, and same-configuration history
  resets drain in-flight fences without reallocating shared textures.
- Frame 1 seeds `f5low` with Frame 0 while presenting Frame 0 via `realOutImage`
  so display timestamps stay strictly monotonic (`0, 0, Gen(0->1), 1, ...`).

## GPU acceptance and upstream handle diagnostics

`sr_xefg_smoke_test.exe` verifies:

- LUID-matched Vulkan/D3D12 interop, `sm_86`, 2×/4×/6× TensorCore generation,
  real pixel gradient readback, DLSS-style split display/render extents
  (`1600x900` color with `800x450` motion/depth), and all 5 depth formats
  (`R32F`, `D32F`, `D24S8`, `D16`, `D32FS8`) with/without `hudlessImage`.
- **Zero steady-state handle growth** across repeated in-session history resets
  and repeated window resizes (`delta <= 2`, typically `0`).
- **Zero leaks of engine-owned kernel handles** (`Event`, `File`, `IoCompletion`,
  `WaitCompletionPacket`, `Thread`) across full `sr_xefg_create`/`destroy` cycles.
- Known upstream note: closed-source `f5low.dll 1.1.0.210` + `D3D12CreateDevice`
  retain ~8 `Mutant`/`Section`/`Semaphore`/`Timer` handles per full context
  teardown/recreate (`+6` inside `f5lowFramesCreate`/`Destroy`, independently
  reproducible via `--runtime-resident`). Within the same Vulkan device session,
  Minecraft creates the engine once and reuses it across toggles and resizes
  with zero steady-state handle growth; only full Vulkan device teardown/rebind
  invokes full destroy/create.
