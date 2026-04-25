package com.yourapp.linux

import android.system.virtualmachine.VirtualMachine
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView

// Placeholder — native setDisplaySurface() does not exist in this AVF version.
// Display is handled via VNC over vsock once wayvnc is installed inside the VM.
class DisplaySurface(private val surfaceView: SurfaceView) : SurfaceHolder.Callback {

    companion object { private const val TAG = "DisplaySurface" }

    fun attachVm(vm: VirtualMachine) {
        Log.d(TAG, "attachVm — native display API not available in this AVF build")
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}
    override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) {}
}
