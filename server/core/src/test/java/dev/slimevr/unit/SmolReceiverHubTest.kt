package dev.slimevr.unit

import dev.slimevr.tracking.trackers.Device
import dev.slimevr.tracking.trackers.smol.SmolReceiverHub
import kotlin.test.Test
import kotlin.test.assertEquals

class SmolReceiverHubTest {
	private val address = 0x665544332211L

	private fun report(type: Int, sequence: Int = 0, flags: Int = 0): ByteArray = ByteArray(64).also {
		it[0] = type.toByte()
		it[1] = 0
		it[48] = 250.toByte()
		it[49] = 255.toByte()
		it[50] = 0xD6.toByte()
		it[51] = 1
		it[52] = 1
		it[53] = sequence.toByte()
		it[54] = 45
		it[55] = flags.toByte()
		it[63] = 0x6D
	}

	private fun registration(): ByteArray = report(255).also {
		for (index in 0 until 6) it[2 + index] = (address shr (index * 8)).toByte()
	}

	@Test
	fun `same tracker from HID and Wi-Fi creates one device and one RF update`() {
		var now = 0L
		val devices = mutableListOf<Device>()
		val hub = SmolReceiverHub({}, { devices += it }, { now })
		hub.ingest("hid:receiver-a", registration())
		hub.ingest("wifi:receiver-b", registration())

		hub.ingest("hid:receiver-a", report(type = 1, sequence = 42, flags = 7))
		now++
		hub.ingest("wifi:receiver-b", report(type = 1, sequence = 42, flags = 7))

		assertEquals(1, devices.size)
		assertEquals("Smol Receiver (HID + Wi-Fi)", devices.single().manufacturer)
		assertEquals(2, hub.sourceCountForAddress(address))
		assertEquals(1, hub.getMetrics().getValue("hid:receiver-a").accepted)
		assertEquals(1, hub.getMetrics().getValue("wifi:receiver-b").duplicates)
	}

	@Test
	fun `source timeout preserves tracker while another receiver remains`() {
		var now = 0L
		val devices = mutableListOf<Device>()
		val hub = SmolReceiverHub({}, { devices += it }, { now })
		hub.ingest("hid:receiver-a", registration())
		assertEquals("HID Device", devices.single().manufacturer)
		hub.ingest("wifi:receiver-b", registration())
		assertEquals("Smol Receiver (HID + Wi-Fi)", devices.single().manufacturer)
		now = 50
		hub.touchSource("hid:receiver-a")
		now = 100
		hub.expireSources(timeoutMs = 75)

		assertEquals(1, hub.activeSourceCount())
		assertEquals(1, hub.sourceCountForAddress(address))
		assertEquals("HID Device", devices.single().manufacturer)
	}

	@Test
	fun `Wi-Fi-only tracker uses Wi-Fi receiver label`() {
		val devices = mutableListOf<Device>()
		val hub = SmolReceiverHub({}, { devices += it })

		hub.ingest("wifi:receiver-a", registration())

		assertEquals("Smol Wi-Fi Receiver", devices.single().manufacturer)
	}
}
