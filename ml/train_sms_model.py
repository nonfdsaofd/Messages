import csv
import json
import os
import random
import re
from collections import Counter
import numpy as np
import tensorflow as tf
from datasets import load_dataset
from sklearn.model_selection import train_test_split
from sklearn.metrics import classification_report, confusion_matrix

SEED = 42
random.seed(SEED)
np.random.seed(SEED)
tf.random.set_seed(SEED)

MAX_LEN = 180
MAX_VOCAB = 4500
HASH_BUCKETS = 500
TOTAL_VOCAB = MAX_VOCAB + HASH_BUCKETS + 2  # 0=PAD, 1..MAX_VOCAB=vocab, rest=hash buckets

# 1. Load real datasets
samples = []  # (text, label) -> 0: Normal, 1: Spam, 2: OTP

ds_en = load_dataset("ucirvine/sms_spam", split="train")
for row in ds_en:
    txt = row["sms"].strip()
    lbl = int(row["label"])
    if txt:
        samples.append((txt, lbl))

zh_csv = "/root/.cache/huggingface/hub/datasets--Olivi-9--Chinese-Spam-Dataset/snapshots/0bd3d7a10912b1afe1b1c4f4da813a6a72782552/train.csv"
with open(zh_csv, "r", encoding="utf-8", errors="replace") as f:
    reader = csv.reader(f)
    next(reader)
    for r in reader:
        if len(r) >= 2 and r[0] in ("0", "1"):
            txt = r[1].strip()
            if txt:
                samples.append((txt, int(r[0])))

print(f"Loaded real samples: {len(samples)}")

# 2. Generate diverse Chinese & English SMS Spam, OTP, and Normal hard-negatives
brands_zh = [
    "淘宝", "京东", "拼多多", "美团", "饿了么", "支付宝", "微信", "抖音", "快手", "小红书",
    "中国移动", "中国联通", "中国电信", "招商银行", "工商银行", "建设银行", "农业银行", "中国银行",
    "中信银行", "平安银行", "顺丰速运", "菜鸟驿站", "携程", "飞猪", "去哪儿", "滴滴出行",
    "12306", "华为", "小米", "荣耀", "网易", "腾讯", "百度", "哔哩哔哩", "知乎", "高德地图",
    "微众银行", "蚂蚁借呗", "度小满", "唯品会", "得物", "贝壳找房", "链家", "Boss直聘"
]
brands_en = [
    "Google", "Apple", "Amazon", "Microsoft", "GitHub", "OpenAI", "PayPal", "Netflix",
    "Uber", "Binance", "Coinbase", "Meta", "Instagram", "WhatsApp", "Discord", "Steam",
    "Bank of America", "Chase", "Stripe", "Cloudflare", "LinkedIn", "Twitter"
]

def rand_code():
    kind = random.choice(["4d", "6d", "6d", "6d", "5d", "6an"])
    if kind == "4d":
        return "".join(random.choices("0123456789", k=4))
    elif kind == "5d":
        return "".join(random.choices("0123456789", k=5))
    elif kind == "6an":
        return "".join(random.choices("0123456789ABCDEFGHJKLMNPQRSTUVWXYZ", k=6))
    return "".join(random.choices("0123456789", k=6))

def rand_tail():
    return "".join(random.choices("0123456789", k=4))

def rand_url():
    dom = "".join(random.choices("abcdefghijklmnopqrstuvwxyz0123456789", k=random.randint(4, 8)))
    tld = random.choice([".cn", ".com", ".cc", ".vip", ".top", ".xyz"])
    path = "".join(random.choices("abcdefghijklmnopqrstuvwxyz0123456789", k=random.randint(3, 6)))
    return f"https://{dom}{tld}/{path}"

