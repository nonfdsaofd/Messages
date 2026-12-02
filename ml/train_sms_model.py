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

    raw_samples = load_jsonl(args.base_dataset)
    print(f"Loaded base samples: {len(raw_samples)} from {args.base_dataset}")
    labels_by_text = {}
    original_by_text = {}
    for text, label in raw_samples:
        key = " ".join(text.split())
        labels_by_text.setdefault(key, set()).add(label)
        original_by_text.setdefault(key, text)
    conflicts = {key for key, values in labels_by_text.items() if len(values) > 1}
    if conflicts:
        print(f"Warning: excluded {len(conflicts)} texts with conflicting labels")
    samples = [(original_by_text[key], next(iter(values)))
               for key, values in labels_by_text.items() if len(values) == 1]
    random.shuffle(samples)
    texts = [x[0] for x in samples]
    labels = np.array([x[1] for x in samples], dtype=np.int32)
    print("Deduplicated class counts (0=Normal, 1=Spam, 2=OTP):", Counter(labels))
    train_indices, val_indices = train_test_split(
        np.arange(len(texts)), test_size=0.15, random_state=SEED, stratify=labels
    )
    X_train_txt = [texts[i] for i in train_indices]
    X_val_txt = [texts[i] for i in val_indices]
    y_train = labels[train_indices]
    y_val = labels[val_indices]

    validation_keys = {" ".join(text.split()) for text in X_val_txt}
    feedback_by_text = {}
    conflicting_feedback = set()
    validation_overlap = 0
    for extra_path in args.extra_dataset:
        extra = load_jsonl(extra_path)
        print(f"Loaded extra samples: {len(extra)} (training only, x{args.extra_weight}) from {extra_path}")
        for text, label in extra:
            key = " ".join(text.split())
            if key in validation_keys:
                validation_overlap += 1
                continue
            previous = feedback_by_text.get(key)
            if previous is not None and previous[1] != label:
                conflicting_feedback.add(key)
            else:
                feedback_by_text[key] = (text, label)
    for key in conflicting_feedback:
        feedback_by_text.pop(key, None)
    if validation_overlap:
        print(f"Skipped {validation_overlap} feedback rows overlapping validation texts")
    if conflicting_feedback:
        print(f"Skipped {len(conflicting_feedback)} feedback texts with conflicting labels")
    weighted_feedback = list(feedback_by_text.values()) * max(1, args.extra_weight)
    X_train_txt.extend(text for text, _ in weighted_feedback)
    if weighted_feedback:
        y_train = np.concatenate((y_train, np.array([label for _, label in weighted_feedback], dtype=np.int32)))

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
