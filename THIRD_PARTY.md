# 第三方组件与许可

FrameCam 自身代码按仓库根目录 `LICENSE`（MIT + 非商用条款）授权。下列第三方组件保持各自的许可证，不受该非商用条款约束。

## 模型

| 文件（`app/src/main/assets/`） | 来源 | 许可证 |
|---|---|---|
| `gaic_backbone_352x256.tflite`、`gaic_backbone_256x352.tflite`、`gaic_head_n192.tflite` | Grid Anchor based Image Cropping（Hui Zeng, Lida Li, Zisheng Cao, Lei Zhang，CVPR 2019 / TPAMI 2020）。权重与代码来自 [lld533/Grid-Anchor-based-Image-Cropping-Pytorch](https://github.com/lld533/Grid-Anchor-based-Image-Cropping-Pytorch/tree/f6f925dadaf3c975f84c422ad575e0c92dc87320)（MobileNetV2 多尺度共享版，权重 SHA-256 `54ef7787…139d2`）；原作者仓库 [HuiZeng/Grid-Anchor-based-Image-Cropping-Pytorch](https://github.com/HuiZeng/Grid-Anchor-based-Image-Cropping-Pytorch)。由 `tools/models/gaic_convert.py` 拆分为主干与打分头并转换为 TFLite，RoIAlign / RoDAlign 在 App 内用 Kotlin 重新实现 | MIT |
| `efficientdet_lite0.tflite` | Google MediaPipe Object Detector（EfficientDet-Lite0，int8） | Apache 2.0 |
| `blaze_face_short_range.tflite` | Google MediaPipe Face Detector（BlazeFace short range） | Apache 2.0 |
| `pose_landmarker_lite.task` | Google MediaPipe Pose Landmarker（lite） | Apache 2.0 |

GAIC 权重在 GAIC 数据集上训练；数据集由原作者通过 Google Drive 发布，未见单独的使用条款。使用者如有疑问请联系原作者。

## 库

| 库 | 许可证 |
|---|---|
| AndroidX（CameraX 含 camera-extensions、Compose、Activity、Lifecycle、Core） | Apache 2.0 |
| Google MediaPipe Tasks Vision | Apache 2.0 |
| Google LiteRT（原 TensorFlow Lite）及 GPU 委托 | Apache 2.0 |
| Kotlin 标准库、kotlinx.coroutines | Apache 2.0 |

## 仅用于构建 / 测试，不随 App 分发

- PyTorch、torchvision、litert-torch（模型转换），BSD / Apache 2.0。
- `tools/models/ref/gaic/` 下的参考代码（MIT，版权声明见其中的 `LICENSE`）。
- 本地测试照片（COCO val2017、TensorFlow 示例图片）只保存在 `tools/models/samples/`，已被 `.gitignore` 排除，不进仓库。

## 设计参考

交互与功能对标 Doka 相机（App Store id6751240418）的公开介绍与截图。未使用 Doka 的任何代码、素材、名称或形象。
