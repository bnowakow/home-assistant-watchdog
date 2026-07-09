package pl.bnowakowski.watchdog.ui

import java.time.Duration
import com.vaadin.flow.component.AttachEvent
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.Key
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.html.Div
import com.vaadin.flow.component.html.H2
import com.vaadin.flow.component.html.H3
import com.vaadin.flow.component.html.Pre
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.notification.Notification
import com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.shared.Tooltip
import com.vaadin.flow.component.textfield.IntegerField
import com.vaadin.flow.data.renderer.ComponentRenderer
import com.vaadin.flow.router.Route
import com.vaadin.flow.server.auth.AnonymousAllowed
import pl.bnowakowski.watchdog.checks.CheckRunBackgroundRunner
import pl.bnowakowski.watchdog.checks.CheckRunProgress
import pl.bnowakowski.watchdog.checks.CheckRunRetryCategory
import pl.bnowakowski.watchdog.checks.CheckRunProgressStage
import pl.bnowakowski.watchdog.checks.CheckRunProgressTracker
import pl.bnowakowski.watchdog.checks.CheckRunStartResult
import pl.bnowakowski.watchdog.domain.CheckRunStatus
import pl.bnowakowski.watchdog.domain.CheckRunTriggerType
import pl.bnowakowski.watchdog.domain.CheckRunRuleCoverageStatus
import pl.bnowakowski.watchdog.domain.RuleCheckStatus
import pl.bnowakowski.watchdog.security.CurrentAppUserService
import tools.jackson.databind.JsonNode

