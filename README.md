# Qwen 听写（Qwen ASR Android）

基于 **Qwen3-ASR**（`llama.cpp` 端侧推理）与 **Kotlin / Jetpack Compose（Material Design 3）** 构建的 Android 端侧离线听写、本地音视频转写、翻译字幕及多协议语音识别网关应用。

- 支持 **Android 13+（arm64-v8a）**，提供两个构建风味：
  - **`snapdragon`（骁龙旗舰版）**：内置 `llama.cpp b12470` Snapdragon Android 运行时，支持 CPU 及已验证设备上的 Qualcomm Hexagon **HTP0** NPU 卸载。
  - **`cpu`（天玑 / 通用 ARM64 CPU 版）**：内置 `llama.cpp b12470` 通用 Android ARM64 CPU 运行时（自动匹配 ARMv8.0 – ARMv9.2 多指令集后端），精简移除设备探测与硬件后端选择项，开箱即用。
- 最新安装包可在 [GitHub Releases](https://github.com/lycs-selling-doors/qwen-asr-android/releases) 下载

---

## 核心功能

| 模块 | 功能亮点 |
| --- | --- |
| **实时听写** | 麦克风与系统内录均使用内置 Silero VAD INT8 检测语音与句尾停顿，生成原文或翻译字幕，支持悬浮字幕与 SRT 导出。 |
| **文件转写** | 直接导入本地音频与视频文件（MP4 / MKV / MOV / WebM / MP3 / M4A / WAV / FLAC 等），通过 `FileDescriptor` 零拷贝提取音轨，按 8 秒分段实时流式出字，支持单次任务切换语种与输出模式（仅原文 / 双语 / 仅译文），并支持一键复制及导出 **SRT / LRC / TXT**。 |
| **本地 API 服务** | 支持 **OpenAI Audio** 与 **阿里云百炼 DashScope**，提供请求指标、加密凭据和可复制的接入命令。 |
| **端侧与联网翻译** | 默认支持 ML Kit 端侧离线翻译包（飞行模式可用），也支持手动配置 OpenAI 兼容联网翻译接口或设为「仅听写」。 |
| **运行日志与诊断** | 深色终端风格实时脱敏日志（搜索、分级筛选、暂停跟随、导出），内置 CPU / GPU / NPU 设备枚举与短音频自检。 |

---

## 快速上手

1. **安装模型**：进入「设置 → 语音模型」（或首页首次配置向导），下载或通过系统文件选择器导入一套 Q8_0 主模型与匹配的 `mmproj` 音频编码器（自动校验 SHA-256，支持旧版资产原地迁移）：
   - 轻量推荐：`qwen3-asr-0.6b-q8_0`（约 1.02 GB）
   - 高质量：`qwen3-asr-1.7b-q8_0`（约 2.53 GB）
2. **硬件自检**：在「设置 → 推理与硬件」或「设备诊断」运行短音频自检。自动档优先启用本机已验证的 HTP0，其余情况使用 CPU。
3. **实时听写**：在「听写」页选择麦克风或播放内录并点击录制按钮；点击右上角语种胶囊可快速切换识别语种与翻译模式。
4. **音视频文件转写**：切到「文件」页导入本地音频或视频，选择识别语言与输出模式（默认「仅原文」），点击开始即可在前台服务下流式转写并导出 SRT / LRC / TXT。
5. **对接外部应用**：在「设置 → 网关与音频来源」中启用所需协议，再在「服务」页开启 API 监听。默认地址为 `127.0.0.1:2370`，协议页提供接口地址和密钥。

---

## API 网关与网络策略

| 协议 | 默认状态 | 鉴权 | 接口契约 |
| --- | --- | --- | --- |
| **OpenAI Audio** | 手动开启 | Bearer | `GET /v1/models`、`POST /v1/audio/transcriptions`（multipart：`file`、`model`、`language`、`json`/`text`） |
| **百炼 DashScope** | 手动开启 | Bearer | `POST /api/v1/services/aigc/multimodal-generation/generation`（Base64 Data URI 或 HTTP(S) 音频地址，支持云模型别名映射） |

### DashScope 音频 URL 下载网络策略
- 自动兼容公网地址、自定义 HTTP(S) 端口、**VPN Fake-IP**（`198.18.0.0/15`、`fc00::/18`）及系统 HTTP 代理。
- DNS 多记录自动过滤有效授权地址，兼容含空格或中日文字符的音频 URL 与重定向。
- 默认允许已鉴权任务访问局域网与 Tailscale（`100.64.0.0/10`）内网音源，也可在「设置 → 网关与音频来源」中关闭并改用多来源白名单；本机回环、本机网卡与链路本地地址始终严格拦截。
- 同步识别音频上限为 8 MiB / 5 分钟。局域网监听支持「仅本机」「IP 白名单（IPv4/IPv6/CIDR）」「局域网全开」三种模式。

## 实时听写的语音检测

- 两个 0.3.0 安装包都内嵌 sherpa-onnx 导出的 16 kHz Silero VAD INT8。模型约 208 KiB，SHA-256 为 `c36d490aff5ab924ca6c7aeec4d8f6bd3d22db6fa17611b9c5b17eae58ac3a20`。 [模型来源](https://k2-fsa.github.io/sherpa/onnx/vad/silero-vad.html)
- `cpu` 使用 `onnxruntime-android:1.29.0`，`snapdragon` 使用 `onnxruntime-android-qnn:1.29.0`。两个风味的 Silero 会话都使用单线程 CPU 执行，ASR 的 CPU / Hexagon HTP0 由 `llama.cpp` 独立配置。 [Android 运行时](https://onnxruntime.ai/docs/tutorials/mobile/) · [QNN 发行包](https://central.sonatype.com/artifact/com.microsoft.onnxruntime/onnxruntime-android-qnn/1.29.0)
- 实时录音按 32 ms 分帧。句尾静音约 320 ms 后提交，连续讲话约每 3 秒提交一次。字幕沿用原录音的采样偏移。VAD 无法运行时回到固定 3 秒分段。

---

## 构建与测试

工程固定使用 **Gradle 9.1.0、AGP 9.0.1、Android SDK 36 与 JDK 17**，在仓库根目录执行：

```powershell
# 暂存两套运行库（也可传 -Variant snapdragon 或 -Variant cpu 单独暂存）
./Stage-PinnedRuntime.ps1 -Variant all
gradle :app:verifyPinnedRuntime :app:verifyPinnedCpuRuntime :app:assembleSnapdragonDebug :app:assembleCpuDebug :app:testSnapdragonDebugUnitTest :app:testCpuDebugUnitTest :app:lintSnapdragonDebug :app:lintCpuDebug
```

- `Stage-PinnedRuntime.ps1` 自动拉取 [llama.cpp b12470](https://github.com/ggml-org/llama.cpp/releases/tag/b12470) 的 Snapdragon Android arm64 运行时（`Runtime-SHA256.txt`）和通用 Android ARM64 CPU 运行时（`Runtime-CPU-SHA256.txt`），逐项校验 SHA-256（已有归档可传 `-Archive`）。GGUF 模型与原生库均不纳入 Git 源码。
- GitHub Actions（[.github/workflows/android.yml](.github/workflows/android.yml)）同时验证两个风味的 Debug APK / 单测 / Lint 构建与基于固定 commit（`dde9de82c`）和容器摘要的独立 arm64 原生编译。

### 真机安装与仪器测试

```powershell
# 骁龙 HTP 版
adb install -r app/build/outputs/apk/snapdragon/debug/app-snapdragon-debug.apk
# 天玑 / 通用 ARM64 CPU 版
adb install -r app/build/outputs/apk/cpu/debug/app-cpu-debug.apk
# 仪器测试
adb install -t -r app/build/outputs/apk/androidTest/snapdragon/debug/app-snapdragon-debug-androidTest.apk
adb shell am instrument -w -e backend CPU dev.workspace.qwen.asr.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e backend HTP0 dev.workspace.qwen.asr.test/androidx.test.runner.AndroidJUnitRunner
```

- 真机验收记录见 [VERIFICATION.md](VERIFICATION.md)，架构设计说明见 [HANDOFF.md](HANDOFF.md)。
- 真实 SDK 契约验证使用 OpenAI Python SDK 2.30.0 与 DashScope Python SDK 1.25.13，通过 `GatewayDeviceTest#serveSdkFixtures` 与 `python tests/verify_sdks.py <桌面端口>` 运行。
  [OpenAI Audio API](https://platform.openai.com/docs/api-reference/audio/createTranscription) · [阿里云百炼 ASR API](https://help.aliyun.com/zh/model-studio/qwen-asr-api-reference)
