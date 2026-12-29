# FrameCam 开发进度（2026-12-29 更新）

对标 Doka 相机的开源实现：App 自带相机 + AI 构图 + 自动调整焦段。许可证见 `LICENSE`（MIT + 非商用），第三方见 `THIRD_PARTY.md`。

## 已完成并在真我 GT7 Pro（RMX5010，Android 17，4k 内核）验证

- 打开即相机：暗色界面、3:4 圆角预览，顶部缩略图 / 自动拍 / 翻转，底部滤镜 / 快门 / AI 构图（激活时变「取消」），焦段快捷档 0.6 / 1 / 2 / 3 / 5。
- GAIC 模型：主干 + 打分头两个 TFLite（LiteRT 1.4.2，GPU），RoIAlign / RoDAlign Kotlin 移植逐值比对通过。模型内部已做 `/256` 与均值方差归一化，输入直接给 RGB 0..255。分数标签为 `(人类MOS - 2.95) / 0.8` 的标准分。
- **AI 构图闭环已在真机端到端跑通**：9 张测试图自然触发（不强制阈值）下：
  - 6 张构图有改进空间的场景（增益 0.25~0.72）全部自然给出推荐框和规则气泡（如「左三分法 · 全身构图」「左三分法 · 合影」），经对准 → 自动变焦 → 二轮微调（第二轮增益不足阈值就直接收尾）→ 「构图就绪」+ 轻震，全部到达 `DONE`。
  - 原本构图已好的拉布拉多（+0.10）、占满画面的玩具（+0.07）正确保持安静提示「当前构图已经不错」；铺满画面的床给出「主体已经占满画面，后退一点再试」。
- 引导层像素与 OCR 双重确认：黄色主体角标与「拍照主体」标签、渐变推荐框、彩色圆环、中心白点、「请对准彩色圆环」提示、底部规则气泡均正常绘制。
- 冷启动压测连续 5 次无 native 崩溃（`crash` 缓冲区为 0），模型（检测 CPU、人脸/姿态/构图 GPU）串行加载预热约 7~8 秒完成，运行期约 9~10 FPS（推理均值 ~100 ms）。
- 构建：41 项单测通过，Lint 0 错误，APK 约 83 MB。代码已在本地提交（未推送）。

## 本轮修掉的关键问题（不要再改回去的原因）

1. **参照框必须是完整画面 `NRect.FULL`**（`FramingPlanner.reference`）。之前用 92% 居中框当「保持现状」，而 GAIC 偏好小框，92% 框分数比 100% 原图虚高约 0.3 分，把 0.43~0.72 的真实改进抵消成 0.12~0.19，全部被阈值 0.25 毙掉。改为对比 100% 视野后好坏场景自然分开。`FramingPlannerTest.comparesAgainstFullCurrentViewNotShrunkReference` 已锁死此约定。
2. **候选网格不能被偏移量稀释**：探出画面的部分在 GAIC RoI 里采样为 0（会被模型扣分），且固定 N×N 网格若按 `[-maxOff, 1-s+maxOff]` 拉宽会丢掉画面内的好位置。现在保留完整画面内 7×7 网格，另加正交方向 ±0.10 的轻微转动机位候选并按 1% 精度去重，默认 `minGain=0.25f, maxOffFrame=0.10f, GRID=7`。默认参数在 `FramingPlanner` 构造器；广播覆盖只用于实验。
3. **构图语境跟随跟踪主体**（`FramingPlanner.sceneFor`）：背景路人不再把狗的场景带成 `PORTRAIT_HALF`。`locate` 在 IDLE 阶段每帧跟随最优主体（不再被第一帧误检锁死），进入非 IDLE 才按标签 + IoU 稳定跟踪；长按仍可手动指定主体。
4. **消除提示互相打架**：距离提醒（太近/后退、再靠近）只在 `Phase.IDLE` 显示，引导对准和自动变焦时不弹出「后退一些」；判定 `构图不错` 时也不附带回退类警告。对准容差由 ±0.04 放宽到 ±0.055（与屏幕彩色圆环半径一致，白点进圆环即算对准）。
5. **性能（5.0 → 9.5 FPS）**：
   - 主要瓶颈是 `ClassicCv.horizon` 在 49 个角度循环里对每个边缘像素重复算 `atan`（15 万次/帧，约 95 ms）；改为先把合格边缘像素角度算一次，CV 降到 ~12–20 ms，结果完全不变。
   - MediaPipe 检测 / 人脸 / 姿态改为 `RunningMode.VIDEO` + 单调递增时间戳 `detectForVideo`（复用图管线）；`GaicScorer` 复用 direct `ByteBuffer`。
   - 当前剩余耗时大头是 `det`（EfficientDet-Lite0 CPU 约 80 ms/帧）。MediaPipe 0.10.20 的 `CpuOptions` / `ObjectDetectorOptions` Java 层均未暴露 CPU 线程数设置；后续若要再提速，可考虑隔帧检测复用上一帧框，或绕开 MediaPipe 直接用 TFLite `Interpreter`（可指定 `numThreads=4`）跑检测模型。
