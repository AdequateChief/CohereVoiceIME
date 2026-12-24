# Cohere Voice IME

A strictly offline Android Voice Input Method (IME) powered by **sherpa-onnx** and **Cohere Transcribe 2.0 Nano (int8)**.

- **100% On-Device & Offline:** Requests only `RECORD_AUDIO` — no `INTERNET` permission is declared in `AndroidManifest.xml`.
- **Target ABI:** `arm64-v8a` (Pixel and modern 64-bit ARM Android devices).

---

## 1. Download Dependencies (sherpa-onnx AAR & Offline ASR Model)

Before building the APK, run both helper scripts from the project root:

1. **Download the `sherpa-onnx` v2.0.4 Android AAR** into `app/libs/sherpa-onnx-2.0.4.aar`:
   ```bash
   ./scripts/download_sherpa.sh
   ```

2. **Download the 5 required model files** (`encoder.onnx`, `encoder.onnx.data`, `decoder.onnx`, `decoder.onnx.data`, and `tokens.txt`, ~518 MB total) from Hugging Face (`Sporer/sherpa-onnx-cohere-transcribe-2.0-nano-int8`) into `app/src/main/assets/cohere-nano/`:
   ```bash
   ./scripts/download_model.sh
   ```

> **Note:** The `.onnx` and `.onnx.data` weights are excluded from Git via `.gitignore` and bundled uncompressed inside the APK (`noCompress`). If `app/libs/` does not yet contain `sherpa-onnx-2.0.4.aar`, `app/build.gradle.kts` automatically includes the `v2.0.4` Kotlin compile stubs from `app/src/sherpaCompileStub/java/` so the project syncs in Android Studio without unresolved symbols; once `scripts/download_sherpa.sh` places the `.aar` in `app/libs/`, Gradle excludes the stub source set automatically to avoid duplicate classes (the `.aar` is required at runtime for the native `arm64-v8a` libraries).

---

## 2. Open and Run in Android Studio

1. Open **Android Studio** and select **Open**, then choose the `CohereVoiceIME` directory.
2. Wait for the Gradle sync to complete (uses JDK 17/21, AGP 8.6.1, Kotlin 2.0.21, `compileSdk 35`, `minSdk 26`).
3. Connect your Android device (with USB debugging enabled) and click **Run** (or build from the command line with `./gradlew assembleDebug`).
4. Launch **Cohere Voice IME** once from the app drawer to grant **Microphone (`RECORD_AUDIO`)** permission and verify the model files are detected.

---

## 3. Enable in Pixel Settings & Use with FUTO Keyboard

### Enable the Voice IME in Android / Pixel Settings
1. Open **Settings → System → Keyboard → On-screen keyboard**.
2. Toggle on **Cohere Voice Input** (accept the standard Android IME warning; this app has no internet permission).

### Use with FUTO Keyboard
1. Open **FUTO Keyboard** settings → **Voice Input** (or **Toolbar / Action key** settings).
2. Set the voice input / microphone action to switch to the **System Voice Input** / **Voice IME** (or tap the globe / keyboard-switcher icon in the bottom-right navigation bar while typing).
3. When you tap the microphone / switch to **Cohere Voice Input**, speak and tap to stop — transcription runs locally and commits directly to the active text field, then switches back to your previous keyboard.
