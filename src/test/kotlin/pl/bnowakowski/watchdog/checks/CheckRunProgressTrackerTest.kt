// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 https://bnowakowski.pl

package pl.bnowakowski.watchdog.checks

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pl.bnowakowski.watchdog.domain.CheckRunTriggerType

class CheckRunProgressTrackerTest {
	@Test
	fun `tracks live run state across stages`() {
		val tracker = CheckRunProgressTracker()
		val startedAt = Instant.parse("2026-07-09T12:00:00Z")

		tracker.start(10, CheckRunTriggerType.MANUAL, listOf("A", "B"), startedAt)
		tracker.evaluating("A")
		tracker.evaluationCompleted("A")
		tracker.waiting(
			"Waiting for provider data",
			"B",
			CheckRunRetryState(CheckRunRetryCategory.ACTIVE_CHECK, 2, 5, Duration.ofSeconds(30)),
		)
		tracker.persisting("A")
		tracker.persistenceCompleted("A")

		val progress = requireNotNull(tracker.snapshot())
		assertEquals(CheckRunProgressStage.PERSISTING_RESULTS, progress.stage)
		assertEquals(listOf("A"), progress.evaluatedDeviceNames)
		assertEquals(listOf("A"), progress.persistedDeviceNames)
		assertEquals(listOf("B"), progress.pendingDeviceNames)
		assertEquals("A", progress.currentDeviceName)
		assertEquals(1, progress.visibleProgressDevices)
		assertEquals(1, progress.persistedDevices)
		assertEquals(0.5, progress.fraction)
		assertNull(progress.retryState)
	}

	@Test
	fun `clears finished run snapshot`() {
		val tracker = CheckRunProgressTracker()
		tracker.start(10, CheckRunTriggerType.MANUAL, listOf("A"), Instant.parse("2026-07-09T12:00:00Z"))

		tracker.finish(10)

		assertNull(tracker.snapshot())
	}

	@Test
	fun `notifies progress listeners on updates and finish`() {
		val tracker = CheckRunProgressTracker()
		val events = mutableListOf<CheckRunProgress?>()
		val listener = tracker.addProgressListener(events::add)

		tracker.start(10, CheckRunTriggerType.MANUAL, listOf("A"), Instant.parse("2026-07-09T12:00:00Z"))
		tracker.evaluating("A")
		tracker.finish(10)

		listener.close()

		assertEquals(3, events.size)
		assertEquals(CheckRunProgressStage.PREPARING, events[0]?.stage)
		assertEquals(CheckRunProgressStage.RESOLVING_RULES, events[1]?.stage)
		assertNull(events[2])
		assertTrue(events.take(2).all { it?.checkRunId == 10L })
	}
}
