# CohereVoiceIME — Architecture & Engineering Overview

> **Quick-start guide for future contributors & coding agents.** Read this first to understand the invariants, architecture, and design decisions we deliberately chose (or steered away from).

---

## 1. Project Summary & Non-Negotiable Invariants

**CohereVoiceIME** (`com.coherevoiceime`, `minSdk = 26`, `targetSdk = 35`, `arm64-v8a`, current `v1.9` / `versionCode = 10`) is a **100% offline Android voice Input Method Editor (IME)** built for Pixel devices. It registers as a voice IME (`android:imeSubtypeMode="voice"` in `app/src/main/res/xml/method.xml`) so **FUTO Keyboard** (or any keyboard supporting Android voice IME switching) invokes it natively via its mic key.

### Privacy Invariants (Strict)
- **NEVER** add `android.permission.INTERNET` or `android.permission.ACCESS_NETWORK_STATE`. All models are bundled in APK assets and run strictly on-device.
- Keep `android:allowBackup="false"` in `AndroidManifest.xml`.
- Only these **4 permissions** are permitted in `app/src/main/AndroidManifest.xml`:

| Permission | Why It Exists |
|---|---|
| `RECORD_AUDIO` | 16 kHz mono PCM microphone capture (`AudioRecorder`). |
| `FOREGROUND_SERVICE` | Required to run `MicForegroundService`. |
| `FOREGROUND_SERVICE_MICROPHONE` | Prevents Android 14/15 from muting `AudioRecord` when a chat app hides the IME during scrolling. |
| `SYSTEM_ALERT_WINDOW` | Optional user-granted permission for the compact draggable floating orb (`TYPE_APPLICATION_OVERLAY`), which keeps a visible window attached while scrolled away and satisfies Android 15's visible-overlay FGS exemption. |

### Signing Invariant (Strict)
- **NEVER** replace, regenerate, or delete `app/debug-signing.keystore` or alter `signingConfigs.debug` in `app/build.gradle.kts` (`alias=androiddebugkey`, `storePassword/keyPassword=android`). CI builds `assembleDebug` signed with this committed keystore so new releases 1-tap over-install cleanly without uninstalling or resetting IME/overlay permissions.

---

## 2. Key Architecture & File Map

| File | Responsibility |
|---|---|
| `app/src/main/java/com/coherevoiceime/VoiceImeService.kt` | `InputMethodService` lifecycle, programmatic dark IME panel (top status strip, 88dp 19-bar `WaveformView` tap-to-finish canvas, `⌫`/`✕`/`⌨` utility row), `ChunkPipeline` orchestration, smart leading-space commit, 45s silence-only grace timer, `ACTION_SCREEN_OFF` safety stop, and `pendingCommitText` auto-insert with 80ms retry. |
| `app/src/main/java/com/coherevoiceime/FloatingListeningOverlay.kt` | Compact draggable ~64dp (`72dp` slot) glowing `TYPE_APPLICATION_OVERLAY` orb (`FLAG_NOT_FOCUSABLE`) docked on the right edge; expands into `✓ Finish` / `✕ Cancel` pill on tap, transitions to `Finishing…` → emerald `✓` + `Tap text box` ready state when finished while scrolled away. |
| `app/src/main/java/com/coherevoiceime/MicForegroundService.kt` | Lightweight silent `FOREGROUND_SERVICE_TYPE_MICROPHONE` service (`IMPORTANCE_LOW`) keeping `AudioRecord` unmuted on Android 14/15 when the IME window hides. |
| `app/src/main/java/com/coherevoiceime/audio/AudioRecorder.kt` | Dedicated `MAX_PRIORITY` thread capturing 16 kHz mono 16-bit PCM → normalized `FloatArray`, RMS amplitude/elapsed `StateFlow`s, and hybrid pause-stitched chunk slicing with 3.0s audio-overlap carry. |
| `app/src/main/java/com/coherevoiceime/asr/CohereRecognizerManager.kt` | Singleton managing `OfflineRecognizer` (`Cohere Transcribe 2.0 Nano int8`), atomic asset extraction to `filesDir/cohere-nano-v2/` (cleans up legacy `cohere-nano/`), and mutex-serialized greedy decoding in `<|clean|>` mode. |
| `app/src/main/java/com/coherevoiceime/asr/SeamPunctuator.kt` | Two-stage seam stitcher: **Step A** Cohere-native overlap word-merge for 3.0s audio-overlap splits; **Step B** normalized `OnlinePunctuation` (`cnn-bilstm` int8) 12+12 word-window fallback for 4s silent pauses. |
| `app/src/main/java/com/coherevoiceime/MainActivity.kt` | Jetpack Compose setup & diagnostic screen: mic permission, overlay permission shortcut, model readiness/pre-warm status, Input Method Settings link, and local Tap-to-Talk test harness. |
| `scripts/download_model.sh` | Downloads official `k2-fsa` `sherpa-onnx-cohere-transcribe-2.0-nano-int8.tar.bz2` → `assets/cohere-nano/` and `sherpa-onnx-online-punct-en-2024-08-06.tar.bz2` → `assets/punct-en/`. |
| `.github/workflows/build-apk.yml` | Builds `k2-fsa/sherpa-onnx` `master` (`arm64-v8a` JNI + ORT `.so`s), syncs Kotlin API stubs (`app/src/sherpaCompileStub/`), fetches models, runs `./gradlew assembleDebug`, verifies APK contents, and publishes the `latest` GitHub Release. |

