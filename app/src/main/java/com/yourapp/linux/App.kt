package com.yourapp.linux

import android.app.Application
import org.lsposed.hiddenapibypass.HiddenApiBypass

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/system/virtualmachine/",
            "Landroid/os/ServiceManager;",
            "Landroid/system/virtualizationservice_internal/",
            "Landroid/crosvm/"
        )
    }
}
