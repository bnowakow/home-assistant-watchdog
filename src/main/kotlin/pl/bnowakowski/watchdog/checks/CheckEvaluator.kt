// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 https://bnowakowski.pl

package pl.bnowakowski.watchdog.checks

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.lang.Math.multiplyExact
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import pl.bnowakowski.watchdog.domain.ComparisonOperator
import pl.bnowakowski.watchdog.domain.Criticality
import pl.bnowakowski.watchdog.domain.Device
import pl.bnowakowski.watchdog.domain.DeviceCheckStatus
import pl.bnowakowski.watchdog.domain.PowerSource
import pl.bnowakowski.watchdog.domain.ProviderType
import pl.bnowakowski.watchdog.domain.RuleCheckStatus
import pl.bnowakowski.watchdog.domain.RuleType
import pl.bnowakowski.watchdog.provider.DeviceProvider
import pl.bnowakowski.watchdog.provider.DeviceProviderRegistry
import pl.bnowakowski.watchdog.provider.DeviceSnapshot
import pl.bnowakowski.watchdog.provider.UnknownDeviceProviderException
import pl.bnowakowski.watchdog.rules.EffectiveRule
import pl.bnowakowski.watchdog.rules.EffectiveRuleStatus
import pl.bnowakowski.watchdog.rules.EffectiveRulesView
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

