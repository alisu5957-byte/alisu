"""Convert veritaderm.pt (YOLOv11) into veritaderm.onnx for the Android app."""

from __future__ import annotations

import argparse
import shutil
from pathlib import Path


def main() -> None:
    parser = argparse.ArgumentParser(description="Export YOLOv11 .pt weights to ONNX (FP32).")
    parser.add_argument("--weights", default="veritaderm.pt", help="Path to veritaderm.pt")
    parser.add_argument(
        "--out",
        default="app/src/main/assets/veritaderm.onnx",
        help="Destination path for veritaderm.onnx",
    )
    parser.add_argument("--imgsz", type=int, default=640, help="Input image size (default: 640)")
    parser.add_argument("--opset", type=int, default=17, help="ONNX opset version (default: 17)")
    parser.add_argument("--no-simplify", action="store_true", help="Skip onnxsim/onnxslim")
    args = parser.parse_args()

    weights = Path(args.weights).resolve()
    if not weights.is_file():
        raise FileNotFoundError(
            f"لم يتم العثور على ملف النموذج: {weights}\n"
            "ضع veritaderm.pt في نفس المجلد أو مرّر مساره عبر --weights"
        )

    from ultralytics import YOLO

    print(f"[1/2] Loading {weights.name} ...")
    model = YOLO(str(weights))

    print(f"[2/2] Exporting ONNX (FP32, imgsz={args.imgsz}, opset={args.opset}) ...")
    exported = Path(
        model.export(
            format="onnx",
            imgsz=args.imgsz,
            opset=args.opset,
            half=False,
            dynamic=False,
            simplify=not args.no_simplify,
        )
    )

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if exported.resolve() != out_path.resolve():
        shutil.move(str(exported), str(out_path))

    size_mb = out_path.stat().st_size / (1024 * 1024)
    print(f"DONE: {out_path} ({size_mb:.2f} MB)")
    print("انسخ هذا الملف إلى هاتفك ثم اضغط «استيراد نموذج (.onnx)» داخل التطبيق.")


if __name__ == "__main__":
    main()
