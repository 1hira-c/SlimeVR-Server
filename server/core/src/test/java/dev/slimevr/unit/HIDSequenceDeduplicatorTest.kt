package dev.slimevr.unit

import dev.slimevr.tracking.trackers.hid.HIDSequenceDecision
import dev.slimevr.tracking.trackers.hid.HIDSequenceDeduplicator
import kotlin.test.Test
import kotlin.test.assertEquals

class HIDSequenceDeduplicatorTest {
	private val trackerAddress = 0x123456789ABCL

	@Test
	fun `first copy wins and duplicate is dropped`() {
		val gate = HIDSequenceDeduplicator()

		assertEquals(HIDSequenceDecision.ACCEPTED, gate.evaluate(trackerAddress, 42, 1000).decision)
		assertEquals(HIDSequenceDecision.DUPLICATE, gate.evaluate(trackerAddress, 42, 1001).decision)
	}

	@Test
	fun `newer sequence reports gaps and stale packet is dropped`() {
		val gate = HIDSequenceDeduplicator()
		gate.evaluate(trackerAddress, 10, 1000)

		val newer = gate.evaluate(trackerAddress, 13, 1005)
		assertEquals(HIDSequenceDecision.ACCEPTED, newer.decision)
		assertEquals(2, newer.missingPackets)
		assertEquals(HIDSequenceDecision.STALE, gate.evaluate(trackerAddress, 12, 1006).decision)
	}

	@Test
	fun `sequence wraps from 255 to zero`() {
		val gate = HIDSequenceDeduplicator()
		gate.evaluate(trackerAddress, 255, 1000)

		assertEquals(HIDSequenceDecision.ACCEPTED, gate.evaluate(trackerAddress, 0, 1001).decision)
	}

	@Test
	fun `silence resets sequence state`() {
		val gate = HIDSequenceDeduplicator(resetAfterMs = 250)
		gate.evaluate(trackerAddress, 100, 1000)

		assertEquals(HIDSequenceDecision.ACCEPTED, gate.evaluate(trackerAddress, 5, 1250).decision)
	}

	@Test
	fun `delta 127 is newer and delta 128 is stale`() {
		val newerGate = HIDSequenceDeduplicator()
		newerGate.evaluate(trackerAddress, 10, 1000)
		assertEquals(HIDSequenceDecision.ACCEPTED, newerGate.evaluate(trackerAddress, 137, 1001).decision)

		val staleGate = HIDSequenceDeduplicator()
		staleGate.evaluate(trackerAddress, 10, 1000)
		assertEquals(HIDSequenceDecision.STALE, staleGate.evaluate(trackerAddress, 138, 1001).decision)
	}

	@Test
	fun `continuous duplicate reception does not resynchronize`() {
		val gate = HIDSequenceDeduplicator(resetAfterMs = 250)
		gate.evaluate(trackerAddress, 42, 1000)
		assertEquals(HIDSequenceDecision.DUPLICATE, gate.evaluate(trackerAddress, 42, 1249).decision)
		assertEquals(HIDSequenceDecision.DUPLICATE, gate.evaluate(trackerAddress, 42, 1251).decision)
	}
}
