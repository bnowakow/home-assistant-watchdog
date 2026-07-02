package pl.bnowakowski.watchdog.security

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
class VaadinRequestLoggingFilter : OncePerRequestFilter() {
	private val logger = LoggerFactory.getLogger(javaClass)

	override fun doFilterInternal(
		request: HttpServletRequest,
		response: HttpServletResponse,
		filterChain: FilterChain,
	) {
		val isVaadinRequest = request.requestURI == "/" ||
			request.requestURI.startsWith("/UIDL") ||
			request.getParameter("v-r") != null ||
			request.requestURI.contains("/VAADIN/")

		if (isVaadinRequest) {
			val session = request.getSession(false)
			logger.info(
				"vaadin-request method={} uri={} query={} sessionPresent={} requestedSessionId={} sessionNew={} sessionId={} cookieHeader={}",
				request.method,
				request.requestURI,
				request.queryString ?: "",
				session != null,
				request.requestedSessionId ?: "",
				session?.isNew ?: false,
				session?.id ?: "",
				request.getHeader("Cookie") ?: "",
			)
		}

		filterChain.doFilter(request, response)

		if (isVaadinRequest) {
			val setCookieHeaders = response.getHeaders("Set-Cookie").joinToString(" | ")
			if (setCookieHeaders.isNotBlank()) {
				logger.info(
					"vaadin-response uri={} setCookieHeaders={}",
					request.requestURI,
					setCookieHeaders,
				)
			}
		}
	}
}
