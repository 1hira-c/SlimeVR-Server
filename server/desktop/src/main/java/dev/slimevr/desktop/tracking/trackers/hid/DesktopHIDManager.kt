package dev.slimevr.desktop.tracking.trackers.hid

import dev.slimevr.VRServer
import dev.slimevr.config.config
import dev.slimevr.tracking.trackers.Device
import dev.slimevr.tracking.trackers.Tracker
import dev.slimevr.tracking.trackers.TrackerStatus
import dev.slimevr.tracking.trackers.hid.HIDCommon
import dev.slimevr.tracking.trackers.hid.HIDCommon.Companion.PACKET_SIZE
import dev.slimevr.tracking.trackers.hid.HIDDevice
import dev.slimevr.tracking.trackers.hid.HIDReportDecoder
import dev.slimevr.tracking.trackers.hid.HIDSequenceDecision
import dev.slimevr.tracking.trackers.hid.HIDSequenceDeduplicator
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
import java.nio.ByteBuffer
import java.util.function.Consumer

/**
 * Handles desktop USB HID dongles and receives tracker data from them.
 */
class DesktopHIDManager(name: String, private val trackersConsumer: Consumer<Tracker>) :
	Thread(name),
	HidServicesListener {
	private val devices: MutableList<HIDDevice> = mutableListOf()
	private val devicesBySerial: MutableMap<String, MutableList<Int>> = HashMap()
	private val devicesByHID: MutableMap<HidDevice, MutableList<Int>> = HashMap()
	private val localDevicesBySerial: MutableMap<String, MutableMap<Int, Int>> = HashMap()
	private val localDevicesByHID: MutableMap<HidDevice, MutableMap<Int, Int>> = HashMap()
	private val devicesByAddress: MutableMap<Long, Int> = HashMap()
	private val receiverSourcesByDevice: MutableMap<Int, MutableSet<HidDevice>> = HashMap()
	private val lastDataByHID: MutableMap<HidDevice, Int> = HashMap()
	private val sequenceDeduplicator = HIDSequenceDeduplicator()
	private val receiverSequenceDeduplicators: MutableMap<String, HIDSequenceDeduplicator> = HashMap()
	private val metricsByReceiver: MutableMap<String, ReceiverMetrics> = HashMap()
	private var lastMetricsLogMs = 0L
	private val hidServicesSpecification = HidServicesSpecification()
	private var hidServices: HidServices? = null

	private data class ReceiverMetrics(
		var received: Long = 0,
		var accepted: Long = 0,
		var duplicates: Long = 0,
		var stale: Long = 0,
		var crcErrors: Long = 0,
		var sequenceMissing: Long = 0,
	)

	init {
		hidServicesSpecification.setAutoStart(false)
		try {
			hidServices = HidManager.getHidServices(hidServicesSpecification)
			hidServices?.addHidServicesListener(this)
			val dataReadThread = Thread(dataReadRunnable)
			dataReadThread.isDaemon = true
			dataReadThread.name = "hid4java data reader"
			dataReadThread.start()
			// We use hid4java but actually do not start the service ever, because it will just enumerate everything and cause problems
			// Do enumeration ourself
			val deviceEnumerateThread = Thread(deviceEnumerateRunnable)
			deviceEnumerateThread.isDaemon = true
			deviceEnumerateThread.name = "hid4java device enumerator"
			deviceEnumerateThread.start()
		} catch (e: HidException) {
			LogManager.severe("Error initializing HID services: ${e.message}", e)
		}
	}

	private fun onHidDeviceReattached(hidDevice: HidDevice, deviceList: MutableList<Int>, serial: String) {
		this.devicesByHID[hidDevice] = deviceList
		this.localDevicesByHID[hidDevice] = this.localDevicesBySerial.getOrPut(serial) { HashMap() }
		this.lastDataByHID[hidDevice] = 0
		synchronized(this.devices) {
			for (id in deviceList) {
			receiverSourcesByDevice.getOrPut(id) { mutableSetOf() }.add(hidDevice)
				val device = this.devices[id]
				for (value in device.trackers.values) {
					if (value.status == TrackerStatus.DISCONNECTED) {
						value.status = TrackerStatus.OK
					}
					value.heartbeat()
				}
			}
		}
		LogManager.info("[TrackerServer] Linked HID device reattached: $serial")
	}

	private fun checkConfigureDevice(hidDevice: HidDevice) {
		if (HIDCommon.matchesAny(hidDevice.vendorId, hidDevice.productId)) {
			val serial = hidDevice.serialNumber ?: "Unknown HID Device"
			if (hidDevice.isClosed) {
				if (!hidDevice.open()) {
					LogManager.warning("[TrackerServer] Unable to open device: $serial")
					return
				}
			}
			// TODO: Configure the device here
			// val product = hidDevice.product
			// val manufacturer = hidDevice.manufacturer
			this.devicesBySerial[serial]?.let {
				onHidDeviceReattached(hidDevice, it, serial)
				return
			}

			// TODO: Need to check that the hidDevice is the same or different?
			// TODO: Get firmware and manufacturer from the device?
			val list: MutableList<Int> = mutableListOf()
			this.devicesBySerial[serial] = list
			this.devicesByHID[hidDevice] = list
			val localDevices: MutableMap<Int, Int> = HashMap()
			this.localDevicesBySerial[serial] = localDevices
			this.localDevicesByHID[hidDevice] = localDevices
			this.lastDataByHID[hidDevice] = 0 // initialize last data received
			LogManager.info("[TrackerServer] (Probably) Compatible HID device detected: $serial")
		}
	}

	private fun removeDevice(hidDevice: HidDevice) {
		this.devicesByHID[hidDevice]?.let {
			synchronized(this.devices) {
				for (id in it) {
					val sources = receiverSourcesByDevice[id]
					sources?.remove(hidDevice)
					if (!sources.isNullOrEmpty()) continue
					val device = this.devices[id]
					for (value in device.trackers.values) {
						if (value.status == TrackerStatus.OK) {
							value.status =
								TrackerStatus.DISCONNECTED
						}
					}
				}
			}
			this.devicesByHID.remove(hidDevice)
			this.localDevicesByHID.remove(hidDevice)
			LogManager.info("[TrackerServer] Linked HID device removed: ${hidDevice.serialNumber}")
		}
	}

	private fun registerDevice(
		hidDevice: HidDevice,
		deviceList: MutableList<Int>,
		deviceId: Int,
		address: Long,
	): HIDDevice {
		val serial = hidDevice.serialNumber ?: "Unknown HID Device"
		val deviceName = String.format("%012X", address)
		synchronized(devices) {
			val deviceIndex = devicesByAddress[address] ?: run {
				val device = HIDDevice(deviceId)
				device.name = deviceName
				device.manufacturer = "HID Device"
				device.hardwareIdentifier = deviceName
				devices.add(device)
				val newIndex = devices.lastIndex
				devicesByAddress[address] = newIndex
				VRServer.instance.deviceManager.addDevice(device)
				LogManager.info("[TrackerServer] Added shared HID device $deviceName from $serial, id $deviceId")
				newIndex
			}

			val localMap = localDevicesByHID.getOrPut(hidDevice) { HashMap() }
			val previousIndex = localMap.put(deviceId, deviceIndex)
			if (previousIndex != null && previousIndex != deviceIndex &&
				localMap.values.none { it == previousIndex }) {
				receiverSourcesByDevice[previousIndex]?.remove(hidDevice)
				deviceList.remove(previousIndex)
			}
			if (!deviceList.contains(deviceIndex)) deviceList.add(deviceIndex)
			receiverSourcesByDevice.getOrPut(deviceIndex) { mutableSetOf() }.add(hidDevice)
			return devices[deviceIndex]
		}
	}

	private fun lookupDevice(hidDevice: HidDevice, deviceId: Int): HIDDevice? = synchronized(devices) {
		localDevicesByHID[hidDevice]?.get(deviceId)?.let { devices.getOrNull(it) }
	}

	private fun receiverKey(hidDevice: HidDevice): String =
		hidDevice.serialNumber ?: "unknown-${System.identityHashCode(hidDevice)}"

	private fun logDiversityMetrics(nowMs: Long) {
		if (nowMs - lastMetricsLogMs < 5000) return
		lastMetricsLogMs = nowMs
		for ((receiver, metrics) in metricsByReceiver) {
			LogManager.info(
				"[TrackerServer] HID diversity $receiver: received=${metrics.received}, " +
					"accepted=${metrics.accepted}, duplicates=${metrics.duplicates}, stale=${metrics.stale}, " +
					"crcErrors=${metrics.crcErrors}, sequenceMissing=${metrics.sequenceMissing}",
			)
		}
	}

	@get:Synchronized
	private val dataReadRunnable: Runnable
		get() = Runnable {
			while (true) {
				try {
					sleep(0) // Possible performance impact
				} catch (e: InterruptedException) {
					currentThread().interrupt()
					break
				}
				try {
					dataRead()
				} catch (e: Exception) {
					LogManager.severe("[TrackerServer] HID data read failed: ${e.message}", e)
				}
			}
		}

	@get:Synchronized
	private val deviceEnumerateRunnable: Runnable
		get() = Runnable {
			try {
				sleep(100) // Delayed start
			} catch (e: InterruptedException) {
				currentThread().interrupt()
				return@Runnable
			}
			while (true) {
				try {
					sleep(1000)
				} catch (e: InterruptedException) {
					currentThread().interrupt()
					break
				}
				try {
					deviceEnumerate()
				} catch (e: Exception) {
					LogManager.severe("[TrackerServer] HID device enumerate failed: ${e.message}", e)
				}
			}
		}

	private fun dataRead() {
		synchronized(devicesByHID) {
			var devicesPresent = false
			var devicesDataReceived = false
			val q = intArrayOf(0, 0, 0, 0)
			val a = intArrayOf(0, 0, 0)
			val m = intArrayOf(0, 0, 0)
			for ((hidDevice, deviceList) in devicesByHID) {
				val dataReceived: ByteArray = try {
					hidDevice.readAll(0) // multiples 64 bytes
				} catch (e: NegativeArraySizeException) {
					continue // Skip devices with read error (Maybe disconnected)
				} catch (e: IllegalStateException) {
					continue // Skip devices with open error (Maybe disconnected)
				}
				devicesPresent = true // Even if the device has no data
				if (dataReceived.isNotEmpty()) {
					// Process data
					// The data is always received as 64 bytes, this check no longer works
					if (dataReceived.size % PACKET_SIZE != 0) {
						LogManager.info("[TrackerServer] Malformed HID packet, ignoring")
						continue // Don't continue with this data
					}
					devicesDataReceived = true // Data is received and is valid (not malformed)
					lastDataByHID[hidDevice] = 0 // reset last data received
					for (record in HIDReportDecoder.decode(dataReceived)) {
						val recordData = record.data
						val metadata = record.metadata
						val receiver = receiverKey(hidDevice)
						val diversityMetrics = if (metadata?.rfV2 == true) {
							metricsByReceiver.getOrPut(receiver) { ReceiverMetrics() }.also { it.received++ }
						} else {
							null
						}
						if (metadata?.rfV2 == true && (!metadata.crcValid || !metadata.sequenceValid)) {
							if (!metadata.crcValid) requireNotNull(diversityMetrics).crcErrors++
							continue
						}
						// Common packet data
						val packetType = recordData[0].toUByte().toInt()
						val id = recordData[1].toUByte().toInt()
						val deviceId = id

						// Register device
						if (packetType == 255) { // device register packet from receiver
							val buffer = ByteBuffer.wrap(recordData, 2, 8)
							buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
							val addr = buffer.getLong() and 0xFFFFFFFFFFFF
							if (addr != 0L) registerDevice(hidDevice, deviceList, deviceId, addr)
							continue
						}

						val device: HIDDevice? = lookupDevice(hidDevice, deviceId)
						if (device == null) { // not registered yet
							continue
						}

						if (metadata?.rfV2 == true) {
							val metrics = requireNotNull(diversityMetrics)
							val address = device.hardwareIdentifier.toLongOrNull(16) ?: continue
							val nowMs = System.nanoTime() / 1_000_000
							val receiverResult = receiverSequenceDeduplicators
								.getOrPut(receiver) { HIDSequenceDeduplicator() }
								.evaluate(address, metadata.sequence, nowMs)
							if (receiverResult.decision == HIDSequenceDecision.ACCEPTED) {
								metrics.sequenceMissing += receiverResult.missingPackets.toLong()
							}
							val result = sequenceDeduplicator.evaluate(
								address,
								metadata.sequence,
								nowMs,
							)
							when (result.decision) {
								HIDSequenceDecision.ACCEPTED -> {
									metrics.accepted++
								}
								HIDSequenceDecision.DUPLICATE -> {
									metrics.duplicates++
									continue
								}
								HIDSequenceDecision.STALE -> {
									metrics.stale++
									continue
								}
							}
						}

						HIDCommon.processPacket(recordData, 0, packetType, device, q, a, m, trackersConsumer)
						if (metadata?.rfV2 == true) {
							device.getTracker(0)?.signalStrength = -metadata.rssi
						}
					}
				} else {
					lastDataByHID[hidDevice] = lastDataByHID.getOrDefault(hidDevice, 0) + 1
				}
			}
			logDiversityMetrics(System.nanoTime() / 1_000_000)
			if (!devicesPresent) {
				sleep(10) // No hid device, "empty loop" so sleep to save the poor cpu
			} else if (!devicesDataReceived) {
				sleep(1) // read has no timeout, no data also causes an "empty loop"
			}
		}
	}

	private fun deviceEnumerate() {
		val trackersOverHID: Boolean = VRServer.instance.configManager.vrConfig.hidConfig.trackersOverHID
		val hidDeviceList: MutableList<HidDevice> = mutableListOf()
		for (rule in HIDCommon.allProductRules()) {
			var root: HidDeviceInfoStructure? = null
			try {
				root = HidApi.enumerateDevices(rule.vendorId, if (rule.productMask == 0xFFFF) rule.productId else 0)
			} catch (e: Throwable) {
				LogManager.severe("[TrackerServer] Couldn't enumerate HID devices using rule ${String.format("%04x:%04x", rule.vendorId, rule.productId)} & ${String.format("0x%04X", rule.productMask)}", e)
			}
			if (root != null) {
				var hidDeviceInfoStructure: HidDeviceInfoStructure? = root
				do {
					val hidDevice = HidDevice(hidDeviceInfoStructure, null, hidServicesSpecification)
					val isReceiver = HIDCommon.matchesReceiver(hidDevice.vendorId, hidDevice.productId)
					val isTracker = HIDCommon.matchesTracker(hidDevice.vendorId, hidDevice.productId)
					if (isReceiver || (trackersOverHID && isTracker)) {
						hidDeviceList.add(hidDevice)
					}
					hidDeviceInfoStructure = hidDeviceInfoStructure?.next()
				} while (hidDeviceInfoStructure != null)
				HidApi.freeEnumeration(root)
			}
		}
		synchronized(devicesByHID) {
			// Work on devicesByHid and add/remove as necessary
			val removeList: MutableList<HidDevice> = devicesByHID.keys.toMutableList()
			removeList.removeAll(hidDeviceList)
			for (device in removeList) {
				removeDevice(device)
			}
			// Quickly reattaching a device may not be detected, so always try to open existing devices
			for (device in devicesByHID.keys) {
				val lastData = lastDataByHID.getOrDefault(device, 0)
				// a receiver sends keep-alive data at 10 packets/s
				if (lastData > 100) { // try to reopen device if no data was received recently (about >100ms)
					if (lastData < 10000) {
						LogManager.info("[TrackerServer] Reopening device ${device.serialNumber} after no data received")
						lastDataByHID[device] = 10000 // flag once
					} else if (lastData < 20000) {
						LogManager.info("[TrackerServer] Repeatedly reopening device ${device.serialNumber}")
						lastDataByHID[device] = 20000 // flag twice
					}
					device.open()
				}
			}
			hidDeviceList.removeAll(devicesByHID.keys) // addList
			for (device in hidDeviceList) {
				checkConfigureDevice(device)
			}
		}
	}

	override fun run() { // Doesn't seem to run
	}

	fun getDevices(): List<Device> = devices

	// We don't use these
	override fun hidDeviceAttached(event: HidServicesEvent) {
	}

	override fun hidDeviceDetached(event: HidServicesEvent) {
	}

	override fun hidFailure(event: HidServicesEvent) {
	}

	override fun hidDataReceived(p0: HidServicesEvent?) {
	}

	companion object {
		private const val resetSourceName = "TrackerServer"
	}
}
