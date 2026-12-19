# AGENTS.md — AI Agent Handoff Guide

This repository (`nonfdsaofd/Messages`) is a customized fork of **Fossify Messages** (`org.fossify.messages`) enhanced with **on-device TFLite SMS/MMS spam & OTP classification**, **pure-Kotlin on-device residual training with base-validation drift checking**, **optional base CNN retraining**, and **Android ROM compatibility/search fixes**.

Read this file first to orient yourself without scanning the entire tree.

---

## 1. Tech Stack & Build Configuration

| Item | Value | Source |
| :--- | :--- | :--- |
| App ID / Version | `org.fossify.messages` / `1.10.5` (`versionCode = 29`) | `gradle.properties` |
| Language / JVM | Kotlin `2.4.20`, Java `17` | `gradle/libs.versions.toml` |
| Android SDK | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26` | `gradle/libs.versions.toml` |
| Build Plugins | AGP `9.4.1`, KSP `2.3.12`, Detekt `1.23.8`, Kotlin Serialization `1.11.0` | `gradle/libs.versions.toml` |
| Flavors / ABI | `foss`, `gplay` (`variants` dimension); `abiFilters = ["arm64-v8a"]` | `app/build.gradle.kts` |
| Persistence | Room `2.8.5` (`MessagesDatabase` v11, `conversations.db`) + `SharedPreferences` (`Config`) | `databases/MessagesDatabase.kt`, `helpers/Config.kt` |
| ML Runtime | `org.tensorflow:tensorflow-lite:2.16.1` (uncompressed `tflite` asset) + pure-Kotlin residual head (`SMSR` v1 binary) | `app/build.gradle.kts`, `ml/LocalResidualClassifier.kt` |
| Testing | JUnit `4.13.2`, Robolectric `4.14.1` (API 34 instrumented), Python `unittest` | `app/build.gradle.kts`, `ml/test_sms_dataset.py` |

---

## 2. Repository Map

- **`app/src/main/kotlin/org/fossify/messages/`**
  - `App.kt`: Application entry; registers Contacts `ContentObserver` to evict `MessagingCache`, reschedules alarms, and calls `SmsAiClassifier.getInstance(this).warmup()` in background.
  - `ml/`:
    - `SmsAiClassifier.kt`: Singleton TFLite 3-class classifier (`NORMAL=0`, `SPAM=1`, `OTP=2`), `classifyBaseProbs(...)`, `LruCache` probability cache (`invalidateCache` / `clearCache`), OTP regex/fallback extraction (incl. `验证密码`), feedback override lookup, and on-device residual correction applied after `probCache`.
    - `LocalResidualClassifier.kt`: Pure-Kotlin single-layer residual linear classifier (`16,384` char 2–3 gram FNV-1a 32-bit buckets → 3 logits, L2-normalized, `b=0` frozen, batch GD `epochs=150, lr=15.0, l2=1e-3`). Loads `assets/base_val.jsonl`, auto-selects `α ∈ {0.0, 0.25, 0.5, 0.75, 1.0}` enforcing `dFP <= 1 && dMacroF1 >= -0.003`, folds `selectedAlpha` into persisted `SMSR` v1 weights, and returns `LocalTrainingReport` with before/after metrics for both feedback and base validation sets.
    - `SmsFeedbackManager.kt`: Thread-safe `AtomicFile` store (`filesDir/sms_feedback_dataset.jsonl`) with full CRUD (`getAllEntries`, `getNewCountSince`, `recordFeedback`, `removeFeedback`, `removeFeedbackBatch`, `restoreEntry`, `clearAll`), `internal fun normalize`, and SAF `Uri` export.
  - `receivers/`:
    - `SmsReceiver.kt`, `MmsReceiver.kt`: Incoming SMS/MMS entry points. Both run `ReceiverUtils.shouldArchiveAsAiSpam(...)` to auto-archive & mute AI-detected spam.
    - `CopyOtpReceiver.kt`, `DirectReplyReceiver.kt`, `MarkAsReadReceiver.kt`, `DeleteSmsReceiver.kt`: Notification actions.
  - `helpers/`:
    - `ReceiverUtils.kt`: `AI_SPAM_ARCHIVE_THRESHOLD = 0.72f`, keyword filtering (`isMessageFilteredOut`), and `shouldArchiveAsAiSpam`.
    - `NotificationHelper.kt`: Builds notifications; attaches "Copy OTP" action when `config.enableAiOtp` is enabled and `SmsAiClassifier` returns `OTP`.
    - `Config.kt`: `BaseConfig` wrapper (`enableAiSpamFilter`, `enableAiOtp`, `lastAiFeedbackExportTimestamp`, `isSystemArchiveSupported`, `blockedKeywords`, `pinnedConversations`, etc.).
    - `MessagingCache.kt`, `MessagesReader.kt`, `MessagesWriter.kt`, `MessagesImporter.kt`.
  - `activities/`: `MainActivity.kt` (conversation list + debounced cursor-paginated search), `ThreadActivity.kt`, `SettingsActivity.kt` (AI toggles, manage/export feedback with delta count since last export, in-app AI test dialog), `ManageAiFeedbackActivity.kt` (filter All/Spam/Normal/OTP, tap to relabel, delete with Undo Snackbar, export all JSONL, clear all, **on-device residual training action + report dialog** showing feedback & 1,000-row base validation before/after metrics and selected `α`), `ArchivedConversationsActivity.kt`, `RecycleBinConversationsActivity.kt`, `ManageBlockedKeywordsActivity.kt`, etc.
  - `adapters/`: `ThreadAdapter.kt` (`markSelectedMessagesForAi()`, `unmarkSelectedMessagesForAi()`, lightweight `thread_message_ai_label` bubble badge), `ConversationsAdapter.kt`, `SearchResultsAdapter.kt`, etc.
  - `databases/` & `interfaces/`: `MessagesDatabase.kt` (entities: `Conversation`, `Attachment`, `MessageAttachment`, `Message`, `RecycleBinMessage`, `Draft`) and Room DAOs.
  - `extensions/`: `Context.kt` (system Telephony queries, `getThreadSnippet`, `updateConversationArchivedStatus` Room fallback, search), `String.kt` (`looksLikeMojibake`, `fixUtf8Mojibake`), etc.
- **`app/src/main/assets/`**:
  - `sms_classifier.tflite` (~1.19 MB, float32) and `vocab.txt` (4,500 chars) — tracked in Git.
  - `base_val.jsonl` (1,000 stratified rows, ~36 KB gzipped) — **generated at CI build time** by `ml/generate_base_val.py` and listed in `.gitignore`.
- **`app/src/test/kotlin/org/fossify/messages/`**: Unit & Robolectric tests (`ml/SmsAiClassifierTest.kt`, `ml/LocalResidualClassifierTest.kt`, `ml/SmsFeedbackManagerTest.kt`, `receivers/MmsReceiverTest.kt`, `extensions/ContextSearchAndArchiveTest.kt`, `helpers/ReceiverUtilsTest.kt`, `databases/MessagesDatabaseTest.kt`, etc.).
- **`ml/`**: Python dataset, validation-asset generation, and optional base CNN retraining pipeline:
  - `datasets/base_dataset.jsonl` (30,309 raw / 28,517 deduped base samples)
  - `datasets/sanitized_feedback.jsonl` (sanitized full-export human feedback dataset; overwrite on each export, never commit raw PII)
  - `generate_base_val.py`: Deterministic (`seed=2026`) stratified 1,000-row draw from `base_dataset.jsonl` excluding `sanitized_feedback.jsonl` overlaps → `app/src/main/assets/base_val.jsonl`.
  - `sms_dataset.py`: Shared text normalization, JSONL loader, deduplication, feedback collection & pre-split exclusion helpers.
  - `train_sms_model.py`: Char-CNN model training (`extra_weight=1`, `epochs=20`, `MacroF1EarlyStopping(patience=5, min_delta=1e-4)`) + float32 TFLite export + post-export TFLite evaluation.
  - `verify_model.py`: TFLite op-version check + inference smoke test.
  - `test_sms_dataset.py`: Unit tests for dataset loading/normalization/deduplication/splitting/merging.
- **`.github/workflows/`** (only 3 active workflows; unused upstream Fossify workflows were removed):
  - `build-apk.yml`: **Manual only (`workflow_dispatch`)**, default `tag_name: "1.10.7"`, `cancel-in-progress: false`. Runs Python tests, `verify_model.py`, `generate_base_val.py`, sequential Gradle test/build, uploads `signed-foss-release-apk`, and creates a GitHub Release.
  - `retrain-sms-model.yml`: Manual `workflow_dispatch` retraining of the base CNN from `ml/datasets/sanitized_feedback.jsonl` (default `extra_weight=1`, `epochs=20`), runs `verify_model.py`, `generate_base_val.py`, commits `.tflite` & `vocab.txt` via `github-actions[bot]`, and builds signed APK artifact.
  - `test-sms-dataset.yml`: Lightweight `ml/**` Python dataset unit tests on `push`/`pull_request`.

---

## 3. Core Customizations & Architecture Details

### A. On-Device AI Classification (`SmsAiClassifier.kt` + `LocalResidualClassifier.kt`)
- **Base Input Encoding** (must stay identical between `SmsAiClassifier.encodeToIds()` and `ml/train_sms_model.py`):
  - Character-level sequence of length `MAX_LEN = 180` (`int32`).
  - `0 = PAD`, `1..4500 = vocab.txt` character IDs, `4501..5000 = ((codePoint & 0x7FFFFFFF) % 500) + 4501` hash buckets.
- **Inference Flow (`classify(body)`)**:
  1. Blank body → `NORMAL` (`1f, 0f, 0f`).
  2. Check `SmsFeedbackManager.getOverrideLabel(body)` (keyed by NFC-normalized, whitespace-collapsed body). If present, return deterministic `1.0f` for that class without running TFLite.
  3. Look up base CNN probabilities in `LruCache` (`probCache`, keyed by raw `body`); on miss, run TFLite `Interpreter` under `inferLock` via `classifyBaseProbs`.
  4. Apply `LocalResidualClassifier` residual logits (when trained weights exist) on top of base log-probs and re-normalize via softmax.
  5. Extract OTP candidate via `extractOtpCode(body)` (CN/EN regexes incl. `验证密码` + keyword-gated 4–8 digit fallback). If `otpCandidate != null` and `(probs[2] >= 0.35f || tfliteFailed)`, promote final category to `OTP`.
- **Spam Auto-Archive (`ReceiverUtils.shouldArchiveAsAiSpam`)**:
  - Triggers only if `config.enableAiSpamFilter == true`, `body.isNotBlank()`, sender is **not** in saved contacts, and `category == SPAM && spamProb >= 0.72f`.
  - Both `SmsReceiver` and `MmsReceiver` archive the thread (`updateConversationArchivedStatus(threadId, true)`), mark thread read (`markThreadMessagesRead(threadId)`), refresh UI, and **skip notification**.

### B. Feedback Loop, Local Residual Training & Optional Base Retraining
- **In-App Labeling & Management**:
  - `ThreadAdapter.markSelectedMessagesForAi` saves `{text, label, label_name, sender, model_pred, timestamp}` to `sms_feedback_dataset.jsonl` via `AtomicFile`. Override key is normalized `text`; `sender` is metadata only.
  - **Intentional behavior**: Manual labeling does **not** auto-archive the conversation. Labeling as `OTP (2)` automatically copies any extracted OTP code to clipboard.
  - Labeled messages show a lightweight bubble badge (`已标·垃圾` / `已标·正常` / `已标·验证码`) and expose `cab_unmark_ai` to remove labels in place.
  - `ManageAiFeedbackActivity` provides filtering, tap-to-relabel, delete with Undo, clear all, full JSONL export, and **on-device residual training**.
- **On-Device Residual Training (`LocalResidualClassifier.kt`)**:
  - Single linear layer equivalent to Keras `Dense(3, use_bias=False, input_shape=(16384,))` using FNV-1a 32-bit char 2–3 gram hashing and L2 normalization (`b=0` frozen).
  - Evaluates candidate `α ∈ {0.0, 0.25, 0.5, 0.75, 1.0}` on bundled `assets/base_val.jsonl` (1,000 rows) and picks the largest `α` satisfying `dFP <= 1 && dMacroF1 >= -0.003` (at threshold `0.72`).
  - Folds `selectedAlpha` directly into saved `SMSR` v1 weights so inference has zero extra multiply overhead.
- **Optional Base CNN Retraining (`.github/workflows/retrain-sms-model.yml`)**:
  - Phone is the single source of truth: export **full** `sms_feedback_dataset.jsonl`, **sanitize PII** (drop `sender`/`timestamp`, redact names/phones/OTPs/link tokens), and **overwrite** `ml/datasets/sanitized_feedback.jsonl`.
  - Trigger `.github/workflows/retrain-sms-model.yml` manually (default `extra_weight=1`, `epochs=20`) to train, verify, generate `base_val.jsonl`, auto-commit binary `.tflite` & `vocab.txt`, and build the signed APK. (Do not attempt to upload binary `.tflite` through text-only GitHub APIs/MCP.)

### C. System Compatibility & Performance Fixes
- **Room Archive Fallback (`Context.updateConversationArchivedStatus`)**: Devices missing the `archived` column in `Telephony.Threads` throw `SQLiteException("no such column: archived")`; the app catches this, persists `config.isSystemArchiveSupported = false`, and uses local Room `conversations` table state instead.
- **MMS Mojibake Fix (`Context.kt`, `String.kt`)**: If `Threads.SNIPPET` is empty or `looksLikeMojibake()`, `getThreadSnippet(threadId)` queries the actual latest MMS/SMS body and falls back to `fixUtf8Mojibake()`.
- **Debounced Paginated Search (`MainActivity.kt`, `Context.kt`)**: Escapes SQL `LIKE` wildcards (`\`, `%`, `_`) and loads search results in cursor pages.

---

## 4. Essential Commands

```bash
# Android unit & Robolectric tests and release build (run SEQUENTIALLY to avoid Room KSP race)
./gradlew :app:testFossDebugUnitTest
./gradlew :app:assembleFossRelease

# Build FOSS debug APK
./gradlew :app:assembleFossDebug

# Static analysis (Detekt / Lint)
./gradlew :app:detekt
./gradlew :app:lintFossDebug

# Python ML dataset unit tests & validation asset generation
python -m unittest discover -s ml -p "test_*.py" -v
python3 ml/generate_base_val.py

# Optional base CNN retrain & verify (outputs to app/src/main/assets/)
python -m pip install -r ml/requirements.txt
python ml/train_sms_model.py --extra-dataset ml/datasets/sanitized_feedback.jsonl --extra-weight 1 --epochs 20
python ml/verify_model.py
```

---

## 5. Critical Gotchas & Constraints (Do Not Break)

1. **Sequential Gradle Invocations (Room KSP Race)**: Never merge `:app:testFossDebugUnitTest` and `:app:assembleFossRelease` into a single parallel `./gradlew` command. `kspFossDebugKotlin` and `kspFossReleaseKotlin` will race on Room schema `11.json` (`JsonDecodingException: Expected end of the object '}', but had 'EOF'`). Keep them as two sequential commands (without `--no-daemon`, so CI reuses the daemon).
2. **Public Repo Privacy**: Never commit raw `sms_feedback_dataset.jsonl` exports containing PII (`sender`, real names, phone numbers, OTP codes, short-link tokens). Sanitize before overwriting `ml/datasets/sanitized_feedback.jsonl`.
3. **TFLite Op Version Compatibility**: Android `tensorflow-lite:2.16.1` **cannot** run `FULLY_CONNECTED` v12+ (produced by int8 dynamic-range quantization in newer TensorFlow). Always export float32 TFLite (`FULLY_CONNECTED` <= v11) and verify with `python3 ml/verify_model.py`.
4. **ProGuard / R8 & Packaging**: Keep `org.tensorflow.lite.**` in `app/proguard-rules.pro` and `noCompress += "tflite"` in `app/build.gradle.kts`. `abiFilters` is pinned to `arm64-v8a` to keep APK size small.
5. **Tokenization Parity**: Any change to `MAX_LEN` (180), `MAX_VOCAB` (4500), `HASH_BUCKETS` (500), or hash formula `((codePoint & 0x7FFFFFFF) % 500) + 4501` **must** be updated in both `SmsAiClassifier.kt` and `ml/train_sms_model.py` + `ml/verify_model.py`.
6. **Normalization Parity**: `SmsFeedbackManager.normalize()` (Kotlin), `LocalResidualClassifier`, `ml/generate_base_val.py`, and `sms_dataset.normalize_sms_text()` (Python) must all perform `trim + collapse whitespace to single space + Unicode NFC`.
7. **CI Triggers & Quota Conservation**: `.github/workflows/build-apk.yml` is **manual `workflow_dispatch` only** (default `tag_name: "1.10.7"`, `cancel-in-progress: false`). Do not re-add `push:` triggers unless explicitly requested; both `build-apk.yml` and `retrain-sms-model.yml` must run `python3 ml/generate_base_val.py` before Gradle builds.
8. **Robolectric Tests**: `app/build.gradle.kts` explicitly bundles `org.robolectric:android-all-instrumented:14-robolectric-10818077-i6`; singletons like `SmsFeedbackManager` must be reset via `resetForTest()` between tests.
