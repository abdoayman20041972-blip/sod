package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.RoomAuditEventEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 5f room audit vocabulary: what gets recorded, how the audit sheet
 * filters it, and how it exports. Events are structured facts only - an event
 * never carries context-packet text, a member reply, or a user message, and a
 * redaction is recorded as count plus kinds, never the secret itself.
 */
enum class RoomAuditType(val category: Category) {
    ROOM_CREATED(Category.ROOM),
    MEMBER_ADDED(Category.MEMBERS),
    MEMBER_UPDATED(Category.MEMBERS),
    MEMBER_DELETED(Category.MEMBERS),

    /** The owner's manual account pick for a tool changed (account id only). */
    ACCOUNT_SWITCHED(Category.MEMBERS),

    /** The owner submitted a message to the room (its text is never recorded). */
    MESSAGE_SUBMITTED(Category.DELIVERY),

    /** A turn's packet was delivered to a member (official send or manual hand-off). */
    TURN_DELIVERED(Category.DELIVERY),
    RUN_STOPPED(Category.DELIVERY),

    /** An approval/question was decided, with its decision and risk class. */
    APPROVAL_DECIDED(Category.APPROVALS),

    /** The owner copied a manual packet to carry it out by hand. */
    MANUAL_COPIED(Category.MANUAL),

    /** The owner pasted a manual member's reply back (the reply is never recorded). */
    MANUAL_IMPORTED(Category.MANUAL),
    MANUAL_CANCELLED(Category.MANUAL),

    /** A web member's reply was read back from its page (never recorded). */
    WEB_IMPORTED(Category.MANUAL),

    /** A web member's page/bridge failed, or the owner cancelled the task. */
    WEB_FAILED(Category.MANUAL),
    WEB_CANCELLED(Category.MANUAL),

    /** Secrets were scrubbed at a boundary; count and kinds only. */
    REDACTION_APPLIED(Category.REDACTIONS),

    /** The audit trail itself was exported (format in the detail label). */
    AUDIT_EXPORTED(Category.EXPORT),
    ;

    enum class Category { ROOM, MEMBERS, DELIVERY, APPROVALS, MANUAL, REDACTIONS, EXPORT }

    companion object {
        fun fromName(name: String): RoomAuditType? = entries.firstOrNull { it.name == name }
    }
}

/** Audit-sheet filter: one category (null = all) and optionally one member. */
data class RoomAuditFilter(
    val category: RoomAuditType.Category? = null,
    val memberId: String? = null,
) {
    fun matches(event: RoomAuditEventEntity): Boolean {
        val type = RoomAuditType.fromName(event.type)
        if (category != null && type?.category != category) return false
        if (memberId != null && event.memberId != memberId) return false
        return true
    }

    fun apply(events: List<RoomAuditEventEntity>): List<RoomAuditEventEntity> = events.filter(::matches)
}

enum class RoomAuditExportFormat { MARKDOWN, JSON }

/**
 * Secret-redacted audit export. Every field is run through [SecretRedaction]
 * again on the way out (defense in depth: the store already redacts), and the
 * export contains only the structured event fields - there is no packet or
 * reply text anywhere in an event to leak.
 */
object RoomAuditExport {
    fun export(
        format: RoomAuditExportFormat,
        roomTitle: String,
        events: List<RoomAuditEventEntity>,
        exportedAtMillis: Long,
    ): String =
        // Phase 6: one final whole-text pass over the assembled export, on top
        // of the per-field scrub, so nothing assembled from fields can carry a
        // secret shape out. The limit line inside the export says plainly that
        // redaction is best-effort, not a guarantee.
        SecretRedaction.redact(
            when (format) {
                RoomAuditExportFormat.MARKDOWN -> toMarkdown(roomTitle, events, exportedAtMillis)
                RoomAuditExportFormat.JSON -> toJson(roomTitle, events, exportedAtMillis)
            },
        )

    fun toMarkdown(
        roomTitle: String,
        events: List<RoomAuditEventEntity>,
        exportedAtMillis: Long,
    ): String =
        buildString {
            appendLine("# Room audit — ${clean(roomTitle)}")
            appendLine()
            appendLine("Exported: ${timestamp(exportedAtMillis)} · ${events.size} event(s)")
            appendLine("Secret redaction is best-effort pattern matching, not a guarantee; review before sharing.")
            appendLine()
            appendLine("| Time | Event | Actor | Member | Tool | Decision | Risk | Redacted | Detail |")
            appendLine("|---|---|---|---|---|---|---|---|---|")
            events.forEach { event ->
                val redacted =
                    if (event.redactionCount > 0) {
                        "${event.redactionCount} (${clean(event.redactionKinds)})"
                    } else {
                        "0"
                    }
                appendLine(
                    "| ${timestamp(event.createdAtMillis)} | ${clean(event.type)} | ${clean(event.actorKind)} " +
                        "| ${clean(event.memberSlug.orEmpty())} | ${clean(event.toolId.orEmpty())} " +
                        "| ${clean(event.decision.orEmpty())} | ${clean(event.riskClass.orEmpty())} " +
                        "| $redacted | ${clean(event.detail)} |",
                )
            }
        }

    fun toJson(
        roomTitle: String,
        events: List<RoomAuditEventEntity>,
        exportedAtMillis: Long,
    ): String =
        buildString {
            appendLine("{")
            appendLine("  \"room\": ${jsonString(clean(roomTitle))},")
            appendLine("  \"exportedAt\": ${jsonString(timestamp(exportedAtMillis))},")
            appendLine(
                "  \"redactionLimit\": " +
                    "\"best-effort pattern matching, not a guarantee; review before sharing\",",
            )
            appendLine("  \"events\": [")
            events.forEachIndexed { index, event ->
                appendLine("    {")
                appendLine("      \"time\": ${jsonString(timestamp(event.createdAtMillis))},")
                appendLine("      \"type\": ${jsonString(clean(event.type))},")
                appendLine("      \"actor\": ${jsonString(clean(event.actorKind))},")
                appendLine("      \"member\": ${jsonNullable(event.memberSlug)},")
                appendLine("      \"tool\": ${jsonNullable(event.toolId)},")
                appendLine("      \"decision\": ${jsonNullable(event.decision)},")
                appendLine("      \"riskClass\": ${jsonNullable(event.riskClass)},")
                appendLine("      \"redactionCount\": ${event.redactionCount},")
                appendLine("      \"redactionKinds\": ${jsonString(clean(event.redactionKinds))},")
                appendLine("      \"detail\": ${jsonString(clean(event.detail))}")
                appendLine(if (index == events.lastIndex) "    }" else "    },")
            }
            appendLine("  ]")
            append("}")
        }

    private fun clean(value: String): String = SecretRedaction.redact(value).replace("\n", " ").replace("|", "\\|")

    private fun jsonNullable(value: String?): String = value?.let { jsonString(clean(it)) } ?: "null"

    private fun jsonString(value: String): String =
        buildString {
            append('"')
            value.forEach { char ->
                when (char) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else ->
                        if (char.code < 0x20) {
                            append("\\u%04x".format(char.code))
                        } else {
                            append(char)
                        }
                }
            }
            append('"')
        }

    private fun timestamp(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
}
