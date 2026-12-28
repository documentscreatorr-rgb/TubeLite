# TubeLite

Fast, lightweight Android mobile video viewer with ad filtering, local watch history, Watch Later, Bookmarks, Subscriptions, floating mini-player, Picture-in-Picture, and landscape zoom.

## Automatic APK Build on GitHub

This repository includes a GitHub Actions workflow (`.github/workflows/build-apk.yml`) that builds the Android APK automatically whenever you push to `main` or `master`, push a `v*` tag, open a pull request, or trigger **Actions -> Build Android APK -> Run workflow** manually.

### Download the APK from GitHub
1. Push this repository to GitHub.
2. Open the **Actions** tab in your GitHub repository.
3. Select the latest **Build Android APK** workflow run.
4. Under **Artifacts**, download **tubelite-debug-apk** and extract the `.apk` file to install on Android.

### Optional: Signed Release APK on GitHub
To also produce a signed release APK in the workflow, add these repository secrets under **Settings -> Secrets and variables -> Actions**:
- `RELEASE_KEYSTORE_BASE64`: Base64-encoded `.jks` upload keystore (`base64 -w 0 my-upload-key.jks`)
- `STORE_PASSWORD`: Keystore password
- `KEY_PASSWORD`: Key password (with alias `upload`)

## Local Build

Requirements: JDK 21 and Android SDK (Compile SDK 37 / Min SDK 24).

```bash
# Decode the included debug keystore if debug.keystore is not present
base64 -d debug.keystore.base64 > debug.keystore

# Build the debug APK
./gradlew assembleDebug
```

The generated APK will be at `app/build/outputs/apk/debug/app-debug.apk`.
