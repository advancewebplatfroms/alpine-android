#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LOCAL_SDK="$SCRIPT_DIR/.android-sdk"

# ── Java check / auto-install ─────────────────────────────────────────────────
_java_ok() {
    # macOS ships a stub /usr/bin/java that prints an error — test with -version output
    java -version 2>&1 | grep -qiE "version|openjdk|jdk" && return 0 || return 1
}

if ! _java_ok; then
    if command -v brew &>/dev/null; then
        echo "Java not found — installing openjdk@17 via Homebrew..."
        brew install --quiet openjdk@17
        # Homebrew does not symlink openjdk into PATH by default on Apple Silicon
        JDK_PREFIX="$(brew --prefix openjdk@17 2>/dev/null)"
        if [ -d "$JDK_PREFIX/bin" ]; then
            export PATH="$JDK_PREFIX/bin:$PATH"
            export JAVA_HOME="$JDK_PREFIX"
        fi
    else
        echo "ERROR: Java not found and Homebrew is not available."
        echo "Install JDK 17+:"
        echo "  macOS:  brew install openjdk@17"
        echo "  Linux:  sudo apt install openjdk-17-jdk"
        exit 1
    fi
fi

# Re-check after potential install
if ! _java_ok; then
    echo "ERROR: Java still not usable after install attempt."
    echo "Try: export JAVA_HOME=\$(brew --prefix openjdk@17) && export PATH=\"\$JAVA_HOME/bin:\$PATH\""
    exit 1
fi

echo "Java: $(java -version 2>&1 | head -1)"

# ── Resolve ANDROID_HOME (auto-download if missing) ───────────────────────────
if [ -z "${ANDROID_HOME:-}" ]; then
    if [ -d "$HOME/Library/Android/sdk" ]; then
        export ANDROID_HOME="$HOME/Library/Android/sdk"
    elif [ -d "$LOCAL_SDK" ] && [ -d "$LOCAL_SDK/platforms" ]; then
        export ANDROID_HOME="$LOCAL_SDK"
    else
        echo "Android SDK not found — downloading into $LOCAL_SDK ..."
        mkdir -p "$LOCAL_SDK"

        # Detect platform
        case "$(uname -s)" in
            Darwin) CMDTOOLS_URL="https://dl.google.com/android/repository/commandlinetools-mac-11076708_latest.zip" ;;
            Linux)  CMDTOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" ;;
            *)      echo "ERROR: Unsupported OS: $(uname -s)"; exit 1 ;;
        esac

        CMDTOOLS_ZIP="$LOCAL_SDK/cmdtools.zip"
        echo "Downloading Android command-line tools..."
        curl -L --progress-bar "$CMDTOOLS_URL" -o "$CMDTOOLS_ZIP"

        echo "Extracting..."
        unzip -q "$CMDTOOLS_ZIP" -d "$LOCAL_SDK/cmdtools-tmp"
        rm "$CMDTOOLS_ZIP"

        # sdkmanager expects cmdline-tools/latest/ layout
        mkdir -p "$LOCAL_SDK/cmdline-tools"
        mv "$LOCAL_SDK/cmdtools-tmp/cmdline-tools" "$LOCAL_SDK/cmdline-tools/latest"
        rmdir "$LOCAL_SDK/cmdtools-tmp" 2>/dev/null || true

        export ANDROID_HOME="$LOCAL_SDK"
        SDKMANAGER="$LOCAL_SDK/cmdline-tools/latest/bin/sdkmanager"

        echo "Accepting licenses..."
        yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true

        echo "Installing SDK platform android-36 and build-tools 35.0.0 ..."
        "$SDKMANAGER" --sdk_root="$ANDROID_HOME" \
            "platforms;android-36" \
            "build-tools;35.0.0" \
            "platform-tools"

        echo "Android SDK installed at $ANDROID_HOME"
    fi
fi
echo "Using ANDROID_HOME: $ANDROID_HOME"

# Ensure sdkmanager installed required components if using a pre-existing SDK
SDKMANAGER="${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager"
if [ ! -d "$ANDROID_HOME/platforms/android-36" ] && [ -f "$SDKMANAGER" ]; then
    echo "Installing missing SDK components..."
    yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
    "$SDKMANAGER" --sdk_root="$ANDROID_HOME" "platforms;android-36" "build-tools;35.0.0"
fi

# ── Build AVF compile-time stubs JAR ─────────────────────────────────────────
STUBS_JAR="$SCRIPT_DIR/app/libs/avf-stubs.jar"
ANDROID_JAR="$ANDROID_HOME/platforms/android-36/android.jar"

if [ ! -f "$STUBS_JAR" ]; then
    echo "Building AVF stubs jar..."
    mkdir -p "$SCRIPT_DIR/app/libs"
    STUBS_SRC="$SCRIPT_DIR/avf-stubs"
    STUBS_OUT="$SCRIPT_DIR/avf-stubs-classes"
    rm -rf "$STUBS_OUT" && mkdir -p "$STUBS_OUT"

    find "$STUBS_SRC" -name "*.java" | xargs \
        javac -source 17 -target 17 \
              -cp "$ANDROID_JAR" \
              -d "$STUBS_OUT"

    jar cf "$STUBS_JAR" -C "$STUBS_OUT" .
    rm -rf "$STUBS_OUT"
    echo "AVF stubs jar created: $STUBS_JAR"
fi

# ── Build ─────────────────────────────────────────────────────────────────────
cd "$SCRIPT_DIR"

echo ""
echo "Building debug APK..."
./gradlew assembleDebug

ADB="$ANDROID_HOME/platform-tools/adb"
APK="$SCRIPT_DIR/app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$APK" ]; then
    echo ""
    echo "✓ Build succeeded!"
    echo "  APK: $APK"
    echo "  ADB: $ADB"
    echo ""
    echo "Run these commands (USB debugging must be enabled on the phone):"
    echo ""
    echo "  # Install"
    echo "  \"$ADB\" install -r \"$APK\""
    echo ""
    echo "  # Grant VM permissions (required once after each install)"
    echo "  \"$ADB\" shell pm grant com.yourapp.linux android.permission.MANAGE_VIRTUAL_MACHINE"
    echo "  \"$ADB\" shell pm grant com.yourapp.linux android.permission.USE_CUSTOM_VIRTUAL_MACHINE"
    echo ""
    echo "  # Enable VirGL GPU acceleration (required once)"
    echo "  \"$ADB\" shell mkdir -p /sdcard/linux && \"$ADB\" shell touch /sdcard/linux/virglrenderer"
    echo ""
    echo "  # View live crash logs"
    echo "  \"$ADB\" logcat --pid=\$(\"$ADB\" shell pidof com.yourapp.linux) -v brief"
else
    echo "ERROR: APK not found — check build output above."
    exit 1
fi
