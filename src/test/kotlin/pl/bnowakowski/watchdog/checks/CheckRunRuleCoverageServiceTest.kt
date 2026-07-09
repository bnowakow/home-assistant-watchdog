// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 https://bnowakowski.pl

package pl.bnowakowski.watchdog.checks

import java.time.Instant
import kotlin.test.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.transaction.support.TransactionOperations
import pl.bnowakowski.watchdog.domain.CheckRunRuleCoverageStatus
import pl.bnowakowski.watchdog.domain.CheckRunStatus

class CheckRunRuleCoverageServiceTest {
	private val queries: CheckRunQueries = mock()
	private val transactionOperations = TransactionOperations.withoutTransaction()

	@Test
	fun `marks run passed when window covers all enabled rules`() {
		val service = service(previousChecks = 1)
		whenever(queries.loadCheckRunsForCoverage()).thenReturn(
			listOf(
				run(1, CheckRunStatus.COMPLETED, "2026-07-01T10:00:00Z"),
				run(2, CheckRunStatus.COMPLETED, "2026-07-01T10:05:00Z"),
			),
		)
		whenever(queries.loadEnabledRuleIds()).thenReturn(setOf(10L, 11L))
		whenever(queries.loadMatchedRuleIdsByRun()).thenReturn(
			mapOf(
				1L to setOf(10L),
				2L to setOf(11L),
			),
		)

		service.recalculateAll()

		verify(queries).updateRuleCoverageStatus(1, null)
		verify(queries).updateRuleCoverageStatus(2, CheckRunRuleCoverageStatus.PASSED)
	}

	@Test
	fun `marks run failed when completed window does not cover all enabled rules`() {
		val service = service(previousChecks = 1)
		whenever(queries.loadCheckRunsForCoverage()).thenReturn(
			listOf(
				run(1, CheckRunStatus.COMPLETED, "2026-07-01T10:00:00Z"),
				run(2, CheckRunStatus.COMPLETED, "2026-07-01T10:05:00Z"),
			),
		)
		whenever(queries.loadEnabledRuleIds()).thenReturn(setOf(10L, 11L))
		whenever(queries.loadMatchedRuleIdsByRun()).thenReturn(
			mapOf(
				1L to setOf(10L),
				2L to emptySet(),
			),
		)

		service.recalculateAll()

		verify(queries).updateRuleCoverageStatus(2, CheckRunRuleCoverageStatus.FAILED)
	}

	@Test
	fun `marks run n slash a when previous run is not completed`() {
		val service = service(previousChecks = 1)
		whenever(queries.loadCheckRunsForCoverage()).thenReturn(
			listOf(
				run(1, CheckRunStatus.TIMED_OUT, "2026-07-01T10:00:00Z"),
				run(2, CheckRunStatus.COMPLETED, "2026-07-01T10:05:00Z"),
			),
		)
		whenever(queries.loadEnabledRuleIds()).thenReturn(setOf(10L))
		whenever(queries.loadMatchedRuleIdsByRun()).thenReturn(mapOf(2L to setOf(10L)))

		service.recalculateAll()

		verify(queries).updateRuleCoverageStatus(2, null)
	}

	@Test
	fun `recalculates all statuses on startup`() {
		val service = service(previousChecks = 0)
		whenever(queries.loadCheckRunsForCoverage()).thenReturn(emptyList())
		whenever(queries.loadEnabledRuleIds()).thenReturn(emptySet())
		whenever(queries.loadMatchedRuleIdsByRun()).thenReturn(emptyMap())

		service.recalculateAllOnStartup()

		verify(queries).loadCheckRunsForCoverage()
		verify(queries).loadEnabledRuleIds()
		verify(queries).loadMatchedRuleIdsByRun()
	}

	private fun service(previousChecks: Int) = CheckRunRuleCoverageService(
		queries = queries,
		properties = CheckProperties(ruleCoveragePreviousChecks = previousChecks),
		transactionOperations = transactionOperations,
	)

	private fun run(id: Long, status: CheckRunStatus, startedAt: String) =
		CheckRunCoverageRow(
			id = id,
			status = status,
			startedAt = Instant.parse(startedAt),
		)
}
