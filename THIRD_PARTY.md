# 开源依赖与模型

| 名称 | 用途 | 许可证 | 来源 |
|---|---|---|---|
| MediaPipe Tasks Vision 0.10.20 | 端侧推理运行时 | Apache-2.0 | https://github.com/google-ai-edge/mediapipe |
| EfficientDet-Lite0（int8） | 主体检测，COCO 80 类 | Apache-2.0（MediaPipe 模型卡） | https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/ |
| BlazeFace short range | 人脸检测 | Apache-2.0（MediaPipe 模型卡） | https://storage.googleapis.com/mediapipe-models/face_detector/blaze_face_short_range/ |
| Pose Landmarker Lite | 人体 33 点关键点 | Apache-2.0（MediaPipe 模型卡） | https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/ |
| AndroidX / Jetpack Compose / Material3 | UI | Apache-2.0 | https://developer.android.com/jetpack |
| CameraX 1.4.1（core / camera2 / lifecycle / view） | App 内 AI 相机 | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/camera |
| Kotlin / kotlinx.coroutines | 语言与并发 | Apache-2.0 | https://kotlinlang.org |
| JUnit 4.13.2 | 单元测试 | EPL-1.0 | https://junit.org/junit4/ |

> 模型文件的 SHA-256 会在下载后写入 `app/src/main/assets/SHA256SUMS.txt`。模型许可证需在下载时对照官方模型卡再确认一次（待办）。

本项目参考了 GAIC（网格锚点候选 + 打分）的思路，但没有使用它的代码或权重。
