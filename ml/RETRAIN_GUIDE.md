# SMS AI 分类模型重训与出包指南

本指南用于在新对话中，直接基于手机端导出的标注数据集，在 `nonfdsaofd/Messages`（公开仓库，`main` 分支）中安全地重训 TFLite 模型并构建签名 APK。

## 1. 仓库关键文件与工作流
- **基础数据集**：`ml/datasets/base_dataset.jsonl`（约 30,309 条原始、28,517 条去重；`0=normal`, `1=spam`, `2=otp`）
- **个人反馈数据集**：`ml/datasets/sanitized_feedback.jsonl`（**必须脱敏后提交**）
- **训练与校验脚本**：`ml/sms_dataset.py`、`ml/train_sms_model.py`、`ml/verify_model.py`
- **模型产物位置**：
  - `app/src/main/assets/sms_classifier.tflite`
  - `app/src/main/assets/vocab.txt`
- **GitHub Actions 工作流**：
  - `.github/workflows/retrain-sms-model.yml`：重训 → 运行 `ml/verify_model.py` 校验 → 由 `github-actions[bot]` 自动提交新 `.tflite` 与 `vocab.txt` 回 `main` → 触发单测与签名 Release APK 构建。
  - `.github/workflows/build-apk.yml`：代码变动后构建签名 APK，产物名称为 `signed-foss-release-apk`。

## 2. 数据导出与单一真源原则
- **手机端是唯一真源**：每次直接从 App 导出**全量** `sms_feedback_dataset.jsonl`（路径：`设置 -> AI 智能过滤与验证码 -> 导出` 或 `管理 AI 标注样本 -> 右上角导出`）。
- **直接覆盖，不要分版本**：脱敏后直接覆盖 `ml/datasets/sanitized_feedback.jsonl`，不要新建 `v1/v2` 等增量文件。
- **支持改标与删除**：App 内已支持在「管理 AI 标注样本」中筛选、改标、单条删除（带撤销）、清空全部，以及在会话气泡长按菜单中使用「取消 AI 标注」。全量覆盖导出会自动体现最新状态。
- **增量提示**：App 会记录 `lastAiFeedbackExportTimestamp`，设置页会显示「已标注 X 条（上次导出后新增 Y 条）」，方便判断是否攒够一批新样本。

## 3. 公开仓库脱敏规范（提交前必做）
本仓库为 **Public**，**禁止**直接提交手机导出的原始 JSONL 文件。提交前必须执行以下检查与脱敏：
1. **移除敏感字段**：删除 `sender` 和 `timestamp`（保留 `text`、`label`、`label_name`、`model_pred`）。
2. **正则/人工脱敏正文**：
   - 真实姓名 → `某用户`
   - 手机号/脱敏号（如 `136****0637`）→ `138****0000`
   - 真实验证码（4-8 位数字/字母）→ `123456`
   - 短信短链中的个人 token → `example`
3. **归一化与去重**：对 `text` 执行 `NFC` 归一化并去除首尾空白；检查是否存在空文本、非法标签（仅允许 `0/1/2`）或同文本冲突标签（如存在冲突以最新导出为准）。
4. **隐私复核**：确认提交内容中不包含任何真实姓名、号码、验证码或个人链接 token。

## 4. 重训策略与自动提交模型（避免二进制上传限制）
GitHub 文本 API/MCP 工具通常只支持 UTF-8 文本，无法直接上传二进制 `.tflite` 文件。**不要尝试直接用文本 API 提交二进制模型**，标准流程为：
1. 将脱敏后的全量样本覆盖提交到 `ml/datasets/sanitized_feedback.jsonl`。
2. 触发 GitHub Actions 工作流 `.github/workflows/retrain-sms-model.yml`（默认参数：`extra_weight=1`、`epochs=20`）：
   - **划分顺序**：先对人工反馈去重并剔除冲突（`collect_feedback_samples`），再从基础数据中移除与反馈正文重合的样本（`split_base_excluding_feedback`），最后从剩余基础样本分层切分 15% 独立验证集，确保人工反馈始终进入训练且不泄漏进验证集。
   - **早停与选模**：保留 `ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=2, min_lr=1e-4)`，并使用 `MacroF1EarlyStopping(patience=5, min_delta=1e-4)` 监控三类验证集 Macro-F1 并恢复最佳轮次权重（不使用 `val_loss` 早停，因该 TextCNN 在第 2 轮后 `val_loss` 会因置信度尖锐化而微升，但分类边界与 Macro-F1 会持续提升至第 11 轮左右）。
   - **导出后实测验收**：直接用导出的 `.tflite` 在独立验证集与人工反馈集上做推理评估（反馈集仅记录命中率，不设硬性 100% 阻断）。
   - **历史对比基准**（24 条反馈样本 + 15% 分层验证集 `SEED=42`）：
     - `baseline`：反馈样本 `10/24 (41.7%)`，spam≥0.72 `4/21`
     - `w1`（`epochs=20` + `Macro-F1` 早停 `p=5`，恢复 Ep11）：`.tflite` 实测反馈样本 `24/24 (100.0%)`，验证集 acc `97.62%`，macro-F1 `0.9797`，OTP P/R `1.0000/1.0000`，`verify_model.py` `5/5`
     - `w2`（12 ep，无 early stop）：反馈样本 `24/24 (100.0%)`，spam≥0.72 `21/21`，验证集 acc `97.57%`，macro-F1 `0.9793`，OTP P/R `1.0000/1.0000`
     - `w3`（12 ep，无 early stop）：反馈样本 `24/24 (100.0%)`，spam≥0.72 `21/21`，验证集 acc `97.38%`
     - `w5`（early stop）：反馈样本 `24/24 (100.0%)`，spam≥0.72 `20/21`，验证集 acc `97.55%`
3. 工作流校验通过后，会自动提交 `app/src/main/assets/sms_classifier.tflite` 与 `app/src/main/assets/vocab.txt` 并产出签名 APK。

## 5. CI 与打包已知坑（勿改回）
- **Room KSP 并发竞态**：不要把 `:app:testFossDebugUnitTest` 和 `:app:assembleFossRelease` 合并为单次并行 `./gradlew` 命令，否则 `kspFossDebugKotlin` 和 `kspFossReleaseKotlin` 会并发写 Room schema `11.json`，触发 `JsonDecodingException: Expected end of the object '}', but had 'EOF' instead at path: $.database`。必须保持**两条顺序执行的 `./gradlew` 命令**（不加 `--no-daemon`，以复用 Gradle daemon）。
- **并发取消**：工作流已启用 `concurrency`，连续 push 时旧任务会自动取消，只需关注最新一次运行结果。
- **签名密钥**：Release 签名由 GitHub Secrets（`SIGNING_KEYSTORE_BASE64`、`SIGNING_KEY_ALIAS`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_PASSWORD`）提供。
- **App 产物获取**：构建绿灯后，在对应 Actions Run 页面底部 Artifacts 下载 `signed-foss-release-apk`。

## 6. 开新对话时给 AI 的最短提示词
> 请先阅读仓库 `https://github.com/nonfdsaofd/Messages` 中的 `ml/RETRAIN_GUIDE.md`。附件是我新导出的全量 `sms_feedback_dataset.jsonl`：请先做隐私脱敏并检查重复/改标情况，覆盖提交到 `ml/datasets/sanitized_feedback.jsonl`，触发 `retrain-sms-model.yml`（默认 `extra_weight=1`、`epochs=20`）重训并校验模型，等签名 APK 构建成功后把 Actions 下载链接发我。
