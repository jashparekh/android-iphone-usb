package iphoneusb.sample

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import iphoneusb.Iphone
import iphoneusb.PairingStep
import iphoneusb.TrustedSession
import java.io.IOException
import kotlin.concurrent.thread

/** Reads a few values from a plugged-in iPhone. It changes nothing on the iPhone except that the iPhone trusts it. */
class MainActivity : Activity() {
    private val usbManager by lazy { getSystemService(USB_SERVICE) as UsbManager }
    private lateinit var button: Button
    private lateinit var output: TextView

    private val permissionAnswer = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) start() else show("USB access was not allowed")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        button = Button(this).apply {
            text = "Read iPhone"
            setOnClickListener { start() }
        }
        output = TextView(this).apply { text = "Plug in an unlocked iPhone, then tap Read iPhone." }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(button)
            addView(output)
        }
        setContentView(ScrollView(this).apply { addView(column) })
        val filter = IntentFilter(ACTION_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(permissionAnswer, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permissionAnswer, filter)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(permissionAnswer)
        super.onDestroy()
    }

    /** Reads the iPhone, asking for USB permission first when needed. */
    private fun start() {
        val device = Iphone.devices(usbManager).firstOrNull() ?: return show("No iPhone on USB")
        if (!usbManager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val answer = Intent(ACTION_PERMISSION).setPackage(packageName)
            usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 0, answer, flags))
            return
        }
        button.isEnabled = false
        output.text = ""
        thread {
            try {
                read(device)
                Log.i(TAG, "Finished")
            } catch (error: IOException) {
                Log.w(TAG, "Stopped", error)
                runOnUiThread { show("Stopped: ${error.message}") }
            }
            runOnUiThread { button.isEnabled = true }
        }
    }

    private fun read(device: UsbDevice) {
        Iphone.open(usbManager, device) { Log.i(TAG, it) }.use { iphone ->
            iphone.trusted(KeystorePairRecordStore(this), onWaiting = ::onWaiting) { session ->
                VALUES.forEach { (key, domain) -> report(key, session.value(key, domain)) }
                battery(session)
            }
        }
    }

    private fun battery(session: TrustedSession) {
        val battery = session.registryEntry("AppleSmartBattery")
        report("CycleCount", battery["CycleCount"])
        report("DesignCapacity", (battery["BatteryData"] as? Map<*, *>)?.get("DesignCapacity"))
    }

    private fun onWaiting(step: PairingStep) {
        Log.i(TAG, "Waiting: $step")
        val text = when (step) {
            PairingStep.TapTrust -> "Tap Trust on the iPhone"
            PairingStep.Unlock -> "Unlock the iPhone"
        }
        runOnUiThread { show(text) }
    }

    /** Shows the value on screen. The system log only says whether there was one. */
    private fun report(name: String, value: Any?) {
        Log.i(TAG, "$name: ${if (value == null) "no value" else "read"}")
        runOnUiThread { show("$name: ${value ?: "no value"}") }
    }

    private fun show(line: String) = output.append("\n$line")

    private companion object {
        const val TAG = "IphoneUsb"
        const val ACTION_PERMISSION = "iphoneusb.sample.USB_PERMISSION"
        val VALUES = listOf(
            "ProductType" to null,
            "ProductVersion" to null,
            "SerialNumber" to null,
            "TotalDiskCapacity" to "com.apple.disk_usage",
            "BatteryCurrentCapacity" to "com.apple.mobile.battery",
        )
    }
}
