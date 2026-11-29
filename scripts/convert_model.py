#!/usr/bin/env python3
"""
Downloads GantMan's open-source NSFW model (MobileNetV2 224x224, v1.1.0) and
converts it to TensorFlow Lite for 22Web:

    app/src/main/assets/nsfw_mobilenet_v2_224.tflite

Usage (Python 3.11 recommended):
    pip install "tensorflow==2.15.1" "tensorflow-hub==0.16.1" "tf-keras==2.15.1"
    python scripts/convert_model.py                 # downloads the release zip
    python scripts/convert_model.py path/to/model   # or convert a local .zip, .h5 or SavedModel dir

The model is published at https://github.com/GantMan/nsfw_model (release 1.1.0).
Check its licence terms before distributing.
"""
import glob
import os
import shutil
import sys
import tempfile
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "nsfw_mobilenet_v2_224.tflite")
RELEASE_URLS = [
    # Release asset names have varied; try the known ones in order.
    "https://github.com/GantMan/nsfw_model/releases/download/1.1.0/nsfw_mobilenet_v2_140_224.zip",
    "https://github.com/GantMan/nsfw_model/releases/download/1.1.0/mobilenet_v2_140_224.1.zip",
]


def fetch(work):
    for url in RELEASE_URLS:
        try:
            dest = os.path.join(work, os.path.basename(url))
            print("Downloading", url)
            urllib.request.urlretrieve(url, dest)
            return dest
        except Exception as e:  # noqa: BLE001
            print("  failed:", e)
    sys.exit("Could not download the model. Download a release zip from "
             "https://github.com/GantMan/nsfw_model/releases/tag/1.1.0 and pass its path.")


def find_model(path, work):
    if path.endswith(".zip"):
        with zipfile.ZipFile(path) as z:
            z.extractall(work)
        path = work
    if os.path.isfile(path):
        return path
    for z in glob.glob(os.path.join(path, "**", "*.zip"), recursive=True):
        with zipfile.ZipFile(z) as zf:
            zf.extractall(os.path.join(work, os.path.splitext(os.path.basename(z))[0]))
    if glob.glob(os.path.join(work, "*")):
        path_candidates = [path, work]
    else:
        path_candidates = [path]
    for base in path_candidates:
        saved = [os.path.dirname(p) for p in glob.glob(os.path.join(base, "**", "saved_model.pb"), recursive=True)]
        if saved:
            return sorted(saved, key=lambda p: ("224" not in p, len(p)))[0]
        h5 = glob.glob(os.path.join(base, "**", "*.h5"), recursive=True)
        if h5:
            return sorted(h5, key=lambda p: ("224" not in p, len(p)))[0]
    sys.exit(f"No SavedModel or .h5 found under {path}")


def convert(model_path):
    import tensorflow as tf

    if os.path.isdir(model_path):
        print("Converting SavedModel", model_path)
        conv = tf.lite.TFLiteConverter.from_saved_model(model_path)
    else:
        print("Converting Keras model", model_path)
        custom = {}
        try:
            import tensorflow_hub as hub
            custom["KerasLayer"] = hub.KerasLayer
        except ImportError:
            pass
        model = tf.keras.models.load_model(model_path, custom_objects=custom, compile=False)
        conv = tf.lite.TFLiteConverter.from_keras_model(model)
    conv.optimizations = [tf.lite.Optimize.DEFAULT]  # dynamic-range quantisation: ~4x smaller, float in/out
    data = conv.convert()

    interp = tf.lite.Interpreter(model_content=data)
    interp.allocate_tensors()
    ins, outs = interp.get_input_details()[0], interp.get_output_details()[0]
    print("input", ins["shape"], ins["dtype"], "output", outs["shape"], outs["dtype"])
    if list(ins["shape"][1:]) != [224, 224, 3] or outs["shape"][-1] != 5:
        sys.exit("Unexpected model shape; 22Web expects [1,224,224,3] -> [1,5]")
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "wb") as f:
        f.write(data)
    print(f"Wrote {OUT} ({len(data) / 1e6:.1f} MB)")


def main():
    work = tempfile.mkdtemp(prefix="nsfw-")
    try:
        src = sys.argv[1] if len(sys.argv) > 1 else fetch(work)
        convert(find_model(src, work))
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
