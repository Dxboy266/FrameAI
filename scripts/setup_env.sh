#!/usr/bin/env bash
# FrameAI 构建环境准备（Linux x86_64）。可重复执行：已存在的组件会跳过。
# 用法：bash scripts/setup_env.sh [工具安装目录，默认 $HOME/frameai-tools]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TOOLS="${1:-$HOME/frameai-tools}"
mkdir -p "$TOOLS"
cd "$TOOLS"

fetch() { # url out
  [ -s "$2" ] && { echo "skip $2"; return; }
  echo "download $1"
  curl -fL --retry 3 --connect-timeout 20 -o "$2.part" "$1" && mv "$2.part" "$2"
}

# 1. JDK 17（Eclipse Temurin）
if [ ! -x "$TOOLS/jdk/bin/java" ]; then
  fetch "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" jdk17.tar.gz
  mkdir -p jdk && tar -xzf jdk17.tar.gz -C jdk --strip-components=1
fi
export JAVA_HOME="$TOOLS/jdk"; export PATH="$JAVA_HOME/bin:$PATH"

# 2. Android SDK 命令行工具 + platform 35 + build-tools 35
export ANDROID_HOME="$TOOLS/android-sdk"
if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  fetch "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" cmdline-tools.zip
  mkdir -p "$ANDROID_HOME/cmdline-tools" && rm -rf "$ANDROID_HOME/cmdline-tools/latest"
  unzip -q cmdline-tools.zip -d "$ANDROID_HOME/cmdline-tools" && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKM" --licenses >/dev/null || true
"$SDKM" "platform-tools" "platforms;android-35" "build-tools;35.0.0" >/dev/null

# 3. Gradle 8.10.2（用于生成 wrapper）
if [ ! -x "$TOOLS/gradle/bin/gradle" ]; then
  fetch "https://services.gradle.org/distributions/gradle-8.10.2-bin.zip" gradle.zip
  rm -rf gradle-8.10.2 && unzip -q gradle.zip && rm -rf gradle && mv gradle-8.10.2 gradle
fi

# 4. 模型（Google AI Edge MediaPipe 官方模型仓库，Apache-2.0）
ASSETS="$ROOT/app/src/main/assets"; mkdir -p "$ASSETS"
M=https://storage.googleapis.com/mediapipe-models
fetch "$M/object_detector/efficientdet_lite0/int8/latest/efficientdet_lite0.tflite" "$ASSETS/efficientdet_lite0.tflite"
fetch "$M/face_detector/blaze_face_short_range/float16/latest/blaze_face_short_range.tflite" "$ASSETS/blaze_face_short_range.tflite"
fetch "$M/pose_landmarker/pose_landmarker_lite/float16/latest/pose_landmarker_lite.task" "$ASSETS/pose_landmarker_lite.task"

# 5. local.properties + wrapper
echo "sdk.dir=$ANDROID_HOME" > "$ROOT/local.properties"
cd "$ROOT"
[ -f gradlew ] || "$TOOLS/gradle/bin/gradle" wrapper --gradle-version 8.10.2 --distribution-type bin -q
chmod +x gradlew

echo "=== 校验 ==="
java -version 2>&1 | head -1
ls -la "$ASSETS"
sha256sum "$ASSETS"/* | tee "$ROOT/app/src/main/assets/SHA256SUMS.txt"
echo "export JAVA_HOME=$JAVA_HOME ANDROID_HOME=$ANDROID_HOME PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:\$PATH" > "$TOOLS/env.sh"
echo "OK：source $TOOLS/env.sh && ./gradlew testDebugUnitTest assembleDebug"
