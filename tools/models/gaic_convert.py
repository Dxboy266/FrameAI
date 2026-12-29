#!/usr/bin/env python3
"""
GAIC 构图裁切模型 → 手机端模型（转换 + 验证）

模型：Grid Anchor based Image Cropping（Zeng et al., CVPR 2019 / TPAMI 2020）
代码与权重：lld533/Grid-Anchor-based-Image-Cropping-Pytorch（MIT），提交 f6f925d，
  mobilenetv2 多尺度共享版（demo_eval.py：scale='multi', alignsize=9, reddim=8, downsample=4）

手机端拆成两段（RoIAlign / RoDAlign 是自定义算子，转不成 TFLite）：
  1. gaic_backbone_<H>x<W>.tflite  RGB 0..255（1×H×W×3，float32）→ 降维特征（1×H/16×W/16×8）
  2. gaic_head_n<N>.tflite         N 个候选框的对齐特征（N×1296，按 通道→行→列 展平）→ N 个构图分
  中间的 RoIAlignAvg / RoDAlignAvg 由 App 用 Kotlin 实现；本脚本的 numpy 版本是它的参考实现。

验证：
  --check-ops  编译原版 C++ 算子，与 numpy 参考实现逐值比对
  打分         原版打分头（卷积 + BN）与折叠后的全连接头比对
  --export     导出 TFLite，并与 PyTorch 输出比对
"""
import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
REF = HERE / "ref" / "gaic"
sys.path.insert(0, str(REF))
from mobilenetv2 import MobileNetV2  # noqa: E402  原仓库文件（MIT），只依赖 torch

SOURCE = "https://github.com/lld533/Grid-Anchor-based-Image-Cropping-Pytorch/tree/f6f925dadaf3c975f84c422ad575e0c92dc87320"
WEIGHTS_SHA256 = "54ef7787d9f345834259c18d4bfbd5d95b25307f795a91001669ac2806a139d2"
ALIGN = 9          # 对齐后的空间尺寸（先采 10×10，再 2×2 平均池化）
REDDIM = 8         # 降维后的通道数
STRIDE = 16        # downsample=4
SHORT_SIDE = 256   # 短边缩放到 256，再取整到 32 的倍数
MEAN = (0.485, 0.456, 0.406)
STD = (0.229, 0.224, 0.225)
HEAD_N = 192       # 打分头一次处理的候选框数（不足时补 0）
FEAT_LEN = 2 * REDDIM * ALIGN * ALIGN  # 1296
f32 = np.float32


# ---------------- 模型（参数名与原版一致，可直接加载权重） ----------------

class Base(nn.Module):
    def __init__(self):
        super().__init__()
        m = MobileNetV2(width_mult=1.0)
        self.feature3 = nn.Sequential(m.features[:7])    # 32 通道，1/8
        self.feature4 = nn.Sequential(m.features[7:14])  # 96 通道，1/16
        self.feature5 = nn.Sequential(m.features[14:])   # 320 通道，1/32

    def forward(self, x):
        f3 = self.feature3(x)
        f4 = self.feature4(f3)
        return f3, f4, self.feature5(f4)


def _block(i, o, k):
    return nn.Sequential(nn.Conv2d(i, o, kernel_size=k), nn.BatchNorm2d(o), nn.ReLU(inplace=True))


class GAIC(nn.Module):
    """原版 crop_model_multi_scale_shared 的特征部分和打分头（对齐算子单独实现）。"""

    def __init__(self):
        super().__init__()
        self.Feat_ext = Base()
        self.DimRed = nn.Conv2d(448, REDDIM, kernel_size=1, padding=0)
        self.downsample2 = nn.UpsamplingBilinear2d(scale_factor=1.0 / 2.0)  # 等价于 align_corners=True
        self.upsample2 = nn.UpsamplingBilinear2d(scale_factor=2.0)
        self.FC_layers = nn.Sequential(_block(2 * REDDIM, 768, ALIGN), _block(768, 128, 1), nn.Dropout(p=0.5),
                                       nn.Conv2d(128, 1, kernel_size=1))

    def features(self, x):
        f3, f4, f5 = self.Feat_ext(x)
        return self.DimRed(torch.cat((self.downsample2(f3), f4, 0.5 * self.upsample2(f5)), 1))

    def score(self, aligned):  # N×16×9×9 → N
        return self.FC_layers(aligned).flatten()


