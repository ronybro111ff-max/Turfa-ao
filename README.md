# TURFA AI (Android)

An Android personal AI assistant built with **Kotlin**, **Jetpack Compose**, and **Material 3**.

## Key Features
- **Startup Smart API Key Setup**: Generic 5-slot API key screen (`এপিআই কী সেট করুন`) right after initial loading. Automatically detects pasted API keys and endpoint URLs regardless of field order.
- **Multi-API Voice Engine with Auto-Failover**: Rotates automatically across configured voice providers whenever a provider hits quota, rate limit, or credit exhaustion, with built-in Gemini Natural Voice fallback.
- **Instant Chat Voice & Live Speech**: Low-latency sentence streaming, Bengali/English/Hindi support, wake word handling, and hands-free loop.
- **Speaker Recognition System**: Local 32-D voice embedding enrollment, sample management, owner/known/unknown voice verification.
- **Multimodal Vision, Research & Studio Tools**: CameraX capture, Photo Picker, web research, PDF/DOCX/XLSX/PPTX export, Coding Studio, Long-Term Memory Vault (Room), and Smart Permissions onboarding.
- **Cloud Sync (Optional)**: Firebase Auth (Google Sign-In via Credential Manager), Firestore, and Firebase AI Logic.

## Removed Unnecessary Server Components
All standalone backend/deployment server folders and static server portals have been removed so this repository contains the clean Android app only:
- Removed `maya_voice_server/` (Python FastAPI / PyTorch / Docker server)
- Removed `public/maya_voice_server/` (duplicate server folder)
- Removed `public/index.html` and `public/maya_voice_api.html` (server deployment portals)
- Removed unused Gradle dependencies (`retrofit`, `converter-moshi`, `moshi-kotlin`, `moshi-kotlin-codegen`, `logging-interceptor`)

## Build Configuration
- **Gradle Wrapper**: `9.3.1` (`gradle/wrapper/gradle-wrapper.properties`)
- **Android Gradle Plugin**: `9.1.1`
- **Kotlin**: `2.4.21`
- **KSP**: `2.3.14`
- **SDK**: `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`
- **Repositories**: `google()` and `mavenCentral()` configured in `settings.gradle.kts`

## Local Build & Tests
1. Ensure **JDK 17+** and the **Android SDK** are installed (`ANDROID_SDK_ROOT` set).
2. Run unit tests:
   ```bash
   ./gradlew :app:testDebugUnitTest --tests com.example.ExampleUnitTest
   ```
3. Build Debug APK:
   ```bash
   ./gradlew :app:assembleDebug
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`

## GitHub Actions APK Build
Pushing to `main` or `master` (or running the workflow manually under **Actions → Build Android APK**) automatically:
1. Restores `debug.keystore` (or generates a fresh debug keystore if absent)
2. Runs unit tests (`ExampleUnitTest`)
3. Builds `app-debug.apk`
4. Uploads the APK as the **`TURFA-AI-APK`** workflow artifact

## API Keys & Firebase Notes
- No API keys are hardcoded in source code. Enter keys inside the app's startup **এপিআই কী সেট করুন** screen or **Settings → B. Voice Engine**. Keys are stored locally encrypted with Android Keystore (`AES/GCM/NoPadding`).
- If you clone this repository without `app/google-services.json`, Gradle still compiles because `googleServices.missing.passthrough=true` and `MissingGoogleServicesStrategy.WARN` are enabled. Add your own `app/google-services.json` to enable Firebase Auth, Firestore sync, and Firebase AI Logic.
