#!/usr/bin/env python3
"""Quantify discrete two-state flicker in a video or frame directory for a normalized ROI."""
import argparse
import glob
import json
import os
import subprocess
import numpy as np
from PIL import Image


def load_roi_means_from_video(source: str, roi):
    probe = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0",
         "-show_entries", "stream=width,height", "-of", "json", source],
        capture_output=True, text=True, check=True
    )
    info = json.loads(probe.stdout)["streams"][0]
    w, h = int(info["width"]), int(info["height"])
    x0, y0, x1, y1 = roi
    cx = int(w * x0)
    cy = int(h * y0)
    cw = max(1, int(w * x1) - cx)
    ch = max(1, int(h * y1) - cy)
    cmd = [
        "ffmpeg", "-v", "error", "-i", source,
        "-vf", f"crop={cw}:{ch}:{cx}:{cy}",
        "-fps_mode", "passthrough",
        "-f", "rawvideo", "-pix_fmt", "gray", "-"
    ]
    proc = subprocess.run(cmd, capture_output=True, check=True)
    frame_bytes = cw * ch
    nframes = len(proc.stdout) // frame_bytes
    if nframes == 0:
        raise SystemExit(f"No frames decoded from {source}")
    arr = np.frombuffer(proc.stdout[:nframes * frame_bytes], dtype=np.uint8).reshape(nframes, frame_bytes)
    return arr.mean(axis=1).astype(np.float32)


def load_roi_means_from_dir(source: str, roi):
    files = sorted(glob.glob(os.path.join(source, "*.png")))
    if not files:
        raise SystemExit(f"No pngs in {source}")
    x0, y0, x1, y1 = roi
    means = []
    for p in files:
        img = Image.open(p).convert("L")
        w, h = img.size
        crop = img.crop((int(w * x0), int(h * y0), int(w * x1), int(h * y1)))
        means.append(float(np.asarray(crop, dtype=np.float32).mean()))
    return np.array(means, dtype=np.float32)


def kmeans_2_1d(vals: np.ndarray):
    c0, c1 = float(np.percentile(vals, 20)), float(np.percentile(vals, 80))
    if abs(c1 - c0) < 1e-6:
        return np.zeros(len(vals), dtype=np.int32), c0, c1
    for _ in range(30):
        d0 = np.abs(vals - c0)
        d1 = np.abs(vals - c1)
        labels = (d1 < d0).astype(np.int32)
        if labels.sum() == 0 or labels.sum() == len(vals):
            break
        nc0 = float(vals[labels == 0].mean())
        nc1 = float(vals[labels == 1].mean())
        if abs(nc0 - c0) < 1e-6 and abs(nc1 - c1) < 1e-6:
            break
        c0, c1 = nc0, nc1
    if c0 > c1:
        labels = 1 - labels
        c0, c1 = c1, c0
    return labels, c0, c1


def run_lengths(labels: np.ndarray):
    runs = []
    cur = int(labels[0])
    length = 1
    for x in labels[1:]:
        xi = int(x)
        if xi == cur:
            length += 1
        else:
            runs.append(length)
            cur = xi
            length = 1
    runs.append(length)
    return runs


def analyze_vals(vals: np.ndarray):
    labels, dark_mean, bright_mean = kmeans_2_1d(vals)
    diffs = np.diff(vals)
    sign_flips = int(np.sum((diffs[1:] * diffs[:-1]) < 0)) if len(diffs) > 1 else 0
    flip_rate = sign_flips / max(1, len(diffs) - 1)
    transitions = int(np.sum(labels[1:] != labels[:-1]))
    runs = run_lengths(labels)
    delta = bright_mean - dark_mean
    s0 = float(vals[labels == 0].std()) if np.any(labels == 0) else 0.0
    s1 = float(vals[labels == 1].std()) if np.any(labels == 1) else 0.0
    pooled_std = max(1e-6, float(np.sqrt(0.5 * (s0 * s0 + s1 * s1))))
    separation_snr = delta / pooled_std
    return {
        "frames": len(vals),
        "mean": round(float(vals.mean()), 2),
        "std": round(float(vals.std()), 2),
        "min": round(float(vals.min()), 2),
        "max": round(float(vals.max()), 2),
        "dark_mean": round(dark_mean, 2),
        "bright_mean": round(bright_mean, 2),
        "delta": round(delta, 2),
        "separation_snr": round(separation_snr, 2),
        "transitions": transitions,
        "flip_rate": round(flip_rate, 3),
        "avg_run": round(float(np.mean(runs)), 2),
        "max_run": int(np.max(runs)),
        "head_40": [round(float(v), 1) for v in vals[:40]],
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("source", help="mp4 file or directory of pngs")
    ap.add_argument("--roi", default="0.43,0.55,0.58,0.85", help="x0,y0,x1,y1 normalized")
    args = ap.parse_args()
    roi = tuple(float(v) for v in args.roi.split(","))
    vals = load_roi_means_from_dir(args.source, roi) if os.path.isdir(args.source) else load_roi_means_from_video(args.source, roi)
    res = analyze_vals(vals)
    for k, v in res.items():
        print(f"{k}: {v}")


if __name__ == "__main__":
    main()
