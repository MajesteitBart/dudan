"""Turn downloaded detector checkpoints into ONNX once, so the test itself never unpickles anything.

python convert.py <checkpoint> <out.onnx> [height width]

A checkpoint is a pickle and can run code when opened. PyTorch's restricted loader opens it first and
refuses anything beyond plain tensors and the network layers listed here.
"""
import sys
from argparse import Namespace
from pathlib import Path

import torch

LAYERS = {
    "torch.nn.modules.activation": ["SiLU"], "torch.nn.modules.batchnorm": ["BatchNorm2d"],
    "torch.nn.modules.container": ["ModuleList", "Sequential"], "torch.nn.modules.conv": ["Conv2d"],
    "torch.nn.modules.linear": ["Identity"], "torch.nn.modules.pooling": ["MaxPool2d"],
    "torch.nn.modules.upsampling": ["Upsample"], "ultralytics.nn.tasks": ["DetectionModel"],
    "ultralytics.nn.modules.block": ["Attention", "Bottleneck", "C2PSA", "C3k", "C3k2", "PSABlock", "SPPF"],
    "ultralytics.nn.modules.conv": ["Concat", "Conv", "DWConv"], "ultralytics.nn.modules.head": ["Detect"],
}


def restricted_load(path, allowed):
    with torch.serialization.safe_globals(allowed):
        return torch.load(path, map_location="cpu", weights_only=True)


def main():
    source, target = Path(sys.argv[1]), Path(sys.argv[2])
    if source.suffix == ".pt":
        from importlib import import_module
        restricted_load(source, [getattr(import_module(m), name) for m, names in LAYERS.items() for name in names])
        from ultralytics import YOLO
        size = [int(n) for n in sys.argv[3:5]] or 640
        made = YOLO(str(source)).export(format="onnx", imgsz=size, opset=17, simplify=True, dynamic=False)
        Path(made).replace(target)
    else:
        restricted_load(source, [Namespace])
        from rfdetr import RFDETRMedium
        RFDETRMedium(pretrain_weights=str(source)).export(output_dir=str(target.parent / "rfdetr"))
        next((target.parent / "rfdetr").glob("*.onnx")).replace(target)
    print("wrote", target, target.stat().st_size)


if __name__ == "__main__":
    main()
