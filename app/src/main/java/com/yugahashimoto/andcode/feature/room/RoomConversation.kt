@file:Suppress("MatchingDeclarationName") // Conversation timeline, bubbles, input, and cards.

package com.yugahashimoto.andcode.feature.room

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.feature.chat.MarkdownBlock
import com.yugahashimoto.andcode.feature.chat.MarkdownInline
import com.yugahashimoto.andcode.feature.chat.MarkdownLite
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 5f room conversation redesign: one timeline instead of three fixed
 * cards eating the screen. Messages are bubbles with a per-member colour and
 * initials, name, tool/model, time, delivery and redaction badges, and
 * Markdown rendering; interrupted/manual/approval cards ride in the same
 * timeline; members, usage, and the audit trail live in sheets from the top
 * bar. Auto-scroll only follows when the owner is already at the bottom -
 * otherwise a "new messages" button appears instead of yanking the scroll.
 *
 * [RoomTimelineItem] is one timeline entry: a message, or a card that needs
 * the owner.
 */
internal sealed interface RoomTimelineItem {
    val key: String

    data class Message(val message: RoomMessageEntity) : RoomTimelineItem {
        override val key: String get() = "msg-${message.id}"
    }

    data class Interrupted(val run: RunEntity) : RoomTimelineItem {
        override val key: String get() = "interrupted-${run.id}"
    }

    data class Manual(val task: PendingManualTask) : RoomTimelineItem {
        override val key: String get() = "manual-${task.id}"
    }

    data class Web(val task: PendingWebTask) : RoomTimelineItem {
        override val key: String get() = "web-${task.id}"
    }

    data class Approval(val approval: PendingRoomApproval) : RoomTimelineItem {
        override val key: String get() = "approval-${approval.id}"
    }
}

@Suppress("LongParameterList") // The whole timeline state, hoisted from RoomScreen.
@Composable
internal fun RoomTimeline(
    messages: List<RoomMessageEntity>,
    members: List<MemberEntity>,
    interruptedRuns: List<RunEntity>,
    manualTasks: List<PendingManualTask>,
    webTasks: List<PendingWebTask> = emptyList(),
    approvals: List<PendingRoomApproval>,
    running: Boolean,
    listState: LazyListState,
    onContinueInterrupted: (RunEntity) -> Unit,
    onDismissInterrupted: (RunEntity) -> Unit,
    onManualDecide: (PendingManualTask, ManualTaskDecision) -> Unit,
    onManualCopied: (PendingManualTask) -> Unit,
    onWebDecide: (PendingWebTask, WebTaskDecision) -> Unit = { _, _ -> },
    onApprovalDecide: (PendingRoomApproval, RoomApprovalDecision) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items =
        remember(messages, interruptedRuns, manualTasks, webTasks, approvals) {
            messages.map { RoomTimelineItem.Message(it) } +
                interruptedRuns.map { RoomTimelineItem.Interrupted(it) } +
                manualTasks.map { RoomTimelineItem.Manual(it) } +
                webTasks.map { RoomTimelineItem.Web(it) } +
                approvals.map { RoomTimelineItem.Approval(it) }
        }
    val scope = rememberCoroutineScope()
    // At the bottom when the last item is (nearly) visible or nothing scrolls.
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 1
        }
    }
    var seenCount by remember { mutableIntStateOf(0) }
    var initialScrollDone by remember { mutableStateOf(false) }
    LaunchedEffect(items.size) {
        when {
            items.isEmpty() -> Unit
            !initialScrollDone -> {
                listState.scrollToItem(items.lastIndex)
                initialScrollDone = true
                seenCount = items.size
            }
            atBottom -> {
                listState.animateScrollToItem(items.lastIndex)
                seenCount = items.size
            }
        }
    }
    LaunchedEffect(atBottom, items.size) {
        if (atBottom) seenCount = items.size
    }
    val newCount = (items.size - seenCount).coerceAtLeast(0)

    Box(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items, key = { it.key }) { item ->
                RoomTimelineItemContent(
                    item = item,
                    members = members,
                    running = running,
                    onContinueInterrupted = onContinueInterrupted,
                    onDismissInterrupted = onDismissInterrupted,
                    onManualDecide = onManualDecide,
                    onManualCopied = onManualCopied,
                    onWebDecide = onWebDecide,
                    onApprovalDecide = onApprovalDecide,
                )
            }
        }
        if (!atBottom && newCount > 0) {
            Button(
                onClick = {
                    scope.launch {
                        if (items.isNotEmpty()) listState.animateScrollToItem(items.lastIndex)
                        seenCount = items.size
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            ) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null)
                Text(stringResource(R.string.sod_room_new_messages, newCount))
            }
        }
    }
}

