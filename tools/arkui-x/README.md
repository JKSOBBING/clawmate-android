# 构建 Android 应用 · Build the Android app

## 构建环境 · Prerequisites

安装 Git、Python 3、JDK 17、Android SDK Platform 36、Build Tools 36.0.0、NDK 25.2.9519653 和 CMake 3.22.1。ArkTS 需要 Node 20.19.5、OpenHarmony 6.0.0.47、ArkUI-X 6.0.0.103、Hvigor 6.22.7 和 ArkUI-X 构建插件 4.22.7。两个 SDK 根目录均需包含 `20/`，Hvigor 工具根目录需包含 `node_modules/@ohos/`。[工具链清单](locks/toolchain-lock.json)

Install Git, Python 3, JDK 17, Android SDK Platform 36, Build Tools 36.0.0, NDK 25.2.9519653 and CMake 3.22.1. ArkTS needs Node 20.19.5, OpenHarmony 6.0.0.47, ArkUI-X 6.0.0.103, Hvigor 6.22.7 and the ArkUI-X build plugin 4.22.7. Each SDK root contains `20/`, and the Hvigor tools root contains `node_modules/@ohos/`. [Toolchain lock](locks/toolchain-lock.json)

## 单仓构建 · Build from one checkout

会议 SDK、Python 后端和 ARM64 运行库随源码提供。构建直接编译当前分支的 ArkTS 和资源。首次构建会获取 Gradle 依赖及固定版本的 MobiInfer 源码并校验其压缩包。模型权重在设备上按需准备。[会议 SDK](../../docs/MEETING_INTEGRATION.md)

The checkout contains the meeting SDK, Python backend and ARM64 runtime. Builds compile the ArkTS and resources in this checkout. The first build downloads Gradle dependencies and the pinned MobiInfer source archive and verifies its hash. Models are provisioned separately on the device. [Meeting SDK](../../docs/MEETING_INTEGRATION.md)

```sh
git clone https://github.com/JKSOBBING/clawmate-android.git
cd clawmate-android
```

### Windows

在 PowerShell 中将占位符替换为本机工具路径。脚本编译前端、构建完整 APK，并检查原生库与 ZIP 的 16 KB 对齐。

Replace the placeholders with your tool paths in PowerShell. The script compiles the frontend, builds the complete APK and checks native libraries and ZIP alignment for 16 KB pages.

```powershell
./scripts/build-shared.ps1 -JavaHome '<JDK 17>' -AndroidSdk '<Android SDK>' `
  -ArkuiXSdk '<ArkUI-X SDK>' -OpenHarmonySdk '<OpenHarmony SDK>' `
  -BuildTools '<Hvigor tools>' -BuildNode '<Node 20/node.exe>' -BuildMode release
```

### Linux

在 Bash 中设置以下环境变量后运行命令。In Bash, set `JAVA_HOME`, `ANDROID_HOME`, `ARKUIX_SDK_HOME`, `OpenHarmony_HOME` and `ARKUI_BUILD_TOOLS`, then run the commands below.

```sh
scripts/arkui-env.sh --check
scripts/build-shared.sh --node '<path to Node 20>' --release
```

### 内置 Planner 和 Decider · Bundled Planner and Decider

Windows 上，调试包和体验版 Release 自动读取 `%LOCALAPPDATA%/ClawMate/Experience/models.json`，校验两个服务地址并把配置写入 APK。应用启动时，Planner 和 Decider 各自在地址留空时使用包内配置。

On Windows, debug and experience release builds automatically read `%LOCALAPPDATA%/ClawMate/Experience/models.json`, validate both service addresses, and embed the profile in the APK. Each model service uses its bundled defaults when its address is blank.

```powershell
$env:ORG_GRADLE_PROJECT_clawmateExperience = 'true'
```

可用 `ORG_GRADLE_PROJECT_clawmateExperienceModelProfile` 指定其他配置文件。设置测试专用的 `clawmateDebugDeciderOrigin` 时，调试包使用测试地址。体验版需要覆盖安装时，可用 `ORG_GRADLE_PROJECT_clawmateExperienceVersionCode` 指定高于已分发包的内部版本号。

To select a different profile file, set `ORG_GRADLE_PROJECT_clawmateExperienceModelProfile`. An explicit `clawmateDebugDeciderOrigin` selects the debug test endpoint. For an experience upgrade, set `ORG_GRADLE_PROJECT_clawmateExperienceVersionCode` above the previously distributed APK's version code.

## 产物与测试 · Outputs and tests

| 用途 / Purpose | 命令或路径 / Command or path |
| --- | --- |
| Release APK（未签名 / unsigned） | `shared-app/build/outputs/apk/release/shared-app-release-unsigned.apk` |
| Debug APK | `shared-app/build/outputs/apk/debug/shared-app-debug.apk` |
| Android 与会议单测 / Android and meeting tests | `./gradlew :android-capabilities:testDebugUnitTest :meeting-sdk:testDebugUnitTest` |
| 前端检查 / Frontend checks (Node 24) | `node tests/arkui-x/verify-bootstrap.mjs` |

