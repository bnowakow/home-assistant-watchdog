package pl.bnowakowski.watchdog.security

import jakarta.servlet.http.HttpSessionEvent
import jakarta.servlet.http.HttpSessionListener
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class HttpSessionLoggingListener : HttpSessionListener {
	private val logger = LoggerFactory.getLogger(javaClass)

	override fun sessionCreated(se: HttpSessionEvent) {
		logger.info(
			"http-session-created id={} maxInactiveSeconds={}",
			se.session.id,
			se.session.maxInactiveInterval,
		)
	}

	override fun sessionDestroyed(se: HttpSessionEvent) {
		logger.info("http-session-destroyed id={}", se.session.id)
	}
}
