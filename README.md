# Eat-me

Eat-me is a camera-first Android food diary. It uses local vision to suggest visible foods and portion ranges, then calculates nutrition from USDA data or user-entered label values. The diary stores an entry when you tap **Log meal**.

## Build and install

Open this folder in Android Studio, select JDK 17 and install Android SDK Platform 36. This checkout uses Gradle 9.3.1, Android Gradle Plugin 9.1.1, and Kotlin 2.4.0. The APK targets ARM64 phones on Android 9 and later.

```bash
export ANDROID_HOME="$HOME/Library/Android/sdk" # macOS, if unset
./gradlew assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

GitHub releases carry a debug-signed APK for direct installation. Debug builds from another signing key cannot update the GitHub APK in place. Export history before uninstalling if you need to keep a copy.

## Offline setup

1. Open the camera, import a photo, or start with **Manual entry**.
2. In **Settings**, choose **Auto**, an explicit provider, or **Manual**. Auto tries ready Gemini Nano first, then a compatible installed Gemma model. A failed analysis leaves food entry available.
3. Compatible AICore apps share system-managed Gemini Nano. Use **Set up Gemini Nano** only when Android reports setup is available. For Gemma, choose **Download in Eat-me** on an unmetered connection and keep the app open, or **Import from Downloads** for a matching exported or browser-downloaded file. An AI Edge Gallery model stored in that app's private files is not visible to Android's picker. The download is 2,588,147,712 bytes and setup requires about 3.2 GB of free storage. Importing also needs space for the original file until you delete it. Canceling setup discards the partial file.
4. For Gemma, the app checks the file size and SHA-256, then promotes the file into private storage. It checks system memory and thermal status before inference and attempts GPU followed by CPU. The memory gate is a conservative threshold and has no device-specific calibration.
5. Confirm matches for food candidates the app cannot match uniquely. For a package close-up, use **Read package label or barcode** and review the extracted text before entering per-100-g values. UPC/EAN extraction works locally. Product lookup requires a future branded food catalog.

The [model catalog](app/src/main/assets/model_catalog.json) records the pinned Gemma 4 E2B artifact and checksum from Hugging Face's upstream LFS metadata. Its model card lists Apache-2.0. Gemini Nano is managed by AICore under Google's ML Kit terms. The APK bundles the runtimes and small barcode/OCR vision models. Gemini and Gemma weights are provisioned separately. [Gemma model card](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) · [ML Kit direct model access](https://developers.google.com/ml-kit/genai/prompt/android/get-started) · [LiteRT-LM Android](https://developers.google.com/edge/litert-lm/android)

## Nutrition and privacy

- The catalog is a 3,131-entry subset of FoodData Central SR Legacy April 2018. Each row retains the FDC ID and per-100-g values. Search includes Armenian dish aliases to help find ingredients or related foods. Review a dish's recipe and cooking method when choosing an entry. [USDA download and documentation](https://fdc.nal.usda.gov/download-datasets/)
- To regenerate, download the April 2018 SR Legacy CSV archive and run `python3 scripts/import_usda.py /path/to/archive.zip`.
- Nutrient contribution is `per100g × edible grams ÷ 100`. Logged intake additionally multiplies each item's grams by its consumed fraction. A missing contribution makes the nutrient total unknown. Low and high estimates use the sum of the corresponding portion bounds when nutrition values are available.
- Local vision proposes food and portion observations. It does not supply nutrient values. An exact, unique food/preparation match can fill in nutrients. Broader matches require user selection. Enter oil, sauce and dressing as separate rows when known. Use a recipe entry or its components for any given dish.
- Bedtime uses local wall time and the elapsed time to the next configured daily bedtime. The meal-to-bed interval controls a comfort-oriented serving suggestion and has no effect on nutrition math.
- Camera captures are deleted after decoding. The resized photo stays in memory while you review it. Meal snapshots, including nutrition source and user corrections, are in a private SQLite diary. Android backup and device transfer are disabled for that data. You can export locally or delete diary entries in the app.

## Architecture

```mermaid
flowchart LR
    A[CameraX or photo picker] --> B[Bounded image decode]
    B --> C[Gemini Nano or Gemma]
    B --> H[Barcode and label reader]
    C --> D[Validated observations]
    D --> E[USDA match and portion editor]
    H --> E
    U[Manual entry] --> E
    E --> F[Deterministic nutrition and timing]
    F --> G[Explicit log to SQLite diary]
```

The first release uses Kotlin Android views, SQLite and preferences to keep the app in one module. It includes manual capture, a single daily bedtime, simple portion suggestions and JSON export. Remaining brief items include Compose/Room/DataStore migration, benchmark-based model ranking and in-app resumable downloads, additional model candidates, live auto-capture, before/after measurements, weekly charts, recipes and favorites, diary import, richer personalization and accessibility/localization coverage. Exercise equivalents and reminders are also outside this build.

## Device verification checklist

- On a Xiaomi 12T, check rear camera and flash, deny/revoke permissions, import a rotated photo, rotate through a result, and confirm edit/log/delete behavior after relaunch.
- Download and verify Gemma, switch to airplane mode after setup, and try single and mixed meals, regional foods, a blurred photo and a non-food photo. Record GPU/CPU outcome, latency, peak memory and thermal state. Check analysis cancellation and low-memory behavior.
- On an AICore-capable device, check Nano availability, opt-in setup, multimodal inference and manual or Gemma fallback. Repeat in airplane mode after model provisioning.
- Check a label and EAN/UPC close-up, confirm serving versus per-100-g units, and verify that logging and exports preserve the chosen source and portion.

The Xiaomi 12T and a Nano-capable physical phone were unavailable for this release. Model quality, speed, memory use and thermal behavior remain provisional.