开发调试时，Windows 选择 `-BuildMode debug`，Linux 省略 `--release`。默认会议模块在 `shared-app/integrations/meeting/android/meeting-sdk/`。维护者已有上游源码时，可运行 `node scripts/export-frontend-inputs.mjs <上游仓库>`，需要运行上游对照测试时，可给构建脚本传入已校验的参考输入目录。

For a development build, use `-BuildMode debug` on Windows or omit `--release` on Linux. The bundled module is in `shared-app/integrations/meeting/android/meeting-sdk/`. Maintainers can run `node scripts/export-frontend-inputs.mjs <upstream checkout>` and optionally pass the resulting directory to the build script for reference-based tests.


## 源码对应与上游更新

桌面和应用内的产品名统一为 `ClawMate`。页面、提示和通知用「手机任务」「记忆管理」「运行记录」等功能名称。

在 Android 仓库直接编辑下列路径。构建脚本将当前分支的文件复制到 `.arkui-x-validation/application/project/` 供 Hvigor 编译。该目录可以重新生成。

| 在两端查找的内容 | Android 仓库路径 |
| --- | --- |
| 应用标识、应用图标、应用级文案 | `AppScope/` |
| 模块声明、Ability 与页面路由 | `entry/src/main/module.json5`、`entry/src/main/ets/entryability/`、`entry/src/main/resources/base/profile/main_pages.json` |
| 界面、通用组件、数据层、工具 | `entry/src/main/ets/{pages,components,datamanager,utils}/` |
| 平台桥接与配置 | `entry/src/main/ets/platform/`、`entry/src/main/ets/config/` |
| 颜色、媒体、工作流、数学排版资源 | `entry/src/main/resources/` |
| Android 宿主、原生能力、本地推理 | `shared-app/`、`android-capabilities/`、`mobiinfer/` |
| 会议 SDK 和 Python 后端 | `shared-app/integrations/meeting/` |
| 共享构建工具与锁、验证、实验 | `tools/arkui-x/`、`tests/arkui-x/`、`experiments/arkui-x/` |

录音分析的入口是 `pages/recording/RecordingPage`。原有的 `pages/meeting/MeetingPage` 仍可直接打开同一界面。两个入口共享 `pages/recording/RecordingContent.ets` 的实现。Windows 旧命令 `shared-frontend/build.ps1` 也可继续使用。

### 比对与合入

1. 在鸿蒙仓库获取待评审的 `coevomind-app` 提交。在 Android 仓库根目录运行下列命令。报告按每个文件自己的基线比较，`--json` 可输出所有记录，包含 Android 同路径、改编、仅参考和资源别名等信息。

   ```sh
   node tools/arkui-x/upstream.mjs <Harmony-checkout> origin/coevomind-app
   node tools/arkui-x/upstream.mjs <Harmony-checkout> origin/coevomind-app --diff entry/src/main/ets/pages/chat/ChatPage.ets
   ```

2. `--diff` 分别展示原锁定版本到鸿蒙新版本、原锁定版本到 Android 当前实现的差异。直接复用的文件可采用选定提交的 blob。改编过的文件在 `entry/` 或 `AppScope/` 合入所需改动，保留 Android 的桥接、权限、存储和返回逻辑。原先只作为参考的文件以及上游新增或删除的文件，先判断是否接入。新的路由同时登记到 `base/profile/main_pages.json`。
3. 对已接入的改动，将 `locks/` 内相关记录的 `ref` 和 `gitBlob` 更新为该文件的新提交和 blob，再与 Android 源码一并提交。同一路径可能出现在两份锁里，`bootstrap.mjs` 会检查一致性。未接入的文件保留原锁。图标源文件的大小写和目标别名以资源锁里的 `target` 为准。Android 的 `DefaultEndpointConfig.ets` 使用空默认值。
4. 运行前端检查并重新构建。依赖历史鸿蒙样本的检查，在本机有相应 Git 对象时可按下列顺序准备输入。`--source-root` 指向按锁导出的多个版本文件合集。切换锁版本时，请使用独立工作树准备新的参考目录。

   ```sh
   node scripts/export-frontend-inputs.mjs <Harmony-checkout>
   node tools/arkui-x/bootstrap.mjs --source-root .arkui-x-validation/upstream-inputs
   node tests/arkui-x/verify-maintenance.mjs --prepare-twice
   node tests/arkui-x/verify.mjs
   ```

`experiments/arkui-x/prepare-project.mjs` 保留独立的上游探针。在已初始化的探针工程中，传入 `--project <探针目录> --overlay entry/src/main/ets` 可验证采用 Android 适配源码的依赖图。`tools/arkui-x/patches/` 中的转换供探针或对照测试使用。工作流资源还内置了离线回退和旧版数据迁移逻辑，调整默认步骤时也需核对 `utils/WorkflowStorage.ets`。相关用例在 `tests/arkui-x/verify-integration.mjs`。
