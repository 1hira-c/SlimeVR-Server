package dev.slimevr.desktop.tracking.trackers.hid

import dev.slimevr.VRServer
import dev.slimevr.config.config
import dev.slimevr.tracking.trackers.Device
import dev.slimevr.tracking.trackers.hid.HIDCommon
import dev.slimevr.tracking.trackers.hid.HIDCommon.Companion.PACKET_SIZE
import dev.slimevr.tracking.trackers.smol.SmolReceiverHub
import io.eiren.util.logging.LogManager
import org.hid4java.HidDevice
import org.hid4java.HidException
import org.hid4java.HidManager
import org.hid4java.HidServices
import org.hid4java.HidServicesListener
import org.hid4java.HidServicesSpecification
import org.hid4java.event.HidServicesEvent
import org.hid4java.jna.HidApi
import org.hid4java.jna.HidDeviceInfoStructure

/** Handles desktop USB HID dongles and forwards reports to the shared receiver hub. */
class DesktopHIDManager(name: String, private val receiverHub: SmolReceiverHub) :
	Thread(name),
	HidServicesListener {
	private val devicesByHID: MutableMap<HidDevice, String> = HashMap()
	private val lastDataByHID: MutableMap<HidDevice, Int> = HashMap()
	private val hidServicesSpecification = HidServicesSpecification()
	private var hidServices: HidServices? = null

	init {
		hidServicesSpecification.setAutoStart(false)
		try {
			hidServices = HidManager.getHidServices(hidServicesSpecification)
			hidServices?.addHidServicesListener(this)
			Thread({ dataReadLoop() }, "hid4java data reader").apply { isDaemon = true }.start()
			Thread({ deviceEnumerateLoop() }, "hid4java device enumerator").apply { isDaemon = true }.start()
		} catch (e: HidException) {
			LogManager.severe("Error initializing HID services: ${e.message}", e)
		}
	}

	private fun sourceId(hidDevice: HidDevice): String = "hid:desktop:${hidDevice.serialNumber ?: "unknown-${System.identityHashCode(hidDevice)}"}"

	private fun checkConfigureDevice(hidDevice: HidDevice) {
		if (!HIDCommon.matchesAny(hidDevice.vendorId, hidDevice.productId)) return
		val serial = hidDevice.serialNumber ?: "Unknown HID Device"
		if (hidDevice.isClosed && !hidDevice.open()) {
			LogManager.warning("[TrackerServer] Unable to open device: $serial")
			return
		}
		val source = sourceId(hidDevice)
		devicesByHID[hidDevice] = source
		lastDataByHID[hidDevice] = 0
		receiverHub.sourceConnected(source)
		LogManager.info("[TrackerServer] Compatible HID device detected: $serial")
	}

	private fun removeDevice(hidDevice: HidDevice) {
		val source = devicesByHID.remove(hidDevice) ?: return
		lastDataByHID.remove(hidDevice)
		receiverHub.sourceDisconnected(source)
		LogManager.info("[TrackerServer] HID device removed: ${hidDevice.serialNumber}")
	}

	private fun dataReadLoop() {
		while (!Thread.currentThread().isInterrupted) {
			try {
				dataRead()
			} catch (e: Exception) {
				LogManager.severe("[TrackerServer] HID data read failed: ${e.message}", e)
			}
		}
	}

	private fun deviceEnumerateLoop() {
		try {
			sleep(100)
			while (!Thread.currentThread().isInterrupted) {
				sleep(1000)
				try {
					deviceEnumerate()
				} catch (e: Exception) {
					LogManager.severe("[TrackerServer] HID device enumerate failed: ${e.message}", e)
				}
			}
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	private fun dataRead() {
		synchronized(devicesByHID) {
			var anyData = false
			for ((hidDevice, source) in devicesByHID) {
				val data = try {
					hidDevice.readAll(0)
				} catch (_: NegativeArraySizeException) {
					continue
				} catch (_: IllegalStateException) {
					continue
				}
				if (data.isNotEmpty()) {
					if (data.size % PACKET_SIZE != 0) {
						LogManager.info("[TrackerServer] Malformed HID packet, ignoring")
						continue
					}
					anyData = true
					lastDataByHID[hidDevice] = 0
					receiverHub.ingest(source, data)
				} else {
					lastDataByHID[hidDevice] = lastDataByHID.getOrDefault(hidDevice, 0) + 1
				}
			}
			when {
				devicesByHID.isEmpty() -> sleep(10)
				!anyData -> sleep(1)
			}
		}
	}

	private fun deviceEnumerate() {
		val trackersOverHID = VRServer.instance.configManager.vrConfig.hidConfig.trackersOverHID
		val enumerated: MutableList<HidDevice> = mutableListOf()
		for (rule in HIDCommon.allProductRules()) {
			var root: HidDeviceInfoStructure? = null
			try {
				root = HidApi.enumerateDevices(rule.vendorId, if (rule.productMask == 0xFFFF) rule.productId else 0)
			} catch (e: Throwable) {
				LogManager.severe(
					"[TrackerServer] Couldn't enumerate HID devices using rule ${String.format("%04x:%04x", rule.vendorId, rule.productId)} & ${String.format("0x%04X", rule.productMask)}",
					e,
				)
			}
			if (root != null) {
				var info: HidDeviceInfoStructure? = root
				do {
					val device = HidDevice(info, null, hidServicesSpecification)
					if (HIDCommon.matchesReceiver(device.vendorId, device.productId) ||
						(trackersOverHID && HIDCommon.matchesTracker(device.vendorId, device.productId))
					) {
						enumerated.add(device)
					}
					info = info?.next()
				} while (info != null)
				HidApi.freeEnumeration(root)
			}
		}
		synchronized(devicesByHID) {
			val removed = devicesByHID.keys.toMutableList().apply { removeAll(enumerated) }
			for (device in removed) removeDevice(device)
			for (device in devicesByHID.keys) {
				val idleLoops = lastDataByHID.getOrDefault(device, 0)
				if (idleLoops > 100) {
					if (idleLoops < 10000) {
						LogManager.info("[TrackerServer] Reopening device ${device.serialNumber} after no data received")
						lastDataByHID[device] = 10000
					} else if (idleLoops < 20000) {
						LogManager.info("[TrackerServer] Repeatedly reopening device ${device.serialNumber}")
						lastDataByHID[device] = 20000
					}
					device.open()
				}
			}
			enumerated.removeAll(devicesByHID.keys)
			for (device in enumerated) checkConfigureDevice(device)
		}
	}

	override fun run() = Unit
	fun getDevices(): List<Device> = receiverHub.getDevices()
	override fun hidDeviceAttached(event: HidServicesEvent) = Unit
	override fun hidDeviceDetached(event: HidServicesEvent) = Unit
	override fun hidFailure(event: HidServicesEvent) = Unit
	override fun hidDataReceived(event: HidServicesEvent?) = Unit
}
