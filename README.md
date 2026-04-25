# Alpine Linux Desktop on Android

Run a full **XFCE4 desktop environment** inside an Android app, powered by Android's native
[Virtualization Framework (AVF)](https://source.android.com/docs/core/virtualization). No root,
no emulation layer — a real ARM64 Linux VM with hardware-accelerated display via VirGL/virtio-gpu.

---

## How It Works

```
Alpine Linux VM (XFCE4 + Xvnc)
  └── Xvnc :1 (TigerVNC, no auth, port 5900)
        └── socat bridge: VSOCK:5900 → TCP:127.0.0.1:5900
              └── vm.connectVsock(5900)  ← Android AVF API
                    └── VncClient.kt (custom RFB decoder)
                          └── SurfaceView (rendered on screen)
                                └── Pixel 9 Pro display
```

The Linux VM boots via **crosvm** (Android's built-in hypervisor). The desktop renders through
VNC-over-vsock — a zero-network path that stays entirely inside the device. Touch and keyboard
events are forwarded from Android back into the VM.

---

## Requirements

| Requirement | Details |
|---|---|
| **Device** | Google Pixel 9 Pro (or any device with AVF support) |
| **Android version** | Android 15+ (API 35+) |
| **Architecture** | ARM64 only (`arm64-v8a`) |
| **macOS (build host)** | Apple Silicon Mac recommended |
| **Apple Container CLI** | For building the Linux image |
| **Homebrew** | For `e2fsprogs` (`mke2fs`) |
| **JDK 17+** | Auto-installed by `build.sh` if missing |
| **Android SDK** | Auto-downloaded by `build.sh` if missing |

---

## Project Structure

```
alpine-android/
├── build.sh                         # Top-level: builds the Android APK
├── build-image-alpine/              # Linux VM image builder
│   ├── build.sh                     # Builds the Alpine rootfs + packages into a tar.gz
│   ├── Containerfile                # (unused — uses container run instead)
│   ├── config/
│   │   ├── sway-config              # Sway WM config (alternative desktop)
│   │   ├── waybar-config            # Waybar status bar config
│   │   ├── waybar-style.css         # Waybar styles
│   │   └── wofi-style.css           # wofi launcher styles
│   ├── scripts/
│   │   ├── start-xfce.sh            # Entrypoint: starts Xvnc + XFCE4 components
│   │   ├── start-wayvnc.sh          # Alternative: Sway + wayvnc (Wayland path)
│   │   └── sway-wrapper.sh          # Sway session wrapper
│   ├── services/
│   │   ├── xfce-session             # OpenRC service: runs start-xfce.sh as 'alpine'
│   │   ├── vnc-vsock                # OpenRC service: socat VSOCK→TCP bridge
│   │   ├── status-stream            # OpenRC service: tails VM logs over vsock:5902
│   │   └── sway-session             # OpenRC service: Sway alternative
│   └── output/                      # Build artifacts (gitignored)
│       ├── alpine.tar.gz    # Final image served to the Android app
│       ├── vmlinuz                  # Kernel (pulled from device or ferrochrome)
│       ├── initrd.img               # Initrd (pulled from device or ferrochrome)
│       └── root_part                # Raw ext4 rootfs (3 GB)
│
└── app/src/main/java/com/yourapp/linux/
    ├── MainActivity.kt              # Entry point: checks if image is installed
    ├── SetupActivity.kt             # First-launch: download + extract progress UI
    ├── DesktopActivity.kt           # Full-screen VNC viewer + VM controls
    ├── VmManager.kt                 # AVF VM lifecycle (create / run / stop)
    ├── VncClient.kt                 # RFB protocol decoder (Raw + ResizeEncodings)
    ├── DisplaySurface.kt            # Wires SurfaceView to vm.setDisplaySurface()
    ├── InputForwarder.kt            # Touch / keyboard → VM input events
    ├── ImageSetup.kt                # Download + extract tar.gz image
    └── VmSettings.kt               # Persist memory & storage settings
```

---

## Quick Start

### 1. Install Build Dependencies (Mac)

```bash
# Apple Container CLI (required for building the Linux image)
# Download from: https://github.com/apple/container/releases
# Install the .pkg, then verify:
container version

# e2fsprogs (provides mke2fs for creating the ext4 image)
brew install e2fsprogs

# JDK 17 (auto-installed by build.sh if missing, but you can pre-install)
brew install openjdk@17
```

### 2. Build the Linux VM Image

```bash
cd build-image-alpine
bash build.sh
```

This will:
1. Pull `vmlinuz` + `initrd.img` from a connected device (or download from ferrochrome)
2. Spin up an Alpine 3.21 container and install XFCE4 + all packages (~362 packages)
3. Inject OpenRC services, configs, and fix the Thunar binary (macOS case-sensitivity workaround)
4. Create a 3 GB ext4 image (`root_part`)
5. Package everything into `output/alpine.tar.gz` (~384 MB)

**Expected output:**
```
output/
├── alpine.tar.gz   384M
├── vmlinuz                  40M
├── initrd.img               36M
└── root_part               3.0G
```

> **Tip:** If `rootfs.tar.gz` already exists in `output/`, Step 2 (container run) is skipped.
> Delete it to force a full rebuild.

### 3. Serve the Image Over USB

The Android app downloads the image over HTTP. During development, serve it from your Mac:

```bash
# Terminal 1 — HTTP server (keep running while installing on device)
cd build-image-alpine/output
python3 -m http.server 8765

# Terminal 2 — ADB reverse tunnel (repeat after each USB reconnect)
.android-sdk/platform-tools/adb reverse tcp:8765 tcp:8765
```

The app will fetch `http://localhost:8765/alpine.tar.gz` (tunnelled to your Mac).

### 4. Build & Install the Android App

```bash
# From the project root — builds the APK and prints install commands
bash build.sh
```

Then install manually:

```bash
ADB=".android-sdk/platform-tools/adb"

# Install APK
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk

# Grant VM permissions (required once after each install)
"$ADB" shell pm grant com.yourapp.linux android.permission.MANAGE_VIRTUAL_MACHINE
"$ADB" shell pm grant com.yourapp.linux android.permission.USE_CUSTOM_VIRTUAL_MACHINE

# Enable VirGL GPU acceleration (required once per device)
"$ADB" shell mkdir -p /sdcard/linux
"$ADB" shell touch /sdcard/linux/virglrenderer
```

### 5. First Launch

1. Open **alpine** on the device
2. The setup screen appears — it downloads and extracts the image (~384 MB)
3. The VM boots automatically (~15 seconds)
4. XFCE4 desktop appears with panel, file manager, and terminal

---

## ADB Commands Reference

### Device Setup

```bash
ADB=".android-sdk/platform-tools/adb"

# Check connected devices
"$ADB" devices

# Enable reverse tunnel for local image server (repeat after USB reconnect)
"$ADB" reverse tcp:8765 tcp:8765

# Grant required permissions (after each fresh install)
"$ADB" shell pm grant com.yourapp.linux android.permission.MANAGE_VIRTUAL_MACHINE
"$ADB" shell pm grant com.yourapp.linux android.permission.USE_CUSTOM_VIRTUAL_MACHINE

# Enable VirGL GPU acceleration
"$ADB" shell mkdir -p /sdcard/linux && "$ADB" shell touch /sdcard/linux/virglrenderer
```

### App Management

```bash
# Install / reinstall
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk

# Force fresh install (clears all data including downloaded image)
"$ADB" shell pm clear com.yourapp.linux

# Launch the app
"$ADB" shell am start -n com.yourapp.linux/.MainActivity

# Force stop
"$ADB" shell am force-stop com.yourapp.linux

# Uninstall
"$ADB" uninstall com.yourapp.linux
```

### Logs & Debugging

```bash
# Live app logs (all components)
"$ADB" logcat -s "VmManager" "DesktopActivity" "VncClient" "ImageSetup" "VmSettings"

# Follow VM serial console (boot messages)
"$ADB" logcat -s "VirtualMachine"

# Save full logcat to file
"$ADB" logcat -d > /tmp/alpine-log.txt

# Screenshot
"$ADB" shell screencap -p /sdcard/screen.png && "$ADB" pull /sdcard/screen.png
```

### Kernel & Initrd (one-time, pulled from device)

```bash
# Pull AVF kernel and initrd from the Pixel (stored in build-image-alpine/output/)
"$ADB" pull /apex/com.android.virt/etc/microdroid_kernel \
    build-image-alpine/output/vmlinuz
"$ADB" pull /apex/com.android.virt/etc/microdroid_initrd_normal_vm.img \
    build-image-alpine/output/initrd.img
```

---

## VM Settings (In-App)

Tap the **🖥** button (bottom-right) to open the settings dialog:

| Setting | Options | Notes |
|---|---|---|
| **Memory** | 1 GB / 2 GB / 4 GB / 6 GB / 8 GB | Default: 4 GB. Takes effect after VM restart. |
| **Storage** | +1 GB / +2 GB / +4 GB / +8 GB | Expands `root_part`. Only increase is allowed. `resize2fs` runs automatically on next boot. |

Storage expansion flow:
1. Android uses `RandomAccessFile.setLength()` to extend `root_part` on disk
2. On next VM boot, `resize2fs /dev/vda` runs in the `xfce-session` OpenRC `start_pre()` hook
3. The ext4 filesystem expands to fill the new space (idempotent — safe to run every boot)

---

## Linux VM Internals

### Boot Sequence

```
crosvm (Android hypervisor)
  └── vmlinuz + initrd.img (Google AVF kernel)
        └── OpenRC init
              ├── syslog
              ├── dbus
              ├── seatd        (seat management for input devices)
              ├── networking   (DHCP on enp0s10)
              ├── vnc-vsock    (socat: VSOCK:5900 → TCP:127.0.0.1:5900)
              ├── status-stream (tails logs over vsock:5902)
              └── xfce-session (start-xfce.sh as user 'alpine')
                    ├── Xvnc :1  (TigerVNC, 1920×1080, no auth)
                    ├── xfsettingsd
                    ├── xfwm4    (window manager)
                    ├── xfdesktop (desktop icons + wallpaper)
                    ├── xfce4-panel
                    └── xfce4-terminal
```

### User Account

| Property | Value |
|---|---|
| Username | `alpine` |
| Password | `alpine` |
| UID/GID | 1001 |
| Home | `/home/alpine` |
| Shell | `/bin/bash` |
| sudo | passwordless (`NOPASSWD:ALL`) |

### Installed Packages

```
xfce4 xfce4-session xfwm4 xfce4-panel xfdesktop
xfce4-settings xfce4-appfinder xfce4-terminal
xfce4-notifyd xfce4-taskmanager xfce4-screenshooter
ristretto xarchiver mousepad
thunar thunar-archive-plugin thunar-volman gvfs xdg-user-dirs
tigervnc xrandr socat
mesa-dri-gallium mesa-egl mesa-gles mesa-gl
font-noto font-noto-extra ttf-dejavu
adwaita-icon-theme hicolor-icon-theme
```

### OpenRC Services

| Service | Description |
|---|---|
| `vnc-vsock` | socat bridge — forwards `VSOCK:5900` → `TCP:127.0.0.1:5900` |
| `xfce-session` | Runs `start-xfce.sh` as user `alpine` (Xvnc + XFCE4) |
| `status-stream` | Tails VM logs (`xfce.log`, `xvnc.log`) over `vsock:5902` |

### Log Files (inside VM)

| File | Contents |
|---|---|
| `/tmp/xfce.log` | XFCE session log (xfwm4, xfdesktop, panel, etc.) |
| `/tmp/xvnc.log` | TigerVNC Xvnc server log |
| `/tmp/resize2fs.log` | Storage resize log (run on every boot) |
| `/var/log/vnc-vsock.log` | socat vsock bridge log |

---

## Dynamic Resolution

The VNC display automatically resizes to match the Android surface:

1. `SurfaceHolder.Callback.surfaceChanged()` fires when the window resizes
2. `DesktopActivity` debounces 300ms then sends RFB `SetDesktopSize` (message 251)
3. TigerVNC responds with `ExtendedDesktopSize` encoding (-308) confirming the new size
4. `VncClient` reallocates the framebuffer bitmap and requests a full update

This works on rotation, multi-window, and external display changes.

---

## Android App Architecture

### Activity Flow

```
MainActivity
  ├── image not installed → SetupActivity (download + extract)
  └── image installed     → DesktopActivity (boot VM + VNC)
```

### Key Classes

| Class | Responsibility |
|---|---|
| `VmManager` | Creates / starts / stops the AVF `VirtualMachine`. Uses reflection for the raw-disk `Disk` constructor and `delete()`. |
| `VncClient` | Full RFB 3.8 client: handshake, auth, Raw encoding, `DesktopSize` and `ExtendedDesktopSize` resize encodings, `SetDesktopSize` client message. |
| `DesktopActivity` | Hosts the `SurfaceView`, VNC retry loop, resize debounce, debug log overlay (⚙ button), VM settings dialog (🖥 button). |
| `ImageSetup` | Downloads the tar.gz (with progress), extracts it, aligns disk images to 4096-byte boundaries. |
| `VmSettings` | SharedPreferences-backed memory setting + `RandomAccessFile.setLength()` for storage expansion. |
| `InputForwarder` | Forwards `MotionEvent` (touch) and `KeyEvent` to the VM via AVF APIs. |

### VM Configuration

```kotlin
VirtualMachineCustomImageConfig.Builder()
    .setKernelPath("$filesDir/vmlinuz")
    .setInitrdPath("$filesDir/initrd.img")
    .addParam("root=/dev/vda")
    .addParam("rw")
    .addParam("rootfstype=ext4")
    .addDisk(Disk(writable=true, imageFilePath="$filesDir/root_part"))
    .setDisplayConfig(DisplayConfig(width, height, 60Hz))
    .useTouch(true)
    .useKeyboard(true)
    .useNetwork(true)
    .build()
```

---

## Deploying a Production Image

For production, upload `alpine.tar.gz` to a CDN or GitHub Releases, then update
`ImageSetup.kt`:

```kotlin
// In ImageSetup.kt — replace localhost with your CDN URL
private val CUSTOM_IMAGE_URL: String? =
    "https://your-cdn.com/alpine.tar.gz"
```

```bash
# Example: upload to GitHub Releases
gh release create v1.0 build-image-alpine/output/alpine.tar.gz \
    --title "alpine v1.0" \
    --notes "Initial XFCE4 desktop image"
```

---

## Troubleshooting

### App shows "AVF not supported"
AVF requires a device with hardware virtualization and the `android.software.virtualization_framework`
system feature. Pixel 9 Pro is confirmed working on Android 15+.

### Black screen after boot
- Check logcat: `adb logcat -s VncClient DesktopActivity`
- Ensure `adb reverse tcp:8765 tcp:8765` is set if downloading from localhost
- VNC connects on attempt 4 typically (~15s after VM start); wait for it

### "Failed to connect" (vsock error 19)
Normal during early boot — the VM isn't ready yet. The app retries every 5 seconds for up to
2 minutes. Error 19 = `ENODEV` (vsock not yet registered).

### Panel not visible
The panel config is baked into the image at `/home/alpine/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml`.
If it disappears, restart the app (VM reboot loads it fresh).

### Thunar won't open
Known macOS build issue — `thunar` binary was replaced by a symlink during tar extraction on
case-insensitive HFS+/APFS. The build script fixes this by extracting the real binary from a
fresh Alpine container. If still broken, rebuild the image.

### Storage expand has no effect
`resize2fs` runs in `xfce-session`'s `start_pre()`. Check `/tmp/resize2fs.log` inside the VM.
The resize only takes effect after a full VM restart.

### Permission denied errors
```bash
# Re-grant permissions (needed after each APK reinstall)
adb shell pm grant com.yourapp.linux android.permission.MANAGE_VIRTUAL_MACHINE
adb shell pm grant com.yourapp.linux android.permission.USE_CUSTOM_VIRTUAL_MACHINE
```

---

## Known Limitations

| Limitation | Notes |
|---|---|
| `MANAGE_VIRTUAL_MACHINE` is `@SystemApi` | Can be granted via ADB for development. Play Store distribution requires Google sign-off or preinstallation. |
| Audio | Not implemented — virtio-sound support is still in progress in Android AVF. |
| VNC latency | Raw encoding with no compression — works fine locally but is not optimised for high-motion content. |
| macOS case-insensitive FS | `Thunar`/`thunar` binary collision during build. Workaround is automated in `build.sh`. |
| No x86_64 support | Image is ARM64 only. An `x86_64` build path could be added for emulator testing. |
