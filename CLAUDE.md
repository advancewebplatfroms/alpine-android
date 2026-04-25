# Linux Desktop on Android — Claude Code Handoff

## Project Overview

Build an Android app (targeting Pixel 9 Pro, Android 16) that boots a full Linux desktop
environment using Android's Virtualization Framework (AVF). On first launch the app downloads
Google's official AVF-tuned Debian image, extracts it, and boots it as a VM. The Linux display
is rendered natively onto an Android `SurfaceView` via `virtio-gpu` / VirGL — no VNC, no remote
desktop.

---

## Target Device & OS

- **Device:** Google Pixel 9 Pro
- **Android version:** Android 16
- **Min SDK:** 35 (Android 15), **Compile SDK:** 36 (Android 16)
- **Architecture:** ARM64 only (`arm64-v8a`)

---

## Key Technical Decisions (already made — do not revisit)

| Decision | Choice | Reason |
|---|---|---|
| Virtualization | Android AVF (`android.system.virtualmachine`) | Native, no root, GPU support |
| Display | `vm.setDisplaySurface(surface)` native API | Zero latency, no VNC |
| Linux distro | Google's own AVF Debian image | Pre-tuned for AVF, virtio-gpu ready |
| Image source | `github.com/ikicha/debian_ci` (Google Googler's CI) | Same URL the official Terminal app uses |
| Desktop env | Sway (Wayland-native WM) | Lightest Wayland compositor, ~80MB idle RAM |
| Terminal | foot | Fastest Wayland-native terminal |
| Dev tools | NOT pre-installed — user runs `apt install` | Keep image small |
| Init system | systemd (Debian default) | Already in Google's image |
| GPU accel | VirGL (virglrenderer signal file) | Enabled via `/sdcard/linux/virglrenderer` |

---

## Image Download URLs (from AOSP `InstallUtils.java`)

```kotlin
// ARM64 (Pixel 9 Pro)
"https://github.com/ikicha/debian_ci/releases/download/release_aarch64/images.tar.gz"

// x86_64 (emulator/Cuttlefish)
"https://github.com/ikicha/debian_ci/releases/download/release_x86_64/images.tar.gz"
```

**Note:** Google has a TODO to move this to `dl.google.com`. Watch for that. Mirror on your
own CDN before production release.

**Download size:** ~567MB  
**Contents of tar.gz:** `rootfs.img` (ext4), `vm_config.json`, possibly `kernel`/`initrd`

---

## Required Android Permission

```xml
<uses-permission android:name="android.permission.MANAGE_VIRTUAL_MACHINE"/>
<uses-permission android:name="android.permission.USE_CUSTOM_VIRTUAL_MACHINE"/>
<uses-feature android:name="android.software.virtualization_framework" android:required="true"/>
```

Grant via ADB for development (cannot be self-granted):
```bash
adb shell pm grant com.yourapp.linux android.permission.MANAGE_VIRTUAL_MACHINE
```

**Note:** `MANAGE_VIRTUAL_MACHINE` is `@SystemApi`. On Android 15 it can be granted via ADB
to any app. On Android 16 same. For Play Store you need Google's sign-off or ship as a
preinstalled app.

---

## Project Structure

```
app/
├── src/main/
│   ├── AndroidManifest.xml
│   ├── java/com/yourapp/linux/
│   │   ├── MainActivity.kt          # Entry point — setup check → boot
│   │   ├── SetupActivity.kt         # First-launch download + extract UI
│   │   ├── DesktopActivity.kt       # Full-screen SurfaceView + VM display
│   │   ├── VmManager.kt             # AVF VM lifecycle
│   │   ├── DisplaySurface.kt        # Wires SurfaceView to vm.setDisplaySurface()
│   │   ├── InputForwarder.kt        # Touch/keyboard → vm.sendTouchEvent/sendKeyEvent
│   │   └── ImageSetup.kt            # Download + extract tar.gz
│   └── assets/
│       ├── kernel                   # Pulled from /apex/com.android.virt/ on Pixel
│       └── initrd.img               # Same
build.gradle.kts
```

---

## vm_config.json

After extracting the tar.gz, the `vm_config.json` from Google's image should be used as-is.
If it needs to be written manually:

```json
{
  "os": "custom",
  "kernel": "assets/kernel",
  "initrd": "assets/initrd.img",
  "params": "root=/dev/vda rw console=hvc0 quiet loglevel=0",
  "disks": [
    {
      "image": "rootfs.img",
      "writable": true,
      "partitions": []
    }
  ],
  "protected": false,
  "memory_mib": 2048,
  "cpu_topology": "match_host",
  "display": {
    "scale": 2,
    "refresh_rate": 60
  }
}
```

---

## VmManager.kt

```kotlin
package com.yourapp.linux

import android.content.Context
import android.system.virtualmachine.*
import java.util.concurrent.Executors

class VmManager(private val context: Context) {

    private var vm: VirtualMachine? = null

    fun isSupported(): Boolean =
        context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_VIRTUALIZATION_FRAMEWORK
        )

    fun start(
        onReady: (VirtualMachine) -> Unit,
        onStopped: () -> Unit,
        onError: (String) -> Unit
    ) {
        val vmm = context.getSystemService(VirtualMachineManager::class.java)
            ?: return onError("AVF not available on this device")

        val config = VirtualMachineConfig.Builder(context)
            .setProtectedVm(false)
            .setMemoryBytes(2048L * 1024 * 1024)
            .setCpuTopology(VirtualMachineConfig.CPU_TOPOLOGY_MATCH_HOST)
            .setDisplayConfig(
                VirtualMachineConfig.DisplayConfig.Builder()
                    .setWidth(context.resources.displayMetrics.widthPixels)
                    .setHeight(context.resources.displayMetrics.heightPixels)
                    .setRefreshRate(60f)
                    .build()
            )
            .build()

        try {
            vm = try {
                vmm.get("linux-desktop") ?: vmm.create("linux-desktop", config)
            } catch (e: VirtualMachineException) {
                vmm.create("linux-desktop", config)
            }

            vm!!.setCallback(Executors.newSingleThreadExecutor(),
                object : VirtualMachineCallback {
                    override fun onPayloadReady(vm: VirtualMachine) = onReady(vm)
                    override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) = onStopped()
                    override fun onError(vm: VirtualMachine, errorCode: Int, msg: String) =
                        onError("VM error $errorCode: $msg")
                    override fun onStopped(vm: VirtualMachine, reason: Int) = onStopped()
                }
            )
            vm!!.run()
        } catch (e: VirtualMachineException) {
            onError(e.message ?: "Failed to start VM")
        }
    }

    fun stop() { vm?.close(); vm = null }
    fun getVm(): VirtualMachine? = vm
}
```

---

## DisplaySurface.kt

```kotlin
package com.yourapp.linux

import android.system.virtualmachine.VirtualMachine
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView

class DisplaySurface(private val surfaceView: SurfaceView) : SurfaceHolder.Callback {

    private var vm: VirtualMachine? = null

    init { surfaceView.holder.addCallback(this) }

    fun attachVm(virtualMachine: VirtualMachine) {
        vm = virtualMachine
        surfaceView.holder.surface?.let { connect(it) }
    }

    private fun connect(surface: Surface) {
        vm?.setDisplaySurface(surface)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = connect(holder.surface)
    override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) = connect(holder.surface)
    override fun surfaceDestroyed(holder: SurfaceHolder) { vm?.setDisplaySurface(null) }
}
```

---

## InputForwarder.kt

```kotlin
package com.yourapp.linux

import android.system.virtualmachine.VirtualMachine
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

class InputForwarder(private val vm: VirtualMachine) : View.OnTouchListener, View.OnKeyListener {
    override fun onTouch(v: View, event: MotionEvent): Boolean { vm.sendTouchEvent(event); return true }
    override fun onKey(v: View, keyCode: Int, event: KeyEvent): Boolean { vm.sendKeyEvent(event); return true }
}
```

---

## ImageSetup.kt

```kotlin
package com.yourapp.linux

import android.content.Context
import android.os.Build
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object ImageSetup {

    private val IMAGE_URL = if (Build.SUPPORTED_ABIS.contains("x86_64"))
        "https://github.com/ikicha/debian_ci/releases/download/release_x86_64/images.tar.gz"
    else
        "https://github.com/ikicha/debian_ci/releases/download/release_aarch64/images.tar.gz"

    val ROOTFS_FILE = "rootfs.img"
    val CONFIG_FILE = "vm_config.json"

    fun isInstalled(context: Context): Boolean =
        File(context.filesDir, ROOTFS_FILE).exists()

    fun install(
        context: Context,
        onProgress: (String, Int) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val tarGz = File(context.filesDir, "images.tar.gz")

        try {
            onProgress("Downloading Linux environment...", 0)
            download(IMAGE_URL, tarGz) { pct ->
                onProgress("Downloading... $pct%", pct * 8 / 10) // 0-80%
            }

            onProgress("Extracting...", 80)
            extract(tarGz, context.filesDir)
            tarGz.delete()

            // Enable VirGL GPU acceleration
            File("/sdcard/linux").mkdirs()
            File("/sdcard/linux/virglrenderer").createNewFile()

            onProgress("Done!", 100)
            onDone()

        } catch (e: Exception) {
            tarGz.delete()
            onError(e.message ?: "Installation failed")
        }
    }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connect()
        val total = conn.contentLengthLong
        var received = 0L

        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(65536)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    output.write(buf, 0, n)
                    received += n
                    if (total > 0) onProgress(((received * 100) / total).toInt())
                }
            }
        }
    }

    private fun extract(tarGz: File, destDir: File) {
        GzipCompressorInputStream(tarGz.inputStream().buffered(65536)).use { gzIn ->
            TarArchiveInputStream(gzIn).use { tarIn ->
                var entry = tarIn.nextEntry
                while (entry != null) {
                    val outFile = File(destDir, entry.name)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { tarIn.copyTo(it, bufferSize = 65536) }
                    }
                    entry = tarIn.nextEntry
                }
            }
        }
    }
}
```

---

## MainActivity.kt

```kotlin
package com.yourapp.linux

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!ImageSetup.isInstalled(this)) {
            startActivity(Intent(this, SetupActivity::class.java))
        } else {
            startActivity(Intent(this, DesktopActivity::class.java))
        }
        finish()
    }
}
```

---

## SetupActivity.kt

```kotlin
package com.yourapp.linux

import android.content.Intent
import android.os.Bundle
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SetupActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        val progressBar = findViewById<ProgressBar>(R.id.progressBar)
        val statusText = findViewById<TextView>(R.id.statusText)

        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                ImageSetup.install(
                    context = this@SetupActivity,
                    onProgress = { msg, pct ->
                        runOnUiThread {
                            statusText.text = msg
                            progressBar.progress = pct
                        }
                    },
                    onDone = {
                        runOnUiThread {
                            startActivity(Intent(this@SetupActivity, DesktopActivity::class.java))
                            finish()
                        }
                    },
                    onError = { msg ->
                        runOnUiThread {
                            statusText.text = "Error: $msg"
                        }
                    }
                )
            }
        }
    }
}
```

---

## DesktopActivity.kt

```kotlin
package com.yourapp.linux

import android.os.Bundle
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class DesktopActivity : AppCompatActivity() {

    private lateinit var surfaceView: SurfaceView
    private lateinit var vmManager: VmManager
    private lateinit var displaySurface: DisplaySurface

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // True fullscreen
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)

        surfaceView = SurfaceView(this)
        setContentView(surfaceView)

        displaySurface = DisplaySurface(surfaceView)
        vmManager = VmManager(this)

        if (!vmManager.isSupported()) {
            Toast.makeText(this, "AVF not supported on this device", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        vmManager.start(
            onReady = { vm ->
                runOnUiThread {
                    displaySurface.attachVm(vm)
                    val inputForwarder = InputForwarder(vm)
                    surfaceView.setOnTouchListener(inputForwarder)
                    surfaceView.setOnKeyListener(inputForwarder)
                    surfaceView.isFocusable = true
                    surfaceView.requestFocus()
                }
            },
            onStopped = { runOnUiThread { finish() } },
            onError = { msg ->
                runOnUiThread {
                    Toast.makeText(this, "VM Error: $msg", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        vmManager.stop()
    }
}
```

---

## AndroidManifest.xml

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.yourapp.linux">

    <uses-permission android:name="android.permission.INTERNET"/>
    <uses-permission android:name="android.permission.MANAGE_VIRTUAL_MACHINE"/>
    <uses-permission android:name="android.permission.USE_CUSTOM_VIRTUAL_MACHINE"/>

    <uses-feature
        android:name="android.software.virtualization_framework"
        android:required="true"/>

    <application android:label="Linux Desktop" android:theme="@style/Theme.AppCompat.NoActionBar">

        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>

        <activity
            android:name=".SetupActivity"
            android:exported="false"/>

        <activity
            android:name=".DesktopActivity"
            android:exported="false"
            android:resizeableActivity="true"
            android:configChanges="screenSize|smallestScreenSize|screenLayout|orientation|density"
            android:screenOrientation="unspecified"/>

    </application>
</manifest>
```

---

## build.gradle.kts (app)

```kotlin
android {
    compileSdk = 36
    defaultConfig {
        minSdk = 35
        targetSdk = 36
        ndk { abiFilters += "arm64-v8a" }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    implementation("com.google.android.material:material:1.12.0")

    // For tar.gz extraction (same library Google's Terminal app uses)
    implementation("org.apache.commons:commons-compress:1.26.0")
    implementation("org.tukaani:xz:1.9") // needed by commons-compress for xz support
}
```

---

## Sway Firstboot Setup (runs inside the VM on first boot)

After the Google Debian image boots for the first time, connect via vsock or the Terminal
app and run:

```bash
#!/bin/bash
# Run as root inside the VM

apt update
apt install -y --no-install-recommends \
    sway \
    foot \
    xwayland \
    mesa-vulkan-drivers \
    libgl1-mesa-dri \
    libgles2-mesa \
    dbus-user-session \
    fonts-noto-core

# Create desktop user (Google's image uses 'droid' as default user)
# Check with: cat /etc/passwd | grep 1000

# Auto-login on tty1
mkdir -p /etc/systemd/system/getty@tty1.service.d
cat > /etc/systemd/system/getty@tty1.service.d/override.conf << 'EOF'
[Service]
ExecStart=
ExecStart=-/sbin/agetty --autologin droid --noclear %I $TERM
EOF

# Auto-start Sway
cat >> /home/droid/.bash_profile << 'PROFILE'
if [ -z "$WAYLAND_DISPLAY" ] && [ "$(tty)" = "/dev/tty1" ]; then
    export XDG_RUNTIME_DIR=/run/user/$(id -u)
    export WLR_RENDERER=gles2
    export WLR_BACKENDS=drm
    export WLR_DRM_DEVICES=/dev/dri/card0
    export WLR_NO_HARDWARE_CURSORS=1
    exec sway
fi
PROFILE

# Sway config
mkdir -p /home/droid/.config/sway
cat > /home/droid/.config/sway/config << 'SWAY'
output Virtual-1 resolution 1080x2400 scale 2
exec foot
set $mod Mod4
bindsym $mod+Return exec foot
bindsym $mod+Shift+q kill
bindsym $mod+Shift+e exit
input "type:touchscreen" { map_to_output Virtual-1 }
default_border none
SWAY

chown -R droid:droid /home/droid/.bash_profile /home/droid/.config

systemctl daemon-reload
```

---

## ADB Setup Commands

```bash
# 1. Enable developer options on Pixel 9 Pro (tap Build Number 7 times)

# 2. Grant VM permission
adb shell pm grant com.yourapp.linux \
    android.permission.MANAGE_VIRTUAL_MACHINE

# 3. Enable VirGL GPU acceleration
adb shell mkdir -p /sdcard/linux
adb shell touch /sdcard/linux/virglrenderer

# 4. Enable Linux dev environment (optional — for reference)
adb shell settings put global development_settings_enabled 1
```

---

## Extract AVF Kernel from Pixel (one-time, store in assets/)

```bash
adb pull /apex/com.android.virt/etc/ ./avf-etc/
# Then copy:
cp avf-etc/microdroid_kernel                          app/src/main/assets/kernel
cp avf-etc/microdroid_initrd_normal_vm.img            app/src/main/assets/initrd.img
```

---

## Display Pipeline (how it works end-to-end)

```
Ubuntu/Debian guest
  └── Sway compositor (Wayland, DRM backend on /dev/dri/card0 = virtio-gpu)
        └── sommelier proxy (virtio-gpu cross-domain Wayland forwarding)
              └── virtio-gpu device in crosvm
                    └── VirGL renderer (gles2 mode)
                          └── vm.setDisplaySurface(yourSurface)  ← your code
                                └── Android SurfaceFlinger
                                      └── Pixel 9 Pro display
```

---

## Known Issues / TODOs

| Issue | Status | Notes |
|---|---|---|
| `MANAGE_VIRTUAL_MACHINE` restricted | ⚠️ Dev only | Grant via ADB; Play Store needs Google approval |
| Image URL temporary | ⚠️ | Mirror before production; Google TODO to move to dl.google.com |
| VirtualMachineConfig.DisplayConfig | ⚠️ Verify API | May need Android 16 SDK; check exact API name |
| `vm.setDisplaySurface()` | ⚠️ Verify API | Check exact method signature in Android 16 |
| `vm.sendTouchEvent()` | ⚠️ Verify API | May be `sendInputEvent()` — check SDK |
| Audio | ❌ Not implemented | Google is still working on audio in the Terminal app |
| Sway firstboot | 🔧 Manual step | Automate via vsock command after first boot |
| Resize support | 🔧 Not yet | Add `vm.resizeDisk()` in settings screen |

---

## What Claude Code Should Build

In priority order:

1. **Scaffold the Android project** with the structure above
2. **SetupActivity** with download progress UI (Material Design linear progress bar)
3. **DesktopActivity** with fullscreen SurfaceView wired to VM display
4. **VmManager** VM lifecycle using AVF APIs
5. **ImageSetup** download + tar.gz extract
6. **Wire everything together** in MainActivity
7. **Test the ADB permission grant** and VM boot flow
8. **Add settings screen** (disk resize, VM restart)

---

## Resources

- AOSP Terminal app source: `android.googlesource.com/platform/packages/modules/Virtualization`
- AVF docs: `source.android.com/docs/core/virtualization`
- Image source: `github.com/ikicha/debian_ci`
- Local Desktop (similar open source app): `localdesktop.github.io`
- crosvm Wayland docs: `crosvm.dev/book/devices/wayland.html`