def _fold(conv, bn):
    w = conv.weight.detach().reshape(conv.out_channels, -1).clone()
    b = conv.bias.detach().clone()
    if bn is not None:
        s = bn.weight.detach() / torch.sqrt(bn.running_var + bn.eps)
        w = w * s[:, None]
        b = (b - bn.running_mean) * s + bn.bias.detach()
    lin = nn.Linear(w.shape[1], w.shape[0])
    lin.weight.data.copy_(w)
    lin.bias.data.copy_(b)
    return lin


class Head(nn.Module):
    """打分头的等价全连接版本：去掉 Dropout，BN 折叠进权重。输入 N×1296（通道→行→列），输出 N。"""

    def __init__(self, fc):
        super().__init__()
        self.l1 = _fold(fc[0][0], fc[0][1])
        self.l2 = _fold(fc[1][0], fc[1][1])
        self.l3 = _fold(fc[3], None)

    def forward(self, x):
        return self.l3(F.relu(self.l2(F.relu(self.l1(x))))).squeeze(-1)


class Backbone(nn.Module):
    """手机端第一段：RGB 0..255（NHWC）→ 原版归一化（/256、减均值、除方差）→ 降维特征（NHWC）。"""

    def __init__(self, gaic):
        super().__init__()
        self.g = gaic
        self.register_buffer("mean", torch.tensor(MEAN).view(1, 3, 1, 1) * 256.0)
        self.register_buffer("std", torch.tensor(STD).view(1, 3, 1, 1) * 256.0)

    def forward(self, rgb):
        x = (rgb.permute(0, 3, 1, 2) - self.mean) / self.std
        return self.g.features(x).permute(0, 2, 3, 1)


def load_model(path):
    digest = hashlib.sha256(Path(path).read_bytes()).hexdigest()
    if digest != WEIGHTS_SHA256:
        sys.exit(f"权重校验失败：{digest}")
    try:
        sd = torch.load(path, map_location="cpu", weights_only=True)
    except Exception:
        sd = torch.load(path, map_location="cpu", weights_only=False)  # 旧格式；文件已按 SHA-256 校验
    sd = {k.removeprefix("module."): v for k, v in sd.items()}
    g = GAIC()
    missing, unexpected = g.load_state_dict(sd, strict=False)
    if missing or unexpected:
        sys.exit(f"权重与结构不一致：缺少 {missing[:6]}，多出 {unexpected[:6]}")
    return g.eval()


# ---------------- 预处理与候选框 ----------------

def input_size(w, h):
    """原版 TransformFunctionTest：短边缩放到 256，两边各自取整到 32 的倍数。返回（宽，高）。"""
    s = SHORT_SIDE / min(w, h)
    return int(round(w * s / 32.0) * 32), int(round(h * s / 32.0) * 32)


def load_rgb(path, size=None):
    im = Image.open(path).convert("RGB")
    w, h = size or input_size(*im.size)
    return np.asarray(im.resize((w, h), Image.Resampling.BILINEAR), np.float32), im


def gaic_anchors(w, h, bins=12.0):
    """原版 generate_bboxes，换算成 (x1, y1, x2, y2)。原版的 x 指行方向（高），y 指列方向（宽）。"""
    sh, sw = h / bins, w / bins
    out = []
    for x1 in range(0, 4):
        for y1 in range(0, 4):
            for x2 in range(8, 12):
                for y2 in range(8, 12):
                    if (x2 - x1) * (y2 - y1) > 0.4999 * bins * bins and 0.5 < (y2 - y1) * sw / (x2 - x1) / sh < 2.0:
                        out.append((sw * (0.5 + y1), sh * (0.5 + x1), sw * (0.5 + y2), sh * (0.5 + x2)))
    return np.array(out, np.float32)


def camera_candidates(w, h, sizes=(0.72, 0.76, 0.80, 0.84, 0.88, 0.92, 0.96), grid=5):
    """相机用候选框：与画面同宽高比（成片画幅不变）；边长 72%–96%，即保留 52%–92% 的面积，
    落在模型的训练分布内（原版候选框至少保留一半画面）；每种大小 5×5 个位置。"""
    out = []
    for s in sizes:
        bw, bh = w * s, h * s
        for j in range(grid):
            for i in range(grid):
                x1 = (w - bw) * i / (grid - 1)
                y1 = (h - bh) * j / (grid - 1)
                out.append((x1, y1, x1 + bw, y1 + bh))
    return np.array(out, np.float32)


def edge_boxes(w, h):
    """边界情况：整幅、贴边、超出画面、极小框、贴右边的窄条。"""
    return np.array([(0, 0, w, h), (0, 0, w - 1, h - 1), (-20, -20, w * 0.6, h * 0.6), (w * 0.5, h * 0.5, w + 30, h + 30),
                     (w * 0.3, h * 0.3, w * 0.3 + 4, h * 0.3 + 4), (w - 8, 0, w, h)], np.float32)


