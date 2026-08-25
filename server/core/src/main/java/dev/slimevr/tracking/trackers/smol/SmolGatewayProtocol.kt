package dev.slimevr.tracking.trackers.smol

import java.util.zip.CRC32

enum class SmolGatewayKind(val wireValue: Int) {
	DISCOVER(1),
	OFFER(2),
	HELLO(3),
	ACK(4),
	REPORT_BATCH(5),
	;

	companion object {
		fun fromWire(value: Int): SmolGatewayKind? = entries.firstOrNull { it.wireValue == value }
	}
}

data class SmolGatewayMessage(
	val kind: SmolGatewayKind,
	val flags: Int = 0,
	val gatewayId: Long,
	val bootId: UInt,
	val sequence: UInt,
	val reports: List<ByteArray> = emptyList(),
) {
	val gatewayIdString: String get() = "%012X".format(gatewayId)
}

object SmolGatewayProtocol {
	const val VERSION = 1
	const val HEADER_SIZE = 28
	const val REPORT_SIZE = 64
	const val MAX_REPORTS = 8
	const val MAX_DATAGRAM_SIZE = HEADER_SIZE + REPORT_SIZE * MAX_REPORTS + 4
	private val magic = byteArrayOf('S'.code.toByte(), 'V'.code.toByte(), 'W'.code.toByte(), '1'.code.toByte())

	fun hasMagic(data: ByteArray, length: Int): Boolean = length >= 4 && data[0] == magic[0] && data[1] == magic[1] && data[2] == magic[2] && data[3] == magic[3]

	fun decode(data: ByteArray, length: Int = data.size): SmolGatewayMessage? {
		if (length < HEADER_SIZE + 4 || length > data.size || !hasMagic(data, length)) return null
		if (u8(data[4]) != VERSION) return null
		val kind = SmolGatewayKind.fromWire(u8(data[5])) ?: return null
		val reportCount = u8(data[7])
		if (reportCount > MAX_REPORTS) return null
		val payloadLength = readU16(data, 24)
		if (readU16(data, 26) != HEADER_SIZE ||
			payloadLength != reportCount * REPORT_SIZE ||
			length != HEADER_SIZE + payloadLength + 4
		) {
			return null
		}
		if (kind != SmolGatewayKind.REPORT_BATCH && reportCount != 0) return null
		val expectedCrc = readU32(data, length - 4)
		val crc = CRC32().apply { update(data, 0, length - 4) }.value.toUInt()
		if (crc != expectedCrc) return null
		var gatewayId = 0L
		for (index in 0 until 6) gatewayId = gatewayId or (u8(data[8 + index]).toLong() shl (index * 8))
		val reports = (0 until reportCount).map { index ->
			data.copyOfRange(HEADER_SIZE + index * REPORT_SIZE, HEADER_SIZE + (index + 1) * REPORT_SIZE)
		}
		return SmolGatewayMessage(
			kind = kind,
			flags = u8(data[6]),
			gatewayId = gatewayId,
			bootId = readU32(data, 16),
			sequence = readU32(data, 20),
			reports = reports,
		)
	}

	fun encode(message: SmolGatewayMessage): ByteArray {
		require(message.reports.size <= MAX_REPORTS)
		require(message.kind == SmolGatewayKind.REPORT_BATCH || message.reports.isEmpty())
		require(message.reports.all { it.size == REPORT_SIZE })
		val payloadLength = message.reports.size * REPORT_SIZE
		val output = ByteArray(HEADER_SIZE + payloadLength + 4)
		magic.copyInto(output)
		output[4] = VERSION.toByte()
		output[5] = message.kind.wireValue.toByte()
		output[6] = message.flags.toByte()
		output[7] = message.reports.size.toByte()
		for (index in 0 until 6) output[8 + index] = (message.gatewayId shr (index * 8)).toByte()
		writeU32(output, 16, message.bootId)
		writeU32(output, 20, message.sequence)
		writeU16(output, 24, payloadLength)
		writeU16(output, 26, HEADER_SIZE)
		message.reports.forEachIndexed { index, report -> report.copyInto(output, HEADER_SIZE + index * REPORT_SIZE) }
		val crc = CRC32().apply { update(output, 0, output.size - 4) }.value.toUInt()
		writeU32(output, output.size - 4, crc)
		return output
	}

	private fun u8(value: Byte): Int = value.toUByte().toInt()
	private fun readU16(data: ByteArray, offset: Int): Int = u8(data[offset]) or (u8(data[offset + 1]) shl 8)
	private fun readU32(data: ByteArray, offset: Int): UInt = u8(data[offset]).toUInt() or
		(u8(data[offset + 1]).toUInt() shl 8) or
		(u8(data[offset + 2]).toUInt() shl 16) or
		(u8(data[offset + 3]).toUInt() shl 24)

	private fun writeU16(data: ByteArray, offset: Int, value: Int) {
		data[offset] = value.toByte()
		data[offset + 1] = (value shr 8).toByte()
	}

	private fun writeU32(data: ByteArray, offset: Int, value: UInt) {
		for (index in 0 until 4) data[offset + index] = (value shr (index * 8)).toByte()
	}
}

/** Rejects reordered and duplicate report datagrams while accepting UInt wraparound. */
class SmolGatewayDatagramGate {
	private data class State(
		var bootId: UInt,
		var sequence: UInt,
		val retiredBootIds: MutableSet<UInt> = mutableSetOf(),
	)
	private val states = mutableMapOf<Long, State>()

	@Synchronized
	fun accept(message: SmolGatewayMessage): Boolean {
		if (message.kind != SmolGatewayKind.REPORT_BATCH) return true
		val previous = states[message.gatewayId]
		if (previous == null) {
			states[message.gatewayId] = State(message.bootId, message.sequence)
			return true
		}
		if (previous.bootId != message.bootId) {
			if (message.bootId in previous.retiredBootIds) return false
			previous.retiredBootIds += previous.bootId
			previous.bootId = message.bootId
			previous.sequence = message.sequence
			return true
		}
		val delta = message.sequence - previous.sequence
		if (delta == 0u || delta >= 0x80000000u) return false
		previous.sequence = message.sequence
		return true
	}
}
