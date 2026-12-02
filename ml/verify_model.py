import os
import sys
import numpy as np
import tensorflow as tf
from tensorflow.lite.python import schema_py_generated as schema_fb

BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
MODEL_PATH = os.path.join(BASE, "app/src/main/assets/sms_classifier.tflite")
VOCAB_PATH = os.path.join(BASE, "app/src/main/assets/vocab.txt")

assert os.path.exists(MODEL_PATH), f"Missing model: {MODEL_PATH}"
assert os.path.exists(VOCAB_PATH), f"Missing vocab: {VOCAB_PATH}"

# 1. Verify TFLite operator versions are compatible with Android tensorflow-lite:2.16.1
with open(MODEL_PATH, "rb") as f:
    buf = f.read()
m = schema_fb.Model.GetRootAsModel(buf, 0)
op_names = {v: k for k, v in vars(schema_fb.BuiltinOperator).items() if isinstance(v, int)}
for i in range(m.OperatorCodesLength()):
    oc = m.OperatorCodes(i)
    code = oc.BuiltinCode() or oc.DeprecatedBuiltinCode()
    name = op_names.get(code, str(code))
    ver = oc.Version()
    if name == "FULLY_CONNECTED":
        assert ver <= 11, f"FULLY_CONNECTED v{ver} is incompatible with Android TFLite 2.16.1 (max v11)"

# 2. Verify inference on core SMS categories
char_to_id = {}
with open(VOCAB_PATH, "r", encoding="utf-8") as f:
    idx = 1
    for raw in f:
        raw = raw.rstrip("\n\r")
        if raw == "\\n": ch = "\n"
        elif raw == "\\r": ch = "\r"
        elif raw == "\\t": ch = "\t"
        elif len(raw) > 0: ch = raw[0]
        else: continue
        char_to_id[ch] = idx
        idx += 1

def encode(txt):
    arr = np.zeros((1, 180), dtype=np.int32)
    for i, ch in enumerate(txt[:180]):
        arr[0, i] = char_to_id.get(ch, ((ord(ch) & 0x7FFFFFFF) % 500) + 4501)
    return arr

interp = tf.lite.Interpreter(model_path=MODEL_PATH)
interp.allocate_tensors()
in_i = interp.get_input_details()[0]["index"]
out_i = interp.get_output_details()[0]["index"]

cases = [
    ("【京东】验证码111111（仅用于短信登录，5分钟内有效，第2次），工作人员不会向您索要，请勿向任何人泄露，谨防被骗。", 2),
    ("Your Google verification code is 839201.", 2),
    ("【淘宝】年终大促全场1折起，点击 https://abc123.cn/sale 抢购！退订回T", 1),
    ("【微粒贷】您有20万额度待领取，点击领取，回TD退订。", 1),
    ("【顺丰速运】您的快件SF123456已到达驿站，请凭取件码8291领取。", 0),
]
for txt, expected in cases:
    interp.set_tensor(in_i, encode(txt))
    interp.invoke()
    probs = interp.get_tensor(out_i)[0]
    pred = int(np.argmax(probs))
    assert pred == expected, f"Expected {expected}, got {pred} ({probs}) for: {txt}"

print(f"Model verification passed! ({len(cases)} inference cases + op version check)")
