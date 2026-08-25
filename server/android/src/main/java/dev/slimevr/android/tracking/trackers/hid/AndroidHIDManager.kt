package dev.slimevr.android.tracking.trackers.hid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import dev.slimevr.VRServer
import dev.slimevr.config.config
import dev.slimevr.tracking.trackers.Device
import dev.slimevr.tracking.trackers.hid.HIDCommon
import dev.slimevr.tracking.trackers.hid.HIDCommon.Companion.PACKET_SIZE
import dev.slimevr.tracking.trackers.smol.SmolReceiverHub
import io.eiren.util.logging.LogManager

const val ACTION_USB_PERMISSION = "dev.slimevr.USB_PERMISSION"

/** Handles Android USB Host HID dongles through the shared receiver hub. */
class AndroidHIDManager(
	name: String,
	private val receiverHub: SmolReceiverHub,
	private val context: Context,
) : Thread(name) {
	private val sourceByHID: MutableMap<UsbDevice, String> = HashMap()
	private val connByHID: MutableMap<UsbDevice, AndroidHIDDevice> = HashMap()
	private val lastDataByHID: MutableMap<UsbDevice, Int> = HashMap()
	private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

	val usbReceiver: BroadcastReceiver = object : BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent) {
			when (intent.action) {
				UsbManager.ACTION_USB_DEVICE_ATTACHED ->
					(intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as UsbDevice?)?.let {
						checkConfigureDevice(it, requestPermission = true)
					}

				UsbManager.ACTION_USB_DEVICE_DETACHED ->
					(intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as UsbDevice?)?.let { removeDevice(it) }

				ACTION_USB_PERMISSION -> deviceEnumerate(false)
			}
		}
	}

	private fun sourceId(device: UsbDevice): String = "hid:android:${device.serialNumber ?: device.deviceName}"

	private fun proceedWithDeviceConfiguration(device: UsbDevice) {
		LogManager.info("[TrackerServer] USB permission granted for ${device.deviceName}")
		synchronized(sourceByHID) {
			connByHID.remove(device)?.close()
			connByHID[device] = AndroidHIDDevice(device, usbManager)
			val source = sourceId(device)
			sourceByHID[device] = source
			lastDataByHID[device] = 0
			receiverHub.sourceConnected(source)
		}
	}

	fun checkConfigureDevice(device: UsbDevice, requestPermission: Boolean = false) {
		if (!HIDCommon.matchesAny(device.vendorId, device.productId)) return
		if (usbManager.hasPermission(device)) {
			proceedWithDeviceConfiguration(device)
		} else if (requestPermission) {
			val permissionIntent = PendingIntent.getBroadcast(
				context,
				0,
				Intent(ACTION_USB_PERMISSION).apply { setPackage(context.packageName) },
				PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)
			usbManager.requestPermission(device, permissionIntent)
		}
	}

	private fun removeDevice(device: UsbDevice) {
		synchronized(sourceByHID) {
			sourceByHID.remove(device)?.let(receiverHub::sourceDisconnected)
			lastDataByHID.remove(device)
			val oldConnection = connByHID.remove(device)
			val serial = oldConnection?.serialNumber ?: "Unknown"
			oldConnection?.close()
			LogManager.info("[TrackerServer] HID device removed: $serial")
		}
	}

	private fun dataRead() {
		synchronized(sourceByHID) {
			var anyData = false
			for ((device, source) in sourceByHID) {
				val data = ByteArray(64)
				val connection = connByHID[device] ?: continue
				val count = connection.deviceConnection.bulkTransfer(connection.endpointIn, data, data.size, 0)
				if (count > 0) {
					if (count % PACKET_SIZE != 0) {
						LogManager.info("[TrackerServer] Malformed HID packet, ignoring")
						continue
					}
					anyData = true
					lastDataByHID[device] = 0
					receiverHub.ingest(source, data.copyOf(count))
				} else {
					lastDataByHID[device] = lastDataByHID.getOrDefault(device, 0) + 1
				}
			}
			when {
				sourceByHID.isEmpty() -> sleep(10)
				!anyData -> sleep(1)
			}
		}
	}

	private fun deviceEnumerate(requestPermission: Boolean = false) {
		val trackersOverHID = VRServer.instance.configManager.vrConfig.hidConfig.trackersOverHID
		val devices = usbManager.deviceList.values.filter {
			HIDCommon.matchesReceiver(it.vendorId, it.productId) ||
				(trackersOverHID && HIDCommon.matchesTracker(it.vendorId, it.productId))
		}.toMutableList()
		synchronized(sourceByHID) {
			val removed = sourceByHID.keys.toMutableList().apply { removeAll(devices) }
			for (device in removed) removeDevice(device)
			devices.removeAll(sourceByHID.keys)
			for (device in devices) checkConfigureDevice(device, requestPermission)
		}
	}

	override fun run() {
		val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
			addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
			addAction(ACTION_USB_PERMISSION)
		}
		ContextCompat.registerReceiver(context, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
		deviceEnumerate(true)
		while (!isInterrupted) {
			try {
				dataRead()
			} catch (_: InterruptedException) {
				interrupt()
			}
		}
	}

	fun getDevices(): List<Device> = receiverHub.getDevices()
}
