package pl.bnowakowski.watchdog.checks

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.springframework.stereotype.Component
import pl.bnowakowski.watchdog.domain.CheckRunTriggerType

@Component
class CheckRunProgressTracker {
	private val current = AtomicReference<CheckRunProgress?>(null)
	private val finishListeners = CopyOnWriteArrayList<(Long) -> Unit>()
	private val progressListeners = CopyOnWriteArrayList<(CheckRunProgress?) -> Unit>()

	fun start(
		checkRunId: Long,
		triggerType: CheckRunTriggerType,
		deviceNames: List<String>,
		startedAt: Instant,
	) {
		current.set(
			CheckRunProgress(
				checkRunId = checkRunId,
				triggerType = triggerType,
				totalDevices = deviceNames.size,
				deviceNames = deviceNames,
				evaluatedDeviceNames = emptyList(),
				persistedDeviceNames = emptyList(),
				currentDeviceName = null,
				stage = CheckRunProgressStage.PREPARING,
				waitingFor = null,
				retryState = null,
				startedAt = startedAt,
			),
		)
		notifyProgressListeners()
	}

	fun stage(
		stage: CheckRunProgressStage,
		currentDeviceName: String? = null,
		waitingFor: String? = null,
		retryState: CheckRunRetryState? = null,
	) {
		current.updateAndGet { progress ->
			progress?.copy(
				stage = stage,
				currentDeviceName = currentDeviceName ?: progress.currentDeviceName,
				waitingFor = waitingFor,
				retryState = retryState,
			)
		}
		notifyProgressListeners()
	}

	fun evaluating(deviceName: String) {
		current.updateAndGet { progress ->
			progress?.copy(
				stage = CheckRunProgressStage.RESOLVING_RULES,
				currentDeviceName = deviceName,
				waitingFor = null,
				retryState = null,
			)
		}
		notifyProgressListeners()
	}

	fun evaluationCompleted(deviceName: String) {
		current.updateAndGet { progress ->
			progress?.copy(
				evaluatedDeviceNames = (progress.evaluatedDeviceNames + deviceName).distinct(),
				currentDeviceName = deviceName,
				waitingFor = null,
				retryState = null,
			)
		}
		notifyProgressListeners()
	}

	fun waiting(
		waitingFor: String,
		currentDeviceName: String? = null,
		retryState: CheckRunRetryState? = null,
	) {
		current.updateAndGet { progress ->
			progress?.copy(
				stage = CheckRunProgressStage.WAITING,
				currentDeviceName = currentDeviceName ?: progress.currentDeviceName,
				waitingFor = waitingFor,
				retryState = retryState,
			)
		}
		notifyProgressListeners()
	}

	fun persisting(deviceName: String) {
		current.updateAndGet { progress ->
			progress?.copy(
				stage = CheckRunProgressStage.PERSISTING_RESULTS,
				currentDeviceName = deviceName,
				waitingFor = null,
				retryState = null,
			)
		}
		notifyProgressListeners()
	}

	fun persistenceCompleted(deviceName: String) {
		current.updateAndGet { progress ->
			progress?.copy(
				stage = CheckRunProgressStage.PERSISTING_RESULTS,
				currentDeviceName = deviceName,
				persistedDeviceNames = (progress.persistedDeviceNames + deviceName).distinct(),
				waitingFor = null,
				retryState = null,
			)
		}
		notifyProgressListeners()
	}

	fun finish(checkRunId: Long) {
		current.updateAndGet { progress ->
			progress?.takeUnless { it.checkRunId == checkRunId }
		}
		notifyProgressListeners()
		finishListeners.forEach { it(checkRunId) }
	}

	fun snapshot(): CheckRunProgress? =
		current.get()

	fun addFinishListener(listener: (Long) -> Unit): AutoCloseable {
		finishListeners.add(listener)
		return AutoCloseable { finishListeners.remove(listener) }
	}

	fun addProgressListener(listener: (CheckRunProgress?) -> Unit): AutoCloseable {
		progressListeners.add(listener)
		return AutoCloseable { progressListeners.remove(listener) }
	}

	private fun notifyProgressListeners() {
		val snapshot = current.get()
		progressListeners.forEach { it(snapshot) }
	}
}

data class CheckRunProgress(
	val checkRunId: Long,
	val triggerType: CheckRunTriggerType,
	val totalDevices: Int,
	val deviceNames: List<String>,
	val evaluatedDeviceNames: List<String>,
	val persistedDeviceNames: List<String>,
	val currentDeviceName: String?,
	val stage: CheckRunProgressStage,
	val waitingFor: String?,
	val retryState: CheckRunRetryState?,
	val startedAt: Instant,
) {
	val visibleProgressDevices: Int
		get() = maxOf(evaluatedDevices, persistedDevices)

	val fraction: Double
		get() = if (totalDevices == 0) 0.0 else visibleProgressDevices.toDouble() / totalDevices.toDouble()

	val evaluatedDevices: Int
		get() = evaluatedDeviceNames.size

	val persistedDevices: Int
		get() = persistedDeviceNames.size

	val pendingDeviceNames: List<String>
		get() = deviceNames.filterNot { persistedDeviceNames.contains(it) }
}

enum class CheckRunProgressStage {
	PREPARING,
	RESOLVING_RULES,
	WAITING,
	PERSISTING_RESULTS,
	CLEANUP,
}

data class CheckRunRetryState(
	val category: CheckRunRetryCategory,
	val currentAttempt: Int,
	val totalAttempts: Int,
	val currentTimeout: Duration,
)

enum class CheckRunRetryCategory {
	ACTIVE_CHECK,
	MISSING_PROPERTY_REFRESH,
}
