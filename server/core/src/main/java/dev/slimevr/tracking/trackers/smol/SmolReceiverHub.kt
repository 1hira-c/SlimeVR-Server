package dev.slimevr.tracking.trackers.smol

import dev.slimevr.tracking.trackers.Device
import dev.slimevr.tracking.trackers.Tracker
import dev.slimevr.tracking.trackers.TrackerStatus
import dev.slimevr.tracking.trackers.hid.HIDCommon
import dev.slimevr.tracking.trackers.hid.HIDDevice
import dev.slimevr.tracking.trackers.hid.HIDReportDecoder
import dev.slimevr.tracking.trackers.hid.HIDSequenceDecision
import dev.slimevr.tracking.trackers.hid.HIDSequenceDeduplicator
import io.eiren.util.logging.LogManager
import java.util.function.Consumer

data class SmolSourceMetrics(
	var received: Long = 0,
	var accepted: Long = 0,
	var duplicates: Long = 0,
	var stale: Long = 0,
	var crcErrors: Long = 0,
	var sequenceMissing: Long = 0,
)

/**
 * Thread-safe convergence point for desktop/Android HID and Smol Wi-Fi input.
 * Tracker identity and the RF sequence gate are global across every receiver.
 */
class SmolReceiverHub(
	private val trackersConsumer: Consumer<Tracker>,
	private val devicesConsumer: Consumer<Device>,
	private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
	private data class Source(
		val localToAddress: MutableMap<Int, Long> = mutableMapOf(),
		var lastSeenMs: Long,
	)

	private val devicesByAddress = mutableMapOf<Long, HIDDevice>()
	private val sources = mutableMapOf<String, Source>()
	private val sourcesByAddress = mutableMapOf<Long, MutableSet<String>>()
	private val sequenceDeduplicator = HIDSequenceDeduplicator()
	private val receiverDeduplicators = mutableMapOf<String, HIDSequenceDeduplicator>()
	private val metrics = mutableMapOf<String, SmolSourceMetrics>()

	@Synchronized
	fun sourceConnected(sourceId: String) {
		val source = sources.getOrPut(sourceId) { Source(lastSeenMs = clockMs()) }
		source.lastSeenMs = clockMs()
		for (address in source.localToAddress.values) markConnected(address)
	}

	@Synchronized
	fun touchSource(sourceId: String) {
		sources.getOrPut(sourceId) { Source(lastSeenMs = clockMs()) }.lastSeenMs = clockMs()
	}

	@Synchronized
	fun sourceDisconnected(sourceId: String) {
		val source = sources.remove(sourceId) ?: return
		for (address in source.localToAddress.values.toSet()) {
			sourcesByAddress[address]?.remove(sourceId)
			if (sourcesByAddress[address].isNullOrEmpty()) {
				markDisconnected(address)
			} else {
				updateSourceLabel(address)
			}
		}
	}

	@Synchronized
	fun expireSources(nowMs: Long = clockMs(), timeoutMs: Long = 3000) {
		val expired = sources.filterValues { nowMs - it.lastSeenMs >= timeoutMs }.keys.toList()
		for (sourceId in expired) sourceDisconnected(sourceId)
	}

	@Synchronized
	fun ingest(sourceId: String, data: ByteArray) {
		if (data.size % HIDCommon.PACKET_SIZE != 0) return
		val source = sources.getOrPut(sourceId) { Source(lastSeenMs = clockMs()) }
		source.lastSeenMs = clockMs()
		val q = intArrayOf(0, 0, 0, 0)
		val a = intArrayOf(0, 0, 0)
		val m = intArrayOf(0, 0, 0)
		for (record in HIDReportDecoder.decode(data)) {
			if (record.data.all { it == 0.toByte() }) continue
			val packetType = record.data[0].toUByte().toInt()
			val localId = record.data[1].toUByte().toInt()
			if (packetType == 255) {
				val address = readAddress(record.data)
				if (address != 0L) register(sourceId, source, localId, address)
				continue
			}
			val address = source.localToAddress[localId] ?: continue
			val device = devicesByAddress[address] ?: continue
			val metadata = record.metadata
			if (metadata?.rfV2 == true) {
				val sourceMetrics = metrics.getOrPut(sourceId) { SmolSourceMetrics() }
				sourceMetrics.received++
				if (!metadata.crcValid || !metadata.sequenceValid) {
					if (!metadata.crcValid) sourceMetrics.crcErrors++
					continue
				}
				val now = clockMs()
				val sourceResult = receiverDeduplicators.getOrPut(sourceId) { HIDSequenceDeduplicator() }
					.evaluate(address, metadata.sequence, now)
				if (sourceResult.decision == HIDSequenceDecision.ACCEPTED) {
					sourceMetrics.sequenceMissing += sourceResult.missingPackets
				}
				when (sequenceDeduplicator.evaluate(address, metadata.sequence, now).decision) {
					HIDSequenceDecision.ACCEPTED -> sourceMetrics.accepted++

					HIDSequenceDecision.DUPLICATE -> {
						sourceMetrics.duplicates++
						continue
					}

					HIDSequenceDecision.STALE -> {
						sourceMetrics.stale++
						continue
					}
				}
			}
			HIDCommon.processPacket(record.data, 0, packetType, device, q, a, m, trackersConsumer)
			if (metadata?.rfV2 == true) device.getTracker(0)?.signalStrength = -metadata.rssi
		}
	}

	@Synchronized
	fun getDevices(): List<Device> = devicesByAddress.values.toList()

	@Synchronized
	fun getMetrics(): Map<String, SmolSourceMetrics> = metrics.mapValues { (_, value) -> value.copy() }

	@Synchronized
	fun activeSourceCount(): Int = sources.size

	@Synchronized
	fun sourceCountForAddress(address: Long): Int = sourcesByAddress[address]?.size ?: 0

	private fun register(sourceId: String, source: Source, localId: Int, address: Long) {
		val previous = source.localToAddress.put(localId, address)
		if (previous != null && previous != address && previous !in source.localToAddress.values) {
			sourcesByAddress[previous]?.remove(sourceId)
			if (sourcesByAddress[previous].isNullOrEmpty()) {
				markDisconnected(previous)
			} else {
				updateSourceLabel(previous)
			}
		}
		val device = devicesByAddress.getOrPut(address) {
			val name = "%012X".format(address)
			HIDDevice(localId).also {
				it.name = name
				it.manufacturer = sourceLabel(setOf(sourceId))
				it.hardwareIdentifier = name
				devicesConsumer.accept(it)
				LogManager.info("[TrackerServer] Added shared Smol device $name from $sourceId")
			}
		}
		sourcesByAddress.getOrPut(address) { mutableSetOf() }.add(sourceId)
		updateSourceLabel(address)
		for (tracker in device.trackers.values) {
			if (tracker.status == TrackerStatus.DISCONNECTED) tracker.status = TrackerStatus.OK
			tracker.heartbeat()
		}
	}

	private fun markConnected(address: Long) {
		for (tracker in devicesByAddress[address]?.trackers?.values.orEmpty()) {
			if (tracker.status == TrackerStatus.DISCONNECTED) tracker.status = TrackerStatus.OK
			tracker.heartbeat()
		}
	}

	private fun markDisconnected(address: Long) {
		for (tracker in devicesByAddress[address]?.trackers?.values.orEmpty()) {
			if (tracker.status == TrackerStatus.OK) tracker.status = TrackerStatus.DISCONNECTED
		}
	}

	private fun updateSourceLabel(address: Long) {
		val activeSources = sourcesByAddress[address].orEmpty()
		if (activeSources.isNotEmpty()) devicesByAddress[address]?.manufacturer = sourceLabel(activeSources)
	}

	private fun sourceLabel(sourceIds: Set<String>): String {
		val hasHid = sourceIds.any { it.startsWith("hid:") }
		val hasWifi = sourceIds.any { it.startsWith("wifi:") }
		return when {
			hasHid && hasWifi -> "Smol Receiver (HID + Wi-Fi)"
			hasWifi -> "Smol Wi-Fi Receiver"
			hasHid -> "HID Device"
			else -> "Smol Receiver"
		}
	}

	private fun readAddress(data: ByteArray): Long {
		var address = 0L
		for (index in 0 until 6) address = address or (data[2 + index].toUByte().toLong() shl (index * 8))
		return address
	}
}