@Suppress("LongParameterList") // Timeline callbacks, hoisted from RoomTimeline.
@Composable
private fun RoomTimelineItemContent(
    item: RoomTimelineItem,
    members: List<MemberEntity>,
    running: Boolean,
    onContinueInterrupted: (RunEntity) -> Unit,
    onDismissInterrupted: (RunEntity) -> Unit,
    onManualDecide: (PendingManualTask, ManualTaskDecision) -> Unit,
    onManualCopied: (PendingManualTask) -> Unit,
    onWebDecide: (PendingWebTask, WebTaskDecision) -> Unit,
    onApprovalDecide: (PendingRoomApproval, RoomApprovalDecision) -> Unit,
) {
    when (item) {
        is RoomTimelineItem.Message ->
            RoomMessageBubble(message = item.message, members = members)
        is RoomTimelineItem.Interrupted ->
            InterruptedRunCard(
                run = item.run,
                member = members.firstOrNull { it.id == item.run.memberId },
                running = running,
                onContinue = { onContinueInterrupted(item.run) },
                onDismiss = { onDismissInterrupted(item.run) },
            )
        is RoomTimelineItem.Manual ->
            ManualTaskCard(
                task = item.task,
                onDecide = { decision -> onManualDecide(item.task, decision) },
                onCopied = { onManualCopied(item.task) },
            )
        is RoomTimelineItem.Web ->
            WebTaskCard(
                task = item.task,
                onDecide = { decision -> onWebDecide(item.task, decision) },
            )
        is RoomTimelineItem.Approval ->
            RoomApprovalCard(
                approval = item.approval,
                onDecide = { decision -> onApprovalDecide(item.approval, decision) },
            )
    }
}

/** Stable per-member bubble/avatar colour, derived from the member id. */
internal fun memberColor(memberId: String?): Color {
    val palette =
        listOf(
            Color(0xFF5B8DEF),
            Color(0xFF43A97B),
            Color(0xFFE08A3C),
            Color(0xFF9B6DD6),
            Color(0xFFD65D7A),
            Color(0xFF3CA6A6),
            Color(0xFF8A9A3C),
            Color(0xFF6D7AD6),
        )
    val hash = (memberId ?: "system").fold(0) { acc, char -> acc * 31 + char.code }
    return palette[((hash % palette.size) + palette.size) % palette.size]
}

/** One or two initials for a member avatar, Arabic or Latin. */
internal fun memberInitials(name: String): String =
    name.trim()
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
        .take(2)
        .joinToString("") { it.first().uppercase() }
        .ifBlank { "?" }

