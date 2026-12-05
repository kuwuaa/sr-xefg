# Third-party notices / 第三方声明

- **[janblade/f5low-fg](https://github.com/janblade/f5low-fg)** — Copyright
  © 2025–2026 the f5low-fg authors. GPL-3.0-only with the upstream Section 7
  permission reproduced in [LICENSE-EXCEPTION.md](LICENSE-EXCEPTION.md).
  `native/third_party/f5low/f5low_frames.h` is from the
  [411fa03 ABI snapshot](https://github.com/janblade/f5low-fg/blob/411fa03ef32c3db21a2fae7d8db17ca42c5b0c87/include/f5low_frames.h)
  with formatting/notice changes; ABI declarations are unchanged. The default
  JAR does not distribute `f5low.dll`; users obtain it from upstream.
- **[Khronos Vulkan-Headers](https://github.com/KhronosGroup/Vulkan-Headers)** —
  vendored 1.3.296 header subset, Copyright © 2014–2024 / 2015–2024 The Khronos
  Group Inc. Apache-2.0; see the [full license](native/third_party/vulkan/LICENSE-APACHE-2.0.txt)
  and the notices in each header. CMake generates a build-only header view
  omitting unused Vulkan Video blocks if their subheaders are absent.
- **[IReallyWantToSleep/superresolution](https://github.com/IReallyWantToSleep/superresolution)** —
  separate mod; current upstream declares GPL-3.0 for the project and LGPL-3.0
  for its [native module](https://github.com/IReallyWantToSleep/superresolution/blob/dev/modules/native/LICENSE_NATIVE).
  The pinned installed `0.9.2-alpha.2+opengl` reference JAR declares MIT in its mod
  metadata; for that release see its accompanying license and component notices.
  SR-XeFG references the API and hooks via Mixin; it does not ship the reference JAR.
- **[Intel XeSS/XeFG](https://github.com/intel/xess/releases)** — Intel's proprietary
  binary runtime; this repository and default release JAR do not distribute
  `libxess_fg.dll`, `libxess.dll`, or `libxell.dll`. Use the official SDK and
  follow the license accompanying the exact version you use.
- **[Forge](https://github.com/MinecraftForge/MinecraftForge)**, **[LWJGL](https://github.com/LWJGL/lwjgl3)**,
  **[NeoForged Bus](https://github.com/neoforged/Bus)** and **[Sponge Mixin](https://github.com/SpongePowered/Mixin)**
  are external build/runtime dependencies, not embedded in the public JAR.
