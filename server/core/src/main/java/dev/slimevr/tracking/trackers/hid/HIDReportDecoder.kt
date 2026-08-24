package dev.slimevr.tracking.trackers.hid

data class HIDRecordMetadata(
	val sequence: Int,
	val rssi: Int,
	val flags: Int,
) {
	val sequenceValid: Boolean get() = flags and FLAG_SEQUENCE_VALID != 0
	val rfV2: Boolean get() = flags and FLAG_RF_V2 != 0
	val crcValid: Boolean get() = flags and FLAG_CRC_VALID != 0

	companion object {
		const val FLAG_SEQUENCE_VALID = 1 shl 0
		const val FLAG_RF_V2 = 1 shl 1
		const val FLAG_CRC_VALID = 1 shl 2
	}
}

data class HIDReportRecord(
	val data: ByteArray,
	val metadata: HIDRecordMetadata? = null,
)

/** Decodes both legacy four-record reports and v1 diversity metadata reports. */
object HIDReportDecoder {
	private const val RECORD_SIZE = HIDCommon.PACKET_SIZE
	private const val REPORT_SIZE = RECORD_SIZE * 4
	private const val METADATA_TYPE = 250
	private const val METADATA_MARKER = 255
	private const val METADATA_MAGIC = 0xD6
	private const val METADATA_VERSION = 1
	private const val METADATA_END_MAGIC = 0x6D

	fun decode(data: ByteArray): List<HIDReportRecord> {
		if (data.size % RECORD_SIZE != 0) return emptyList()

		val records = mutableListOf<HIDReportRecord>()
		var reportOffset = 0
		while (reportOffset + REPORT_SIZE <= data.size) {
			val metadataOffset = reportOffset + RECORD_SIZE * 3
			if (isMetadata(data, metadataOffset)) {
				for (slot in 0 until 3) {
					val offset = reportOffset + slot * RECORD_SIZE
					val metaOffset = metadataOffset + 5 + slot * 3
					records += HIDReportRecord(
						data.copyOfRange(offset, offset + RECORD_SIZE),
						HIDRecordMetadata(
							sequence = data[metaOffset].toUByte().toInt(),
							rssi = data[metaOffset + 1].toUByte().toInt(),
							flags = data[metaOffset + 2].toUByte().toInt(),
						),
					)
				}
			} else {
				for (slot in 0 until 4) {
					val offset = reportOffset + slot * RECORD_SIZE
					records += HIDReportRecord(data.copyOfRange(offset, offset + RECORD_SIZE))
				}
			}
			reportOffset += REPORT_SIZE
		}

		// Retain compatibility with implementations that return individual
		// 16-byte records instead of complete 64-byte endpoint reports.
		while (reportOffset + RECORD_SIZE <= data.size) {
			records += HIDReportRecord(data.copyOfRange(reportOffset, reportOffset + RECORD_SIZE))
			reportOffset += RECORD_SIZE
		}
		return records
	}

	private fun isMetadata(data: ByteArray, offset: Int): Boolean =
		data[offset].toUByte().toInt() == METADATA_TYPE &&
			data[offset + 1].toUByte().toInt() == METADATA_MARKER &&
			data[offset + 2].toUByte().toInt() == METADATA_MAGIC &&
			data[offset + 3].toUByte().toInt() == METADATA_VERSION &&
			data[offset + 4].toUByte().toInt() <= 3 &&
			data[offset + 15].toUByte().toInt() == METADATA_END_MAGIC
}