# OTP templates (Label = 2)
otp_zh_templates = [
    "【{b}】验证码：{c}，您正在登录{b}，5分钟内有效，请勿泄露给他人。",
    "【{b}】您的动态验证码为 {c}，有效期10分钟。如非本人操作，请忽略本短信。",
    "【{b}】{c}（登录验证码，请勿转发或告知他人）。",
    "【{b}】校验码：{c}，您正在进行身份验证，切勿向他人提供。",
    "【{b}】尊敬的用户，您本次操作的短信验证码是{c}，请在3分钟内输入。",
    "【{b}】您尾号{t}的银行卡正在进行快捷支付，验证码：{c}，工作人员绝不会索要此码。",
    "【{b}】随机密码：{c}，用于本次业务办理，15分钟内有效。",
    "【{b}】注册验证码 {c}，欢迎使用{b}，请勿将验证码告知他人。",
    "【{b}】修改密码验证码：{c}。如非本人操作，请及时修改账户密码。",
    "您的{b}验证码为{c}，请在页面中输入完成验证，切勿泄露。",
    "[{b}] 验证码 {c}，用于绑定手机号，5分钟内有效。",
    "【{b}】安全校验码：{c}，您正在解除设备绑定，请勿泄露。",
]

otp_en_templates = [
    "Your {b} verification code is {c}. It expires in 10 minutes.",
    "[{b}] {c} is your authentication code. Do not share it with anyone.",
    "{c} is your {b} OTP. Please do not share this code with anyone.",
    "{b}: Use verification code {c} to sign in to your account.",
    "Your one-time passcode for {b} is {c}. Valid for 5 mins.",
    "G-{c} is your {b} verification code.",
    "Security alert: Your {b} login code is {c}. Never share this code.",
]

for _ in range(4200):
    b = random.choice(brands_zh)
    t = random.choice(otp_zh_templates)
    samples.append((t.format(b=b, c=rand_code(), t=rand_tail()), 2))

for _ in range(1800):
    b = random.choice(brands_en)
    t = random.choice(otp_en_templates)
    samples.append((t.format(b=b, c=rand_code()), 2))

# Realistic Chinese SMS Spam templates (Label = 1)
spam_brands = [
    "淘宝特卖", "京东金融", "度小满", "放心借", "微粒贷", "平安普惠", "澳门新葡京",
    "威尼斯人", "优品商城", "大润发", "移动商城", "联通特惠", "电信营业厅",
    "万科地产", "保利楼盘", "中公教育", "新东方", "医美中心", "茅台专享", "唯品会"
]
spam_zh_templates = [
    "【{b}】尊敬的会员，您有最高{m}万元备用金待领取，日息低至0.02%，点击 {u} 立即申请，拒收请回复R。",
    "【{b}】年终大促！全场低至{d}折起，满300减50优惠券已发至您账户，点击 {u} 抢购！退订回T",
    "【{b}】恭喜您获得{m}元现金红包，限时今日领取，戳 {u} 立即提现，回TD退订。",
    "【{b}】您的手机号已被选中免费升级5G尊享套餐，首月0元，回复1办理，退订回N。",
    "【{b}】诚聘兼职刷单，日结300-800元，时间自由，加微信号 wx{t} 了解详情！",
    "【{b}】精选学区现房首付{m}万起，地铁口直达，周末看房享98折，详询138{t}{t}，退订回T。",
    "【{b}】会员专享福利：充100送50，更有VIP豪礼相送，点击 {u} 参与活动，回N退订。",
    "【{b}】您的积分即将清零！请立即登录 {u} 兑换超值好礼，逾期作废。退订回TD",
    "【{b}】全网最低价！名牌手表/白酒工厂直供，货到付款，加V：vip{t}，退订回T。",
    "【{b}】私人定制贷款，无抵押秒下款，额度5-50万，当天到账，点击 {u} 办理。",
    "【{b}】注册即送88元彩金，真人娱乐捕鱼棋牌应有尽有，网址 {u} 随时提现！",
    "【{b}】您的ETC认证已过期，请于24小时内点击 {u} 完成激活，以免影响高速通行！",
]

for _ in range(3600):
    b = random.choice(spam_brands)
    t = random.choice(spam_zh_templates)
    m = random.choice([5, 10, 15, 20, 50, 88, 188, 500])
    d = random.choice([1, 2, 3, 5, 6])
    samples.append((t.format(b=b, m=m, d=d, u=rand_url(), t=rand_tail()), 1))

