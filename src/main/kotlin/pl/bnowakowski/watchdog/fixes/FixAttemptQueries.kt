// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 https://bnowakowski.pl

package pl.bnowakowski.watchdog.fixes

import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import org.postgresql.util.PGobject
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import pl.bnowakowski.watchdog.domain.FixAttemptStatus
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Repository
class FixAttemptQueries(
	private val jdbc: NamedParameterJdbcTemplate,
	private val objectMapper: ObjectMapper,
) {
	fun insertAttempt(
		ruleCheckResultId: Long,
		status: FixAttemptStatus,
		requestedValue: JsonNode?,
		providerResponse: JsonNode?,
		requestedAt: Instant,
		confirmedAt: Instant?,
	): Long {
		val keyHolder = GeneratedKeyHolder()
		jdbc.update(
			"""
			INSERT INTO fix_attempt (
				rule_check_result_id,
				status,
				requested_value,
				provider_response,
				requested_at,
				confirmed_at
			)
			VALUES (
				:ruleCheckResultId,
				:status,
				:requestedValue,
				:providerResponse,
				:requestedAt,
				:confirmedAt
			)
			""".trimIndent(),
			MapSqlParameterSource()
				.addValue("ruleCheckResultId", ruleCheckResultId)
				.addValue("status", status.name)
				.addValue("requestedValue", requestedValue?.toJsonb(), Types.OTHER)
				.addValue("providerResponse", providerResponse?.toJsonb(), Types.OTHER)
				.addValue("requestedAt", requestedAt.toSqlTimestamp())
				.addValue("confirmedAt", confirmedAt?.toSqlTimestamp()),
			keyHolder,
			arrayOf("id"),
		)
		return requireNotNull(keyHolder.key).toLong()
	}

	fun latestAttemptAt(
		ruleId: Long,
		deviceId: Long,
	): Instant? =
		jdbc.query(
			"""
			SELECT fa.requested_at
			FROM fix_attempt fa
			JOIN rule_check_result rcr ON rcr.id = fa.rule_check_result_id
			JOIN device_check_result dcr ON dcr.id = rcr.device_check_result_id
			WHERE rcr.rule_id = :ruleId
				AND dcr.device_id = :deviceId
			ORDER BY fa.requested_at DESC, fa.id DESC
			LIMIT 1
			""".trimIndent(),
			mapOf(
				"ruleId" to ruleId,
				"deviceId" to deviceId,
			),
		) { rs, _ -> rs.getTimestamp("requested_at").toInstant() }
			.firstOrNull()

	private fun JsonNode.toJsonb(): PGobject =
		PGobject().also {
			it.type = "jsonb"
			it.value = objectMapper.writeValueAsString(this)
		}

	private fun Instant.toSqlTimestamp(): Timestamp =
		Timestamp.from(this)
}
