package pl.bnowakowski.watchdog.ui

import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.html.H2
import com.vaadin.flow.component.notification.Notification
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.textfield.PasswordField
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.router.Route
import com.vaadin.flow.server.auth.AnonymousAllowed
import pl.bnowakowski.watchdog.notifications.NotificationPreferenceInput
import pl.bnowakowski.watchdog.notifications.NotificationPreferenceService
import pl.bnowakowski.watchdog.notifications.NotificationQueries
import pl.bnowakowski.watchdog.security.CurrentAppUserService

@Route("notifications", layout = MainLayout::class)
@AnonymousAllowed
class NotificationsView(
	private val uiQueries: UiQueries,
	private val notificationQueries: NotificationQueries,
	private val preferenceService: NotificationPreferenceService,
	private val currentAppUserService: CurrentAppUserService,
) : VerticalLayout() {
	private val authenticated = currentAppUserService.isAuthenticated()
	init {
		setSizeFull()
		val appUserId = if (authenticated) currentAppUserService.currentAppUserId() else null
		val preference = appUserId?.let(notificationQueries::findPushoverPreference)
		val userKey = PasswordField("Pushover user key").apply {
			isVisible = authenticated
			placeholder = preference?.pushoverUserKeySuffix?.let { "Saved key ending in $it" } ?: ""
		}
		val devices = TextField("Device targets").apply {
			isVisible = authenticated
			value = preference?.pushoverDevices?.joinToString(", ").orEmpty()
		}
		val importDevices = Button("Import devices from Pushover") {
			runCatching {
				preferenceService.importPushoverDevices(userKey.value)
			}.onSuccess { importedDevices ->
				devices.value = importedDevices.joinToString(", ")
				Notification.show("Imported ${importedDevices.size} Pushover devices")
			}.onFailure {
				Notification.show("Could not import Pushover devices: ${it.message}")
			}
		}.apply { isVisible = authenticated }
		val recovery = Checkbox("Recovery notifications").apply {
			isVisible = authenticated
			value = preference?.notifyRecoveryEnabled ?: true
		}
		val mismatch = Checkbox("Mismatch notifications").apply {
			isVisible = authenticated
			value = preference?.notifyMismatchEnabled ?: true
		}
		val lowBattery = Checkbox("Low battery notifications").apply {
			isVisible = authenticated
			value = preference?.notifyLowBatteryEnabled ?: true
		}
		val offlineStale = Checkbox("Offline / stale notifications").apply {
			isVisible = authenticated
			value = preference?.notifyOfflineStaleEnabled ?: true
		}
		val fixSuccess = Checkbox("Fix success notifications").apply {
			isVisible = authenticated
			value = preference?.notifyFixSuccessEnabled ?: true
		}
		val fixFailure = Checkbox("Fix failure notifications").apply {
			isVisible = authenticated
			value = preference?.notifyFixFailureEnabled ?: true
		}
		val save = Button("Save Pushover") {
			runCatching {
				preferenceService.savePushoverPreference(
					appUserId = requireNotNull(appUserId),
					input = NotificationPreferenceInput(
						pushoverUserKey = userKey.value,
						pushoverDevices = listOf(devices.value),
						notifyMismatchEnabled = mismatch.value,
						notifyLowBatteryEnabled = lowBattery.value,
						notifyOfflineStaleEnabled = offlineStale.value,
						notifyRecoveryEnabled = recovery.value,
						notifyFixSuccessEnabled = fixSuccess.value,
						notifyFixFailureEnabled = fixFailure.value,
					),
				)
			}.onSuccess {
				userKey.clear()
				userKey.placeholder = "Saved key ending in ${it.pushoverUserKeySuffix}"
				Notification.show("Pushover preferences saved")
			}.onFailure {
				Notification.show("Could not save Pushover preferences: ${it.message}")
			}
		}.apply { isVisible = authenticated }
		val grid = Grid(NotificationRow::class.java, false).apply {
			addColumn(UiDateTimes.relativeRenderer<NotificationRow> { it.createdAt }).setHeader("Created")
			addColumn(NotificationRow::status).setHeader("Status")
			addColumn(NotificationRow::severity).setHeader("Severity")
			addColumn { it.deviceName ?: it.deviceId?.toString() ?: "-" }.setHeader("Device")
			addColumn { it.ruleId?.toString() ?: "-" }.setHeader("Rule")
			addColumn(NotificationRow::message).setHeader("Message")
			setItems(uiQueries.recentNotifications())
			setSizeFull()
		}
		add(
			H2("Pushover"),
			userKey,
			HorizontalLayout(devices, importDevices),
			mismatch,
			lowBattery,
			offlineStale,
			recovery,
			fixSuccess,
			fixFailure,
			save,
			H2("History"),
			grid,
		)
		expand(grid)
	}
}
