# SR-XeFG

> **Minecraft 1.20.1 Forge 原生 XeFG 多帧生成插件（SuperResolution 扩展）**
>
> 在 Minecraft Java 版 + Oculus 光影环境下，通过 `SuperResolution` 直接接入 **Intel XeFG（X2 / X3 帧生成）**，无需安装 OptiScaler 本体，让 RTX 20/30 系等显卡也能体验高质量插帧。

[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1%20Forge-brightgreen.svg)](#环境要求)
[![SuperResolution](https://img.shields.io/badge/SuperResolution-0.9.2--alpha.2%2Bopengl-blue.svg)](https://github.com/IReallyWantToSleep/superresolution)
[![Frame Generation](https://img.shields.io/badge/XeFG-X2%20%2F%20X3-blueviolet.svg)](#快速安装与启用)
[![License](https://img.shields.io/badge/License-GPL--3.0--only%20%2B%20Sec.7-orange.svg)](LICENSE)

[中文说明](#sr-xefg) · [English Documentation](#english)

---

## 核心特性

- **原生接入 SuperResolution**：直接向 `SuperResolution` 注册 **`XeFG Tensor (RTX)`**（`sr_xefg:xefg_tensor`）帧生成提供者，在游戏内设置面板一键切换 **OFF / X2 / X3**，无需额外部署 OptiScaler。
- **支持 X2 与 X3 多帧生成**：底层通过自有 JNI 桥接与 Vulkan ↔ D3D12 互操作层调用 `f5low` + `libxess_fg`，每个真实帧可插入 1 帧（X2）或 2 帧（X3）。
- **Oculus 光影兼容 & 低延迟队列**：适配 `Embeddium` + `Oculus` 光影管线，并针对帧呈现队列做低延迟优化。
- **中文 / 非 ASCII 游戏路径开箱兼容**：解决 Windows + JDK 17 下 `System.load()` 遇中文路径报错的问题——运行时自动校验并将原生库同步到 ASCII 安全目录加载，实例配置与运行库目录仍保留在你的游戏目录内。
- **合规分层、缺库不崩**：公开版 JAR **仅包含本项目自研的 `sr_xefg_native.dll`**，不夹带任何第三方 DLL；若未放入外部运行库，模组只会在日志中提示精确文件路径并自动停用帧生成，绝不导致 Minecraft 崩溃。

---

## 环境要求

| 项目 | 要求 / 验证基线 |
| --- | --- |
| 操作系统 | Windows 10 / 11 (x64) |
| Java | Java 17 (x64) |
| Minecraft / Loader | Minecraft `1.20.1`，Forge `47.4.0+` |
| 前置模组 | [SuperResolution](https://github.com/IReallyWantToSleep/superresolution/releases) `0.9.2-alpha.2+opengl` |
| 显卡与驱动 | **NVIDIA RTX 系列显卡**（支持 Vulkan Win32 外部内存/信号量与时间线信号量的新版驱动） |
| 光影支持（可选） | 兼容版 Oculus（推荐搭配 Embeddium 使用） |

---

## 快速安装与启用

> [!IMPORTANT]
> 出于开源协议与厂商授权合规要求，公开版发布包 **不包含** `f5low.dll` 与 `libxess_fg.dll`。请按第 2 步从官方上游获取并放到指定目录即可。

### 第 1 步：安装模组

将以下两个 JAR 放入游戏实例的 `mods/` 目录：
- `SuperResolution`（Forge 1.20.1 `0.9.2-alpha.2+opengl`）
- 本项目 [Releases](https://github.com/kuwuaa/sr-xefg/releases) 中的 `sr-xefg-forge-1.20.1-*.jar`

### 第 2 步：准备两枚外部运行库 DLL

分别从官方仓库获取以下两个文件：

| 文件名 | 官方来源 | 已验证 DLL 文件版本 |
| --- | --- | --- |
| `f5low.dll` | [janblade/f5low-fg Releases](https://github.com/janblade/f5low-fg/releases) | `1.1.0.210+411fa03` |
| `libxess_fg.dll` | [Intel XeSS SDK Releases](https://github.com/intel/xess/releases) | `1.3.4.95` *(注：SDK 发布版本号与 DLL 文件版本号不同，请以文件属性中的版本为准)* |

将这两枚 DLL 放进 **你的游戏实例目录** 下的 `config/sr_xefg/runtime/`（哪怕实例路径含中文也直接放这里）：

```text
<你的游戏实例目录>/
├── mods/
│   ├── super_resolution-0.9.2-alpha.2+opengl.jar
│   └── sr-xefg-forge-1.20.1-0.1.0.jar
└── config/
    └── sr_xefg/
        └── runtime/
            ├── f5low.dll
            └── libxess_fg.dll
```

> 兼容说明：旧版的 `<实例目录>/config/sr_xefg/override/` 以及 ASCII 缓存根下的 `override/` 仍可自动识别，但推荐统一使用 `config/sr_xefg/runtime/`。

### 第 3 步：在游戏内开启帧生成

1. 启动 Minecraft，打开 **SuperResolution 设置界面**。
2. 开启 **Vulkan 呈现（Vulkan Presentation）**。
3. 在帧生成提供者中选择 **`XeFG Tensor (RTX)`**（内部 ID：`sr_xefg:xefg_tensor`）。
4. 按需要选择 **`X2`** 或 **`X3`**（选 **`OFF`** 可随时关闭）。

*帧生成倍率直接由 SuperResolution 统一控制，SR-XeFG 不再额外重复设开关。*

---

## 常见问题（FAQ）

<details>
<summary><b>1. 为什么设置里看不到或启不动 XeFG Tensor？</b></summary>

- 先检查 `logs/latest.log` 中 `sr_xefg` 相关提示：如果缺少 `f5low.dll` 或 `libxess_fg.dll`，日志会打印出精确的缺失文件名和目标目录路径，补齐后重启游戏即可。
- 确认已在 SuperResolution 中开启 **Vulkan 呈现**，且显卡为 NVIDIA RTX 系列并已更新驱动。
</details>

<details>
<summary><b>2. 我的游戏路径带中文（比如 PCL2 版本文件夹），能用吗？</b></summary>

可以。模组会自动校验 DLL 并同步到纯 ASCII 路径的内容寻址缓存目录再加载，绕开 JDK 17 中文路径加载本地库报错的问题；你的 `config.toml` 和 `config/sr_xefg/runtime/` 依然留在原游戏目录内，不用手动折腾环境变量。
</details>

<details>
<summary><b>3. 为什么不直接把两个 DLL 打包进 Release JAR？</b></summary>

`libxess_fg.dll` 属于 Intel 专有运行库，`f5low.dll` 属于上游 `janblade/f5low-fg` 独立发布的二进制产物。遵循各自授权协议，本项目只分发自研桥接代码与自有 `sr_xefg_native.dll`，并通过 Gradle 任务 `verifyPublicJar` 强制确保公开构建绝不混入第三方二进制。
</details>

---

## 从源码构建

### 构建环境
- **JDK 17 (x64)**
- **Gradle 8.9**
- **Visual Studio 2022**（含 x64 C++ Build Tools 与 Windows SDK）
- **CMake**

### 准备编译期参考依赖（`reference/`）

下列 JAR 仅用于本地编译与单元测试，不随本仓库分发，请自行放到 `reference/` 目录：

| 本地放置路径 | 来源与版本 |
| --- | --- |
| `reference/super_resolution-installed.jar` | [SuperResolution Releases](https://github.com/IReallyWantToSleep/superresolution/releases)（Forge 1.20.1 `0.9.2-alpha.2+opengl`） |
| `reference/lwjgl-vulkan-3.3.4.jar` | [Maven Central](https://repo.maven.apache.org/maven2/org/lwjgl/lwjgl-vulkan/3.3.4/) |
| `reference/bus-8.0.5.jar` | [NeoForged Maven](https://maven.neoforged.net/releases/net/neoforged/bus/8.0.5/) |

### 编译与验证命令

```powershell
# 请先确保 JAVA_HOME 指向本机 JDK 17 目录
cmake -S native -B native/build -G 'Visual Studio 17 2022' -A x64
cmake --build native/build --config Release
gradle build verifyCore auditRuntime verifyPublicJar
```

也可直接运行仓库根目录的辅助脚本：

```powershell
./build-local.ps1
# 依赖已缓存时可加 -Offline；自动探测失败可显式传 -JavaHome 与 -Gradle
```

- 默认构建产物在 `build/libs/`，仅内嵌自有 `sr_xefg_native.dll`；`verifyPublicJar` 会在打包后自动拦截任何误打入的第三方 DLL。
- 若仅用于**个人本地自测**，可将两枚外部 DLL 放入 `native_runtime/` 后附加 `-PbundleLocalRuntimes=true`（**请勿公开发布该自测包**）。
- 原生层独立 GPU 烟测说明见 [native/README.md](native/README.md)。

---

## 开源协议与致谢

- 本模组构建由 **氖基米** 和 **6.2sol** 完成。
- 本项目自有代码采用 **[GPL-3.0-only](LICENSE)** 协议，并附带与上游一致的 **[Section 7 厂商库链接例外](LICENSE-EXCEPTION.md)**（允许与 Intel XeSS / NVIDIA / AMD 及系统图形运行库链接组合；该例外**不授予**任何第三方厂商库的再分发权限）。
- 衷心感谢 [janblade/f5low-fg](https://github.com/janblade/f5low-fg)、[IReallyWantToSleep/superresolution](https://github.com/IReallyWantToSleep/superresolution)、Khronos Vulkan-Headers 以及 Minecraft Forge / LWJGL / Sponge Mixin 等开源社区项目。完整版权与来源清单请参阅 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

---

<a id="english"></a>

# English

> **Native Intel XeFG (X2 / X3) Frame Generation Add-on for Minecraft 1.20.1 Forge & SuperResolution**

**SR-XeFG** is a client-side Minecraft `1.20.1` Forge add-on that registers **`XeFG Tensor (RTX)`** (`sr_xefg:xefg_tensor`) as a native frame generation provider inside [SuperResolution](https://github.com/IReallyWantToSleep/superresolution). Through a custom JNI bridge and Vulkan ↔ D3D12 interop layer (`f5low` + Intel `libxess_fg`), it brings **X2** (1 generated frame per real frame) and **X3** (2 generated frames per real frame) frame generation to Java Edition — **without installing OptiScaler**, with **Oculus shader compatibility** and **full non-ASCII instance path support**.

## Highlights

- **Native SuperResolution integration**: Toggle **OFF / X2 / X3** directly in SuperResolution's in-game UI (`XeFG Tensor (RTX)`), no separate OptiScaler setup required.
- **X2 & X3 multi-frame generation**: Runs on NVIDIA RTX GPUs (including RTX 20/30 series) via Vulkan ↔ D3D12 interop and low-latency frame pacing.
- **Oculus shader & non-ASCII path ready**: Automatically stages verified native binaries into an ASCII-safe content-addressed cache to avoid JDK 17 `System.load()` failures on non-ASCII Windows paths, while keeping your configs and runtime folder inside the instance directory.
- **Clean & compliant distribution**: Public release JARs ship **only** this project's own `sr_xefg_native.dll`. Missing external vendor DLLs are reported clearly in the log and cleanly disable only this provider without crashing Minecraft.

## Requirements

| Component | Requirement / Verified Baseline |
| --- | --- |
| OS | Windows 10 / 11 (x64) |
| Java | Java 17 (x64) |
| Minecraft / Loader | Minecraft `1.20.1`, Forge `47.4.0+` |
| Required Mod | [SuperResolution](https://github.com/IReallyWantToSleep/superresolution/releases) `0.9.2-alpha.2+opengl` |
| GPU & Driver | **NVIDIA RTX GPU** with a driver supporting Win32 Vulkan external memory/semaphores and timeline semaphores |
| Shaders (Optional) | Compatible Oculus (commonly paired with Embeddium) |

## Quick Start

> [!IMPORTANT]
> For license compliance, public release JARs **do not** bundle `f5low.dll` or `libxess_fg.dll`. Obtain both files from their official upstream releases below.

### 1. Install the Mods

Place both JARs into your Minecraft instance's `mods/` folder:
- `SuperResolution` (Forge 1.20.1 `0.9.2-alpha.2+opengl`)
- `sr-xefg-forge-1.20.1-*.jar` from [Releases](https://github.com/kuwuaa/sr-xefg/releases)

### 2. Place the External Runtime DLLs

Download the two external runtime binaries from their upstream sources:

| File | Official Source | Tested DLL File Version |
| --- | --- | --- |
| `f5low.dll` | [janblade/f5low-fg Releases](https://github.com/janblade/f5low-fg/releases) | `1.1.0.210+411fa03` |
| `libxess_fg.dll` | [Intel XeSS SDK Releases](https://github.com/intel/xess/releases) | `1.3.4.95` *(Note: SDK release tags differ from DLL file versions)* |

Put both DLLs into **`<instance>/config/sr_xefg/runtime/`** (works identically on non-ASCII instance paths):

```text
<your-minecraft-instance>/
├── mods/
│   ├── super_resolution-0.9.2-alpha.2+opengl.jar
│   └── sr-xefg-forge-1.20.1-0.1.0.jar
└── config/
    └── sr_xefg/
        └── runtime/
            ├── f5low.dll
            └── libxess_fg.dll
```

*Legacy `<instance>/config/sr_xefg/override/` and ASCII cache-root `override/` locations remain supported for backward compatibility.*

### 3. Enable In-Game

1. Launch Minecraft and open **SuperResolution Settings**.
2. Enable **Vulkan Presentation**.
3. Select **`XeFG Tensor (RTX)`** (`sr_xefg:xefg_tensor`) as the frame generation provider.
4. Pick **`X2`** or **`X3`** (or **`OFF`** to disable). Frame rate multiplier is controlled directly by SuperResolution.

## Building from Source

### Prerequisites
- **JDK 17 (x64)**, **Gradle 8.9**
- **Visual Studio 2022** (x64 C++ Build Tools + Windows SDK), **CMake**

### Local Compile/Test Reference JARs (`reference/`)

Place the following JARs locally before building (not redistributed in this repository):
- `reference/super_resolution-installed.jar` — [SuperResolution Releases](https://github.com/IReallyWantToSleep/superresolution/releases) (Forge 1.20.1 `0.9.2-alpha.2+opengl`)
- `reference/lwjgl-vulkan-3.3.4.jar` — [Maven Central](https://repo.maven.apache.org/maven2/org/lwjgl/lwjgl-vulkan/3.3.4/)
- `reference/bus-8.0.5.jar` — [NeoForged Maven](https://maven.neoforged.net/releases/net/neoforged/bus/8.0.5/)

### Build Commands

```powershell
# Ensure JAVA_HOME points to your JDK 17 installation
cmake -S native -B native/build -G 'Visual Studio 17 2022' -A x64
cmake --build native/build --config Release
gradle build verifyCore auditRuntime verifyPublicJar
```

Or run `./build-local.ps1` (supports `-Offline`, `-JavaHome`, and `-Gradle`).

- Default outputs in `build/libs/` bundle **only** `sr_xefg_native.dll`, enforced by `verifyPublicJar`.
- For **private local testing only**, you may place vendor DLLs in `native_runtime/` and pass `-PbundleLocalRuntimes=true` (**do not redistribute bundled artifacts**).
- See [native/README.md](native/README.md) for standalone native GPU smoke tests.

## License & Acknowledgments

- Mod build completed by **氖基米** and **6.2sol**.
- Project code is licensed under **[GPL-3.0-only](LICENSE)** with the **[Section 7 vendor-library linking exception](LICENSE-EXCEPTION.md)** (which permits combining with Intel XeSS, NVIDIA, AMD, and OS graphics runtime libraries, without granting redistribution rights for those vendor binaries).
- Thanks to [janblade/f5low-fg](https://github.com/janblade/f5low-fg), [IReallyWantToSleep/superresolution](https://github.com/IReallyWantToSleep/superresolution), Khronos Vulkan-Headers, Minecraft Forge, LWJGL, NeoForged Bus, and Sponge Mixin. Full attribution is listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
