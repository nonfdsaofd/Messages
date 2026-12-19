# Fossify Messages
<img alt="Logo" src="graphics/icon.webp" width="120" />

<a href='https://play.google.com/store/apps/details?id=org.fossify.messages'><img alt='Get it on Google Play' src='https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png' height=80/></a> <a href="https://f-droid.org/packages/org.fossify.messages/"><img src="https://fdroid.gitlab.io/artwork/badge/get-it-on-en.svg" alt="Get it on F-Droid" height=80/></a> <a href="https://apt.izzysoft.de/fdroid/index/apk/org.fossify.messages"><img src="https://gitlab.com/IzzyOnDroid/repo/-/raw/master/assets/IzzyOnDroid.png" alt="Get it on IzzyOnDroid" height=80/></a>

Fossify Messages is your trusted messaging companion, designed to enhance your messaging experience in various ways.

**📱 STAY CONNECTED WITH EASE:**  
With Fossify Messages, you can effortlessly send SMS and MMS messages to stay connected with your loved ones. Enjoy SMS/MMS based group messaging and express yourself with photos, emojis, and quick greetings.

**🚫 BLOCK UNWANTED MESSAGES:**  
Take control of your messaging experience with a robust blocking feature, easily preventing unwanted messages, even from unknown contacts. You can also export and import blocked numbers for hassle-free backup. Additionally, customize your experience by preventing messages with specific words or phrases from reaching your inbox.

**🔒 EFFORTLESS SMS BACKUP:**  
Say goodbye to worries about losing important messages. Fossify Messages offers convenient SMS backup functionality by allowing you to export and import your messages. This feature ensures that you can easily switch devices without losing your valuable conversations.

**🚀 LIGHTNING-FAST AND LIGHTWEIGHT:**  
Despite its powerful features, Fossify Messages boasts a remarkably small app size, making it quick and easy to download and install. Experience speed and efficiency while enjoying the peace of mind that comes with SMS backup.

**🔐 ENHANCED PRIVACY:**  
Customize what appears on your lock screen for added privacy. Choose to display only the sender, message content, or nothing at all. Your messages are in your control.

**🔍 EFFICIENT MESSAGE SEARCH:**  
Say goodbye to endless scrolling through conversations. Fossify Messages simplifies message retrieval with a quick and efficient search feature. Find what you need, when you need it.

**🌈 MODERN DESIGN & USER-FRIENDLY INTERFACE:**  
Enjoy a clean, modern design with a user-friendly interface. The app features a material design and a dark theme option, providing a visually appealing and comfortable user experience.

**🌐 OPEN-SOURCE TRANSPARENCY:**  
Your privacy is a top priority. Fossify Messages operates without requiring an internet connection, guaranteeing message security and stability. Our app is completely free of ads and does not request unnecessary permissions. Moreover, it is fully open-source, providing you with peace of mind, as you have access to the source code for security and privacy audits.

Make the switch to Fossify Messages and experience messaging the way it should be – private, efficient, and user-friendly. Download now and join our community committed to safeguarding your messaging experience.

➡️ Explore more Fossify apps: https://www.fossify.org<br>
➡️ Open-Source Code: https://www.github.com/FossifyOrg<br>
➡️ Join the community on Reddit: https://www.reddit.com/r/Fossify<br>
➡️ Connect on Telegram: https://t.me/Fossify

<div align="center">
<img alt="App image" src="fastlane/metadata/android/en-US/images/phoneScreenshots/1_en-US.png" width="30%">
<img alt="App image" src="fastlane/metadata/android/en-US/images/phoneScreenshots/2_en-US.png" width="30%">
<img alt="App image" src="fastlane/metadata/android/en-US/images/phoneScreenshots/3_en-US.png" width="30%">
</div>



## AI SMS feedback, on-device training, and optional retraining

The optional on-device SMS classifier supports three labels: normal (0), spam (1), and OTP (2). In a conversation, select one or more messages and use **Mark as spam**, **Mark as normal**, or **Mark as OTP**. These corrections are saved locally as `sms_feedback_dataset.jsonl`; the sender is kept as metadata, while the classifier's override key is the normalized message body because the model input is the body alone. OTP codes are copied when a selected message contains a recognizable code.

**On-device residual training (recommended for daily use):** Open **Manage AI feedback** and tap the local training action. The app trains a pure-Kotlin single-layer residual head (`16,384` char 2–3 gram FNV-1a buckets → 3 logits, `b=0` frozen) on top of the frozen base TFLite model, automatically selects fusion strength `α ∈ {0.0, 0.25, 0.5, 0.75, 1.0}` against the bundled 1,000-row `base_val.jsonl` asset (generated at build time by `ml/generate_base_val.py`), and displays before/after metrics for both your feedback set and the base validation set.

**Manual APK builds:** `.github/workflows/build-apk.yml` is triggered manually via `workflow_dispatch` (it does not run on every `push`).

**Optional base CNN retraining:** If you ever accumulate a large sanitized dataset and want to retrain the base TFLite model itself, export your feedback dataset, sanitize all PII (never commit raw PII to a public repository), and either trigger `.github/workflows/retrain-sms-model.yml` or run locally:

```bash
python -m pip install -r ml/requirements.txt
python -m unittest discover -s ml -p 'test_*.py'
python ml/train_sms_model.py --extra-dataset ml/datasets/sanitized_feedback.jsonl --extra-weight 1 --epochs 20
python ml/verify_model.py
python ml/generate_base_val.py
```

Review validation metrics before shipping a retrained model; more feedback does not automatically guarantee better accuracy.
