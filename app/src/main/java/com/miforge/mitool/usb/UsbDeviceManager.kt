package com.miforge.mitool.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.miforge.mitool.data.model.ConnectedDevice
import com.miforge.mitool.data.model.ConnectionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Manages USB OTG Host discovery, permissions, and Fastboot / Mi-Assistant sessions.
 */
class UsbDeviceManager(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.miforge.mitool.USB_PERMISSION"
        private val SUPPORTED_VIDS = setOf(0x18D1, 0x2717, 0x05C6, 0x0E8D)
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _deviceState = MutableStateFlow(ConnectedDevice())
    val deviceState: StateFlow<ConnectedDevice> = _deviceState.asStateFlow()

    private var activeConnection: UsbDeviceConnection? = null
    private var activeInterface: UsbInterface? = null
    private var activeFastboot: FastbootProtocol? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = getParcelableDevice(intent)
                    if (granted && device != null) {
                        inspectDevice(device)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    closeConnection()
                    _deviceState.value = ConnectedDevice()
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(usbReceiver, filter)
        }
        scanDevices()
    }

    fun unregister() {
        runCatching { context.unregisterReceiver(usbReceiver) }
        closeConnection()
    }

    fun scanDevices() {
        val devices = usbManager.deviceList.values
        val target = devices.firstOrNull { isTargetXiaomiOrFastboot(it) }
        if (target == null) {
            closeConnection()
            _deviceState.value = ConnectedDevice()
            return
        }

        if (!usbManager.hasPermission(target)) {
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.PERMISSION_REQUIRED,
                usbDeviceName = target.productName ?: target.deviceName,
                vendorId = target.vendorId,
                productId = target.productId
            )
            requestPermission(target)
        } else {
            inspectDevice(target)
        }
    }

    private fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val permissionIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            flags
        )
        usbManager.requestPermission(device, permissionIntent)
    }

    private fun isTargetXiaomiOrFastboot(device: UsbDevice): Boolean {
        if (device.vendorId in SUPPORTED_VIDS) return true
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == 0xFF && intf.interfaceSubclass == 0x42) {
                return true
            }
        }
        return false
    }

    private fun inspectDevice(device: UsbDevice) {
        closeConnection()
        val fastbootIntf = findInterface(device, protocol = 0x03)
        val adbIntf = findInterface(device, protocol = 0x01)

        val chosenIntf = fastbootIntf ?: adbIntf
        if (chosenIntf == null) {
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.DISCONNECTED,
                usbDeviceName = device.productName ?: "Unknown USB Device"
            )
            return
        }

        val conn = usbManager.openDevice(device) ?: return
        if (!conn.claimInterface(chosenIntf, true)) {
            conn.close()
            return
        }

        activeConnection = conn
        activeInterface = chosenIntf

        if (fastbootIntf != null) {
            val (inEp, outEp) = findBulkEndpoints(fastbootIntf)
            if (inEp != null && outEp != null) {
                val fb = FastbootProtocol(conn, inEp, outEp)
                activeFastboot = fb
                val product = fb.getVar("product").ifBlank { device.productName ?: "Xiaomi" }
                val serial = fb.getVar("serialno").ifBlank { device.serialNumber ?: "—" }
                val unlockedStr = fb.getVar("unlocked")
                val anti = fb.getVar("anti").ifBlank { "1" }
                val token = fb.getVar("token")

                _deviceState.value = ConnectedDevice(
                    mode = ConnectionMode.FASTBOOT,
                    usbDeviceName = device.productName ?: "Xiaomi Fastboot",
                    vendorId = device.vendorId,
                    productId = device.productId,
                    codename = product,
                    serialNumber = serial,
                    bootloaderUnlocked = unlockedStr.equals("yes", ignoreCase = true),
                    antiRollbackVersion = anti,
                    tokenAvailable = token.isNotBlank(),
                    rawToken = token
                )
            }
        } else {
            _deviceState.value = ConnectedDevice(
                mode = ConnectionMode.MI_ASSISTANT,
                usbDeviceName = device.productName ?: "Xiaomi Mi-Assistant",
                vendorId = device.vendorId,
                productId = device.productId,
                codename = device.productName ?: "Xiaomi Recovery",
                serialNumber = device.serialNumber ?: "—"
            )
        }
    }

    suspend fun rebootDevice(target: String = ""): Result<String> = withContext(Dispatchers.IO) {
        val fb = activeFastboot ?: return@withContext Result.failure(
            IllegalStateException("No Fastboot device connected over USB OTG")
        )
        val resp = fb.reboot(target)
        if (resp.isSuccess) Result.success("Reboot command accepted")
        else Result.failure(RuntimeException(resp.payload))
    }

    suspend fun fetchUnlockToken(): Result<String> = withContext(Dispatchers.IO) {
        val fb = activeFastboot ?: return@withContext Result.failure(
            IllegalStateException("Connect your Xiaomi phone in Fastboot mode first")
        )
        val token = fb.getVar("token")
        if (token.isNotBlank()) {
            _deviceState.value = _deviceState.value.copy(tokenAvailable = true, rawToken = token)
            Result.success(token)
        } else {
            Result.failure(RuntimeException("Device did not return a bootloader token"))
        }
    }

    fun getFastbootProtocol(): FastbootProtocol? = activeFastboot

    private fun findInterface(device: UsbDevice, protocol: Int): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == 0xFF &&
                intf.interfaceSubclass == 0x42 &&
                intf.interfaceProtocol == protocol
            ) {
                return intf
            }
        }
        return null
    }

    private fun findBulkEndpoints(intf: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                else outEp = ep
            }
        }
        return inEp to outEp
    }

    private fun closeConnection() {
        activeFastboot = null
        activeInterface?.let { intf -> runCatching { activeConnection?.releaseInterface(intf) } }
        runCatching { activeConnection?.close() }
        activeInterface = null
        activeConnection = null
    }

    private fun getParcelableDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}