@Service
class CheckEvaluator(
	private val providerRegistry: DeviceProviderRegistry,
	private val properties: CheckProperties,
	private val progressTracker: CheckRunProgressTracker,
	private val clock: Clock = Clock.systemUTC(),
	private val sleeper: CheckRetrySleeper = ThreadCheckRetrySleeper,
) {
	private val logger = LoggerFactory.getLogger(javaClass)

	fun evaluate(view: EffectiveRulesView): EvaluatedDeviceCheck {
		return evaluateAll(listOf(view)).single()
	}

	fun evaluateAll(views: List<EffectiveRulesView>): List<EvaluatedDeviceCheck> {
		val providerBindings = views.associateWith { view -> provider(view.device) }
		val activeResults = mutableMapOf<EffectiveRulesView, ActiveCheckReadResult>()
		providerBindings.entries
			.groupBy({ it.value }, { it.key })
			.forEach { (provider, providerViews) ->
				if (provider != null && provider.confirmsActiveCheckUpdates()) {
					activeResults.putAll(triggerAndReadSnapshots(provider, providerViews))
				}
			}
		val snapshots = mutableMapOf<EffectiveRulesView, DeviceSnapshot>()
		providerBindings.entries
			.groupBy({ it.value }, { it.key })
			.forEach { (provider, providerViews) ->
				if (provider != null) {
					val initialSnapshots = providerViews.associateWith { view ->
						activeResults[view]?.snapshot ?: provider.readSnapshot(view.device)
					}
					snapshots.putAll(readSnapshotsWithMissingPropertyRetries(provider, initialSnapshots))
				}
			}

		return views.map { view ->
			val device = view.device
			val checkedAt = clock.instant()
			val provider = providerBindings[view]
				?: return@map missingProviderResult(view, checkedAt)
			val activeCheckResult = activeResults[view]
			if (activeCheckResult != null && !activeCheckResult.refreshed) {
				return@map EvaluatedDeviceCheck(
					device = device,
					status = DeviceCheckStatus.NOT_RECEIVED,
					snapshot = activeCheckResult.snapshot,
					checkedAt = checkedAt,
					ruleResults = view.rules.map {
						EvaluatedRuleCheck(
							effectiveRule = it,
							status = RuleCheckStatus.ERROR,
							message = activeCheckResult.message,
						)
					},
					message = activeCheckResult.message,
				)
			}

			val adjustedSnapshot = requireNotNull(snapshots[view]).adjustHomeAssistantUnavailable(device)
			if (!adjustedSnapshot.available) {
				val message = "Active check received no usable available device state."
				return@map EvaluatedDeviceCheck(
					device = device,
					status = DeviceCheckStatus.OFFLINE,
					snapshot = adjustedSnapshot,
					checkedAt = checkedAt,
					ruleResults = view.rules.map {
						EvaluatedRuleCheck(
							effectiveRule = it,
							status = RuleCheckStatus.ERROR,
							message = message,
						)
					},
					message = message,
				)
			}
			val ruleResults = view.rules.map { evaluateRule(it, adjustedSnapshot) }
			val deviceStatus = deviceStatus(adjustedSnapshot, ruleResults)

			EvaluatedDeviceCheck(
				device = device,
				status = deviceStatus,
				snapshot = adjustedSnapshot,
				checkedAt = checkedAt,
				ruleResults = ruleResults,
			)
		}
	}

	private fun provider(device: Device): DeviceProvider? =
		try {
			providerRegistry.providerFor(device.providerType)
		} catch (_: UnknownDeviceProviderException) {
			null
		}

	private fun readSnapshotsWithMissingPropertyRetries(
		provider: DeviceProvider,
		initialSnapshots: Map<EffectiveRulesView, DeviceSnapshot>,
	): Map<EffectiveRulesView, DeviceSnapshot> {
		var snapshots = initialSnapshots.toMutableMap()
		repeat(properties.missingPropertyRetryCount) {
			val refreshRequests = snapshots.mapNotNull { (view, snapshot) ->
				val missingProperties = missingCheckedProperties(snapshot, view.activeRules)
				if (missingProperties.isEmpty()) {
					null
				} else {
					view.device to missingProperties
				}
			}.toMap()
			if (refreshRequests.isEmpty()) {
				return snapshots
			}
			val retryDelay = missingPropertyRetryDelay(it)
			progressTracker.waiting(
				waitingFor =
					"Refreshing missing provider properties " +
						"(retry ${it + 1}/${properties.missingPropertyRetryCount}; delay ${formatDuration(retryDelay)})",
				currentDeviceName = refreshRequests.keys.firstOrNull()?.displayName,
				retryState = CheckRunRetryState(
					category = CheckRunRetryCategory.MISSING_PROPERTY_REFRESH,
					currentAttempt = it + 1,
					totalAttempts = properties.missingPropertyRetryCount,
					currentTimeout = retryDelay,
				),
			)
			runCatching { provider.refreshProperties(refreshRequests) }
			sleeper.sleep(retryDelay)
			refreshRequests.keys.forEach { device ->
				val view = snapshots.keys.first { it.device == device }
				snapshots[view] = provider.readSnapshot(device)
			}
		}
		return snapshots
	}

	private fun triggerAndReadSnapshots(
		provider: DeviceProvider,
		views: List<EffectiveRulesView>,
	): Map<EffectiveRulesView, ActiveCheckReadResult> {
		val baselineSnapshots = views.associateWith { provider.readSnapshot(it.device) }
		val pendingViews = views.toMutableSet()
		val results = mutableMapOf<EffectiveRulesView, ActiveCheckReadResult>()
		val attempts = buildActiveCheckAttempts()
		logger.info(
			"Starting active check batch for provider={} devices={} attempts={} pollInterval={}",
			provider.providerType,
			views.size,
			attempts.joinToString { formatDuration(it) },
			formatDuration(properties.activeCheckPollInterval),
		)
		attempts.forEach { timeout ->
			if (pendingViews.isEmpty()) {
				return@forEach
			}
			val pendingDeviceNames = pendingViews.map { it.device.displayName }
			progressTracker.waiting(
				waitingFor =
					"Waiting for ${provider.providerType} active check updates " +
						"(retry ${attempts.indexOf(timeout) + 1}/${attempts.size}; timeout ${formatDuration(timeout)}; " +
						"pending ${pendingDeviceNames.joinToString()})",
				retryState = CheckRunRetryState(
					category = CheckRunRetryCategory.ACTIVE_CHECK,
					currentAttempt = attempts.indexOf(timeout) + 1,
					totalAttempts = attempts.size,
					currentTimeout = timeout,
				),
			)
			runCatching { provider.triggerActiveChecks(pendingViews.map { it.device }) }
			val refreshedSnapshots = awaitSnapshotUpdates(
				provider = provider,
				baselines = pendingViews.associateWith {
					baselineSnapshots.getValue(it).receivedAt ?: baselineSnapshots.getValue(it).lastSeenAt
				},
				timeout = timeout,
			)
			if (refreshedSnapshots.isNotEmpty()) {
				logger.info(
					"Active check attempt succeeded for provider={} timeout={} refreshed={}/{} devices={}",
					provider.providerType,
					formatDuration(timeout),
					refreshedSnapshots.size,
					pendingViews.size,
					refreshedSnapshots.keys.joinToString { it.device.displayName },
				)
			}
			val timedOutNames = pendingDeviceNames.filterNot { deviceName ->
				refreshedSnapshots.keys.any { it.device.displayName == deviceName }
			}
			if (timedOutNames.isNotEmpty()) {
				logger.info(
					"Active check attempt timed out for provider={} timeout={} pending={}",
					provider.providerType,
					formatDuration(timeout),
					timedOutNames.joinToString(),
				)
			}
			refreshedSnapshots.forEach { (view, snapshot) ->
				results[view] = ActiveCheckReadResult(
					refreshed = true,
					snapshot = snapshot,
					message = null,
				)
			}
			pendingViews.removeAll(refreshedSnapshots.keys)
		}
		pendingViews.forEach { view ->
			results[view] = ActiveCheckReadResult(
				refreshed = false,
				snapshot = baselineSnapshots.getValue(view),
				message = activeCheckNotReceivedMessage(attempts),
			)
		}
		if (pendingViews.isNotEmpty()) {
			logger.warn(
				"Active check batch failed for provider={} devices={} attempts={} lastSeen={}",
				provider.providerType,
				pendingViews.joinToString { it.device.displayName },
				attempts.joinToString { formatDuration(it) },
				pendingViews.joinToString { view ->
					"${view.device.displayName}:${baselineSnapshots.getValue(view).lastSeenAt ?: "null"}"
				},
			)
		}
		progressTracker.stage(CheckRunProgressStage.WAITING, waitingFor = "Evaluating provider snapshots")
		return results
	}

	private fun awaitSnapshotUpdates(
		provider: DeviceProvider,
		baselines: Map<EffectiveRulesView, Instant?>,
		timeout: Duration,
	): Map<EffectiveRulesView, DeviceSnapshot> {
		val deadline = clock.instant().plus(timeout)
		val pendingViews = baselines.keys.toMutableSet()
		val refreshedSnapshots = mutableMapOf<EffectiveRulesView, DeviceSnapshot>()
		while (true) {
			pendingViews.forEach { view ->
				val snapshot = provider.readSnapshot(view.device)
				if (isUpdated(snapshot.receivedAt ?: snapshot.lastSeenAt, baselines.getValue(view))) {
					refreshedSnapshots[view] = snapshot
				}
			}
			pendingViews.removeAll(refreshedSnapshots.keys)
			if (pendingViews.isEmpty()) {
				return refreshedSnapshots
			}
			if (!clock.instant().isBefore(deadline)) {
				return refreshedSnapshots
			}
			sleeper.sleep(properties.activeCheckPollInterval)
		}
	}

	private fun missingPropertyRetryDelay(attempt: Int): Duration =
		Duration.ofSeconds(
			multiplyExact(
				properties.missingPropertyRetryDelaySeconds,
				power(properties.missingPropertyRetryBackoffMultiplier, attempt),
			),
		)

	private fun isUpdated(current: Instant?, baseline: Instant?): Boolean =
		when {
			current == null -> false
			baseline == null -> true
			else -> current.isAfter(baseline)
		}

	private fun buildActiveCheckAttempts(): List<Duration> =
		(0..properties.activeCheckRetryCount).map { attempt ->
			Duration.ofMillis(
				multiplyExact(
					properties.activeCheckWaitTimeout.toMillis(),
					power(properties.activeCheckBackoffMultiplier, attempt),
				),
			)
		}

	private fun power(base: Long, exponent: Int): Long {
		var result = 1L
		repeat(exponent) {
			result = multiplyExact(result, base)
		}
		return result
	}

	private fun activeCheckNotReceivedMessage(attempts: List<Duration>): String =
		"Active check did not receive a fresh device update after ${attempts.size} attempts " +
			"(${attempts.joinToString { formatDuration(it) }})."

	private fun missingProviderResult(
		view: EffectiveRulesView,
		checkedAt: Instant,
	): EvaluatedDeviceCheck {
		val device = view.device
		return EvaluatedDeviceCheck(
			device = device,
			status = DeviceCheckStatus.UNKNOWN,
			snapshot = null,
			checkedAt = checkedAt,
			ruleResults = view.rules.map {
				EvaluatedRuleCheck(
					effectiveRule = it,
					status = RuleCheckStatus.ERROR,
					message = "No provider registered for ${device.providerType}",
				)
			},
			message = "No provider registered for ${device.providerType}",
		)
	}

	private fun missingCheckedProperties(
		snapshot: DeviceSnapshot,
		activeRules: List<EffectiveRule>,
	): Set<String> =
		activeRules.mapNotNull { rule ->
			when (rule.rule.ruleType) {
				RuleType.DESIRED_PROPERTY -> rule.propertyKey
					?.propertyPath
					?.takeIf { propertyValue(snapshot, it) == null }
				RuleType.BATTERY_THRESHOLD -> (rule.rule.propertyPath ?: "battery")
					.takeIf { snapshot.batteryLevel == null && propertyValue(snapshot, it) == null }
				RuleType.AVAILABILITY,
				RuleType.FRESHNESS,
				-> null
			}
		}.toSet()

	private fun evaluateRule(
		effectiveRule: EffectiveRule,
		snapshot: DeviceSnapshot,
	): EvaluatedRuleCheck {
		if (effectiveRule.status != EffectiveRuleStatus.ACTIVE) {
			return EvaluatedRuleCheck(
				effectiveRule = effectiveRule,
				status = RuleCheckStatus.SKIPPED,
				message = effectiveRule.reason,
			)
		}

		return when (effectiveRule.rule.ruleType) {
			RuleType.AVAILABILITY -> evaluateAvailability(effectiveRule, snapshot)
			RuleType.FRESHNESS -> evaluateFreshness(effectiveRule, snapshot)
			RuleType.BATTERY_THRESHOLD -> evaluateBattery(effectiveRule, snapshot)
			RuleType.DESIRED_PROPERTY -> evaluateDesiredProperty(effectiveRule, snapshot)
		}
	}

	private fun evaluateAvailability(
		rule: EffectiveRule,
		snapshot: DeviceSnapshot,
	): EvaluatedRuleCheck =
		EvaluatedRuleCheck(
			effectiveRule = rule,
			status = if (snapshot.available) RuleCheckStatus.MATCH else RuleCheckStatus.MISMATCH,
			actualValue = JsonNodeFactory.instance.booleanNode(snapshot.available),
			expectedValue = JsonNodeFactory.instance.booleanNode(true),
			message = if (snapshot.available) null else "Device is unavailable",
		)

	private fun evaluateFreshness(
		rule: EffectiveRule,
		snapshot: DeviceSnapshot,
	): EvaluatedRuleCheck {
		val lastSeenAt = snapshot.lastSeenAt
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				message = "Snapshot does not contain last seen time",
			)
		val staleAfter = staleThreshold(rule.device)
		val age = Duration.between(lastSeenAt, snapshot.observedAt)
		val fresh = age <= staleAfter
		return EvaluatedRuleCheck(
			effectiveRule = rule,
			status = if (fresh) RuleCheckStatus.MATCH else RuleCheckStatus.MISMATCH,
			actualValue = JsonNodeFactory.instance.numberNode(age.seconds),
			expectedValue = JsonNodeFactory.instance.numberNode(staleAfter.seconds),
			message = if (fresh) null else "Device state is stale for ${age.seconds} seconds",
		)
	}

	private fun evaluateBattery(
		rule: EffectiveRule,
		snapshot: DeviceSnapshot,
	): EvaluatedRuleCheck {
		val actual = snapshot.batteryLevel
			?: propertyValue(snapshot, rule.rule.propertyPath ?: "battery")?.takeIf { it.isNumber }?.doubleValue()
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				expectedValue = rule.rule.desiredValue,
				message = "Snapshot does not contain battery level",
			)
		val expected = rule.rule.desiredValue?.takeIf { it.isNumber }?.doubleValue()
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				actualValue = JsonNodeFactory.instance.numberNode(actual),
				message = "Battery rule does not contain a numeric threshold",
			)
		val matches = compareNumbers(actual, expected, rule.rule.comparisonOperator)
		return EvaluatedRuleCheck(
			effectiveRule = rule,
			status = if (matches) RuleCheckStatus.MATCH else RuleCheckStatus.MISMATCH,
			actualValue = JsonNodeFactory.instance.numberNode(actual),
			expectedValue = rule.rule.desiredValue,
			message = if (matches) null else "Battery level $actual does not satisfy ${rule.rule.comparisonOperator} $expected",
		)
	}

	private fun evaluateDesiredProperty(
		rule: EffectiveRule,
		snapshot: DeviceSnapshot,
	): EvaluatedRuleCheck {
		val propertyPath = rule.propertyKey?.propertyPath
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				expectedValue = rule.rule.desiredValue,
				message = "Desired-property rule has no property path",
			)
		val actual = propertyValue(snapshot, propertyPath)
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				expectedValue = rule.rule.desiredValue,
				message = "Snapshot does not contain $propertyPath after retries",
			)
		val expected = rule.rule.desiredValue
			?: return EvaluatedRuleCheck(
				effectiveRule = rule,
				status = RuleCheckStatus.ERROR,
				actualValue = actual,
				message = "Desired-property rule has no expected value",
			)
		val matches = compareJson(actual, expected, rule.rule.comparisonOperator)
		return EvaluatedRuleCheck(
			effectiveRule = rule,
			status = if (matches) RuleCheckStatus.MATCH else RuleCheckStatus.MISMATCH,
			actualValue = actual,
			expectedValue = expected,
			message = if (matches) null else desiredPropertyMismatchMessage(propertyPath, rule.rule.comparisonOperator, expected, actual),
		)
	}

	private fun desiredPropertyMismatchMessage(
		propertyPath: String,
		operator: ComparisonOperator,
		expected: JsonNode,
		actual: JsonNode,
	): String =
		"Value at $propertyPath does not satisfy $operator; expected ${expected.toJsonString()}, received ${actual.toJsonString()}"

	private fun JsonNode.toJsonString(): String = toString()

	private fun propertyValue(snapshot: DeviceSnapshot, propertyPath: String): JsonNode? {
		snapshot.properties.entries
			.firstOrNull { it.key.propertyPath == propertyPath }
			?.let { return it.value.presentValue() }

		return propertyPath.split('.').fold(snapshot.payload as JsonNode?) { node, part ->
			node?.get(part)
		}.presentValue()
	}

	private fun JsonNode?.presentValue(): JsonNode? =
		this?.takeUnless { it.isNull }

	private fun compareJson(
		actual: JsonNode,
		expected: JsonNode,
		operator: ComparisonOperator,
	): Boolean =
		when {
			actual.isNumber && expected.isNumber -> compareNumbers(actual.doubleValue(), expected.doubleValue(), operator)
			actual.isBoolean && expected.isBoolean -> compareComparable(actual.booleanValue(), expected.booleanValue(), operator)
			else -> compareComparable(actual, expected, operator)
		}

	private fun <T> compareComparable(
		actual: T,
		expected: T,
		operator: ComparisonOperator,
	): Boolean =
		when (operator) {
			ComparisonOperator.EQUALS -> actual == expected
			ComparisonOperator.NOT_EQUALS -> actual != expected
			else -> false
		}

	private fun compareNumbers(
		actual: Double,
		expected: Double,
		operator: ComparisonOperator,
	): Boolean =
		when (operator) {
			ComparisonOperator.EQUALS -> actual == expected
			ComparisonOperator.NOT_EQUALS -> actual != expected
			ComparisonOperator.GREATER_THAN -> actual > expected
			ComparisonOperator.GREATER_THAN_OR_EQUAL -> actual >= expected
			ComparisonOperator.LESS_THAN -> actual < expected
			ComparisonOperator.LESS_THAN_OR_EQUAL -> actual <= expected
		}

	private fun staleThreshold(device: Device): Duration =
		Duration.ofSeconds(
			when {
				device.criticality == Criticality.CRITICAL -> properties.staleCriticalSeconds
				device.powerSource == PowerSource.BATTERY -> properties.staleBatterySeconds
				else -> properties.staleMainsSeconds
			},
		)

	private fun deviceStatus(
		snapshot: DeviceSnapshot,
		ruleResults: List<EvaluatedRuleCheck>,
	): DeviceCheckStatus =
		when {
			!snapshot.available -> DeviceCheckStatus.OFFLINE
			ruleResults.any { it.status == RuleCheckStatus.ERROR || it.status == RuleCheckStatus.MISMATCH } -> DeviceCheckStatus.DEGRADED
			ruleResults.any { it.status == RuleCheckStatus.SKIPPED } -> DeviceCheckStatus.UNKNOWN
			else -> DeviceCheckStatus.HEALTHY
		}

	private fun DeviceSnapshot.adjustHomeAssistantUnavailable(device: Device): DeviceSnapshot {
		if (device.providerType != ProviderType.HOME_ASSISTANT) {
			return this
		}
		val state = payload["state"]?.asText()
		return if (state == "unavailable") copy(available = false) else this
	}

	private fun formatDuration(duration: Duration): String {
		val millis = duration.toMillis()
		return if (millis < 1_000) {
			"$millis ms"
		} else {
			"${duration.seconds} s"
		}
	}

	private data class ActiveCheckReadResult(
		val refreshed: Boolean,
		val snapshot: DeviceSnapshot,
		val message: String?,
	)
}

fun interface CheckRetrySleeper {
	fun sleep(duration: Duration)
}

object ThreadCheckRetrySleeper : CheckRetrySleeper {
	override fun sleep(duration: Duration) {
		if (!duration.isZero && !duration.isNegative) {
			Thread.sleep(duration.toMillis())
		}
	}
}
