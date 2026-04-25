package com.yourapp.linux

import android.content.Context
import android.os.IBinder
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.system.virtualmachine.VirtualMachineException
import android.system.virtualmachine.VirtualMachineManager
import android.util.Log
import java.util.concurrent.Executors

class VmManager(private val context: Context) {

    private var vm: VirtualMachine? = null

    fun isSupported(): Boolean =
        context.packageManager.hasSystemFeature("android.software.virtualization_framework")

    companion object { private const val TAG = "VmManager" }

    fun start(
        onReady: (VirtualMachine) -> Unit,
        onStopped: () -> Unit,
        onError: (String) -> Unit
    ) {
        val vmm = context.getSystemService(VirtualMachineManager::class.java)
            ?: return onError("AVF not available on this device")

        val filesDir = context.filesDir.absolutePath

        val metrics = context.resources.displayMetrics
        val dpi = metrics.densityDpi

        // Match external monitor resolution; sway config uses same 1920x1080
        val w = if (metrics.widthPixels >= 1280) metrics.widthPixels else 1920
        val h = if (metrics.heightPixels >= 720) metrics.heightPixels else 1080
        val displayConfig = VirtualMachineCustomImageConfig.DisplayConfig.Builder()
            .setWidth(w)
            .setHeight(h)
            .setRefreshRate(60)
            .setHorizontalDpi(dpi)
            .setVerticalDpi(dpi)
            .build()

        val rootDisk = buildRootDiskViaReflection(filesDir)
            ?: return onError("Failed to build root disk config via reflection")

        val customImageConfig = VirtualMachineCustomImageConfig.Builder()
            .setName("linux-desktop")
            .setKernelPath("$filesDir/vmlinuz")
            .setInitrdPath("$filesDir/initrd.img")
            .addParam("root=/dev/vda")
            .addParam("rw")
            .addParam("rootfstype=ext4")
            .addParam("arm64.nompam")
            .addParam("8250.nr_uarts=4")
            .addParam("console=ttyS0")
            .addParam("loglevel=7")
            .addDisk(rootDisk)
            .setDisplayConfig(displayConfig)
            .useTouch(true)
            .useKeyboard(true)
            .useMouse(false)
            .useNetwork(true)
            .build()

        val config = VirtualMachineConfig.Builder(context)
            .setProtectedVm(false)
            .setMemoryBytes(VmSettings.getMemoryMb(context) * 1024L * 1024L)
            .setCpuTopology(VirtualMachineConfig.CPU_TOPOLOGY_MATCH_HOST)
            .setCustomImageConfig(customImageConfig)
            .build()

        try {
            try {
                val existing = vmm.get("linux-desktop")
                if (existing != null) {
                    val deleteMethod = vmm.javaClass.getDeclaredMethod("delete", String::class.java)
                    deleteMethod.isAccessible = true
                    deleteMethod.invoke(vmm, "linux-desktop")
                    Log.d(TAG, "Deleted existing VM to pick up new config")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not delete existing VM: ${e.message}")
            }

            vm = try {
                vmm.create("linux-desktop", config)
            } catch (e: VirtualMachineException) {
                Log.e(TAG, "create failed: ${e.message}")
                return onError(e.message ?: "Failed to create VM")
            }

            vm!!.setCallback(
                Executors.newSingleThreadExecutor(),
                object : VirtualMachineCallback {
                    override fun onPayloadReady(vm: VirtualMachine) {
                        Log.d(TAG, "onPayloadReady fired")
                        onReady(vm)
                    }
                    override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {
                        Log.d(TAG, "onPayloadFinished exitCode=$exitCode")
                        onStopped()
                    }
                    override fun onError(vm: VirtualMachine, errorCode: Int, msg: String) {
                        Log.e(TAG, "onError errorCode=$errorCode msg=$msg")
                        onError("VM error $errorCode: $msg")
                    }
                    override fun onStopped(vm: VirtualMachine, reason: Int) {
                        Log.d(TAG, "onStopped reason=$reason")
                        onStopped()
                    }
                }
            )
            Log.d(TAG, "Calling vm.run()")
            vm!!.run()
            // For custom Linux (non-Microdroid) onPayloadReady never fires.
            // Start VNC/status connections immediately after run() returns.
            Log.d(TAG, "vm.run() returned — signalling onReady")
            onReady(vm!!)
        } catch (e: VirtualMachineException) {
            Log.e(TAG, "VirtualMachineException: ${e.message}", e)
            onError(e.message ?: "Failed to start VM")
        } catch (e: Exception) {
            Log.e(TAG, "Exception in start(): ${e.message}", e)
            onError(e.stackTraceToString())
        }
    }

    /**
     * Alpine root_part is a raw ext4 image (no GPT partition table).
     * Use the raw-disk Disk constructor: Disk(writable=true, imageFilePath="...root_part")
     * This maps to /dev/vda in crosvm — kernel param must be root=/dev/vda.
     */
    private fun buildRootDiskViaReflection(filesDir: String): VirtualMachineCustomImageConfig.Disk? {
        return try {
            val diskClass = Class.forName("android.system.virtualmachine.VirtualMachineCustomImageConfig\$Disk")
            val diskCtor = diskClass.getDeclaredConstructor(Boolean::class.java, String::class.java)
            diskCtor.isAccessible = true
            // writable=true, imageFilePath=root_part (raw ext4, no partition table)
            diskCtor.newInstance(true, "$filesDir/root_part") as VirtualMachineCustomImageConfig.Disk
        } catch (e: Exception) {
            Log.e(TAG, "buildRootDiskViaReflection failed: ${e.message}", e)
            null
        }
    }

    fun stop() {
        vm?.close()
        vm = null
    }

    fun getVm(): VirtualMachine? = vm

    fun getVsiBinder(): IBinder? {
        val vmObj = vm ?: return null
        return try {
            val vsField = vmObj.javaClass.getDeclaredField("mVirtualizationService")
            vsField.isAccessible = true
            val vs = vsField.get(vmObj) ?: return null
            val binderMethod = vs.javaClass.getDeclaredMethod("getBinder")
            binderMethod.isAccessible = true
            val binder = binderMethod.invoke(vs)
            val asBinderMethod = binder?.javaClass?.getMethod("asBinder")
            asBinderMethod?.invoke(binder) as? IBinder
        } catch (e: Exception) {
            Log.e(TAG, "getVsiBinder reflection failed: ${e.message}", e)
            null
        }
    }
}