# Realistic Chinese Normal SMS & Hard Negatives (containing numbers, NOT OTP/Spam) (Label = 0)
normal_zh_templates = [
    "【{b}】您尾号{t}的账户于12月{d}日收入人民币{m}.00元，当前活期余额{b_amt}.50元。",
    "【{b}】您尾号{t}信用卡本期账单金额{m}.80元，最后还款日12月{d}日。",
    "【{b}】您的快件 SF{t}{t}01 已到达{loc}，请凭取件码 {t} 前往菜鸟驿站领取。",
    "【{b}】您的外卖已由骑手取货，预计15分钟内送达，骑手电话139{t}{t}。",
    "【12306】您已成功购买12月{d}日G{m}次列车{d}车0{d}F号车票，请凭身份证乘车。",
    "【{b}】尊敬的客户，您本月话费账单已出，消费{m}.20元，剩余流量12.5GB。",
    "晚上{d}点一起吃饭吗？我大概{d}点半到地铁站，到时候电话联系。",
    "好的，收到，文件我已经发到你邮箱了，总共{m}页，注意查收。",
    "妈，我周末回家，车票买好了，周六上午{d}点到站。",
    "明天下午2点在{m}会议室开项目评审会，请提前准备好PPT。",
    "【医院】您已成功预约明日上午9:30心内科专家号，就诊序号{d}，请携带身份证就诊。",
    "【物业通知】小区将于明日9:00-17:00进行水箱清洗，请提前储水，给您带来不便敬请谅解。",
]
locs = ["朝阳区驿站", "科技园丰巢柜", "花园小区门卫室", "南门快递柜"]

for _ in range(3000):
    b = random.choice(["招商银行", "中国银行", "工商银行", "顺丰速运", "美团", "中国移动", "京东快递"])
    t = random.choice(normal_zh_templates)
    d = random.randint(10, 28)
    m = random.randint(10, 999)
    b_amt = random.randint(1000, 50000)
    samples.append((t.format(b=b, t=rand_tail(), d=d, m=m, b_amt=b_amt, loc=random.choice(locs)), 0))

random.shuffle(samples)
texts = [x[0] for x in samples]
labels = np.array([x[1] for x in samples], dtype=np.int32)

print("Class counts (0=Normal, 1=Spam, 2=OTP):", Counter(labels))

# 3. Train/Val split
X_train_txt, X_val_txt, y_train, y_val = train_test_split(
    texts, labels, test_size=0.15, random_state=SEED, stratify=labels
)

# 4. Build character vocabulary on training set only
char_counter = Counter()
for t in X_train_txt:
    char_counter.update(t)

most_common_chars = [ch for ch, _ in char_counter.most_common(MAX_VOCAB)]
char_to_id = {ch: idx + 1 for idx, ch in enumerate(most_common_chars)}  # 1..MAX_VOCAB

def encode_text(text: str) -> np.ndarray:
    arr = np.zeros(MAX_LEN, dtype=np.int32)
    for i, ch in enumerate(text[:MAX_LEN]):
        idx = char_to_id.get(ch)
        if idx is None:
            # Deterministic hash bucket matching Kotlin implementation:
            # (ch.code and 0x7fffffff) % HASH_BUCKETS + MAX_VOCAB + 1
            idx = (ord(ch) & 0x7FFFFFFF) % HASH_BUCKETS + MAX_VOCAB + 1
        arr[i] = idx
    return arr

X_train = np.stack([encode_text(t) for t in X_train_txt])
X_val = np.stack([encode_text(t) for t in X_val_txt])

# 5. Build lightweight Char-CNN model
inputs = tf.keras.Input(shape=(MAX_LEN,), dtype=tf.int32, name="input_ids")
x = tf.keras.layers.Embedding(input_dim=TOTAL_VOCAB, output_dim=48, name="char_emb")(inputs)

c2 = tf.keras.layers.Conv1D(64, 2, activation="relu", padding="same")(x)
c3 = tf.keras.layers.Conv1D(64, 3, activation="relu", padding="same")(x)
c5 = tf.keras.layers.Conv1D(64, 5, activation="relu", padding="same")(x)
merged = tf.keras.layers.Concatenate()([c2, c3, c5])

