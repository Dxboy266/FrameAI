# FrameAI 技术调研

> 仅记录经公开资料核实的信息，并附来源链接。未核实的内容明确标注。

## 1. 竞品研究

### 1.1 Doka 相机

- 形态：**独立相机 App**（iOS App Store id6751240418；Android 有第三方渠道 APK 分发）。
- 核心卖点：AI 扫描分析拍摄场景 + **AR 引导线**实时引导构图；支持“二次构图”（在首次构图基础上进一步放大主体、剔除多余元素）；附带复古胶片 / CCD 质感滤镜。
- Android 版申请存储、媒体、位置、电话状态、开机自启和前台服务等权限（来自第三方分发站描述）。
- 关键结论：Doka 是**自己接管相机**的独立 App，不是给系统原生相机叠加辅助层，无法保留厂商原生影像算法。这正是 FrameAI 的差异化方向。
- 来源：
  - https://geo.itunes.apple.com/app/id6751240418
  - https://appteka.store/app/65dr298240
  - https://www.liqucn.com/en/rj/9189960586818.shtml
  - https://builds.io/apps/photo-video-editing/doka_minimalist_ai_camera

### 1.2 Google Pixel Camera Coach（Pixel 10）

- 基于 Gemini 模型；在按快门**之前**扫描场景，给出取景、拍摄模式、变焦等建议，并分步骤引导。
- 使用前需联网（官方博客要求连接 Wi-Fi），入口是相机内的图标按钮，**由用户主动触发**，不是常驻实时分析。
- 可以针对“可设计的场景”给出建议（例如让朋友站在雪山前的构图）。
- 来源：
  - https://blog.google/products-and-platforms/devices/pixel/how-to-use-camera-coach/
  - https://store.google.com/us/magazine/camera-coach?hl=en-US
  - https://support.google.com/pixelcamera/answer/17367411
  - https://cnet.com/tech/mobile/i-let-the-pixel-10s-ai-camera-coach-tell-me-how-to-take-photos-and-here-are-the-results/

### 1.3 Samsung Shot Suggestions

- 内置于三星原生相机（自 Galaxy S10 起）。开启后预览画面出现一个引导标记，用户将其对准主体，相机根据主体的位置和角度识别构图，并在预览上显示推荐构图，用户移动手机使标记对齐即可。
- 另有“构图辅助线（Composition guide）”：网格线 + 水平仪，属于静态辅助，不是 AI 推荐。
- 来源：
  - https://www.samsung.com/in/support/mobile-devices/how-to-use-shot-suggestions-galaxy/
  - https://www.samsung.com/sg/support/mobile-devices/how-to-use-shot-suggestions/
  - https://www.makeuseof.com/hidden-samsung-photo-features/

### 1.4 竞品对 FrameAI 的启示

1. 三款产品都是**相机厂商 / App 自身内置**的能力，没有一款是“给第三方原生相机加 AI 辅助层”。FrameAI 的路线没有现成参照，必须先做可行性验证。
2. Samsung 的交互范式（一个目标点 + 一个当前点，移动手机使其重合）最简单、学习成本最低，作为 FrameAI 默认引导范式的参考。
3. Pixel Camera Coach 依赖云端大模型、按需触发；FrameAI 的核心功能要求离线、实时，因此主路线是“轻量端侧检测 + 构图算法”，不强行使用大模型。

## 2. 原生相机辅助的关键系统约束

### 2.1 MediaProjection（屏幕采集）

- Android 14（API 34）起支持**单应用屏幕共享**：用户可以只共享一个 App 窗口，而不是整个屏幕。
- 系统会在以下情况结束 MediaProjection 会话并回调 `onStop()`：用户在系统 UI 中停止、**锁屏**、另一个投屏会话开始。客户端必须在回调中释放 VirtualDisplay 和 Surface；会话结束后不能再创建新的 VirtualDisplay。→ 每次拍摄会话都需要用户重新授权，**授权不可永久复用**。
- 来源：
  - https://developer.android.com/media/grow/media-projection
  - https://developer.android.com/about/versions/14/features/app-screen-sharing
  - https://developer.android.com/reference/kotlin/android/media/projection/MediaProjectionManager
  - https://developer.android.com/reference/kotlin/android/media/projection/MediaProjectionConfig

### 2.2 悬浮层触摸穿透（Android 12+ 不可信触摸）

- Android 12 起，触摸事件如果穿过**另一个 App 的窗口**，默认会被拦截（与 targetSdk 无关）。
- 悬浮窗（SAW / TYPE_APPLICATION_OVERLAY）有例外：窗口设置 FLAG_NOT_TOUCHABLE 让触摸穿透，并且触摸区域内的**累计不透明度不超过 0.8**，触摸就能正常传给下层 App。
- 设计结论：AI 引导层 = 全屏、`FLAG_NOT_TOUCHABLE`、窗口 `alpha ≤ 0.8`，只绘制细线条；可交互控件（暂停 / 刷新 / 指定主体）放在独立的小窗口里，并避开原生相机的快门区和模式切换区。
- 来源：
  - https://medium.com/androiddevelopers/untrusted-touch-events-2c0e0b9c374c
  - https://android.googlesource.com/platform/frameworks/base/+/a451d5bae2e2
  - https://developer.android.com/privacy-and-security/risks/tapjacking

### 2.3 厂商开放能力（OPPO / realme）

- OPPO CameraUnit 是 OPPO 提供给**第三方 App 自己拍照**用的影像能力 API（超级防抖、HDR 等）。
- 它让第三方 App 调用厂商算法，**不能读取或控制系统原生相机的预览**，属于需求中的“第二种”路线，不能满足“直接辅助原生相机”。realme GT7 Pro 是否在支持列表内：**未核实**。
- 来源：https://developers-eu.oppomobile.com/newservice/capability?pagename=cameraunit

## 3. 视觉模型候选

| 候选 | 是否存在 | 权重可得 | Android 部署 | 结论 |
|---|---|---|---|---|
| MediaPipe Object Detector + EfficientDet-Lite0（COCO 80 类） | 是（Google AI Edge；HF litert-community） | 是 | 官方 Android Tasks 库 | **首选**主体检测 |
| EfficientDet-Lite2（448 输入） | 是 | 是 | 是 | 精度更高但更慢，备选 |
| GAIC（Grid Anchor based Image Cropping，CVPR 2019 / TPAMI） | 是（官方 + 非官方 PyTorch 实现） | 官方提供预训练模型 | 依赖自定义 RoI/RoD Align C++/CUDA 扩展，端侧移植成本高 | 第一版不采用，借鉴其“网格锚点候选 + 打分”的思路 |
| Human-Centric Image Cropping（ECCV 2022） | 是（bcmi 官方实现） | 待核实 | 待评估 | 后续评估 |

- 来源：
  - https://huggingface.co/litert-community/MediaPipe-ObjectDetector-EfficientDet-Lite0
  - https://developers.google.com/edge/mediapipe/solutions/vision/object_detector/android
  - https://github.com/HuiZeng/Grid-Anchor-based-Image-Cropping
  - https://github.com/bo-zhang-cs/GAIC-Pytorch
  - https://github.com/bcmi/Human-Centric-Image-Cropping

> 待补充：MediaPipe Pose / Face 模型、显著性模型、许可证核对、实测推理耗时。
