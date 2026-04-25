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
