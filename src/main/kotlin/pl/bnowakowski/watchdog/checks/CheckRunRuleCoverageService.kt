// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 https://bnowakowski.pl

package pl.bnowakowski.watchdog.checks

import java.util.ArrayDeque
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pl.bnowakowski.watchdog.domain.CheckRunRuleCoverageStatus
import pl.bnowakowski.watchdog.domain.CheckRunStatus

@Service
class CheckRunRuleCoverageService(
	private val queries: CheckRunQueries,
	private val properties: CheckProperties,
	private val transactionOperations: TransactionOperations,
) {
	private val logger = LoggerFactory.getLogger(javaClass)

	fun recalculateAll() {
		val windowSize = properties.ruleCoveragePreviousChecks + 1
		transactionOperations.executeWithoutResult {
			val runs = queries.loadCheckRunsForCoverage()
			val enabledRuleIds = queries.loadEnabledRuleIds()
			val matchedRuleIdsByRun = queries.loadMatchedRuleIdsByRun()
			val window = ArrayDeque<CheckRunCoverageRow>(windowSize)

			runs.forEach { run ->
				window.addLast(run)
				if (window.size > windowSize) {
					window.removeFirst()
				}
				val status = evaluateWindow(window, windowSize, enabledRuleIds, matchedRuleIdsByRun)
				queries.updateRuleCoverageStatus(run.id, status)
			}
		}
	}

	@EventListener(ApplicationReadyEvent::class)
	@Order(Ordered.HIGHEST_PRECEDENCE + 1)
	fun recalculateAllOnStartup() {
		recalculateAll()
		logger.info(
			"Recalculated check run rule coverage statuses using current + {} previous completed checks",
			properties.ruleCoveragePreviousChecks,
		)
	}

	private fun evaluateWindow(
		window: ArrayDeque<CheckRunCoverageRow>,
		windowSize: Int,
		enabledRuleIds: Set<Long>,
		matchedRuleIdsByRun: Map<Long, Set<Long>>,
	): CheckRunRuleCoverageStatus? {
		if (window.size < windowSize) {
			return null
		}
		val currentRun = window.last()
		if (currentRun.status != CheckRunStatus.COMPLETED) {
			return null
		}
		if (window.take(window.size - 1).any { it.status != CheckRunStatus.COMPLETED }) {
			return null
		}
		val coveredRuleIds = buildSet {
			window.forEach { run -> addAll(matchedRuleIdsByRun[run.id].orEmpty()) }
		}
		return if (coveredRuleIds.containsAll(enabledRuleIds)) {
			CheckRunRuleCoverageStatus.PASSED
		} else {
			CheckRunRuleCoverageStatus.FAILED
		}
	}
}