@Composable
internal fun MemberAvatar(
    name: String,
    memberId: String?,
) {
    Box(
        modifier =
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(memberColor(memberId)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = memberInitials(name),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Suppress("LongMethod") // One card/bubble layout, kept whole.
@Composable
internal fun RoomMessageBubble(
    message: RoomMessageEntity,
    members: List<MemberEntity>,
) {
    val member = members.firstOrNull { it.id == message.authorMemberId }
    val isUser = message.authorKind == RoomAuthorKind.USER.name
    val isSystem = message.authorKind == RoomAuthorKind.SYSTEM.name
    if (isSystem) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.widthIn(max = 560.dp),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatRoomTime(message.createdAtMillis),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        return
    }
    val authorName =
        when {
            isUser -> stringResource(R.string.sod_room_author_you)
            member != null -> member.displayName
            else -> stringResource(R.string.sod_room_former_member)
        }
    val seenBy =
        if (isUser) members.count { it.lastSeenSeq >= message.seq } else 0
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        if (!isUser) {
            MemberAvatar(name = authorName, memberId = message.authorMemberId)
            Box(Modifier.size(8.dp))
        }
        Surface(
            shape =
                RoundedCornerShape(
                    topStart = 16.dp,
                    topEnd = 16.dp,
                    bottomStart = if (isUser) 16.dp else 4.dp,
                    bottomEnd = if (isUser) 4.dp else 16.dp,
                ),
            color =
                if (isUser) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            modifier = Modifier.widthIn(max = 560.dp).weight(1f, fill = false),
        ) {
            Column(
                Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = authorName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = memberColor(message.authorMemberId),
                    )
                    if (member != null) {
                        Text(
                            text = "@${member.mentionSlug}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (member != null) {
                    val modelLabel =
                        listOfNotNull(member.providerId, member.modelId).joinToString("/")
                            .ifBlank { stringResource(R.string.sod_room_model_default) }
                    Text(
                        text = "${toolLabel(member.toolId)} · $modelLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RoomMarkdownText(text = message.text)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatRoomTime(message.createdAtMillis),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (isUser) {
                        Text(
                            text =
                                if (seenBy > 0) {
                                    stringResource(R.string.sod_room_message_seen, seenBy)
                                } else {
                                    stringResource(R.string.sod_room_message_sent)
                                },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (message.handoffDepth > 0) {
                        BadgeChip(stringResource(R.string.sod_room_message_handoff))
                    }
                    if (message.text.contains("<redacted")) {
                        BadgeChip(stringResource(R.string.sod_room_message_redacted_badge))
                    }
                }
            }
        }
        if (isUser) {
            Box(Modifier.size(8.dp))
            MemberAvatar(name = authorName, memberId = "user")
        }
    }
}

@Composable
private fun BadgeChip(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** Compact Markdown rendering for room bubbles, reusing the chat parser. */
@Composable
internal fun RoomMarkdownText(text: String) {
    val blocks = remember(text) { MarkdownLite.parse(text) }
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBackground = MaterialTheme.colorScheme.surface
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            blocks.forEach { block ->
                RoomMarkdownBlock(block, linkColor, codeBackground)
            }
        }
    }
}

@Suppress("LongMethod") // One branch per Markdown block kind.
@Composable
private fun RoomMarkdownBlock(
    block: MarkdownBlock,
    linkColor: Color,
    codeBackground: Color,
) {
    when (block) {
        is MarkdownBlock.Heading ->
            Text(
                text = inlineAnnotated(block.inlines, linkColor, codeBackground),
                style =
                    when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                fontWeight = FontWeight.Bold,
            )
        is MarkdownBlock.Paragraph ->
            Text(
                text = inlineAnnotated(block.inlines, linkColor, codeBackground),
                style = MaterialTheme.typography.bodyMedium,
            )
        is MarkdownBlock.BulletList ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                block.items.forEach { item ->
                    Text(
                        text =
                            buildAnnotatedString {
                                append("•  ")
                                append(inlineAnnotated(item, linkColor, codeBackground))
                            },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        is MarkdownBlock.OrderedList ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                block.items.forEachIndexed { index, item ->
                    Text(
                        text =
                            buildAnnotatedString {
                                append("${index + 1}.  ")
                                append(inlineAnnotated(item, linkColor, codeBackground))
                            },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        is MarkdownBlock.CodeBlock ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = codeBackground,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = block.code,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier =
                        Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(8.dp),
                )
            }
        is MarkdownBlock.Blockquote ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = inlineAnnotated(block.inlines, linkColor, codeBackground),
                    style = MaterialTheme.typography.bodyMedium,
                    fontStyle = FontStyle.Italic,
                    modifier = Modifier.padding(8.dp),
                )
            }
        is MarkdownBlock.Table ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = block.headers.joinToString("  |  "),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                block.rows.forEach { row ->
                    Text(
                        text = row.joinToString("  |  "),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        is MarkdownBlock.DisplayMath ->
            Text(text = block.formula, style = MaterialTheme.typography.bodyMedium)
        MarkdownBlock.HorizontalRule ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
    }
}

private fun inlineAnnotated(
    inlines: List<MarkdownInline>,
    linkColor: Color,
    codeBackground: Color,
): AnnotatedString =
    buildAnnotatedString {
        fun appendInlines(nodes: List<MarkdownInline>) {
            nodes.forEach { node ->
                when (node) {
                    is MarkdownInline.Plain -> append(node.text)
                    is MarkdownInline.Bold ->
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            appendInlines(node.inlines)
                        }
                    is MarkdownInline.Italic ->
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            appendInlines(node.inlines)
                        }
                    is MarkdownInline.Strikethrough ->
                        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                            appendInlines(node.inlines)
                        }
                    is MarkdownInline.Code ->
                        withStyle(
                            SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground),
                        ) {
                            append(node.text)
                        }
                    is MarkdownInline.Link ->
                        withStyle(
                            SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                        ) {
                            append(node.text)
                        }
                    is MarkdownInline.Image -> append(node.text)
                }
            }
        }
        appendInlines(inlines)
    }