# ---------------- 对齐算子（Kotlin 实现的参考） ----------------

def _bilinear(feat, h, w):
    _, H, W = feat.shape
    hs = int(min(np.floor(h), H - 2))   # 原版：起始格最多取到 H-2，底边附近会外推（比例可超过 1）
    ws = int(min(np.floor(w), W - 2))
    hr = f32(h - f32(hs))
    wr = f32(w - f32(ws))
    return (feat[:, hs, ws] * (1 - hr) * (1 - wr) + feat[:, hs, ws + 1] * (1 - hr) * wr
            + feat[:, hs + 1, ws] * hr * (1 - wr) + feat[:, hs + 1, ws + 1] * hr * wr)


def _avgpool2(x):
    return (x[..., :-1, :-1] + x[..., 1:, :-1] + x[..., :-1, 1:] + x[..., 1:, 1:]) * f32(0.25)


def roi_align_avg(feat, boxes, scale=f32(1.0 / STRIDE)):
    """RoIAlignAvg（原版 roi_align.cpp，与 CUDA 核函数一致）：框内 10×10 点、每点一次双线性采样；
    框宽高按 终点-起点+1 计算；落在特征图外的点为 0；再 2×2 平均池化得到 9×9。"""
    C, H, W = feat.shape
    A = ALIGN + 1
    out = np.zeros((len(boxes), C, A, A), np.float32)
    for n, (x1, y1, x2, y2) in enumerate(boxes):
        sw, sh, ew, eh = f32(x1) * scale, f32(y1) * scale, f32(x2) * scale, f32(y2) * scale
        bh = f32(max(eh - sh + 1.0, 0.0) / (A - 1.0))
        bw = f32(max(ew - sw + 1.0, 0.0) / (A - 1.0))
        for ph in range(A):
            h = f32(f32(ph) * bh + sh)
            for pw in range(A):
                w = f32(f32(pw) * bw + sw)
                if 0 <= h < H and 0 <= w < W:
                    out[n, :, ph, pw] = _bilinear(feat, h, w)
    return _avgpool2(out)


def rod_align_avg(feat, boxes, scale=f32(1.0 / STRIDE)):
    """RoDAlignAvg（原版 rod_align.cpp，与 CUDA 核函数一致）：整张特征图上 10×10 点采样，
    步长 (H-1.001)/9；落在框内（含边界）的点为 0；再 2×2 平均池化得到 9×9。"""
    _, H, W = feat.shape
    A = ALIGN + 1
    bh = f32((H - 1.001) / (A - 1.0))
    bw = f32((W - 1.001) / (A - 1.0))
    hs = [f32(f32(p) * bh) for p in range(A)]
    ws = [f32(f32(p) * bw) for p in range(A)]
    grid = np.stack([np.stack([_bilinear(feat, h, w) for w in ws], -1) for h in hs], -2)  # C×A×A
    out = np.repeat(grid[None], len(boxes), 0)
    for n, (x1, y1, x2, y2) in enumerate(boxes):
        sw, sh, ew, eh = f32(x1) * scale, f32(y1) * scale, f32(x2) * scale, f32(y2) * scale
        for ph, h in enumerate(hs):
            for pw, w in enumerate(ws):
                if sh <= h <= eh and sw <= w <= ew:
                    out[n, :, ph, pw] = 0.0
    return _avgpool2(out)


def aligned(feat, boxes):
    return np.concatenate([roi_align_avg(feat, boxes), rod_align_avg(feat, boxes)], 1)  # N×16×9×9


# ---------------- 原版 C++ 算子（只用于比对） ----------------

def load_original_ops(build):
    from torch.utils.cpp_extension import load
    ops = {}
    for k in ("roi", "rod"):
        d = build / k
        d.mkdir(parents=True, exist_ok=True)
        src = (REF / f"{k}_align/src/{k}_align.cpp").read_text()
        # 只改编译兼容性：去掉已删除的 TH 头文件和 macOS 没有的 OpenMP；data<T>() 已改名为 data_ptr<T>()
        src = src.replace("#include <TH/TH.h>", "").replace("#include <omp.h>", "").replace(".data<float>()", ".data_ptr<float>()")
        (d / f"{k}_align.h").write_text((REF / f"{k}_align/src/{k}_align.h").read_text())
        (d / f"{k}_align.cpp").write_text(src)
        ops[k] = load(name=f"gaic_{k}_align_ref", sources=[str(d / f"{k}_align.cpp")], build_directory=str(d), verbose=False)
    return ops


