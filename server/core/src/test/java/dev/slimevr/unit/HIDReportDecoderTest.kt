package dev.slimevr.unit

import dev.slimevr.tracking.trackers.hid.HIDReportDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HIDReportDecoderTest {
	private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

	@Test
	fun `shared Smol report golden vector decodes`() {
		val report = "0102030405060708090a0b0c0d0e0f10ff02112233445566000000000000000000000000000000000000000000000000faffd60101fe2a07000000000000006d".hexBytes()
		val decoded = HIDReportDecoder.decode(report)
		assertEquals(3, decoded.size)
		assertEquals(254, decoded[0].metadata?.sequence)
		assertEquals(42, decoded[0].metadata?.rssi)
		assertEquals(255, decoded[1].data[0].toUByte().toInt())
	}

	@Test
	fun `legacy report retains all four records`() {
		val report = ByteArray(64)
		for (slot in 0 until 4) report[slot * 16] = slot.toByte()

		val decoded = HIDReportDecoder.decode(report)

		assertEquals(4, decoded.size)
		assertEquals(listOf(0, 1, 2, 3), decoded.map { it.data[0].toUByte().toInt() })
		assertTrue(decoded.all { it.metadata == null })
	}

	@Test
	fun `metadata report returns three aligned records`() {
		val report = ByteArray(64)
		for (slot in 0 until 3) {
			report[slot * 16] = (10 + slot).toByte()
			report[48 + 5 + slot * 3] = (250 + slot).toByte()
			report[48 + 6 + slot * 3] = (40 + slot).toByte()
			report[48 + 7 + slot * 3] = 0x07
		}
		report[48] = 250.toByte()
		report[49] = 255.toByte()
		report[50] = 0xD6.toByte()
		report[51] = 1
		report[52] = 3
		report[63] = 0x6D

		val decoded = HIDReportDecoder.decode(report)

		assertEquals(3, decoded.size)
		assertEquals(listOf(10, 11, 12), decoded.map { it.data[0].toUByte().toInt() })
		assertEquals(250, decoded[0].metadata?.sequence)
		assertEquals(41, decoded[1].metadata?.rssi)
		assertTrue(decoded[2].metadata?.rfV2 == true)
		assertTrue(decoded[2].metadata?.crcValid == true)
	}

	@Test
	fun `invalid metadata magic falls back to legacy`() {
		val report = ByteArray(64)
		report[48] = 250.toByte()
		report[49] = 255.toByte()
		report[50] = 0xD5.toByte()
		report[63] = 0x6D

		val decoded = HIDReportDecoder.decode(report)

		assertEquals(4, decoded.size)
		assertNull(decoded.last().metadata)
	}
}
