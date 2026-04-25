package com.yourapp.linux

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SetupActivity : AppCompatActivity() {

    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // User returned from Settings — check again and proceed regardless
        startInstall()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)

        if (needsStoragePermission()) {
            requestStoragePermission()
        } else {
            startInstall()
        }
    }

    private fun needsStoragePermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager()

    private fun requestStoragePermission() {
        AlertDialog.Builder(this)
            .setTitle("Storage Permission Required")
            .setMessage(
                "This app needs access to storage to enable GPU acceleration " +
                "for the Linux VM.\n\nGrant \"All files access\" on the next screen."
            )
            .setPositiveButton("Open Settings") { _, _ ->
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                storagePermissionLauncher.launch(intent)
            }
            .setNegativeButton("Skip") { _, _ ->
                // GPU acceleration won't work, but the rest will
                startInstall()
            }
            .setCancelable(false)
            .show()
    }

    private fun startInstall() {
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