def original_aligned(ops, feat, boxes):
    f = torch.from_numpy(np.ascontiguousarray(feat[None]))
    rois = torch.from_numpy(np.concatenate([np.zeros((len(boxes), 1), np.float32), boxes], 1))
    res = []
    for k in ("roi", "rod"):
        out = torch.zeros(len(boxes), feat.shape[0], ALIGN + 1, ALIGN + 1)
        ops[k].forward(ALIGN + 1, ALIGN + 1, 1.0 / STRIDE, f, rois, out)
        res.append(F.avg_pool2d(out, kernel_size=2, stride=1).numpy())
    return res


# ---------------- 主流程 ----------------

def sha256(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def draw(im, boxes, size, colors, path):
    sx, sy = im.width / size[0], im.height / size[1]
    vis = im.copy()
    d = ImageDraw.Draw(vis)
    lw = max(2, im.width // 160)
    for b, c in zip(boxes, colors):
        d.rectangle([b[0] * sx, b[1] * sy, b[2] * sx, b[3] * sy], outline=c, width=lw)
    vis.thumbnail((720, 720))
    vis.save(path, quality=88)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", default=str(HERE / "cache" / "gaic_mobilenetv2.pth"))
    ap.add_argument("--images", nargs="*", default=[])
    ap.add_argument("--out", default=str(HERE / "out"))
    ap.add_argument("--check-ops", action="store_true")
    ap.add_argument("--export", action="store_true")
    a = ap.parse_args()
    out = Path(a.out)
    (out / "vis").mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(0)
    torch.set_grad_enabled(False)

    g = load_model(a.weights)
    head = Head(g.FC_layers).eval()
    backbone = Backbone(g).eval()
    print("[1] 权重加载：OK（SHA-256 校验通过，参数一一对应）")

    PW, PH = 256, 352  # 竖拍 3:4 的模型输入
    if a.check_ops:
        t = time.time()
        ops = load_original_ops(out / "build")
        print(f"[2] 原版 C++ 算子编译完成（{time.time() - t:.0f} 秒）")
        boxes = np.concatenate([gaic_anchors(PW, PH), camera_candidates(PW, PH), edge_boxes(PW, PH)])
        for name, feat in (("随机特征", rng.standard_normal((REDDIM, PH // STRIDE, PW // STRIDE)).astype(np.float32)),
                           ("大数值特征", (rng.standard_normal((REDDIM, PH // STRIDE, PW // STRIDE)) * 50).astype(np.float32))):
            roi_ref, rod_ref = original_aligned(ops, feat, boxes)
            roi, rod = roi_align_avg(feat, boxes), rod_align_avg(feat, boxes)
            print(f"    {name}，{len(boxes)} 个框：RoI 最大误差 {np.abs(roi - roi_ref).max():.2e}，"
                  f"RoD 最大误差 {np.abs(rod - rod_ref).max():.2e}（数值范围 {np.abs(roi_ref).max():.1f}）")

    print("[3] 真实照片：原版打分头 vs 折叠后的全连接头，以及推荐裁切")
    for p in a.images:
        rgb, im = load_rgb(p)
        H, W = rgb.shape[:2]
        t = time.time()
        feat = backbone(torch.from_numpy(rgb[None]))[0].permute(2, 0, 1).numpy()
        t_bb = (time.time() - t) * 1000
        anchors = gaic_anchors(W, H)
        al = aligned(feat, anchors)
        s_conv = g.score(torch.from_numpy(al)).numpy()
        s_fc = head(torch.from_numpy(al.reshape(len(al), -1))).numpy()
        cams = camera_candidates(W, H)
        s_cam = head(torch.from_numpy(aligned(feat, cams).reshape(len(cams), -1))).numpy()
        ref_i = len(cams) - 13  # 最大一档（96%）居中的框，代表“基本保持当前构图”
        best_i = int(np.argmax(s_cam))
        b = cams[best_i]
        top = anchors[np.argsort(-s_fc)[:3]]
        name = Path(p).stem
        draw(im, [top[2], top[1], top[0], b], (W, H), ["#888888", "#BBBBBB", "#FFC24A", "#3DDC97"], out / "vis" / f"{name}.jpg")
        print(f"    {name}：输入 {W}×{H}，主干 {t_bb:.0f} ms，{len(anchors)} 个原版候选；两种打分头最大差 {np.abs(s_conv - s_fc).max():.1e}；"
              f"原版最佳 {np.round(top[0] / [W, H, W, H], 2).tolist()}；"
              f"同比例最佳 边长 {(b[2] - b[0]) / W:.2f} 中心 ({(b[0] + b[2]) / 2 / W:.2f}, {(b[1] + b[3]) / 2 / H:.2f})，"
              f"比保持构图高 {s_cam[best_i] - s_cam[ref_i]:+.3f}（分数范围 {s_cam.min():.2f}–{s_cam.max():.2f}）")

    if not a.export:
        return
    import litert_torch as aet  # 原 ai-edge-torch，已改名；旧包不再提供 convert
    print("[4] 导出 TFLite")
    files = {}
    sample = a.images[0] if a.images else None
    for (H, W) in ((PH, PW), (PW, PH)):
        x = torch.from_numpy(load_rgb(sample, (W, H))[0][None]) if sample else torch.rand(1, H, W, 3) * 255
        edge = aet.convert(backbone, (x,))
        path = out / f"gaic_backbone_{H}x{W}.tflite"
        edge.export(str(path))
        y_t = backbone(x).numpy()
        y_l = np.asarray(edge(x))
        files[path.name] = sha256(path)
        print(f"    {path.name}：{path.stat().st_size / 1e6:.1f} MB，输出 {list(y_l.shape)}，与 PyTorch 最大误差 {np.abs(y_l - y_t).max():.2e}"
              f"（数值范围 {np.abs(y_t).max():.1f}）")
    hx = torch.from_numpy(aligned(backbone(x)[0].permute(2, 0, 1).numpy(), camera_candidates(W, H))[:HEAD_N].reshape(-1, FEAT_LEN))
    hx = torch.cat([hx, torch.zeros(HEAD_N - len(hx), FEAT_LEN)]) if len(hx) < HEAD_N else hx
    edge = aet.convert(head, (hx,))
    path = out / f"gaic_head_n{HEAD_N}.tflite"
    edge.export(str(path))
    s_t = head(hx).numpy()
    s_l = np.asarray(edge(hx)).reshape(-1)
    files[path.name] = sha256(path)
    print(f"    {path.name}：{path.stat().st_size / 1e6:.1f} MB，与 PyTorch 最大误差 {np.abs(s_l - s_t).max():.2e}，"
          f"排序一致：{bool((np.argsort(-s_l)[:5] == np.argsort(-s_t)[:5]).all())}")

    # Kotlin 单测用的测试数据：竖拍输入的特征、若干候选框、对齐结果和分数
    rgb = load_rgb(sample, (PW, PH))[0] if sample else (rng.random((PH, PW, 3)) * 255).astype(np.float32)
    feat = backbone(torch.from_numpy(rgb[None]))[0].permute(2, 0, 1).numpy()
    tb = np.concatenate([camera_candidates(PW, PH)[[0, 87, 162, 174]], edge_boxes(PW, PH)[[0, 2, 3, 4]]])
    ta = aligned(feat, tb).reshape(len(tb), -1)
    vec = {"feat_shape": list(feat.shape), "feat": feat.flatten().tolist(), "boxes": tb.flatten().tolist(),
           "aligned": ta.flatten().tolist(), "scores": head(torch.from_numpy(ta)).numpy().tolist()}
    (out / "gaic_testvec.json").write_text(json.dumps(vec, separators=(",", ":")))

    manifest = {
        "model": "GAIC mobilenetv2 multi-scale shared (alignsize=9, reddim=8, downsample=4)",
        "source": SOURCE, "license": "MIT", "weights_sha256": WEIGHTS_SHA256,
        "input": {"format": "RGB float32 0..255, NHWC", "sizes_hw": [[PH, PW], [PW, PH]],
                  "note": "短边 256、两边取整到 32 的倍数；归一化（/256、减均值、除方差）已在模型内"},
        "feature": {"stride": STRIDE, "channels": REDDIM, "layout": "NHWC"},
        "align": {"samples": ALIGN + 1, "output": ALIGN, "spatial_scale": 1.0 / STRIDE,
                  "boxes": "x1,y1,x2,y2，模型输入图像的像素坐标", "reference": "gaic_convert.py: roi_align_avg / rod_align_avg"},
        "head": {"n": HEAD_N, "feat_len": FEAT_LEN, "order": "通道（0-7 RoI，8-15 RoD）→ 行 → 列"},
        "files": files,
    }
    (out / "gaic_manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2))
    print("    已写出 gaic_manifest.json、gaic_testvec.json")


if __name__ == "__main__":
    main()
