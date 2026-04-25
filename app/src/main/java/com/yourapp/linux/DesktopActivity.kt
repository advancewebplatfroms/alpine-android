package com.yourapp.linux

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DesktopActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DesktopActivity"
        private const val VSOCK_PORT = 5900L
        private const val STATUS_PORT = 5902L
        private const val RETRY_DELAY_MS = 5_000L
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var vmManager: VmManager
    private var vncClient: VncClient? = null
    private var vncJob: Job? = null
    private var consoleJob: Job? = null
    private var resizeJob: Job? = null
    private var statusFd: ParcelFileDescriptor? = null
    private var vncFd: ParcelFileDescriptor? = null
    private val logLines = ArrayDeque<String>(200)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

        val frame = FrameLayout(this)

        surfaceView = SurfaceView(this)
        frame.addView(surfaceView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // Send SetDesktopSize whenever the surface dimensions change (e.g. orientation / window resize)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                sendResizeDebounced(width, height)
            }
        })

        // Log overlay — hidden by default, toggled by the debug button
        logScroll = ScrollView(this).apply {
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
        }
        logText = TextView(this).apply {
            setTextColor(0xFF00FF00.toInt())
            textSize = 9f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(12, 8, 12, 8)
        }
        logScroll.addView(logText)
        val logParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, 400
        ).also { it.gravity = android.view.Gravity.BOTTOM }
        frame.addView(logScroll, logParams)

        statusText = TextView(this).apply {
            setTextColor(0xFFFFFF00.toInt())
            setBackgroundColor(0xDD000000.toInt())
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(16, 12, 16, 12)
            text = "Booting Alpine Linux..."
        }
        frame.addView(statusText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))

        // Bottom-right button cluster
        val dp = resources.displayMetrics.density
        val btnSize  = (36 * dp).toInt()
        val btnMargin = (8 * dp).toInt()
        val gap = (44 * dp).toInt()   // distance between the two buttons

        fun makeBtn(emoji: String) = android.widget.TextView(this).apply {
            text = emoji
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xCCFFFFFF.toInt())
            setBackgroundColor(0x88000000.toInt())
        }

        // ⚙  — log toggle (rightmost)
        val debugBtn = makeBtn("⚙")
        val debugParams = FrameLayout.LayoutParams(btnSize, btnSize).also {
            it.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            it.bottomMargin = btnMargin
            it.rightMargin = btnMargin
        }
        frame.addView(debugBtn, debugParams)
        debugBtn.setOnClickListener {
            logScroll.visibility = if (logScroll.visibility == View.GONE) View.VISIBLE else View.GONE
        }

        // 🖥  — VM settings (left of debug button)
        val settingsBtn = makeBtn("🖥")
        val settingsParams = FrameLayout.LayoutParams(btnSize, btnSize).also {
            it.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            it.bottomMargin = btnMargin
            it.rightMargin = btnMargin + gap
        }
        frame.addView(settingsBtn, settingsParams)
        settingsBtn.setOnClickListener { showVmSettingsDialog() }

        setContentView(frame)

        window.insetsController?.let {
            it.hide(android.view.WindowInsets.Type.systemBars())
            it.systemBarsBehavior =
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        vmManager = VmManager(this)

        if (!vmManager.isSupported()) {
            appendLog("ERROR: AVF not supported on this device")
            return
        }

        vmManager.start(
            onReady = { vm ->
                runOnUiThread { statusText.text = "VM running — connecting to desktop…" }
                startStatusStream(vm)
                startVncRetryLoop(vm)
            },
            onStopped = {
                runOnUiThread { statusText.text = "[VM stopped]" }
            },
            onError = { msg ->
                runOnUiThread { statusText.text = "VM Error: $msg" }
                appendLog("VM Error: $msg")
            }
        )
    }

    /** Debounce rapid resize events (e.g. window drag) — wait 300 ms of quiet before sending. */
    private fun sendResizeDebounced(width: Int, height: Int) {
        resizeJob?.cancel()
        resizeJob = CoroutineScope(Dispatchers.IO).launch {
            delay(300)
            val client = vncClient ?: return@launch
            if (client.running && width > 0 && height > 0) {
                Log.d(TAG, "SurfaceChanged → SetDesktopSize ${width}x${height}")
                client.sendSetDesktopSize(width, height)
            }
        }
    }

    private fun startStatusStream(vm: android.system.virtualmachine.VirtualMachine) {
        consoleJob = CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                try {
                    val fd = vm.connectVsock(STATUS_PORT)
                    statusFd = fd
                    val input = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader()
                    appendLog("[VM log stream connected]")
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isNotBlank()) appendLog(line)
                    }
                } catch (_: Exception) {}
                delay(3_000L)
            }
        }
    }

    private fun appendLog(text: String) {
        runOnUiThread {
            text.lines().filter { it.isNotBlank() }.forEach { line ->
                if (logLines.size >= 200) logLines.removeFirst()
                logLines.addLast(line.take(120))
            }
            logText.text = logLines.takeLast(60).joinToString("\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun startVncRetryLoop(vm: android.system.virtualmachine.VirtualMachine) {
        vncJob = CoroutineScope(Dispatchers.IO).launch {
            var attempt = 0
            while (true) {
                attempt++
                runOnUiThread {
                    statusText.text = "Connecting to desktop… attempt $attempt (vsock:5900)"
                }
                try {
                    val fd = vm.connectVsock(VSOCK_PORT)
                    vncFd = fd
                    val input = java.io.FileInputStream(fd.fileDescriptor)
                    val output = java.io.FileOutputStream(fd.fileDescriptor)
                    val client = VncClient(input, output, surfaceView.holder)
                    vncClient = client

                    runOnUiThread {
                        statusText.visibility = View.GONE
                        wireInput(client)
                    }

                    Log.d(TAG, "VNC connected on attempt $attempt")
                    client.connect {
                        // After handshake: push current surface size as the VNC desktop size
                        val w = surfaceView.width
                        val h = surfaceView.height
                        if (w > 0 && h > 0) {
                            Log.d(TAG, "Sending initial SetDesktopSize ${w}x${h}")
                            client.sendSetDesktopSize(w, h)
                        }
                    }
                    Log.d(TAG, "VNC disconnected")

                    runOnUiThread {
                        statusText.visibility = View.VISIBLE
                        statusText.text = "VNC disconnected — reconnecting…"
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "VNC attempt $attempt failed: ${e.message}")
                    runOnUiThread {
                        statusText.visibility = View.VISIBLE
                        val reason = when {
                            e.message?.contains("EOF") == true -> "wayvnc not ready yet"
                            e.message?.contains("Connection refused") == true -> "port not open"
                            e.message?.contains("Failed to connect") == true -> "VM starting…"
                            else -> e.message?.take(40) ?: "?"
                        }
                        statusText.text = "Attempt $attempt — $reason"
                    }
                }
                delay(RETRY_DELAY_MS)
            }
        }
    }

    private fun wireInput(client: VncClient) {
        val sx: () -> Float = { if (client.fbWidth > 0) client.fbWidth.toFloat() / surfaceView.width else 1f }
        val sy: () -> Float = { if (client.fbHeight > 0) client.fbHeight.toFloat() / surfaceView.height else 1f }

        // Touch + mouse button clicks
        surfaceView.setOnTouchListener { _, event ->
            val x = (event.x * sx()).toInt()
            val y = (event.y * sy()).toInt()
            val buttons = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> when {
                    event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> 4
                    event.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> 2
                    else -> 1
                }
                else -> 0
            }
            client.sendPointerEvent(x, y, buttons)
            true
        }

        // Mouse hover, scroll wheel, and generic pointer button events
        surfaceView.setOnGenericMotionListener { _, event ->
            if (event.source and InputDevice.SOURCE_CLASS_POINTER == 0) return@setOnGenericMotionListener false
            val x = (event.x * sx()).toInt()
            val y = (event.y * sy()).toInt()
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_EXIT -> {
                    client.sendPointerEvent(x, y, 0)
                    true
                }
                MotionEvent.ACTION_SCROLL -> {
                    val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    val btn = if (v > 0) 8 else 16  // VNC: button4=scroll-up, button5=scroll-down
                    client.sendPointerEvent(x, y, btn)
                    client.sendPointerEvent(x, y, 0)
                    true
                }
                MotionEvent.ACTION_BUTTON_PRESS -> {
                    val btn = when (event.actionButton) {
                        MotionEvent.BUTTON_PRIMARY -> 1
                        MotionEvent.BUTTON_SECONDARY -> 4
                        MotionEvent.BUTTON_TERTIARY -> 2
                        else -> 0
                    }
                    if (btn != 0) client.sendPointerEvent(x, y, btn)
                    true
                }
                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    client.sendPointerEvent(x, y, 0)
                    true
                }
                else -> false
            }
        }

        // Keyboard
        surfaceView.isFocusableInTouchMode = true
        surfaceView.requestFocus()
        surfaceView.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            val keySym = keycodeToKeySym(keyCode, event)
            if (keySym != 0) {
                client.sendKeyEvent(keySym, event.action == KeyEvent.ACTION_DOWN)
                true
            } else false
        }
    }

    private fun keycodeToKeySym(keyCode: Int, event: KeyEvent): Int {
        // Unmodified unicode char — let VNC server combine with tracked modifier state
        val uchar = event.getUnicodeChar(0)
        if (uchar in 0x20..0xFFFE) return uchar

        return when (keyCode) {
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER    -> 0xFF0D  // XK_Return
            KeyEvent.KEYCODE_DEL             -> 0xFF08  // XK_BackSpace
            KeyEvent.KEYCODE_FORWARD_DEL     -> 0xFFFF  // XK_Delete
            KeyEvent.KEYCODE_TAB             -> 0xFF09  // XK_Tab
            KeyEvent.KEYCODE_ESCAPE          -> 0xFF1B  // XK_Escape
            KeyEvent.KEYCODE_HOME            -> 0xFF50  // XK_Home
            KeyEvent.KEYCODE_MOVE_END        -> 0xFF57  // XK_End
            KeyEvent.KEYCODE_PAGE_UP         -> 0xFF55  // XK_Page_Up
            KeyEvent.KEYCODE_PAGE_DOWN       -> 0xFF56  // XK_Page_Down
            KeyEvent.KEYCODE_DPAD_LEFT       -> 0xFF51  // XK_Left
            KeyEvent.KEYCODE_DPAD_UP         -> 0xFF52  // XK_Up
            KeyEvent.KEYCODE_DPAD_RIGHT      -> 0xFF53  // XK_Right
            KeyEvent.KEYCODE_DPAD_DOWN       -> 0xFF54  // XK_Down
            KeyEvent.KEYCODE_INSERT          -> 0xFF63  // XK_Insert
            KeyEvent.KEYCODE_F1              -> 0xFFBE
            KeyEvent.KEYCODE_F2              -> 0xFFBF
            KeyEvent.KEYCODE_F3              -> 0xFFC0
            KeyEvent.KEYCODE_F4              -> 0xFFC1
            KeyEvent.KEYCODE_F5              -> 0xFFC2
            KeyEvent.KEYCODE_F6              -> 0xFFC3
            KeyEvent.KEYCODE_F7              -> 0xFFC4
            KeyEvent.KEYCODE_F8              -> 0xFFC5
            KeyEvent.KEYCODE_F9              -> 0xFFC6
            KeyEvent.KEYCODE_F10             -> 0xFFC7
            KeyEvent.KEYCODE_F11             -> 0xFFC8
            KeyEvent.KEYCODE_F12             -> 0xFFC9
            KeyEvent.KEYCODE_SHIFT_LEFT      -> 0xFFE1  // XK_Shift_L
            KeyEvent.KEYCODE_SHIFT_RIGHT     -> 0xFFE2  // XK_Shift_R
            KeyEvent.KEYCODE_CTRL_LEFT       -> 0xFFE3  // XK_Control_L
            KeyEvent.KEYCODE_CTRL_RIGHT      -> 0xFFE4  // XK_Control_R
            KeyEvent.KEYCODE_ALT_LEFT        -> 0xFFE9  // XK_Alt_L
            KeyEvent.KEYCODE_ALT_RIGHT       -> 0xFFEA  // XK_Alt_R
            KeyEvent.KEYCODE_META_LEFT       -> 0xFFEB  // XK_Super_L
            KeyEvent.KEYCODE_META_RIGHT      -> 0xFFEC  // XK_Super_R
            KeyEvent.KEYCODE_CAPS_LOCK       -> 0xFFE5  // XK_Caps_Lock
            KeyEvent.KEYCODE_NUM_LOCK        -> 0xFF7F  // XK_Num_Lock
            KeyEvent.KEYCODE_SCROLL_LOCK     -> 0xFF14  // XK_Scroll_Lock
            KeyEvent.KEYCODE_SYSRQ           -> 0xFF61  // XK_Print
            KeyEvent.KEYCODE_BREAK           -> 0xFF6B  // XK_Pause
            else -> 0
        }
    }

    // ── VM Settings dialog ────────────────────────────────────────────────────

    private fun showVmSettingsDialog() {
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()

        val scroll = ScrollView(this)
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        scroll.addView(root)

        // ── Memory ────────────────────────────────────────────────────────
        val currentMemMb = VmSettings.getMemoryMb(this)
        val memLabel = android.widget.TextView(this).apply {
            text = "Memory"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        root.addView(memLabel)

        val memNote = android.widget.TextView(this).apply {
            text = "Current: ${currentMemMb / 1024} GB  •  takes effect on next boot"
            textSize = 11f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        root.addView(memNote)

        val memRadioGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
        }
        var selectedMemMb = currentMemMb
        VmSettings.MEMORY_OPTIONS_MB.forEachIndexed { i, mb ->
            memRadioGroup.addView(android.widget.RadioButton(this).apply {
                text = VmSettings.MEMORY_LABELS[i]
                isChecked = mb == currentMemMb
                setOnCheckedChangeListener { _, checked -> if (checked) selectedMemMb = mb }
            })
        }
        root.addView(memRadioGroup)

        // ── Storage ───────────────────────────────────────────────────────
        val divider = android.view.View(this).apply {
            setBackgroundColor(0xFFDDDDDD.toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1
            ).also { it.topMargin = (16 * dp).toInt(); it.bottomMargin = (12 * dp).toInt() }
        }
        root.addView(divider)

        val currentGb = VmSettings.getStorageSizeGb(this)
        val storageLabel = android.widget.TextView(this).apply {
            text = "Storage"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        root.addView(storageLabel)

        val storageNote = android.widget.TextView(this).apply {
            text = "Current: ${"%.1f".format(currentGb)} GB  •  can only expand  •  resize2fs runs on next boot"
            textSize = 11f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        root.addView(storageNote)

        // +1 / +2 / +4 / +8 GB buttons in a row
        val addOptions = intArrayOf(1, 2, 4, 8)
        val storageRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        var selectedAddGb = 0
        val addBtns = addOptions.map { addGb ->
            android.widget.ToggleButton(this).apply {
                textOn = "+$addGb GB"; textOff = "+$addGb GB"; isChecked = false
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).also { it.marginEnd = (4 * dp).toInt() }
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        selectedAddGb = addGb
                        storageRow.children.forEach { v -> if (v !== this) (v as? android.widget.ToggleButton)?.isChecked = false }
                    } else if (selectedAddGb == addGb) selectedAddGb = 0
                }
            }.also { storageRow.addView(it) }
        }
        root.addView(storageRow)

        val newSizeLabel = android.widget.TextView(this).apply {
            text = ""
            textSize = 11f
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        root.addView(newSizeLabel)

        // Update label when selection changes
        storageRow.children.forEach { btn ->
            (btn as? android.widget.ToggleButton)?.setOnCheckedChangeListener { v, checked ->
                val gb = addOptions[storageRow.indexOfChild(v)]
                if (checked) {
                    selectedAddGb = gb
                    storageRow.children.forEach { other -> if (other !== v) (other as? android.widget.ToggleButton)?.isChecked = false }
                } else if (selectedAddGb == gb) selectedAddGb = 0
                val newTotal = currentGb + selectedAddGb
                newSizeLabel.text = if (selectedAddGb > 0) "→ New size: ${"%.1f".format(newTotal)} GB" else ""
            }
        }

        // ── Dialog ────────────────────────────────────────────────────────
        android.app.AlertDialog.Builder(this)
            .setTitle("VM Settings")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply & Reboot") { _, _ ->
                applyVmSettings(selectedMemMb, selectedAddGb, currentGb)
            }
            .show()
    }

    private val android.widget.LinearLayout.children: Sequence<android.view.View>
        get() = sequence { for (i in 0 until childCount) yield(getChildAt(i)) }

    private fun applyVmSettings(newMemMb: Long, addStorageGb: Int, currentGb: Float) {
        val memChanged = newMemMb != VmSettings.getMemoryMb(this)
        val storageChanged = addStorageGb > 0

        if (!memChanged && !storageChanged) {
            android.widget.Toast.makeText(this, "No changes", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        // Save memory preference
        if (memChanged) VmSettings.setMemoryMb(this, newMemMb)

        // Stop everything first
        vncJob?.cancel(); vncClient?.stop(); vncFd?.close(); vncFd = null; vncClient = null
        vmManager.stop()

        runOnUiThread {
            statusText.visibility = View.VISIBLE
            statusText.text = "Applying settings…"
        }

        CoroutineScope(Dispatchers.IO).launch {
            // Expand storage on disk
            if (storageChanged) {
                val newGb = (currentGb + addStorageGb).toInt().coerceAtLeast(addStorageGb + currentGb.toInt())
                val ok = VmSettings.expandStorage(this@DesktopActivity, (currentGb + addStorageGb).toInt() + 1)
                runOnUiThread {
                    statusText.text = if (ok) "Storage expanded — rebooting VM…"
                                     else "Storage expansion failed — rebooting VM anyway…"
                }
                delay(1000)
            }

            // Restart VM
            runOnUiThread {
                statusText.text = "Rebooting VM…"
                vmManager.start(
                    onReady = { vm ->
                        runOnUiThread { statusText.text = "VM running — connecting to desktop…" }
                        startStatusStream(vm)
                        startVncRetryLoop(vm)
                    },
                    onStopped = { runOnUiThread { statusText.text = "[VM stopped]" } },
                    onError   = { msg -> runOnUiThread { statusText.text = "VM Error: $msg" } }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        vncJob?.cancel()
        consoleJob?.cancel()
        resizeJob?.cancel()
        vncClient?.stop()
        vncFd?.close()
        statusFd?.close()
        if (::vmManager.isInitialized) vmManager.stop()
    }
}
