package pl.bnowakowski.watchdog.ui

import com.vaadin.flow.component.applayout.AppLayout
import com.vaadin.flow.component.applayout.DrawerToggle
import com.vaadin.flow.component.AttachEvent
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.html.Div
import com.vaadin.flow.component.html.H1
import com.vaadin.flow.component.html.Nav
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.orderedlayout.Scroller
import com.vaadin.flow.component.progressbar.ProgressBar
import com.vaadin.flow.component.sidenav.SideNav
import com.vaadin.flow.component.sidenav.SideNavItem
import com.vaadin.flow.router.Layout
import com.vaadin.flow.server.auth.AnonymousAllowed
import pl.bnowakowski.watchdog.checks.CheckRunProgressTracker
import pl.bnowakowski.watchdog.security.CurrentAppUserService
import pl.bnowakowski.watchdog.security.SecurityProperties
import pl.bnowakowski.watchdog.version.AppBuildProperties

@Layout
@AnonymousAllowed
class MainLayout(
	private val progressTracker: CheckRunProgressTracker,
	private val buildProperties: AppBuildProperties,
	private val currentAppUserService: CurrentAppUserService,
	private val securityProperties: SecurityProperties,
) : AppLayout() {
	private val progressText = Span()
	private val progressBar = ProgressBar(0.0, 1.0)
	private val progressIndicator = HorizontalLayout(progressText, progressBar)
	private var progressListener: AutoCloseable? = null

	init {
		primarySection = Section.DRAWER
		progressBar.width = "10rem"
		progressIndicator.apply {
			alignItems = com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment.CENTER
			isVisible = false
			style
				.set("margin-left", "auto")
				.set("gap", "var(--lumo-space-s)")
		}
		progressText.style
			.set("font-size", "var(--lumo-font-size-s)")
			.set("color", "var(--lumo-secondary-text-color)")
			.set("white-space", "nowrap")
		addToNavbar(
			DrawerToggle(),
			H1("Home Assistant Watchdog").apply {
				style
					.set("font-size", "var(--lumo-font-size-l)")
					.set("margin", "0")
			},
			progressIndicator,
			authButton(),
		)
		addToDrawer(
			Scroller(
				Nav(
					SideNav().apply {
						addItem(SideNavItem("Dashboard", DashboardView::class.java))
						addItem(SideNavItem("Devices", DevicesView::class.java))
						addItem(SideNavItem("Groups", GroupsView::class.java))
						addItem(SideNavItem("Checks", ChecksView::class.java))
						addItem(SideNavItem("Notifications", NotificationsView::class.java))
						addItem(SideNavItem("Settings", SettingsView::class.java))
					},
				),
			),
			buildVersionBadge(),
		)
		updateCheckProgress()
	}

	private fun authButton(): Button {
		val button = if (currentAppUserService.isAuthenticated()) {
			Button("Logout") { navigate("/logout") }
		} else {
			Button("Login") { navigate("/oauth2/authorization/google") }
		}
		button.isVisible = securityProperties.enabled
		return button
	}

	private fun navigate(path: String) {
		UI.getCurrent().page.setLocation(path)
	}

	override fun onAttach(attachEvent: AttachEvent) {
		super.onAttach(attachEvent)
		val ui = attachEvent.ui
		progressListener = progressTracker.addProgressListener {
			ui.access {
				updateCheckProgress()
				ui.push()
			}
		}
		updateCheckProgress()
	}

	override fun onDetach(detachEvent: DetachEvent) {
		progressListener?.close()
		progressListener = null
		super.onDetach(detachEvent)
	}

	private fun updateCheckProgress() {
		val progress = progressTracker.snapshot()
		progressIndicator.isVisible = progress != null
		if (progress == null) {
			return
		}
		progressBar.value = progress.fraction
		val currentDevice = progress.currentDeviceName?.let { " / $it" } ?: ""
		progressText.text =
			"Check #${progress.checkRunId}: evaluated ${progress.evaluatedDevices}/${progress.totalDevices}, " +
				"saved ${progress.persistedDevices}/${progress.totalDevices}$currentDevice"
	}

	private fun buildVersionBadge(): Div {
		val versionFooter = Span("v${buildProperties.displayVersion}")
		versionFooter.element.style.set("font-size", "13px")
		versionFooter.element.style.set("color", "var(--lumo-tertiary-text-color)")
		versionFooter.element.style.set("line-height", "1")

		val badge = Div(versionFooter)
		badge.element.style.set("position", "fixed")
		badge.element.style.set("left", "8px")
		badge.element.style.set("bottom", "4px")
		badge.element.style.set("z-index", "900")
		badge.element.style.set("padding", "0")
		badge.element.style.set("background", "transparent")
		badge.element.style.set("border", "0")
		badge.element.style.set("box-shadow", "none")
		badge.element.style.set("opacity", "0.58")
		return badge
	}
}
