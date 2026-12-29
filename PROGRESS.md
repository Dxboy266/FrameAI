# FrameCam 开发进度（2026-12-29）

对标 Doka 相机的开源实现：App 自带相机 + AI 构图 + 自动调整焦段。许可证见 `LICENSE`（MIT + 非商用），第三方见 `THIRD_PARTY.md`。

## 已完成（真我 GT7 Pro / Android 17 上已安装运行）

- 打开即相机：暗色界面、3:4 圆角预览，底部滤镜 / 快门 / AI 构图。
- GAIC 构图美学模型（MIT）：拆成主干 + 打分头两个 TFLite，RoIAlign / RoDAlign 用 Kotlin 重写，与原版 C++ 逐值比对通过（`tools/models/gaic_convert.py`、`GaicAlignTest`）。真机 GPU：主干 3.6 ms，192 个候选打分 2.0 ms。
- 取景规划 `FramingPlanner`：同画幅候选（边长 72%–92%）→ 摄影硬规则（主体完整只保护当前完整可见的边、不切脸、不切关节）→ GAIC 打分，比 92% 居中参照高 0.3 才建议。
- 引导：主体黄色角标、渐变推荐框、彩色圆环 + 中心白点；对准后自动变焦（对数倍率五次缓动，最多两轮），构图就绪轻震，可选自动拍。
- 气泡：距离、镜头高度（重力传感器判断俯拍）、水平、构图规则；长按选主体；滤镜按场景推荐。
- 构建：38 项单测通过，Lint 0 错误。

## 真机已确认

- 模型加载：主体检测 CPU（int8 在 GPU 上推理会失败，见 FrameAI 的修复），人脸 / 姿态 / GAIC 均为 GPU。
- 已修：主体铺满画面贴边时所有候选被过滤、误报「构图不错」；主体标签与提示语重叠；底部调试信息；空缩略图背景。

## 待验证 / 待调

- 推荐框与引导的实拍效果、`minGain = 0.3` 阈值（看日志 `plan pass=... valid=.../... bestGain=...`）。
- 自动变焦切换镜头（后置逻辑多摄 0.6×–20×）的实际表现。

## 下一步

1. 实拍调阈值与规则；横屏。
2. CameraX 厂商扩展：夜景 / HDR / 人像（手机已提供 `androidx.camera.extensions.impl`）。
3. 第二批：姿势引导、拍完精修、AI 摄影师人设、LUT 滤镜。
4. 模型 float16 量化减小 APK（当前约 83 MB）；16 KB 页对齐（升级 MediaPipe / CameraX）。

## 构建与调试

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home   # .zshrc 里的 JAVA_17_HOME 路径在本机不存在
GP=(-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897)
./gradlew "${GP[@]}" testDebugUnitTest lintDebug assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

注意：
- 手机锁屏时 adb 安装会卡在确认步骤并作废；ColorOS 安装页有安全扫描和「大家还喜欢」推荐区，**安装确认由人工点击，脚本不要点安装页**。
- 测试时开启「保持唤醒状态」并保持解锁；脚本只在 FrameCam 处于前台时点击。
- 模型转换环境：`tools/models/.venv`（PyTorch 2.16 + litert-torch），测试照片在 `tools/models/samples/`（不进仓库）。