---

## 3. Explicit Design Decisions & What We Steered Away From

### Runtime & ASR Model
- **Decision:** Compile `k2-fsa/sherpa-onnx` `master` (`arm64-v8a`, ONNX Runtime 1.32.0, NeMo fbank fix #4535, native Cohere v2 GQA/6-token prompt) paired with official `k2-fsa` `sherpa-onnx-cohere-transcribe-2.0-nano-int8.tar.bz2` (keeps encoder `down_proj` in FP32). Extract assets atomically to `filesDir/cohere-nano-v2/` and load with `assetManager = null`. Set native `<|clean|>` mode per stream via `stream.setOption("language", "en")` and `stream.setOption("transcript_mode", "clean")`.
- **Why:** `OfflineCohereTranscribeModelConfig` in `sherpa-onnx` exits `-1` when given an Android `AssetManager`; real filesystem paths + `assetManager = null` are mandatory. Official k2-fsa int8 weights + ORT 1.32.0 produce accurate, punctuated, ITN-formatted English transcripts.
- **Avoid:** `sherpa-onnx-2.0.4.aar` (ORT 1.28.2) and `Sporer/sherpa-onnx-cohere-transcribe-2.0-nano-int8` — caused corrupted activations and gibberish `<|startoftranscript|>` loops on ARM64.

### Pause-Stitched Chunking & Seams
- **Decision:** Hybrid chunk slicing in `AudioRecorder` + two-stage stitching in `SeamPunctuator`:
  - **< 25s:** Split only after `≥ 8.0s` (`MIN_CHUNK_SECONDS`) + speech detected (`SPEECH_RMS_THRESHOLD = 0.015f`) + `4.0s` continuous silence (`SILENCE_RMS_THRESHOLD = 0.012f`) — fresh next chunk, no overlap.
  - **25s–32s:** Soft breath split on `0.7s` silence — carries **3.0s audio overlap** (`OVERLAP_SAMPLES = 48_000`) into the next chunk.
  - **32s cap (`HARD_SPLIT_SECONDS`):** Splits at the quietest 100ms window in the last 3s — carries **3.0s audio overlap** + remaining tail.
  - **Stitching:** Step A matches `≥ 2` word cores across the seam (allowing up to 2 clipped edge words per side) so Cohere's own acoustic inflection, punctuation, and casing flow across the boundary. Step B (for 4s silent pauses) feeds a **12+12 word lowercase unpunctuated** window (preserving internal contraction apostrophes) into `OnlinePunctuation` (`sherpa-onnx-online-punct-en-2024-08-06`, ~7.5 MB) with `±3` token offset alignment, applying *only* the boundary punctuation and next-word casing decision.
- **Why:** Cohere Transcribe has a ~35s receptive window; carrying 3.0s of audio lets the ASR model itself resolve mid-sentence prosody without a heavy text model. Normalizing input to `OnlinePunctuation` prevents tokenization mismatches.
- **Avoid:** Short `0.9s` silence thresholds (chopped mid-sentence during normal pauses), feeding raw punctuated text into `OnlinePunctuation` (caused silent alignment bailouts), or bundling heavy 55–105 MB Transformer/LLM post-processors.

### IME Panel UI & Haptics
- **Decision:** Build the IME panel with programmatic Android Views in `VoiceImeService` (Compose is used only in `MainActivity`). Keep `● Listening` + timer always visible alongside a separate right-aligned pill (`Transcribing part N…` → `N part(s) saved`). Fire a single crisp haptic (`HapticFeedbackConstants.CONFIRM` on API 30+, else `KEYBOARD_TAP`) **only** on `onMicReady` at fresh session start. Provide a large `88dp` full-width tap-to-finish waveform canvas (`WaveformView`) above a compact `30dp` `⌫` / `✕` / `⌨` utility row.
- **Why:** Programmatic Views avoid `ComposeView` `ViewTreeLifecycleOwner` / `SavedStateRegistryOwner` crashes inside `InputMethodService`. Keeping `Listening` visible reassures the user that the mic stays live while prior chunks transcribe. `performHapticFeedback()` requires no `VIBRATE` permission.
- **Avoid:** Plain `✓ Done` pill + Cancel button layouts, hiding `Listening` during background transcription, firing haptics between chunks, or adding `VIBRATE` permission.

### Smart Spacing
- **Decision:** In `commitWithSmartLeadingSpace()`, prepend a single leading space **only** if `getTextBeforeCursor(1, 0)` is non-empty, non-whitespace, and not opening punctuation (`(`, `[`, `{`, `"`, `'`, `“`, `‘`, `/`, `-`). **Never** append a trailing space.
- **Why:** Prevents unwanted trailing spaces at the end of messages/sentences while seamlessly separating consecutive dictations or appended clauses.
- **Avoid:** Always appending a trailing space after `commitText`.

### Scroll-Safe Dictation & Draggable Floating Orb
- **Decision:** When a chat app hides the keyboard on scroll (`onFinishInputView`), immediately attach the compact draggable ~64dp glowing `TYPE_APPLICATION_OVERLAY` orb (`FLAG_NOT_FOCUSABLE`, docked on the right edge) **before** the IME finishes hiding, and start `MicForegroundService` under Android 15's visible-overlay exemption. Guard background listening with a **45s silence-only** inactivity timer (`GRACE_TIMEOUT_MS = 45_000L`, reset whenever `amplitude ≥ 0.015f` or a chunk emits) plus an `ACTION_SCREEN_OFF` receiver (both preserve any transcribed parts as a 2-minute `pendingDraftParts` buffer). When tapping `✓ Finish` on the orb while scrolled away, stop the mic, stitch in the background, store `pendingCommitText` (2-minute TTL, package-scoped), and switch the orb to emerald `✓` + `Tap text box`; on tap-back (`onStartInputView`), verify a live editable `InputConnection` (`inputType != TYPE_NULL`) and auto-commit with an 80ms retry.
- **Why:** On Android 14/15 (`targetSdk = 35`), `InputMethodService` alone cannot start `FOREGROUND_SERVICE_TYPE_MICROPHONE`, and Android mutes `AudioRecord` the instant a process has zero visible windows.
- **Avoid:**
  - Full-width bottom overlay bar (obscured chat input boxes).
  - Fixed 45s wall-clock timer (cut off users who were actively speaking while reading).
  - Calling `requestShowSelf(0)` on orb `✓ Finish` (opened the IME against an unfocused/dead `InputConnection`, silently dropping the transcript).

---

## 4. Version History (`v1.0` – `v1.9`)

| Version | Highlights |
|---|---|
| **v1.0** | Initial offline voice IME + Compose setup app + GitHub Actions APK build. |
| **v1.1** | Switched to `k2-fsa/sherpa-onnx` `master` (`arm64-v8a`, ORT 1.32.0) + official `k2-fsa` Cohere Transcribe 2.0 Nano int8 (`<|clean|>` mode) extracted to `filesDir/cohere-nano-v2/`. |
| **v1.2** | Unlimited pause-stitched dictation (`ChunkPipeline`), single `onMicReady` haptic, smart leading space (no trailing space), larger Done target. |
| **v1.3** | `OnlinePunctuation` seam stitcher (`SeamPunctuator`), 4.0s hybrid pause timing, scroll-safe listening draft preservation, redesigned 88dp waveform voice panel, persistent `app/debug-signing.keystore`. |
| **v1.4** | `MicForegroundService` (`microphone` FGS), `ACTION_SCREEN_OFF` safety stop, glowing reactive 19-bar `WaveformView` & pulsing listening dot. |
| **v1.5** | Scroll-safe floating overlay (`SYSTEM_ALERT_WINDOW`) to keep mic unmuted on Android 14/15 when chat apps hide the IME. |
| **v1.6** | Replaced full-width bar with compact draggable ~64dp glowing floating orb (right-edge docked) + 45s **silence-only** grace timer. |
| **v1.7** | 3.0s audio-overlap carry on soft/hard splits, `SeamPunctuator` overlap word-merge + normalized `OnlinePunctuation` fallback, orb `Finishing…` / ready state. |
| **v1.8** | Fixed scrolled-away orb `✓ Finish` auto-insert bug: removed premature `requestShowSelf(0)`, added calm emerald `✓` / `Tap text box` ready state, verified live editable `InputConnection` before committing with 80ms retry. |
| **v1.9** | Added in-app Dictation Settings (`MainActivity` + `AppPreferences`): per-stream Clean vs. Verbatim transcript mode selector (`<|clean|>` / `<|verbatim|>`), Balanced Tier 1+2 voice newline commands (`"new line"` / `"new paragraph"` with Double `¶` or Single `↵` style), and newline-aware smart leading-space commit. |

---

## 5. Future Trajectory (Optional Next Steps)

- **Voice commands & custom replacements:** Lightweight local post-pass for spoken commands ("new line", "new paragraph", "delete last sentence") and user-defined word/proper-noun replacements.
- **In-app settings:** Expose toggleable preferences in `MainActivity` (silence split timing, haptic toggle, auto-return to previous keyboard, language selector).
- **Local recent-dictations history:** Ephemeral on-device ring buffer (e.g., last 10 transcripts, memory or encrypted local store) so users can recover/copy a dictation if an app drops focus.
- **Bluetooth / external mic routing:** Explicit `AudioDeviceInfo` routing & SCO/LE Audio handling for earbuds and headsets.
- **Prebuilt `sherpa-onnx v2.0.5+` AAR & minified release build:** Once upstream ships ORT 1.32.0 + NeMo fbank fix #4535 + Cohere v2 in a release AAR, drop the CI NDK compile step to cut build times from ~10 min to ~1 min, and enable R8/ProGuard minification for a signed release APK.