/** Local time for bubbles and quota labels; the date rides along off-day. */
internal fun formatRoomTime(millis: Long): String {
    val pattern =
        if (SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(millis)) ==
            SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        ) {
            "HH:mm"
        } else {
            "yyyy-MM-dd HH:mm"
        }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
}

/**
 * Copies [text] marked sensitive (Android 13+ hides it from the clipboard
 * preview and other apps' clipboard access is restricted). Used for manual
 * packets and audit exports, which the owner carries out by hand (5f).
 * Phase 6: the copy itself is the last boundary, so the text is re-scrubbed
 * here even though packet/export builders already redacted it.
 */
internal fun copySensitiveText(
    context: Context,
    label: String,
    text: String,
) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, SecretRedaction.redact(text))
    clip.description.extras =
        PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    clipboard.setPrimaryClip(clip)
}

/**
 * Room input with @mention completion and a pre-send secret warning (5f):
 * typing `@` offers enabled members (and @all/@الكل), and a message that
 * looks like it carries a secret asks before sending, offering the redacted
 * version explicitly.
 */
@Suppress("LongMethod") // One card/bubble layout, kept whole.
@Composable
internal fun RoomInputRow(
    input: TextFieldValue,
    onInputChange: (TextFieldValue) -> Unit,
    members: List<MemberEntity>,
    running: Boolean,
    onStop: () -> Unit,
    onSend: (String) -> Boolean,
) {
    var secretReport by remember { mutableStateOf<SecretRedaction.RedactionReport?>(null) }
    val query =
        remember(input) {
            MentionParser.completionQuery(input.text, input.selection.start)
        }
    val suggestions =
        remember(query, members) {
            if (query == null) {
                emptyList()
            } else {
                val slugs =
                    members.filter { it.enabled }.map { it.mentionSlug } +
                        listOf(MentionParser.ALL_SLUG_EN, MentionParser.ALL_SLUG_AR)
                slugs.filter { it.startsWith(query, ignoreCase = true) }.distinct().take(6)
            }
        }
    Column {
        if (suggestions.isNotEmpty()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                suggestions.forEach { slug ->
                    AssistChip(
                        onClick = {
                            val (text, cursor) =
                                MentionParser.applyCompletion(input.text, input.selection.start, slug)
                            onInputChange(TextFieldValue(text, TextRange(cursor)))
                        },
                        label = { Text("@$slug") },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                label = { Text(stringResource(R.string.sod_room_input_hint)) },
                modifier = Modifier.weight(1f),
                maxLines = 4,
            )
            if (running) {
                OutlinedButton(onClick = onStop) {
                    Text(stringResource(R.string.sod_room_stop))
                }
            } else {
                Button(
                    enabled = input.text.isNotBlank(),
                    onClick = {
                        val report = SecretRedaction.redactWithReport(input.text.trim())
                        if (report.hasSecrets) {
                            secretReport = report
                        } else if (onSend(input.text.trim())) {
                            onInputChange(TextFieldValue(""))
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_send))
                }
            }
        }
    }
    secretReport?.let { report ->
        AlertDialog(
            onDismissRequest = { secretReport = null },
            title = { Text(stringResource(R.string.sod_room_secret_warning_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            R.string.sod_room_secret_warning_body,
                            report.totalCount,
                            report.kindsSummary(),
                        ),
                    )
                    Text(
                        text = stringResource(R.string.sod_room_redaction_limit),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        secretReport = null
                        if (onSend(report.text)) onInputChange(TextFieldValue(""))
                    },
                ) {
                    Text(stringResource(R.string.sod_room_secret_send_redacted))
                }
            },
            dismissButton = {
                TextButton(onClick = { secretReport = null }) {
                    Text(stringResource(R.string.sod_room_secret_edit))
                }
            },
        )
    }
}

