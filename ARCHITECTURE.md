# FrameAI 架构

## 数据流（原生相机辅助模式）

```
快捷开关 / 桌面快捷方式 / 主界面
        │
        ▼
ProjectionRequestActivity（透明）
  ├─ 悬浮窗权限检查
  ├─ MediaProjection 授权（Android 14+：用户可选“单个应用 → 相机”）
  ├─ startForegroundService(type=mediaProjection)
  └─ 打开系统相机（MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA）
        │
        ▼
AssistantService（前台服务）
  采集线程：VirtualDisplay → ImageReader(RGBA, maxImages=2) → acquireLatestImage
            → 复用 Bitmap → PreviewRegionDetector（剔除相机控制栏）→ 裁剪 + 降采样到长边 512
            → 若分析线程空闲则提交（最新帧优先，否则丢帧）
  分析线程：VisionAnalyzer（MediaPipe 检测 / 人脸 / 姿态 + ClassicCv）
            → IMU 水平修正 → GuidanceEngine（状态机 + 锁定 + 滞回）
  主线程：  OverlayController.render → GuideView（按屏幕刷新率插值绘制）
```

## 数据流（App 内 AI 相机）

```
CameraActivity（CameraX，同一相机会话绑定 3 个用例）
  Preview       4:3 → PreviewView（FIT_CENTER，TextureView）
                实时滤镜：图层颜色矩阵（FilmFilter.previewMatrix）+ Compose 径向暗角
  ImageAnalysis 640×480 RGBA，只保留最新帧 → 转正（前摄再镜像）→ 长边 512
                → VisionAnalyzer → GuidanceEngine（zoomBase = 当前倍率）→ GuideView（与原生相机模式共用）
                → 顶部 AI 状态（场景 · 构图规则，或没有推荐的原因）
  ImageCapture  4:3，约 1200 万像素 → 转正（前摄镜像）→ FilmRenderer（分条逐像素）→ MediaSaver → 相册 Pictures/FrameAI
```

## 数据流（照片分析 / 二次构图）

```
AnalyzeImageActivity（系统照片选择器，或 AI 相机缩略图传入 Uri）
  → VisionAnalyzer（长边 640）
  → CompositionEngine()            实时引导方案：允许转动镜头（最多 22% 画外），给出“拍摄时”的动作
  → CompositionEngine.forReframe() 二次构图：不出框、倍率 1–2.5×、改进阈值 0.04
  → 预览（裁切 + 滤镜，后台线程渲染）→ 按原图分辨率（长边 ≤ 4096）裁切 → FilmRenderer → MediaSaver
```

## 模块职责

| 包 | 职责 | 依赖 Android? |
|---|---|---|
| `core` | 归一化几何 `NRect`、分析结果模型、预览区域检测、坐标映射、设置、相册写入 `MediaSaver`、中文标签 `Labels` | `Prefs`、`MediaSaver` 是 |
| `vision` | `ClassicCv`（纯 Kotlin：地平线 Hough、显著性、复杂度、亮度、帧差）；`VisionAnalyzer`（MediaPipe 推理 + 场景判定） | `VisionAnalyzer` 是 |
| `composition` | 候选生成（锚点驱动 + 网格，多倍率）→ 按场景策略打分 → 与当前构图比较；实时引导和二次构图两套参数 | 否 |
| `guidance` | 状态机、主体关联与 EMA 跟踪、目标相对主体锁定、动作选择（滞回 / 死区 / 最短保持）、文案 | 否 |
| `capture` | MediaProjection 会话、前台服务、授权入口 | 是 |
| `overlay` | 不可触摸的全屏引导层 + 小型控制按钮 | 是 |
| `camera` | App 内 AI 相机：CameraX 预览 / 分析 / 拍照、点击对焦、双指缩放、一键变焦、前后摄 | 是 |
| `film` | `FilmFilter`（纯 Kotlin：LUT 曲线、白平衡、饱和度、色调分离、暗角、颗粒，另有实时预览颜色矩阵）；`FilmRenderer`（Bitmap 分条渲染 + CCD 日期水印） | `FilmRenderer` 是 |
| `ui` | 主界面、照片分析与二次构图、快捷开关 | 是 |

视觉分析的输入是任意 `Bitmap`，与图像来源无关：屏幕采集帧、CameraX 分析帧、相册照片都走同一条路径。

## 关键设计决策

1. **目标框相对主体锁定**：推荐框保存为“主体中心 + 主体尺度 × 相对偏移”。用户转动镜头或变焦时，主体在画面中移动或缩放，目标框跟着移动，因此不需要重新构图，也不会出现“永远对不齐”。
2. **只给一个动作**：优先级是摆正水平 → 左右 → 上下 → 变焦。进入阈值和释放阈值不同（滞回系数 0.55），动作最短保持 400 ms，对齐后需要持续 500 ms 才判为“可以拍摄”。
3. **低频复核**：锁定后每 2.5 秒重新评估一次，只有新方案高出 0.15 分且与原目标差异很大时才切换；切换时跟踪对象一起换成新方案的主体。
4. **安静优先**：没有主体、也没有可靠水平线时不给建议（顶部状态说明原因）；当前构图与最优候选差距小于 0.08 分时提示“构图不错”。
5. **画外内容不编造**：候选框最多允许 22% 落在当前画面之外（表示需要转动镜头），并按出框面积扣分；照片分析中出框部分用灰色显示。
6. **触摸穿透**：引导层使用 `FLAG_NOT_TOUCHABLE`，窗口 alpha 取 `min(0.8, InputManager.maximumObscuringOpacityForTouch)`，符合 Android 12+ 不可信触摸规则。
7. **隐私**：相机不可见（`onCapturedContentVisibilityChanged`）、屏幕静止超过 0.8 秒或暂停时，不分析也不绘制；取景帧只存在于内存，不写盘；debug 版日志只记录识别结果，不记录画面。
8. **二次构图只裁原图**：`maxOffFrame = 0`、倍率 1–2.5×、改进阈值 0.04。实时引导的阈值是 0.08，用来避免拍摄时频繁打扰；二次构图由用户主动发起，适度的改进也值得给出。
9. **实时滤镜与成片分开实现**：取景用 GPU 图层颜色矩阵（不拷贝像素、不掉帧），成片用 CPU 完整算法；单元测试校验两者的色彩方向一致。
10. **拍照分辨率约 1200 万像素**：CPU 逐像素滤镜在 5000 万像素下内存峰值过高。
11. **无主体场景跟踪视觉重心**：只有地平线、没有检测主体时，用“视觉重心”伪主体给推荐，并每帧按视觉重心重建它来跟踪。
12. **多只宠物按合影处理**：面积不小于主宠物 1/4 的宠物都必须完整保留在推荐框内。
