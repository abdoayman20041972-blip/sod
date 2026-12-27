package com.yugahashimoto.andcode.feature.room

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.room.ApprovalRecordEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomAuditEventEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import java.util.Locale

/**
 * Phase 5f sheets opened from the room top bar: members + honest usage, and
 * the append-only audit trail with filters and redacted export. These used
 * to be three fixed cards eating the conversation screen.
 */

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList") // Sheet state hoisted from RoomScreen.
@Composable
internal fun MembersUsageSheet(
    members: List<MemberEntity>,
    usage: Map<String, MemberUsage>,
    liveTask: RoomTaskCard?,
    lastTask: TaskEntity?,
    running: Boolean,
    onEdit: (MemberEntity) -> Unit,
    onDelete: (MemberEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_members_usage),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.sod_room_members),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            members.forEach { member ->
                MemberLine(
                    member = member,
                    running = running,
                    onEdit = { onEdit(member) },
                    onDelete = { onDelete(member) },
                )
            }
            if (liveTask != null || lastTask != null) {
                Text(
                    text = stringResource(R.string.sod_room_task_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (liveTask != null) {
                    Text(
                        text =
                            stringResource(
                                R.string.sod_room_task_running,
                                liveTask.memberSlug,
                                toolLabel(liveTask.toolId),
                            ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else if (lastTask != null) {
                    Text(text = lastTask.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text =
                            stringResource(
                                R.string.sod_room_task_state,
                                lastTask.state,
                                lastTask.turnsUsed,
                            ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Text(
                text = stringResource(R.string.sod_room_usage_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            members.forEach { member ->
                UsageLine(member = member, usage = usage[member.id])
            }
        }
    }
}


/**
 * Stored role text for display: preset segments (stable ids, or legacy
 * localized labels) shown with this UI language's chip label, free-text
 * segments as the owner wrote them.
 */
@Composable
private fun localizedRoleText(role: String): String {
    val labels = ROLE_PRESETS.associate { (id, labelRes) -> id to stringResource(labelRes) }
    return role.split(Regex("[,،;؛\n]"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(", ") { segment ->
            RoomRoles.roleForSegment(segment)?.let { labels[it.id] } ?: segment
        }
}

@Composable
internal fun MemberLine(
    member: MemberEntity,
    running: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val modelLabel =
        listOfNotNull(member.providerId, member.modelId).joinToString("/")
            .ifBlank { stringResource(R.string.sod_room_model_default) }
    val badges = mutableListOf(toolLabel(member.toolId))
    if (RoomTools.isManual(member.toolId)) badges += stringResource(R.string.sod_room_manual_badge)
    if (RoomTools.isWeb(member.toolId) || RoomTools.isGlmApi(member.toolId)) {
        badges += stringResource(R.string.sod_room_web_badge)
    }
    if (RoomTools.isExternal(member.toolId)) badges += stringResource(R.string.sod_room_external_badge)
    if (member.isLeader) badges += stringResource(R.string.sod_room_leader_badge)
    if (!member.enabled) badges += stringResource(R.string.sod_room_disabled_badge)
    // The account profile is internal only (HOME isolation) and is not shown.
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MemberAvatar(name = member.displayName, memberId = member.id)
        Column {
            Text(
                text =
                    listOf(
                        stringResource(R.string.sod_room_member_line, member.mentionSlug, modelLabel),
                        badges.joinToString(" · "),
                        localizedRoleText(member.role),
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                TextButton(onClick = onEdit) {
                    Text(stringResource(R.string.sod_room_edit_member))
                }
                // Deleting mid-run would orphan the live turn; the coordinator
                // refuses it too, this just says so before the tap.
                TextButton(onClick = onDelete, enabled = !running) {
                    Text(stringResource(R.string.sod_room_delete_member))
                }
            }
        }
    }
}

@Composable
internal fun UsageLine(
    member: MemberEntity,
    usage: MemberUsage?,
) {
    val parts = mutableListOf<String>()
    parts +=
        stringResource(
            R.string.sod_room_usage_turns,
            member.mentionSlug,
            usage?.turns ?: 0,
        )
    if (usage?.inputTokens != null && usage.outputTokens != null) {
        parts +=
            stringResource(
                R.string.sod_room_usage_tokens,
                usage.inputTokens,
                usage.outputTokens,
            )
    }
    usage?.reportedCost?.let { cost ->
        parts +=
            stringResource(
                R.string.sod_room_usage_cost,
                String.format(Locale.US, "%.4f", cost),
            )
    }
    val quota = usage?.quotaUsedPercent
    parts +=
        if (quota != null) {
            stringResource(
                R.string.sod_room_quota_percent,
                String.format(Locale.US, "%.0f", quota),
            )
        } else {
            stringResource(R.string.sod_room_quota_not_reported)
        }
    usage?.quotaResetsAtEpochSeconds?.let { resetsAt ->
        parts +=
            stringResource(
                R.string.sod_room_quota_resets,
                formatRoomTime(resetsAt * 1000),
            )
    }
    val updatedAt = usage?.quotaUpdatedAtMillis
    parts +=
        if (updatedAt != null) {
            stringResource(R.string.sod_room_quota_updated, formatRoomTime(updatedAt))
        } else {
            stringResource(R.string.sod_room_quota_update_unknown)
        }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Audit sheet (5f): category + member filters, the event list, approval
 * records (readable at last), and redacted Markdown/JSON export copied as
 * sensitive clipboard content. Events carry no packet/reply text.
 */
@Suppress("LongMethod") // Filters, export, events, and approval records in one sheet.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoomAuditSheet(
    events: List<RoomAuditEventEntity>,
    approvals: List<ApprovalRecordEntity>,
    members: List<MemberEntity>,
    onExport: (RoomAuditExportFormat, RoomAuditFilter, (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var category by remember { mutableStateOf<RoomAuditType.Category?>(null) }
    var memberId by remember { mutableStateOf<String?>(null) }
    var exported by remember { mutableStateOf(false) }
    val filter = RoomAuditFilter(category = category, memberId = memberId)
    val shown = remember(events, filter) { filter.apply(events) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_audit_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.sod_room_audit_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.sod_room_redaction_limit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = category == null,
                    onClick = { category = null },
                    label = { Text(stringResource(R.string.sod_room_audit_filter_all)) },
                )
                RoomAuditType.Category.entries.forEach { entry ->
                    FilterChip(
                        selected = category == entry,
                        onClick = { category = entry },
                        label = { Text(stringResource(categoryLabel(entry))) },
                    )
                }
            }
            if (members.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = memberId == null,
                        onClick = { memberId = null },
                        label = { Text(stringResource(R.string.sod_room_audit_filter_member_all)) },
                    )
                    members.forEach { member ->
                        FilterChip(
                            selected = memberId == member.id,
                            onClick = { memberId = member.id },
                            label = { Text("@${member.mentionSlug}") },
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        onExport(RoomAuditExportFormat.MARKDOWN, filter) { text ->
                            copySensitiveText(context, "Sōd room audit", text)
                            exported = true
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_audit_export_markdown))
                }
                OutlinedButton(
                    onClick = {
                        onExport(RoomAuditExportFormat.JSON, filter) { text ->
                            copySensitiveText(context, "Sōd room audit", text)
                            exported = true
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_audit_export_json))
                }
            }
            if (exported) {
                Text(
                    text = stringResource(R.string.sod_room_audit_export_copied),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (shown.isEmpty()) {
                Text(
                    text = stringResource(R.string.sod_room_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(shown, key = { it.id }) { event ->
                        AuditEventLine(event = event)
                    }
                }
            }
            Text(
                text = stringResource(R.string.sod_room_audit_approvals_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            if (approvals.isEmpty()) {
                Text(
                    text = stringResource(R.string.sod_room_audit_approvals_empty),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(approvals, key = { it.id }) { record ->
                        val slug =
                            members.firstOrNull { it.id == record.memberId }?.mentionSlug
                        Column {
                            Text(
                                text =
                                    listOfNotNull(
                                        record.decidedAtMillis?.let { formatRoomTime(it) },
                                        slug?.let { "@$it" },
                                        record.decision,
                                    ).joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = record.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditEventLine(event: RoomAuditEventEntity) {
    val type = RoomAuditType.fromName(event.type)
    Column {
        Text(
            text =
                listOfNotNull(
                    formatRoomTime(event.createdAtMillis),
                    type?.let { stringResource(auditTypeLabel(it)) } ?: event.type,
                    event.memberSlug?.let { "@$it" },
                    event.toolId,
                ).joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
        )
        val details =
            listOfNotNull(
                event.decision,
                event.riskClass,
                event.detail.ifBlank { null },
                if (event.redactionCount > 0) {
                    stringResource(
                        R.string.sod_room_audit_redacted,
                        event.redactionCount,
                        event.redactionKinds,
                    )
                } else {
                    null
                },
            )
        if (details.isNotEmpty()) {
            Text(
                text = details.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun categoryLabel(category: RoomAuditType.Category): Int =
    when (category) {
        RoomAuditType.Category.ROOM -> R.string.sod_room_audit_filter_room
        RoomAuditType.Category.MEMBERS -> R.string.sod_room_audit_filter_members
        RoomAuditType.Category.DELIVERY -> R.string.sod_room_audit_filter_delivery
        RoomAuditType.Category.APPROVALS -> R.string.sod_room_audit_filter_approvals
        RoomAuditType.Category.MANUAL -> R.string.sod_room_audit_filter_manual
        RoomAuditType.Category.REDACTIONS -> R.string.sod_room_audit_filter_redactions
        RoomAuditType.Category.EXPORT -> R.string.sod_room_audit_filter_export
    }

private fun auditTypeLabel(type: RoomAuditType): Int =
    when (type) {
        RoomAuditType.ROOM_CREATED -> R.string.sod_room_audit_type_room_created
        RoomAuditType.MEMBER_ADDED -> R.string.sod_room_audit_type_member_added
        RoomAuditType.MEMBER_UPDATED -> R.string.sod_room_audit_type_member_updated
        RoomAuditType.MEMBER_DELETED -> R.string.sod_room_audit_type_member_deleted
        RoomAuditType.ACCOUNT_SWITCHED -> R.string.sod_room_audit_type_account_switched
        RoomAuditType.MESSAGE_SUBMITTED -> R.string.sod_room_audit_type_message_submitted
        RoomAuditType.TURN_DELIVERED -> R.string.sod_room_audit_type_turn_delivered
        RoomAuditType.RUN_STOPPED -> R.string.sod_room_audit_type_run_stopped
        RoomAuditType.APPROVAL_DECIDED -> R.string.sod_room_audit_type_approval_decided
        RoomAuditType.MANUAL_COPIED -> R.string.sod_room_audit_type_manual_copied
        RoomAuditType.MANUAL_IMPORTED -> R.string.sod_room_audit_type_manual_imported
        RoomAuditType.MANUAL_CANCELLED -> R.string.sod_room_audit_type_manual_cancelled
        RoomAuditType.WEB_IMPORTED -> R.string.sod_room_audit_type_web_imported
        RoomAuditType.WEB_FAILED -> R.string.sod_room_audit_type_web_failed
        RoomAuditType.WEB_CANCELLED -> R.string.sod_room_audit_type_web_cancelled
        RoomAuditType.REDACTION_APPLIED -> R.string.sod_room_audit_type_redaction_applied
        RoomAuditType.AUDIT_EXPORTED -> R.string.sod_room_audit_type_audit_exported
    }
