# Cohere Voice IME

A strictly offline Android Voice Input Method (IME) powered by **sherpa-onnx** and **Cohere Transcribe 2.0 Nano (int8)**.

- **100% On-Device & Offline:** Requests only `RECORD_AUDIO` — no `INTERNET` permission is declared in `AndroidManifest.xml`.
- **Target ABI:** `arm64-v8a` (Pixel and modern 64-bit ARM Android devices).

---

## 1. Dependencies (sherpa-onnx `master` & Official k2-fsa Offline ASR Model)

This project targets the official **Cohere Transcribe 2.0 Nano (int8)** runtime in **`k2-fsa/sherpa-onnx` `master`** (with native v2 GQA/6-token prompt support, `<|clean|>` transcript mode, NeMo fbank feature extraction, and ONNX Runtime 1.32.0):

1. **Download the official k2-fsa model files** (`cohere-encoder.int8.onnx`, `cohere-decoder.int8.onnx`, and `tokens.txt`) from `k2-fsa/sherpa-onnx` release `asr-models` (`sherpa-onnx-cohere-transcribe-2.0-nano-int8.tar.bz2`) into `app/src/main/assets/cohere-nano/`:
   ```bash
   ./scripts/download_model.sh
   ```

2. **Native `sherpa-onnx` `arm64-v8a` libraries (`libsherpa-onnx-jni.so` & `libonnxruntime.so`)**:
   - GitHub Actions (`.github/workflows/build-apk.yml`) automatically builds `k2-fsa/sherpa-onnx` `master` for `arm64-v8a` using `build-android-arm64-v8a.sh`, bundles the `.so` files in `app/src/main/jniLibs/arm64-v8a/`, and publishes `CohereVoiceIME-debug.apk` to the `latest` GitHub Release.
   - For local builds, clone `k2-fsa/sherpa-onnx` (`master`), run `./build-android-arm64-v8a.sh` with `ANDROID_NDK` set, and copy `build-android-arm64-v8a/install/lib/libsherpa-onnx-jni.so` and `libonnxruntime.so` into `app/src/main/jniLibs/arm64-v8a/`.

> **Note:** The `.onnx` weights and native `.so` libraries are excluded from Git via `.gitignore` and bundled in the APK (`noCompress` for `.onnx`/`.txt`). The matching `k2-fsa/sherpa-onnx` `master` Kotlin API sources live in `app/src/sherpaCompileStub/java/com/k2fsa/sherpa/onnx/` and are automatically compiled when no `.aar` is present in `app/libs/`.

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
