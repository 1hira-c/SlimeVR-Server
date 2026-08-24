package dev.slimevr.tracking.trackers.hid

enum class HIDSequenceDecision {
	ACCEPTED,
	DUPLICATE,
	STALE,
}

data class HIDSequenceResult(
	val decision: HIDSequenceDecision,
	val missingPackets: Int = 0,
)

/**
 * Global sequence gate keyed by the tracker's 48-bit hardware address.
 * The first receiver copy wins; later copies of the same sequence are dropped.
 */
class HIDSequenceDeduplicator(private val resetAfterMs: Long = 250) {
	private data class State(val sequence: Int, val receivedAtMs: Long)

	private val states = mutableMapOf<Long, State>()

	@Synchronized
	fun evaluate(trackerAddress: Long, sequence: Int, nowMs: Long): HIDSequenceResult {
		val normalizedSequence = sequence and 0xFF
		val previous = states[trackerAddress]
		if (previous == null || nowMs - previous.receivedAtMs >= resetAfterMs) {
			states[trackerAddress] = State(normalizedSequence, nowMs)
			return HIDSequenceResult(HIDSequenceDecision.ACCEPTED)
		}

		val delta = (normalizedSequence - previous.sequence) and 0xFF
		return when {
			delta == 0 -> {
				states[trackerAddress] = State(previous.sequence, nowMs)
				HIDSequenceResult(HIDSequenceDecision.DUPLICATE)
			}
			delta in 1..127 -> {
				states[trackerAddress] = State(normalizedSequence, nowMs)
				HIDSequenceResult(HIDSequenceDecision.ACCEPTED, delta - 1)
			}
			else -> {
				states[trackerAddress] = State(previous.sequence, nowMs)
				HIDSequenceResult(HIDSequenceDecision.STALE)
			}
		}
	}

	@Synchronized
	fun clear(trackerAddress: Long) {
		states.remove(trackerAddress)
	}
}
