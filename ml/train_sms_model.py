import argparse
import json
import os
import random
from collections import Counter
import numpy as np
import tensorflow as tf
from sklearn.metrics import classification_report, confusion_matrix
from sklearn.model_selection import train_test_split

SEED = 42
MAX_LEN = 180
MAX_VOCAB = 4500
HASH_BUCKETS = 500
TOTAL_VOCAB = MAX_VOCAB + HASH_BUCKETS + 2  # 0=PAD, 1..MAX_VOCAB=vocab, rest=hash buckets


def load_jsonl(path: str):
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            txt = str(obj.get("text", "")).strip()
            lbl = int(obj["label"])
            if txt and lbl in (0, 1, 2):
                rows.append((txt, lbl))
    return rows


def main():
    parser = argparse.ArgumentParser(description="Train 3-class SMS TFLite model (Normal/Spam/OTP)")
    parser.add_argument(
        "--base-dataset",
        default=os.path.join(os.path.dirname(__file__), "datasets", "base_dataset.jsonl"),
        help="Path to base JSONL dataset",
    )
    parser.add_argument(
        "--extra-dataset",
        action="append",
        default=[],
        help="Path(s) to user-exported feedback JSONL dataset(s) to merge for retraining",
    )
    parser.add_argument(
        "--extra-weight",
        type=int,
        default=3,
        help="Repeat factor for user-labeled feedback samples (default: 3)",
    )
    parser.add_argument(
        "--output-dir",
        default=os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets")),
        help="Directory to write sms_classifier.tflite and vocab.txt",
    )
    parser.add_argument("--epochs", type=int, default=12)
    args = parser.parse_args()

    random.seed(SEED)
    np.random.seed(SEED)
    tf.random.set_seed(SEED)

    samples = load_jsonl(args.base_dataset)
    print(f"Loaded base samples: {len(samples)} from {args.base_dataset}")

    for extra_path in args.extra_dataset:
        extra = load_jsonl(extra_path)
        print(f"Loaded extra samples: {len(extra)} (x{args.extra_weight}) from {extra_path}")
        samples.extend(extra * max(1, args.extra_weight))

    random.shuffle(samples)
    texts = [x[0] for x in samples]
    labels = np.array([x[1] for x in samples], dtype=np.int32)
    print("Class counts (0=Normal, 1=Spam, 2=OTP):", Counter(labels))

    X_train_txt, X_val_txt, y_train, y_val = train_test_split(
        texts, labels, test_size=0.15, random_state=SEED, stratify=labels
    )

    char_counter = Counter()
    for t in X_train_txt:
        char_counter.update(t)

    most_common_chars = [ch for ch, _ in char_counter.most_common(MAX_VOCAB)]
    char_to_id = {ch: idx + 1 for idx, ch in enumerate(most_common_chars)}

    def encode_text(text: str) -> np.ndarray:
        arr = np.zeros(MAX_LEN, dtype=np.int32)
        for i, ch in enumerate(text[:MAX_LEN]):
            idx = char_to_id.get(ch)
            if idx is None:
                idx = (ord(ch) & 0x7FFFFFFF) % HASH_BUCKETS + MAX_VOCAB + 1
            arr[i] = idx
        return arr

    X_train = np.stack([encode_text(t) for t in X_train_txt])
    X_val = np.stack([encode_text(t) for t in X_val_txt])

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

    callbacks = [
        tf.keras.callbacks.EarlyStopping(monitor="val_accuracy", patience=3, restore_best_weights=True),
        tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=2, min_lr=1e-4),
    ]

    model.fit(
        X_train, y_train,
        validation_data=(X_val, y_val),
        epochs=args.epochs,
        batch_size=128,
        callbacks=callbacks,
        verbose=2,
    )

    val_preds = np.argmax(model.predict(X_val, batch_size=256, verbose=0), axis=1)
    print("\n=== Validation Classification Report ===")
    print(classification_report(y_val, val_preds, target_names=["Normal(0)", "Spam(1)", "OTP(2)"], digits=4))
    print("Confusion Matrix:\n", confusion_matrix(y_val, val_preds))

    os.makedirs(args.output_dir, exist_ok=True)
    vocab_path = os.path.join(args.output_dir, "vocab.txt")
    with open(vocab_path, "w", encoding="utf-8") as f:
        for ch in most_common_chars:
            if ch == "\n":
                f.write("\\n\n")
            elif ch == "\r":
                f.write("\\r\n")
            elif ch == "\t":
                f.write("\\t\n")
            else:
                f.write(ch + "\n")

    # Export float32 TFLite to avoid newer quantized op versions (e.g. FULLY_CONNECTED v12) incompatible with older Android TFLite AARs
    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    tflite_model = converter.convert()

    tflite_path = os.path.join(args.output_dir, "sms_classifier.tflite")
    with open(tflite_path, "wb") as f:
        f.write(tflite_model)

    print(f"Saved vocab: {vocab_path}")
    print(f"Saved TFLite model: {tflite_path} ({len(tflite_model) / 1024:.1f} KB)")


if __name__ == "__main__":
    main()