6. **启动偶发 native 崩溃（`SIGBUS` 于 `mediapipe_gl_ru` 线程）已修**：MediaPipe `createFromOptions` 只是提交建图，GPU 委托/OpenCL 编译在它内部多条 GL 线程上异步并发跑，`face` 和 `pose` 同时编译会撞上 Adreno 驱动并发初始化 bug（`Replacing 291 out of 291` 两条线程并发日志后 43 ms 崩溃）。现在 `VisionAnalyzer.load()` 每建一个 GPU 模型立刻用 128×128 黑图 `detectForVideo` 空跑一次等其编译完成，再建下一个；`vision` 字段也等 GAIC 全部加载完再赋值。详见 `tools` 无关，代码在 `VisionAnalyzer.warmupFace/warmupPose`。

## 真机调试注意事项（这台手机实测）

- **`uiautomator dump` 在这台 ColorOS 上不可用**：报错 `ERROR: null root node returned by UiTestAutomationBridge`，不要依赖它读按钮或定位。
  - 替代方案：`adb exec-out screencap -p` 截图，用 macOS 自带 Vision OCR（离线、支持中文，按像素坐标输出文字）读取按钮与提示语坐标，再 `adb shell input tap x y`。
  - OCR 源码已收进 `tools/ocr.m`（`clang -O2 -framework Foundation -framework AppKit -framework Vision tools/ocr.m -o /tmp/fc_ocr` 即可编译）。当前环境无图片查看工具时用 OCR + 像素颜色统计同样能验证界面与绘制。
  - 屏幕顶部偶发微信通知横幅会短暂遮挡顶部文字，属正常手机通知，不是 App 界面问题。
- **底部按钮在 1264×2780（560dpi）屏幕上的坐标**：「滤镜」中心约 `(245, 2515)`，快门中心约 `(632, 2515)`，「AI 构图 / 取消」中心约 `(1010, 2515)`（建议用 OCR 复核后再点，最稳妥）。
- **只在 `topResumedActivity` 确认是 `com.framecam` 时点击屏幕**，绝不碰安装页或其他 App。`adb install -r` 现在可直接 `Success`，安装后要 `sleep 4` 等系统 `PackageUpdateActivity` 过渡页消失再启动，避免撞上过渡窗口。
- **「Android 应用兼容性（16 KB）」提示**：来自 `libtensorflowlite-jni.so`（LiteRT 1.4.2）与 `libsurface_util_jni.so`（CameraX 1.4.1）。手机内核是 `-4k`，运行时无影响，只是 debug 包提示。已在手机点过「不再显示」，不会反复弹。后续升级 LiteRT 2.x / CameraX 新版时可顺带消除，升级需重测 GPU 推理兼容性。
- 手机自带相机或桌面下拉搜索有时会抢前台；测试脚本每次点击前都要检查前台包名，不在前台就停止或只 `am start` 拉起自己的 App（不要点其他 App 界面）。

## 回放测试工具（不需要物理摆手机也能回归构图链路）

- 仅 debug 包生效的广播接收器 `com.framecam.DEBUG_REPLAY`（`CameraActivity` 注册，读 `filesDir` 下相对路径）：
  - 开始：`adb shell am broadcast -a com.framecam.DEBUG_REPLAY --es file replay/xxx.jpg --ez autoAlign true`
  - 停止：加 `--ez stop true`
  - 实验调参（可选）：`--ef minGain 0.25 --ef maxOff 0.10 --ei grid 7`
  - `autoAlign=true` 会在 `GUIDING` 阶段模拟「用户转动手机」把目标框中心推向屏幕中心，从而触发真实的对准判定、`animateZoom`（操作真实相机 `setZoomRatio`）、二轮 `SCANNING` 直到 `DONE`。
- 一键脚本：`tools/replay_test.sh <本地图片路径> [autoAlign=true|false]`（自动 push → `run-as` 拷入 `files/replay/` → 广播 → 点「AI 构图」→ 截图 → OCR 和打日志）。
  - 若要让 `autoAlign=true` 在 1.0x 未变焦时也能自由平移模拟转向，测试图需预先做成**外圈镜像扩展 3 倍的 1440×1920 JPG**（中心 1/3 是原 480×640 画面；横图先等比 contain 进 480×640 并用模糊背景填充，避免裁切原图主体）。`stepReplay` 按 `fw = 1/(3*z)` 从 `1440×1920` 里裁切。

## 下一步建议

1. **人工手持实拍**：把镜头对着桌上的杯子、水瓶、人像（主体偏离画面中心一些），点「AI 构图」，看推荐框位置是否符合直觉、白点对进圆环的手感、两轮变焦后的成片效果。当前桌面镜头对着木纹桌面时本身检不到明确主体属正常。
2. CameraX 厂商扩展（夜景 / HDR / 人像）：手机已提供 `androidx.camera.extensions.impl`。注意厂商扩展模式通常限制 UseCase 组合（常不支持同时绑 `ImageAnalysis`），接入时先查 `ExtensionsManager` 的支持组合，避免破坏 AI 实时分析。
3. 第二批功能：姿势引导、拍完精修（`CompositionEngine.forReframe()` 已在仓库里有实现和单测，可直接接到拍完精修入口）、AI 摄影师人设、LUT 滤镜。
4. 模型 float16 量化减小 APK（当前约 83 MB）；16 KB 页对齐（升级 LiteRT / CameraX，见上文）。