/** Approval/question card with a live countdown to auto-reject (5f). */
@Suppress("LongMethod") // One card/bubble layout, kept whole.
@Composable
internal fun RoomApprovalCard(
    approval: PendingRoomApproval,
    onDecide: (RoomApprovalDecision) -> Unit,
) {
    var remainingMillis by remember(approval.id) {
        mutableStateOf(
            (approval.createdAtMillis + approval.timeoutMillis - System.currentTimeMillis())
                .coerceAtLeast(0L),
        )
    }
    LaunchedEffect(approval.id) {
        while (remainingMillis > 0) {
            delay(500)
            remainingMillis =
                (approval.createdAtMillis + approval.timeoutMillis - System.currentTimeMillis())
                    .coerceAtLeast(0L)
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor =
                    if (approval.riskClass == ApprovalPolicy.RiskClass.DANGEROUS) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
            ),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text =
                    if (approval.kind == PendingRoomApproval.Kind.QUESTION) {
                        stringResource(R.string.sod_room_question_title, approval.memberSlug)
                    } else {
                        stringResource(R.string.sod_room_approval_title, approval.memberSlug)
                    },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            approval.riskClass?.let { risk ->
                val riskText =
                    when (risk) {
                        ApprovalPolicy.RiskClass.DANGEROUS -> R.string.sod_room_risk_dangerous
                        ApprovalPolicy.RiskClass.SENSITIVE -> R.string.sod_room_risk_sensitive
                        ApprovalPolicy.RiskClass.DEVICE_CONTROL -> R.string.sod_room_risk_device
                        ApprovalPolicy.RiskClass.NETWORK -> R.string.sod_room_risk_network
                        ApprovalPolicy.RiskClass.SHELL -> R.string.sod_room_risk_shell
                        ApprovalPolicy.RiskClass.STANDARD -> null
                    }
                if (riskText != null) {
                    Text(
                        text = stringResource(riskText),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(text = approval.description, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = stringResource(R.string.sod_room_needs_approval),
                style = MaterialTheme.typography.bodySmall,
            )
            if (approval.timeoutMillis > 0) {
                val fraction =
                    (remainingMillis.toFloat() / approval.timeoutMillis.toFloat())
                        .coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text =
                        if (remainingMillis > 0) {
                            stringResource(
                                R.string.sod_room_approval_countdown,
                                formatCountdown(remainingMillis),
                            )
                        } else {
                            stringResource(R.string.sod_room_approval_expired)
                        },
                    style = MaterialTheme.typography.labelMedium,
                    color =
                        if (remainingMillis > 0) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                )
            }
            if (approval.kind == PendingRoomApproval.Kind.QUESTION && approval.options.isNotEmpty()) {
                approval.options.forEach { option ->
                    OutlinedButton(
                        onClick = { onDecide(RoomApprovalDecision.Answer(option)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(option)
                    }
                }
                TextButton(onClick = { onDecide(RoomApprovalDecision.Reject) }) {
                    Text(stringResource(R.string.sod_room_reject))
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onDecide(RoomApprovalDecision.ApproveOnce) }) {
                        Text(stringResource(R.string.sod_room_approve_once))
                    }
                    OutlinedButton(onClick = { onDecide(RoomApprovalDecision.Reject) }) {
                        Text(stringResource(R.string.sod_room_reject))
                    }
                }
                Text(
                    text = stringResource(R.string.sod_room_approval_note),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

internal fun formatCountdown(millis: Long): String {
    val totalSeconds = (millis + 999) / 1000
    return "%d:%02d".format(Locale.US, totalSeconds / 60, totalSeconds % 60)
}

/**
 * Manual task card (5f): the packet starts folded, copying marks it sensitive
 * on the clipboard and is audited, and the card says how much was redacted.
 */
@Suppress("LongMethod") // One card/bubble layout, kept whole.
@Composable
internal fun ManualTaskCard(
    task: PendingManualTask,
    onDecide: (ManualTaskDecision) -> Unit,
    onCopied: () -> Unit,
) {
    val context = LocalContext.current
    var reply by remember(task.id) { mutableStateOf("") }
    var packetExpanded by remember(task.id) { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            ),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_manual_task_title, task.memberSlug),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = toolLabel(RoomTools.MANUAL_PREFIX + task.preset),
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = stringResource(R.string.sod_room_manual_task_note),
                style = MaterialTheme.typography.bodySmall,
            )
            if (task.redactionCount > 0) {
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_manual_redacted,
                            task.redactionCount,
                            task.redactionKinds,
                        ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            TextButton(onClick = { packetExpanded = !packetExpanded }) {
                Icon(
                    if (packetExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                )
                Text(
                    stringResource(
                        if (packetExpanded) {
                            R.string.sod_room_manual_packet_hide
                        } else {
                            R.string.sod_room_manual_packet_show
                        },
                    ),
                )
            }
            if (packetExpanded) {
                SelectionContainer {
                    Text(
                        text = task.packet,
                        style = MaterialTheme.typography.bodySmall,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 200.dp)
                                .verticalScroll(rememberScrollState()),
                    )
                }
            }
            OutlinedButton(
                onClick = {
                    copySensitiveText(context, "Sōd manual packet", task.packet)
                    onCopied()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.sod_room_manual_copy))
            }
            Text(
                text = stringResource(R.string.sod_room_manual_copy_sensitive_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.sod_room_redaction_limit),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = reply,
                onValueChange = { reply = it },
                label = { Text(stringResource(R.string.sod_room_manual_paste_hint)) },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 6,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = reply.isNotBlank(),
                    onClick = { onDecide(ManualTaskDecision.Imported(reply)) },
                ) {
                    Text(stringResource(R.string.sod_room_manual_import))
                }
                OutlinedButton(onClick = { onDecide(ManualTaskDecision.Cancelled) }) {
                    Text(stringResource(R.string.sod_room_manual_cancel))
                }
            }
        }
    }
}

/**
 * Phase 5d interrupted-turn card, now riding in the timeline: continue first
 * imports a reply that completed after the baseline if one exists, else sends
 * one follow-up in the same session; dismiss re-sends nothing.
 */
@Composable
internal fun InterruptedRunCard(
    run: RunEntity,
    member: MemberEntity?,
    running: Boolean,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
            ),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text =
                    if (member != null) {
                        stringResource(
                            R.string.sod_room_interrupted_title_member,
                            member.mentionSlug,
                        )
                    } else {
                        stringResource(R.string.sod_room_interrupted_title)
                    },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.sod_room_interrupted_body),
                style = MaterialTheme.typography.bodySmall,
            )
            if (run.readOnly) {
                Text(
                    text = stringResource(R.string.sod_room_interrupted_read_only),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !running && member?.enabled == true,
                    onClick = onContinue,
                ) {
                    Text(stringResource(R.string.sod_room_interrupted_continue))
                }
                OutlinedButton(onClick = onDismiss) {
                    Text(stringResource(R.string.sod_room_interrupted_dismiss))
                }
            }
            if (running) {
                Text(
                    text = stringResource(R.string.sod_room_interrupted_busy),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
