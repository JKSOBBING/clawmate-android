# Android 本地文字推理

共享版的「我的 → 模型与智能体 → 本地模型」可以导入单文件 GGUF 对话模型。也可选择现有 ModelScope 下载中已完成且只有一个主 GGUF 的模型包。聊天页点「本地」后，模型和本轮输入都在手机上处理。首次导入需要额外的私有存储空间。模型大小、架构和上下文长度都会影响实际内存占用，模型能否运行须由引擎加载确认。

## 引擎与升级

「模型与智能体 → 推荐模型」提供一键下载、继续下载或切换到已下载的 Mobi 2B。「自定义模型」可另填 ModelScope 仓库。

内置推荐下载的 `fengerhu1/mobi_2B_offline_npu2_kirin9030_online_v2` 是 Mobi 2B 的 MNN 运行包。按当前默认规则下载 29 个根目录文件，共 3,279,889,376 字节（3.05 GiB），包括 CPU 语言模型图、外置权重、嵌入、分词器和视觉资源。下载完整与可供 llama.cpp 加载是两个独立的状态。MNN 文件不能改扩展名作为 GGUF 使用。项目方列出了对应的原始权重 `YYDH21/mobi0402_2B_halfimage_rl` 和 MNN 导入所用的 W8/group128 量化权重。[上游模型对应表](https://github.com/IPADS-SAI/Mobiinfer-HarmonyOS#模型下载)

ClawMate 的 arm64 JNI 链接指定的 [MobiInfer Android 源码（230f08a8）](https://github.com/yydhYYDH/Mobiinfer-Android/tree/230f08a87e1a3da980bf0a4dc799e4ab5aade132)。默认使用 CPU。配备 SM8750 的手机可在「本地推理运行方式」选择 Hexagon NPU。应用按需释放 v79 DSP 库，通过 FastRPC 打开 HTP0，由 MobiInfer 分配语言层。驱动加载错误会在聊天中显示。此路径接受 Q8_0 矩阵和浮点张量，含其他量化类型的 GGUF 可切回 CPU。设备匹配范围来自 nubia P0110 真机测试。

默认推荐包下载完整后，选择该模型并在「聊天 → 本地」发送消息。首次使用需额外约 2.2 GB 可用空间。应用核对图、权重、嵌入与分词器的 SHA-256，按块读取包内的 W8/group128、BF16、FP16 和浮点语言权重，用 MobiInfer 的 Q8_0 量化器写入私有文字缓存。后续请求复用缓存，删除模型会一并删除缓存。手机无需再次下载权重。这里处理文字，包内视觉和 Kirin OM 资源各自保留。

复现 Hexagon 后端请在 Linux 配置 `ANDROID_NDK_HOME`（25.2.9519653）和 `HEXAGON_SDK_ROOT`（6.7.0.0），运行 `mobiinfer/rebuild-hexagon.sh <上游源码目录> <独立构建目录>`。脚本用同一提交生成 arm64 后端归档和 v79 DSP 库。复现语言张量映射时，先用 MNNConvert 将固定的 `llm.mnn` 导出为 JSON，再运行 `python mobiinfer/tools/mobi2b_layout.py graph.json Mobi-2B-Q8_0.gguf`。参考 GGUF 的生成方法见下文。应用内仅打包该参考文件的分词器、文字模型描述和张量目录。311 个张量的数据全部取自手机下载的推荐包。

| 层 | 职责 |
| --- | --- |
| `mobiinfer/src/main/cpp/Upstream.cmake` | 固定上游 commit 与源归档 SHA-256。首次构建下载并验证归档，后续复用本机 Gradle 工程缓存。 |
| `mobiinfer/src/main/cpp/inference.cpp`、`MobiInferTextEngine.kt` | 适配 llama C API、模板和 token 预算、分批预填、采样、UTF-8 流与原生资源生命周期。 |
| `LocalInferenceJobs`、`LocalModelManager` | 处理模型 ID、任务互斥、取消及错误。Kotlin 的 `LocalTextGenerator` 只接收受控的模型文件、文字消息和回调。 |
| `PlatformBridge`、`LocalModelAccess.ets` | 聊天页按请求 ID 获取进度。模型来源、历史会话、采集授权和工作流由 ClawMate 管理。 |

升级时在 `Upstream.cmake` 同时更换 commit 与归档校验值，核对许可证，再编译 `:mobiinfer:assembleDebug`。若上游 C API 改名或调整语义，修改 JNI 和引擎模块。保持文字输入、增量回调、取消与错误协议即可沿用页面及用户已导入的模型。变更 GGUF 模板或分词行为时要用真实对话模型复测多轮、超长输入和中途停止。

Gradle 的 `--offline` 控制 Gradle 依赖。全新机器仍需为 CMake 准备源码归档，离线构建可将已核对的上游 zip 放在 `.gradle/mobiinfer/<commit>.zip`。手机运行时无需下载引擎。模型按用户选择另行准备。

当前适配使用上游内置的对话模板识别器。上下文上限取模型训练窗口与 4,096 tokens 中的较小值，每轮最多生成 512 tokens。超过预算时，按渲染和分词后的实际长度去掉最早的完整问答，完整会话仍保存在手机上。单条问题超窗时提示缩短。模型逐轮加载和释放，加载权重、预填和生成阶段均有取消检查。Debug 安装包将调试符号单独存放在模块原生构建目录的 `symbols/` 下。

## 与数据采集和 Mika 的关系

普通本地聊天仅使用本地会话中最近的完整问答和当前输入。“查本机：昨天采集的微博热搜第3名是什么？”会复用现有的本机查询，显示最多 1,800 字的摘录。确认后重新读取并比对，数据一致才交给本轮模型。查询支持已保存的采集记录、整理记忆、日历和邮件副本。回答保存在本机会话，模型收到的原始摘录只用于这次请求。采集、同步、删除和授权沿用原有入口。

Mika 的手机任务涉及结构化工具调用、逐应用授权、可能的截图、动作执行与结果核查，有的流程还使用独立的模型复核及记忆提取。本地文字模式不注册这些工具，也不会因 GGUF 加载失败改走云服务。后续可以先为 Mika 增加只读文字步骤的显式模型选择，再分别测试工具参数、截图输入、取消、失败回执与复核模型的实际执行位置，通过后才开放对应操作。

## 回归

运行 `:android-capabilities:testDebugUnitTest --tests "com.clawmate.platform.localmodel.*"`、`node shared-frontend/verify-context.mjs` 和 `node shared-frontend/verify-integration.mjs`。按共享宿主流程重新编译 ArkTS、构建 APK，并核对新增 ELF 的 LOAD 对齐和 APK 的 zipalign 结果。

复测 App 推荐的 Mobi 2B 时，分别记录两种交付物。推荐下载包的 `llm.mnn.weight` 为 2,120,738,968 字节，SHA-256 为 `23c072fb9a870812cdf4c859bf2fe57b3b9594852fb8794dc34dbf62c0c29095`。同一检查点的文本 GGUF 可从 [原始模型仓库](https://modelscope.cn/models/YYDH21/mobi0402_2B_halfimage_rl) 的版本 `02bd014300496e99cedc74d47de6708a76dba22d` 导出。原始 `model.safetensors` 的 SHA-256 为 `573cc1807edf146c088e60d09e2a9dbe9028dbaf2e29b38a7f0cc4c0a4066efc`。使用固定 MobiInfer 源码中的 `convert_hf_to_gguf.py`，输入包含模型配置、权重和原始分词器的完整目录。Q8_0 会重新量化语言主干；此导出用于复现文字模型元数据。运行时从 MNN 包转换的语言权重经过另一轮量化，两个 GGUF 的文件摘要会不同。

在 MobiInfer 源码根目录安装转换器依赖后，可用下列命令复现本次文本导出。输入目录名对应模型仓库名，本次环境使用 PyTorch 2.11.0（CPU）与 Transformers 5.5.1。

```sh
python convert_hf_to_gguf.py mobi0402_2B_halfimage_rl --outtype q8_0 --outfile Mobi-2B-Q8_0.gguf --model-name "Mobi 2B (mobi0402_2B_halfimage_rl)"
```

产物含 311 个语言张量，大小为 2,165,040,224 字节，SHA-256 为 `8730d0f868d68210eb54d9224b1caba807171316da63ef2668a0c59f464d25e5`。OPPO PKB110 从系统文件选择器导入后可用中文聊天。对一条合成的微博榜单提问“查本机：微博热搜第3名是什么？”，确认摘录后，模型给出了记录中的标题。

真机验收使用独立测试安装。在空模型目录的测试包私有 `cache/gguf-fixture.gguf` 放入实际单文件对话模型，按 AndroidJUnitRunner 运行 `com.clawmate.shared.LocalInferenceDeviceTest`。该测试走导入、选择、聊天原生桥、真实生成与取消，记录实际回答；没有准备测试模型时会跳过。用户界面的验收另从系统文件选择器导入，切换「本地」并发送消息。
