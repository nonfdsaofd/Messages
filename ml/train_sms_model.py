import argparse
import os
import random
from collections import Counter
import numpy as np
import tensorflow as tf
from sklearn.metrics import accuracy_score, classification_report, confusion_matrix, f1_score, recall_score
from sklearn.model_selection import train_test_split

from sms_dataset import (
    collect_feedback_samples,
    deduplicate_samples,
    load_jsonl,
    split_base_excluding_feedback,
)

SEED = 42
MAX_LEN = 180
MAX_VOCAB = 4500
HASH_BUCKETS = 500
TOTAL_VOCAB = MAX_VOCAB + HASH_BUCKETS + 2  # 0=PAD, 1..MAX_VOCAB=vocab, rest=hash buckets


class MacroF1EarlyStopping(tf.keras.callbacks.Callback):
    """Stop training when validation 3-class Macro-F1 plateaus and restore best weights."""

    def __init__(self, X_val: np.ndarray, y_val: np.ndarray, patience: int = 5, min_delta: float = 1e-4):
        super().__init__()
        self.X_val = X_val
        self.y_val = y_val
        self.patience = patience
        self.min_delta = min_delta
        self.best_f1 = -1.0
        self.best_epoch = 0
        self.best_weights = None
        self.wait = 0

    def on_epoch_end(self, epoch, logs=None):
        val_probs = self.model.predict(self.X_val, batch_size=256, verbose=0)
        val_preds = np.argmax(val_probs, axis=1)
        macro_f1 = float(f1_score(self.y_val, val_preds, average="macro"))
        recalls = recall_score(self.y_val, val_preds, average=None, labels=[0, 1, 2])
        print(
            f"  [val] epoch={epoch + 1} macro_f1={macro_f1:.4f} "
            f"recall=(N:{recalls[0]:.4f}, S:{recalls[1]:.4f}, O:{recalls[2]:.4f})"
        )
        if macro_f1 > self.best_f1 + self.min_delta:
            self.best_f1 = macro_f1
            self.best_epoch = epoch + 1
            self.best_weights = self.model.get_weights()
            self.wait = 0
        else:
            self.wait += 1
            if self.wait >= self.patience:
                print(
                    f"Early stopping on val_macro_f1 at epoch {epoch + 1}; "
                    f"restoring best epoch {self.best_epoch} (macro_f1={self.best_f1:.4f})"
                )
                self.model.stop_training = True

    def on_train_end(self, logs=None):
        if self.best_weights is not None:
            self.model.set_weights(self.best_weights)
            print(f"Restored best weights from epoch {self.best_epoch} (macro_f1={self.best_f1:.4f})")


def run_tflite_inference(tflite_path: str, X: np.ndarray) -> np.ndarray:
    interp = tf.lite.Interpreter(model_path=tflite_path)
    interp.allocate_tensors()
    in_i = interp.get_input_details()[0]["index"]
    out_i = interp.get_output_details()[0]["index"]
    preds = np.empty(len(X), dtype=np.int32)
    for i in range(len(X)):
        interp.set_tensor(in_i, X[i:i + 1])
        interp.invoke()
        probs = interp.get_tensor(out_i)[0]
        preds[i] = int(np.argmax(probs))
    return preds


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
        default=1,
        help="Repeat factor for user-labeled feedback samples (default: 1)",
    )
    parser.add_argument(
        "--output-dir",
        default=os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets")),
        help="Directory to write sms_classifier.tflite and vocab.txt",
    )
    parser.add_argument("--epochs", type=int, default=20)
    args = parser.parse_args()

    random.seed(SEED)
    np.random.seed(SEED)
    tf.random.set_seed(SEED)

    raw_samples = load_jsonl(args.base_dataset)
    print(f"Loaded base samples: {len(raw_samples)} from {args.base_dataset}")
    samples, base_conflicts = deduplicate_samples(raw_samples)
    if base_conflicts:
        print(f"Warning: excluded {base_conflicts} base texts with conflicting labels")

    feedback_datasets = []
    for extra_path in args.extra_dataset:
        extra = load_jsonl(extra_path)
        print(f"Loaded valid extra samples: {len(extra)} from {extra_path}")
        feedback_datasets.append(extra)

    feedback_samples, feedback_stats = collect_feedback_samples(feedback_datasets)

    # Exclude base rows that overlap with human feedback BEFORE splitting the validation pool
    # so feedback always enters training without leaking into the held-out validation set.
    non_overlap_base, overridden_base = split_base_excluding_feedback(samples, feedback_samples)
    random.shuffle(non_overlap_base)
    texts = [x[0] for x in non_overlap_base]
    labels = np.array([x[1] for x in non_overlap_base], dtype=np.int32)
    print("Base pool class counts (0=Normal, 1=Spam, 2=OTP):", Counter(labels))

    class_counts = Counter(labels)
    stratify = labels if len(class_counts) > 1 and min(class_counts.values()) >= 2 else None
    train_indices, val_indices = train_test_split(
        np.arange(len(texts)), test_size=0.15, random_state=SEED, stratify=stratify
    )
    base_train = [(texts[i], int(labels[i])) for i in train_indices]
    validation = [(texts[i], int(labels[i])) for i in val_indices]

    weight = max(1, int(args.extra_weight))
    merged_train = base_train + (feedback_samples * weight)
    print(
        "Feedback merge: "
        f"accepted={feedback_stats['accepted_feedback']}, "
        f"overrode_base={overridden_base}, "
        f"skipped_conflicts={feedback_stats['conflicting_feedback']}, "
        f"weight=x{weight}"
    )

    X_train_txt = [text for text, _ in merged_train]
    y_train = np.array([label for _, label in merged_train], dtype=np.int32)
    X_val_txt = [text for text, _ in validation]
    y_val = np.array([label for _, label in validation], dtype=np.int32)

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
        tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=2, min_lr=1e-4),
        MacroF1EarlyStopping(X_val, y_val, patience=5, min_delta=1e-4),
    ]

    model.fit(
        X_train, y_train,
        validation_data=(X_val, y_val),
        epochs=args.epochs,
        batch_size=128,
        callbacks=callbacks,
        verbose=2,
    )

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

    # Evaluate using the actual exported TFLite model (not just Keras)
    val_preds = run_tflite_inference(tflite_path, X_val)
    val_acc = accuracy_score(y_val, val_preds)
    val_f1 = f1_score(y_val, val_preds, average="macro")
    print(f"\n=== Exported TFLite Validation Report (acc={val_acc:.4f}, macro_f1={val_f1:.4f}) ===")
    print(classification_report(y_val, val_preds, target_names=["Normal(0)", "Spam(1)", "OTP(2)"], digits=4))
    print("Confusion Matrix:\n", confusion_matrix(y_val, val_preds))

    if feedback_samples:
        X_fb = np.stack([encode_text(t) for t, _ in feedback_samples])
        y_fb = np.array([l for _, l in feedback_samples], dtype=np.int32)
        fb_preds = run_tflite_inference(tflite_path, X_fb)
        fb_ok = int(np.sum(fb_preds == y_fb))
        print(f"=== Exported TFLite Feedback Check: {fb_ok}/{len(y_fb)} ({fb_ok / len(y_fb) * 100:.1f}%) ===")
        for idx, ((txt, label), pred) in enumerate(zip(feedback_samples, fb_preds), start=1):
            if int(pred) != int(label):
                print(f"  [MISS #{idx}] true={label} pred={int(pred)} text={txt[:80]}")


if __name__ == "__main__":
    main()
