# 构建说明

## 环境

| 组件 | 版本 |
|---|---|
| JDK | 17 |
| Android Gradle Plugin | 8.7.3 |
| Gradle | 8.10.2（wrapper：`gradlew` / `gradle/wrapper`） |
| Kotlin | 2.0.21 |
| compileSdk / targetSdk | 35（需要 `platforms;android-35`、`build-tools;35.0.0`） |
| minSdk | 31（Android 12，用于不可信触摸规则与 `maximumWindowMetrics`） |

## Windows 命令行（本机已验证，2026-12-29）

```bash
# Git Bash
export JAVA_HOME='/c/Program Files/Java/jdk-17'   # JAVA_HOME 指向 JDK 25 时 Gradle 8.10 无法运行
export PATH="$JAVA_HOME/bin:$PATH"
# local.properties 用正斜杠；写反斜杠会被当成转义符，SDK 路径变成 C:UsersDxBoy...
printf 'sdk.dir=C:/Users/<用户名>/AppData/Local/Android/Sdk\n' > local.properties
# 需要代理时
P='-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7890 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7890'
./gradlew $P testDebugUnitTest lintDebug assembleDebug
```

- 产物：`app/build/outputs/apk/debug/app-debug.apk`（只打包 arm64-v8a，约 58 MB）。
- 交付副本：`deliverables/apk/FrameAI-v0.1.0-debug.apk`。
- 缺少 SDK 组件时：`sdkmanager --proxy=http --proxy_host=127.0.0.1 --proxy_port=7890 "platforms;android-35" "build-tools;35.0.0"`。

## 模型

3 个 MediaPipe 模型放在 `app/src/main/assets/`，SHA-256 记录在同目录的 `SHA256SUMS.txt`：

- `efficientdet_lite0.tflite`（主体检测）
- `blaze_face_short_range.tflite`（人脸）
- `pose_landmarker_lite.task`（人体姿态）

下载地址见 `scripts/setup_env.sh` 第 4 步。缺少模型时 APK 可以安装，但主体检测会报“模型加载失败”，不会给出推荐。

## 模拟器冒烟测试

- 本机的 Android 16 Google APIs x86_64 镜像自带 ARM 转译（`ro.dalvik.vm.native.bridge=libndk_translation.so`），可以直接安装交付用的 arm64 APK。
- 模拟器的软件渲染不支持 MediaPipe 的 GPU 推理（`GL_INVALID_ENUM`），代码会自动退回 CPU。
- 只支持 32 位 x86 的镜像：`./gradlew assembleDebug -PwithX86=true`（MediaPipe 0.10.20 没有 x86_64 原生库）。
- 后置摄像头用虚拟场景：`emulator -avd <名称> -camera-back virtualscene`。
- Git Bash 里用 `adb shell` 访问设备路径时要加 `MSYS_NO_PATHCONV=1`，否则 `/sdcard/...` 会被改写成 Windows 路径。
- 本次验证使用的专用模拟器是 `frameai_api36`（不影响其他模拟器），不再需要时可以删除：`avdmanager delete avd -n frameai_api36`。

## Linux

```bash
bash scripts/setup_env.sh          # 下载 JDK / Android SDK / Gradle / 3 个 MediaPipe 模型
source ~/frameai-tools/env.sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```
