package dev.slimevr.unit

import dev.slimevr.tracking.trackers.smol.SmolGatewayDatagramGate
import dev.slimevr.tracking.trackers.smol.SmolGatewayKind
import dev.slimevr.tracking.trackers.smol.SmolGatewayMessage
import dev.slimevr.tracking.trackers.smol.SmolGatewayProtocol
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmolGatewayProtocolTest {
	private val gatewayId = 0x665544332211L
	private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

	@Test
	fun `shared gateway hello golden vector is stable`() {
		val expected = "5356573101030000112233445566000012345678ffffffff00001c0062e70af1".hexBytes()
		val encoded = SmolGatewayProtocol.encode(
			SmolGatewayMessage(
				SmolGatewayKind.HELLO,
				gatewayId = gatewayId,
				bootId = 0x78563412u,
				sequence = UInt.MAX_VALUE,
			),
		)
		assertContentEquals(expected, encoded)
	}

	@Test
	fun `multiple reports round trip`() {
		val reports = listOf(ByteArray(64) { it.toByte() }, ByteArray(64) { (255 - it).toByte() })
		val encoded = SmolGatewayProtocol.encode(
			SmolGatewayMessage(SmolGatewayKind.REPORT_BATCH, gatewayId = gatewayId, bootId = 7u, sequence = 42u, reports = reports),
		)
		val decoded = SmolGatewayProtocol.decode(encoded)

		assertEquals(SmolGatewayKind.REPORT_BATCH, decoded?.kind)
		assertEquals(gatewayId, decoded?.gatewayId)
		assertEquals(2, decoded?.reports?.size)
		assertContentEquals(reports[1], decoded?.reports?.get(1))
	}

	@Test
	fun `crc and malformed report count are rejected`() {
		val encoded = SmolGatewayProtocol.encode(
			SmolGatewayMessage(SmolGatewayKind.HELLO, gatewayId = gatewayId, bootId = 1u, sequence = 2u),
		)
		encoded[8] = (encoded[8].toInt() xor 1).toByte()
		assertNull(SmolGatewayProtocol.decode(encoded))

		val invalidCount = SmolGatewayProtocol.encode(
			SmolGatewayMessage(SmolGatewayKind.ACK, gatewayId = gatewayId, bootId = 1u, sequence = 3u),
		)
		invalidCount[7] = 9
		assertNull(SmolGatewayProtocol.decode(invalidCount))
	}

	@Test
	fun `discovery and offer retain gateway identity`() {
		val discover = SmolGatewayMessage(SmolGatewayKind.DISCOVER, gatewayId = gatewayId, bootId = 99u, sequence = 0u)
		val decoded = SmolGatewayProtocol.decode(SmolGatewayProtocol.encode(discover))!!
		val offer = SmolGatewayMessage(SmolGatewayKind.OFFER, gatewayId = decoded.gatewayId, bootId = decoded.bootId, sequence = 10u)

		assertEquals(SmolGatewayKind.DISCOVER, decoded.kind)
		assertEquals(gatewayId, SmolGatewayProtocol.decode(SmolGatewayProtocol.encode(offer))?.gatewayId)
	}

	@Test
	fun `gate rejects duplicate and reorder but accepts boot and sequence wrap`() {
		val gate = SmolGatewayDatagramGate()
		fun message(sequence: UInt, boot: UInt = 1u) = SmolGatewayMessage(
			SmolGatewayKind.REPORT_BATCH,
			gatewayId = gatewayId,
			bootId = boot,
			sequence = sequence,
			reports = listOf(ByteArray(64)),
		)
		assertTrue(gate.accept(message(10u)))
		assertFalse(gate.accept(message(10u)))
		assertFalse(gate.accept(message(9u)))
		assertTrue(gate.accept(message(11u)))
		assertTrue(gate.accept(message(UInt.MAX_VALUE, boot = 2u)))
		assertTrue(gate.accept(message(0u, boot = 2u)))
		assertTrue(gate.accept(message(0u, boot = 3u)))
		assertFalse(gate.accept(message(1u, boot = 2u)))
	}
}