p_max = tf.keras.layers.GlobalMaxPooling1D()(merged)
p_avg = tf.keras.layers.GlobalAveragePooling1D()(merged)
feat = tf.keras.layers.Concatenate()([p_max, p_avg])

feat = tf.keras.layers.Dropout(0.35)(feat)
feat = tf.keras.layers.Dense(64, activation="relu")(feat)
feat = tf.keras.layers.Dropout(0.25)(feat)
outputs = tf.keras.layers.Dense(3, activation="softmax", name="probs")(feat)

model = tf.keras.Model(inputs=inputs, outputs=outputs)
model.compile(
    optimizer=tf.keras.optimizers.Adam(learning_rate=1.5e-3),
    loss="sparse_categorical_crossentropy",
    metrics=["accuracy"],
)
model.summary()

callbacks = [
    tf.keras.callbacks.EarlyStopping(monitor="val_accuracy", patience=3, restore_best_weights=True),
    tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=2, min_lr=1e-4),
]

history = model.fit(
    X_train, y_train,
    validation_data=(X_val, y_val),
    epochs=12,
    batch_size=128,
    callbacks=callbacks,
    verbose=2,
)

# 6. Evaluate
val_preds = np.argmax(model.predict(X_val, batch_size=256, verbose=0), axis=1)
print("\n=== Validation Classification Report ===")
print(classification_report(y_val, val_preds, target_names=["Normal(0)", "Spam(1)", "OTP(2)"], digits=4))
print("Confusion Matrix:\n", confusion_matrix(y_val, val_preds))

# 7. Export vocab.txt (one character per line, index = line_number + 1; escaped newline/tab)
with open("/content/sms_train/vocab.txt", "w", encoding="utf-8") as f:
    for ch in most_common_chars:
        if ch == "\n":
            f.write("\\n\n")
        elif ch == "\r":
            f.write("\\r\n")
        elif ch == "\t":
            f.write("\\t\n")
        else:
            f.write(ch + "\n")

# 8. Convert to TFLite (float16 / dynamic range quantization for tiny footprint & fast CPU inference)
converter = tf.lite.TFLiteConverter.from_keras_model(model)
converter.optimizations = [tf.lite.Optimize.DEFAULT]
tflite_model = converter.convert()

tflite_path = "/content/sms_train/sms_classifier.tflite"
with open(tflite_path, "wb") as f:
    f.write(tflite_model)

print(f"\nSaved TFLite model: {tflite_path} ({len(tflite_model) / 1024:.1f} KB)")

# 9. Verify TFLite inference on real-world edge cases
interpreter = tf.lite.Interpreter(model_path=tflite_path)
interpreter.allocate_tensors()
in_det = interpreter.get_input_details()[0]
out_det = interpreter.get_output_details()[0]

test_cases = [
    ("【支付宝】验证码：482910，您正在登录支付宝，5分钟内有效，请勿泄露。", "OTP"),
    ("Your Google verification code is 839201.", "OTP"),
    ("【淘宝】年终大促全场1折起，点击 https://abc123.cn/sale 抢购！退订回T", "Spam"),
    ("【微粒贷】您有20万额度待领取，点击领取，回TD退订。", "Spam"),
    ("FREE entry in 2 a wkly comp to win FA Cup tkts! Text WIN to 87121 now!", "Spam"),
    ("【顺丰速运】您的快件SF123456已由菜鸟驿站代收，取件码 8291。", "Normal"),
    ("【招商银行】您尾号8829卡支出128.00元，余额10240.00元。", "Normal"),
    ("晚上7点一起去吃火锅吗？", "Normal"),
]

labels_map = ["Normal", "Spam", "OTP"]
print("\n=== TFLite Edge-Case Verification ===")
for txt, expected in test_cases:
    inp = encode_text(txt)[None, :]
    interpreter.set_tensor(in_det["index"], inp)
    interpreter.invoke()
    probs = interpreter.get_tensor(out_det["index"])[0]
    pred = labels_map[int(np.argmax(probs))]
    print(f"Expected={expected:6s} | Pred={pred:6s} ({probs[0]:.2f}, {probs[1]:.2f}, {probs[2]:.2f}) | {txt[:45]}")
