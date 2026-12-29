#!/bin/zsh
# 真机回放测试：把测试图（建议预先处理为外圈镜像扩展 3 倍的 1440×1920 JPG，中心 1/3 为 480×640 画面）
# 送入 FrameCam 真实视觉+GAIC+规划管线，autoAlign=true 时模拟「用户转动手机对准圆环」。
# 用法：tools/replay_test.sh <本地图片路径> [autoAlign=true|false]
set -e
LOCAL_IMG=$1
ALIGN=${2:-true}
BN=$(basename "$LOCAL_IMG")
PKG=com.framecam
DEST=/data/user/0/$PKG/files/replay

adb push "$LOCAL_IMG" /data/local/tmp/$BN >/dev/null
adb shell chmod 644 /data/local/tmp/$BN
adb shell "run-as $PKG mkdir -p $DEST"
adb shell "run-as $PKG cp /data/local/tmp/$BN $DEST/$BN"

adb shell am start -n $PKG/.camera.CameraActivity >/dev/null 2>&1
sleep 2
TOP=$(adb shell dumpsys activity activities | grep -m 1 topResumedActivity)
case "$TOP" in *$PKG*) ;; *) echo "FrameCam 不在前台：$TOP"; exit 1;; esac

adb logcat -c
adb shell am broadcast -a $PKG.DEBUG_REPLAY --es file replay/$BN --ez autoAlign $ALIGN >/dev/null
sleep 2.5
# 底部「AI 构图」圆按钮中心（1264×2780、560dpi 实测定标）；若已在引导中，按钮显示「取消」
adb shell input tap 1010 2512
sleep 8
OUT=/tmp/fc_replay_$(date +%s).png
adb exec-out screencap -p > "$OUT"
echo "截图：$OUT"
adb logcat -d -s 'FrameCam.Camera:*' | grep -E 'models:|plan pass|phase '

# OCR（macOS Vision，离线）：uiautomator 在部分 ColorOS 机型报 null root node，用 OCR 读界面文字更稳
BIN=/tmp/fc_ocr_bin
if [ ! -x "$BIN" ]; then clang -O2 -framework Foundation -framework AppKit -framework Vision "$(dirname $0)/ocr.m" -o "$BIN"; fi
echo "--- 界面文字 ---"
"$BIN" "$OUT" | head -20