@Route("checks", layout = MainLayout::class)
@AnonymousAllowed
class ChecksView(
	private val uiQueries: UiQueries,
	private val checkRunBackgroundRunner: CheckRunBackgroundRunner,
	private val progressTracker: CheckRunProgressTracker,
	private val currentAppUserService: CurrentAppUserService,
) : VerticalLayout() {
	private val authenticated = currentAppUserService.isAuthenticated()
	private val runsPageSize = 10
	private val grid = Grid(CheckRunRow::class.java, false)
	private val previousPageButton = Button("Previous") { changeRunsPage(-1) }
	private val nextPageButton = Button("Next") { changeRunsPage(1) }
	private val pageIndicator = Span()
	private val pageNumberField = IntegerField().apply {
		label = "Page"
		min = 1
		step = 1
		isStepButtonsVisible = false
		value = 1
		width = "7rem"
		addKeyDownListener(Key.ENTER, { jumpToRunsPage() })
	}
	private val goToPageButton = Button("Go") { jumpToRunsPage() }
	private val runsPager = HorizontalLayout(previousPageButton, pageIndicator, pageNumberField, goToPageButton, nextPageButton)
	private val detail = VerticalLayout()
	private val emptyState = Span("No checks have run yet.")
	private val detailTitle = H2()
	private val detailTiming = HorizontalLayout()
	private val detailSummary = HorizontalLayout()
	private val liveProgressContainer = Div()
	private val errorText = Span()
	private val ruleResultsHeader = H3("Rules results")
	private val noRulesText = Span("No rules were evaluated.")
	private val deviceResultsHeader = H3("Device results")
	private val deviceResultsGrid = Grid(CheckRunDeviceResultRow::class.java, false)
	private val ruleResultsGrid = Grid(CheckRunRuleResultRow::class.java, false)
	private var allRuns: List<CheckRunRow> = emptyList()
	private var currentRunsPage = 0
	private var selectedRun: CheckRunRow? = null
	private var finishListener: AutoCloseable? = null
	private var progressListener: AutoCloseable? = null
	private var expandedRuleRows: Set<Long> = emptySet()

	init {
		setSizeFull()
		configureRunsGrid()
		configureRunsPager()
		configureDetailGrids()
		configureDetail()
		val runButton = Button("Run check now") { startManualCheck() }.apply { isVisible = authenticated }
		add(runButton, grid, runsPager, detail)
		expand(detail)
		refresh()
	}

	override fun onAttach(attachEvent: AttachEvent) {
		super.onAttach(attachEvent)
		val ui = attachEvent.ui
		finishListener = progressTracker.addFinishListener {
			ui.access {
				refresh()
				ui.push()
			}
		}
		progressListener = progressTracker.addProgressListener { progress ->
			val shouldRefresh = progress != null || selectedRun?.status == CheckRunStatus.RUNNING
			if (shouldRefresh) {
				ui.access {
					refresh()
					ui.push()
				}
			}
		}
	}

	override fun onDetach(detachEvent: DetachEvent) {
		progressListener?.close()
		progressListener = null
		finishListener?.close()
		finishListener = null
		super.onDetach(detachEvent)
	}

	private fun startManualCheck() {
		if (!currentAppUserService.isAuthenticated()) {
			Notification.show("Log in to run checks manually")
			return
		}
		runCatching { checkRunBackgroundRunner.startCheck(CheckRunTriggerType.MANUAL) }
			.onSuccess {
				when (it) {
					CheckRunStartResult.STARTED -> {
						Notification.show("Check started")
					}
					CheckRunStartResult.ALREADY_RUNNING -> Notification.show("A check is already running")
				}
			}
			.onFailure { Notification.show("Check failed: ${it.message}") }
		refresh()
	}

	private fun configureRunsGrid() {
		grid.addColumn(CheckRunRow::id).setHeader("ID").setAutoWidth(true)
		grid.addColumn(CheckRunRow::triggerType).setHeader("Trigger").setAutoWidth(true)
		grid.addColumn { it.status.name }.setHeader("Status").setAutoWidth(true)
		grid.addColumn(ComponentRenderer { row -> ruleCoverageStatusCell(row.ruleCoverageStatus) }).setHeader("Rule coverage").setAutoWidth(true)
		grid.addColumn(UiDateTimes.relativeRenderer<CheckRunRow> { it.startedAt }).setHeader("Started").setAutoWidth(true)
		grid.addColumn(UiDateTimes.relativeRenderer<CheckRunRow> { it.finishedAt }).setHeader("Finished").setAutoWidth(true)
		grid.addColumn { summaryLabel(it.summary, "healthy", "devices") }.setHeader("Devices")
		grid.addColumn { rulesPassedLabel(it.summary) }.setHeader("Rules passed")
		grid
			.addColumn(ComponentRenderer { row -> tooltipCell(summaryProblems(row.summary), "32rem") })
			.setHeader("Problems")
			.setAutoWidth(true)
			.setFlexGrow(1)
		grid.setHeight("15rem")
		grid.setMinHeight("15rem")
		grid.addSelectionListener { event ->
			event.firstSelectedItem.ifPresent { showRun(it) }
		}
	}

	private fun configureRunsPager() {
		runsPager.setWidthFull()
		runsPager.isPadding = false
		runsPager.defaultVerticalComponentAlignment = Alignment.CENTER
	}

	private fun configureDetailGrids() {
		deviceResultsGrid.addColumn(CheckRunDeviceResultRow::deviceName).setHeader("Device").setAutoWidth(true)
		deviceResultsGrid.addColumn(CheckRunDeviceResultRow::criticality).setHeader("Criticality")
		deviceResultsGrid.addColumn(CheckRunDeviceResultRow::status).setHeader("Status")
		deviceResultsGrid.addColumn(UiDateTimes.relativeRenderer<CheckRunDeviceResultRow> { it.checkedAt }).setHeader("Checked").setAutoWidth(true)
		deviceResultsGrid.addColumn { "${it.matchedRuleCount}/${it.ruleCount}" }.setHeader("Rules passed")
		deviceResultsGrid.addColumn { it.mismatchedRuleCount + it.errorRuleCount }.setHeader("Failed")
		deviceResultsGrid.addColumn(CheckRunDeviceResultRow::skippedRuleCount).setHeader("Skipped")
		deviceResultsGrid.setAllRowsVisible(true)

		ruleResultsGrid
			.addColumn(ComponentRenderer { row -> tooltipCell(row.deviceName, "20rem") })
			.setHeader("Device")
			.setAutoWidth(true)
		ruleResultsGrid.addColumn(CheckRunRuleResultRow::groupName).setHeader("Group").setAutoWidth(true)
		ruleResultsGrid
			.addColumn(ComponentRenderer { row -> statusCell(row.status) })
			.setHeader("Status")
			.setAutoWidth(true)
		ruleResultsGrid
			.addColumn(ComponentRenderer { row ->
				row.fixStatus?.let { statusPill(it, PillStatus.SUCCESS) } ?: Span("-")
			})
			.setHeader("Fix")
			.setAutoWidth(true)
		ruleResultsGrid.addColumn { it.propertyPath ?: "-" }.setHeader("Property").setAutoWidth(true)
		ruleResultsGrid.addColumn { it.endpoint ?: "-" }.setHeader("Endpoint")
		ruleResultsGrid.addColumn { it.expectedValue?.toDisplayString() ?: "-" }.setHeader("Expected")
		ruleResultsGrid.addColumn { it.actualValue?.toDisplayString() ?: "-" }.setHeader("Actual")
		ruleResultsGrid
			.addColumn(ComponentRenderer { row -> messageCell(row) })
			.setHeader("Message")
			.setAutoWidth(true)
			.setFlexGrow(1)
		ruleResultsGrid.setItemDetailsRenderer(ComponentRenderer { row -> ruleResultDetails(row) })
		ruleResultsGrid.addItemClickListener { event ->
			val row = event.item
			ruleResultsGrid.setDetailsVisible(row, !ruleResultsGrid.isDetailsVisible(row))
			expandedRuleRows = if (ruleResultsGrid.isDetailsVisible(row)) {
				expandedRuleRows + row.id
			} else {
				expandedRuleRows - row.id
			}
		}
		ruleResultsGrid.setAllRowsVisible(true)
	}

	private fun configureDetail() {
		detail.setWidthFull()
		detailTiming.setWidthFull()
		detailSummary.setWidthFull()
		liveProgressContainer.setWidthFull()
		errorText.isVisible = false
		noRulesText.isVisible = false
		detail.add(
			emptyState,
			detailTitle,
			detailTiming,
			detailSummary,
			liveProgressContainer,
			errorText,
			ruleResultsHeader,
			noRulesText,
			ruleResultsGrid,
			deviceResultsHeader,
			deviceResultsGrid,
		)
	}

	private fun refresh() {
		allRuns = uiQueries.recentCheckRuns()
		val totalPages = totalRunsPages()
		currentRunsPage = currentRunsPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
		updateRunsGridPage()
		updateRunsPager()
		val runToShow = selectedRun?.let { selected -> allRuns.firstOrNull { it.id == selected.id } } ?: allRuns.firstOrNull()
		if (runToShow == null) {
			selectedRun = null
			expandedRuleRows = emptySet()
			showEmptyState()
		} else {
			val preserveOpenRuleDetails = selectedRun?.id == runToShow.id && expandedRuleRows.isNotEmpty()
			selectedRun = runToShow
			grid.select(runToShow)
			if (!preserveOpenRuleDetails) {
				showRun(runToShow)
			}
		}
	}

	private fun changeRunsPage(delta: Int) {
		val nextPage = (currentRunsPage + delta).coerceIn(0, (totalRunsPages() - 1).coerceAtLeast(0))
		if (nextPage == currentRunsPage) {
			return
		}
		currentRunsPage = nextPage
		updateRunsGridPage()
		updateRunsPager()
	}

	private fun jumpToRunsPage() {
		val requestedPage = pageNumberField.value ?: (currentRunsPage + 1)
		val nextPage = (requestedPage - 1).coerceIn(0, (totalRunsPages() - 1).coerceAtLeast(0))
		if (nextPage == currentRunsPage) {
			updateRunsPager()
			return
		}
		currentRunsPage = nextPage
		updateRunsGridPage()
		updateRunsPager()
	}

	private fun updateRunsGridPage() {
		val fromIndex = (currentRunsPage * runsPageSize).coerceAtMost(allRuns.size)
		val toIndex = (fromIndex + runsPageSize).coerceAtMost(allRuns.size)
		grid.setItems(allRuns.subList(fromIndex, toIndex))
	}

	private fun updateRunsPager() {
		val totalPages = totalRunsPages()
		val hasPages = allRuns.isNotEmpty()
		runsPager.isVisible = hasPages
		previousPageButton.isEnabled = currentRunsPage > 0
		nextPageButton.isEnabled = currentRunsPage + 1 < totalPages
		pageNumberField.max = totalPages
		pageNumberField.value = if (hasPages) currentRunsPage + 1 else 1
		pageNumberField.isEnabled = hasPages
		goToPageButton.isEnabled = hasPages
		pageIndicator.text = if (hasPages) {
			"Page ${currentRunsPage + 1} of $totalPages"
		} else {
			""
		}
	}

	private fun totalRunsPages(): Int =
		((allRuns.size + runsPageSize - 1) / runsPageSize).coerceAtLeast(1)

	private fun showRun(run: CheckRunRow) {
		selectedRun = run
		val deviceRows = uiQueries.checkRunDeviceResults(run.id)
		val ruleRows = uiQueries.checkRunRuleResults(run.id)
		val liveProgress = progressTracker.snapshot()?.takeIf { it.checkRunId == run.id }

		emptyState.isVisible = false
		deviceResultsGrid.setItems(deviceRows)
		ruleResultsGrid.setItems(ruleRows)
		restoreExpandedRuleRows(ruleRows)
		detailTitle.text = "Check #${run.id}"
		detailTiming.removeAll()
		detailTiming.add(
			Span("${run.triggerType} ${run.status} / started"),
			UiDateTimes.relativeCell(run.startedAt),
			Span("/ finished"),
			UiDateTimes.relativeCell(run.finishedAt),
		)
		detailSummary.removeAll()
		detailSummary.add(
			summary("Devices", (liveProgress?.totalDevices ?: summaryValue(run.summary, "devices")).toString()),
			summary("Healthy", summaryValue(run.summary, "healthy").toString()),
			summary("Skipped", summaryValue(run.summary, "skipped").toString()),
			summary("Needs attention", deviceRows.count { it.status.name !in setOf("HEALTHY", "SKIPPED") }.toString()),
			summary("Rules passed", summaryValue(run.summary, "rules_match").toString()),
			summary("Rules failed", (summaryValue(run.summary, "rules_mismatch") + summaryValue(run.summary, "rules_error")).toString()),
			summary("Rules skipped", summaryValue(run.summary, "rules_skipped").toString()),
		)
		liveProgressContainer.removeAll()
		liveProgressContainer.isVisible = liveProgress != null
		if (liveProgress != null) {
			liveProgressContainer.add(liveProgressSection(liveProgress, deviceRows))
		}
		val error = run.summary?.get("error")?.text()
		errorText.text = error?.let { "Error: $it" } ?: ""
		errorText.isVisible = error != null
		noRulesText.isVisible = ruleRows.isEmpty()
		ruleResultsGrid.isVisible = ruleRows.isNotEmpty()
		deviceResultsGrid.isVisible = true
	}

	private fun restoreExpandedRuleRows(ruleRows: List<CheckRunRuleResultRow>) {
		val visibleRowIds = ruleRows.map { it.id }.toSet()
		expandedRuleRows = expandedRuleRows.intersect(visibleRowIds)
		ruleRows.forEach { row ->
			ruleResultsGrid.setDetailsVisible(row, row.id in expandedRuleRows)
		}
	}

	private fun showEmptyState() {
		emptyState.isVisible = true
		detailTitle.text = ""
		detailTiming.removeAll()
		detailSummary.removeAll()
		liveProgressContainer.removeAll()
		liveProgressContainer.isVisible = false
		errorText.text = ""
		errorText.isVisible = false
		noRulesText.isVisible = false
		ruleResultsGrid.setItems(emptyList())
		ruleResultsGrid.isVisible = false
		deviceResultsGrid.setItems(emptyList())
		deviceResultsGrid.isVisible = false
	}

	private fun liveProgressSection(progress: CheckRunProgress, deviceRows: List<CheckRunDeviceResultRow>): VerticalLayout {
		val completedDeviceNames = deviceRows.map { it.deviceName }
		val pendingDeviceNames = progress.deviceNames.filterNot { completedDeviceNames.contains(it) }
		return VerticalLayout(
			H3("Live progress"),
			HorizontalLayout(
				summary("Finished", completedDeviceNames.size.toString()),
				summary("Pending", pendingDeviceNames.size.toString()),
				summary("Evaluated", progress.evaluatedDevices.toString()),
				summary("Persisted", progress.persistedDevices.toString()),
			).apply { setWidthFull() },
			Span("Current stage: ${progress.stage.label()}"),
			Span("Current device: ${progress.currentDeviceName ?: "-"}"),
			Span("Waiting for: ${progress.waitingFor ?: "Nothing blocked right now"}"),
			Span("Retry category: ${progress.retryState?.category?.label() ?: "-"}"),
			Span("Retry attempt: ${progress.retryState?.let { "${it.currentAttempt}/${it.totalAttempts}" } ?: "-"}"),
			Span("Current timeout before next retry: ${progress.retryState?.currentTimeout?.let(::formatDuration) ?: "-"}"),
			Span("Finished devices: ${completedDeviceNames.joinToString().ifBlank { "-" }}"),
			Span("Pending devices: ${pendingDeviceNames.joinToString().ifBlank { "-" }}"),
		).apply {
			width = "100%"
			style.set("border", "1px solid var(--lumo-contrast-20pct)")
			style.set("border-radius", "8px")
			style.set("padding", "var(--lumo-space-m)")
		}
	}

	private fun summary(label: String, value: String) =
		VerticalLayout(Span(label), H3(value)).apply {
			width = "12rem"
			style.set("border", "1px solid var(--lumo-contrast-20pct)")
			style.set("border-radius", "8px")
			style.set("padding", "var(--lumo-space-m)")
		}

	private fun summaryLabel(summary: JsonNode?, passedKey: String, totalKey: String): String {
		val total = summaryValue(summary, totalKey)
		val passed = summaryValue(summary, passedKey)
		return "$passed/$total"
	}

	private fun rulesPassedLabel(summary: JsonNode?): String {
		val passed = summaryValue(summary, "rules_match")
		val total = passed +
			summaryValue(summary, "rules_mismatch") +
			summaryValue(summary, "rules_error") +
			summaryValue(summary, "rules_skipped")
		return "$passed/$total"
	}

	private fun summaryProblems(summary: JsonNode?): String {
		val failedRules = summaryValue(summary, "rules_mismatch") + summaryValue(summary, "rules_error")
		val skippedRules = summaryValue(summary, "rules_skipped")
		val offlineDevices = summaryValue(summary, "offline")
		val unknownDevices = summaryValue(summary, "unknown")
		val skippedDevices = summaryValue(summary, "skipped")
		return "$failedRules failed, $skippedRules rules skipped, $skippedDevices devices skipped, $offlineDevices offline, $unknownDevices unknown"
	}

	private fun summaryValue(summary: JsonNode?, field: String): Int =
		summary?.get(field)?.asInt(0) ?: 0

	private fun CheckRunProgressStage.label(): String =
		when (this) {
			CheckRunProgressStage.PREPARING -> "Preparing device list"
			CheckRunProgressStage.RESOLVING_RULES -> "Resolving rules"
			CheckRunProgressStage.WAITING -> "Waiting for provider data"
			CheckRunProgressStage.PERSISTING_RESULTS -> "Persisting results"
			CheckRunProgressStage.CLEANUP -> "Cleanup"
		}

	private fun CheckRunRetryCategory.label(): String =
		when (this) {
			CheckRunRetryCategory.ACTIVE_CHECK -> "Active check refresh"
			CheckRunRetryCategory.MISSING_PROPERTY_REFRESH -> "Missing property refresh"
		}

	private fun formatDuration(duration: Duration): String {
		val millis = duration.toMillis()
		return if (millis < 1_000) {
			"$millis ms"
		} else {
			"${duration.seconds} s"
		}
	}

	private fun messageCell(row: CheckRunRuleResultRow): Span =
		tooltipCell(row.message ?: "-", "34rem", row.message != null)

	private fun ruleCoverageStatusCell(status: CheckRunRuleCoverageStatus?): Span =
		if (status == null) {
			Span("N/A")
		} else {
			statusPill(
				status.name,
				when (status) {
					CheckRunRuleCoverageStatus.PASSED -> PillStatus.SUCCESS
					CheckRunRuleCoverageStatus.FAILED -> PillStatus.ERROR
				},
			)
		}

	private fun tooltipCell(text: String, maxWidth: String, showTooltip: Boolean = true): Span {
		val cell = Span(text).apply {
			style.set("display", "block")
			style.set("max-width", maxWidth)
			style.set("overflow", "hidden")
			style.set("text-overflow", "ellipsis")
			style.set("white-space", "nowrap")
		}
		if (showTooltip) {
			Tooltip.forComponent(cell).withText(text)
		}
		return cell
	}

	private fun statusCell(status: RuleCheckStatus): Span =
		statusPill(
			status.name,
			when (status) {
				RuleCheckStatus.MATCH -> PillStatus.SUCCESS
				RuleCheckStatus.SKIPPED -> PillStatus.WARNING
				RuleCheckStatus.MISMATCH,
				RuleCheckStatus.ERROR,
				-> PillStatus.ERROR
			},
		)

	private fun statusPill(label: String, status: PillStatus): Span =
		Span(label).apply {
			style.set("display", "inline-flex")
			style.set("align-items", "center")
			style.set("min-width", "5.5rem")
			style.set("justify-content", "center")
			style.set("border-radius", "999px")
			style.set("font-size", "var(--lumo-font-size-xs)")
			style.set("font-weight", "700")
			style.set("padding", "0.15rem 0.5rem")
			style.set("border", "1px solid")
			when (status) {
				PillStatus.SUCCESS -> {
					style.set("background-color", "#dcfce7")
					style.set("border-color", "#86efac")
					style.set("color", "#166534")
				}
				PillStatus.WARNING -> {
					style.set("background-color", "#fef9c3")
					style.set("border-color", "#fde047")
					style.set("color", "#854d0e")
				}
				PillStatus.ERROR -> {
					style.set("background-color", "#fee2e2")
					style.set("border-color", "#fca5a5")
					style.set("color", "#991b1b")
				}
				PillStatus.INFO -> {
					style.set("background-color", "#dbeafe")
					style.set("border-color", "#93c5fd")
					style.set("color", "#1e40af")
				}
			}
		}

	private fun ruleResultDetails(row: CheckRunRuleResultRow): VerticalLayout =
		VerticalLayout(
			HorizontalLayout(
				detailField("Device", row.deviceName),
				detailField("Group", row.groupName),
				detailField("Status", row.status.name),
				detailField("Fix", row.fixStatus ?: "-"),
			).apply {
				setWidthFull()
				isSpacing = true
				style.set("gap", "var(--lumo-space-l)")
				style.set("flex-wrap", "wrap")
				style.set("margin-bottom", "var(--lumo-space-s)")
			},
			HorizontalLayout(
				detailField("Property", row.propertyPath ?: "-"),
				detailField("Endpoint", row.endpoint ?: "-"),
				detailField("Expected", row.expectedValue?.toDisplayString() ?: "-"),
				detailField("Actual", row.actualValue?.toDisplayString() ?: "-"),
			).apply {
				setWidthFull()
				isSpacing = true
				style.set("gap", "var(--lumo-space-l)")
				style.set("flex-wrap", "wrap")
			},
			Div(detailLabel("Message"), Pre(row.message ?: "-").apply {
				style.set("margin", "var(--lumo-space-xs) 0 0")
				style.set("max-height", "14rem")
				style.set("overflow", "auto")
				style.set("white-space", "pre-wrap")
				style.set("overflow-wrap", "anywhere")
				style.set("background", "var(--lumo-contrast-5pct)")
				style.set("border", "1px solid var(--lumo-contrast-20pct)")
				style.set("border-radius", "6px")
				style.set("padding", "var(--lumo-space-s)")
			}).apply { setWidthFull() },
		).apply {
			setWidthFull()
			style.set("padding", "var(--lumo-space-m)")
			style.set("gap", "var(--lumo-space-m)")
			style.set("background", "var(--lumo-contrast-5pct)")
			style.set("border-top", "1px solid var(--lumo-contrast-20pct)")
			style.set("border-bottom", "1px solid var(--lumo-contrast-20pct)")
		}

	private fun detailField(label: String, value: String): VerticalLayout =
		VerticalLayout(
			detailLabel(label),
			Span(value).apply {
				style.set("font-weight", "600")
				style.set("overflow-wrap", "anywhere")
				style.set("line-height", "1.35")
			},
		).apply {
			width = "14rem"
			style.set("gap", "var(--lumo-space-s)")
			style.set("padding", "0")
		}

	private fun detailLabel(label: String): Span =
		Span(label).apply {
			style.set("color", "var(--lumo-secondary-text-color)")
			style.set("font-size", "var(--lumo-font-size-xs)")
			style.set("font-weight", "700")
			style.set("letter-spacing", "0")
			style.set("text-transform", "uppercase")
		}

	private fun JsonNode.toDisplayString(): String =
		if (isValueNode) text() else toString()

	@Suppress("DEPRECATION")
	private fun JsonNode.text(): String =
		asText()

	private enum class PillStatus {
		SUCCESS,
		WARNING,
		ERROR,
		INFO,
	}
}
