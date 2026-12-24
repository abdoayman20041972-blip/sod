package com.yugahashimoto.andcode.feature.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 5b/5c room UI: room list, create a room, add many members (official tools
 * on the owner's ordinary account — OpenCode/Codex/Antigravity/Claude Code — and
 * manual experimental services the owner carries by hand), and the room itself:
 * members, live task card, honest usage counter, transcript, in-room approval
 * card (approve once / reject, never "always"), manual task card (copy packet,
 * paste reply), send/stop.
 */

private val OFFICIAL_TOOLS = listOf("opencode", "codex", "antigravity", "claude-code")

private val TOOL_LABELS =
    mapOf(
        "opencode" to R.string.sod_room_tool_opencode,
        "codex" to R.string.sod_room_tool_codex,
        "antigravity" to R.string.sod_room_tool_antigravity,
        "claude-code" to R.string.sod_room_tool_claude_code,
        "manual:muse" to R.string.sod_room_manual_muse,
        "manual:instinct" to R.string.sod_room_manual_instinct,
        "manual:claude" to R.string.sod_room_manual_claude,
        "manual:chatgpt" to R.string.sod_room_manual_chatgpt,
        "manual:glm" to R.string.sod_room_manual_glm,
        "manual:qwen" to R.string.sod_room_manual_qwen,
        "manual:deepseek" to R.string.sod_room_manual_deepseek,
        "manual:kimi" to R.string.sod_room_manual_kimi,
        "manual:minimax" to R.string.sod_room_manual_minimax,
        "manual:doubao" to R.string.sod_room_manual_doubao,
        "manual:trae" to R.string.sod_room_manual_trae,
        "manual:manus" to R.string.sod_room_manual_manus,
        "manual:genspark" to R.string.sod_room_manual_genspark,
        "manual:perplexity" to R.string.sod_room_manual_perplexity,
        "manual:v0" to R.string.sod_room_manual_v0,
    )

@Composable
private fun toolLabel(toolId: String): String = stringResource(TOOL_LABELS[toolId] ?: R.string.sod_room_manual_service)

@Composable
private fun sourceLabelFor(toolId: String): String =
    stringResource(
        when (toolId) {
            "codex" -> R.string.sod_room_source_codex
            "antigravity" -> R.string.sod_room_source_antigravity
            "claude-code" -> R.string.sod_room_source_claude_code
            "opencode" -> R.string.sod_room_account_source_default
            else -> R.string.sod_room_source_manual
        },
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomListScreen(
    viewModel: RoomViewModel,
    onOpenDrawer: () -> Unit,
    onOpenRoom: (String) -> Unit,
) {
    val rooms by viewModel.rooms.collectAsState(initial = emptyList())
    val runningRooms by viewModel.runningRooms.collectAsState()
    var showCreate by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sod_room_title)) },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = null)
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreate = true }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.sod_room_create))
            }
        },
    ) { padding ->
        if (rooms.isEmpty()) {
            Text(
                text = stringResource(R.string.sod_room_list_empty),
                modifier = Modifier.padding(padding).padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(rooms, key = { it.id }) { room ->
                    RoomCard(
                        room = room,
                        running = room.id in runningRooms,
                        onOpenRoom = onOpenRoom,
                    )
                }
            }
        }
    }

    if (showCreate) {
        MemberDialog(
            viewModel = viewModel,
            title = stringResource(R.string.sod_room_create),
            showRoomTitle = true,
            onDismiss = { showCreate = false },
            onConfirm = { form, onError ->
                viewModel.createRoom(
                    title = form.roomTitle,
                    memberName = form.memberName,
                    mentionSlug = form.slug,
                    role = form.role,
                    providerId = form.providerId,
                    modelId = form.modelId,
                    sourceLabel = form.sourceLabel,
                    toolId = form.toolId,
                    onCreated = { roomId ->
                        showCreate = false
                        onOpenRoom(roomId)
                    },
                )
                onError(false)
            },
        )
    }
}

@Composable
private fun RoomCard(
    room: RoomEntity,
    running: Boolean,
    onOpenRoom: (String) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable { onOpenRoom(room.id) },
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(room.title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.sod_room_workspace, room.workspacePath),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (running) {
                Text(
                    text = stringResource(R.string.sod_room_running),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

private data class MemberForm(
    val roomTitle: String,
    val memberName: String,
    val slug: String,
    val role: String,
    val toolId: String,
    val providerId: String?,
    val modelId: String?,
    val sourceLabel: String,
)

@Suppress("LongMethod") // One dialog holding the whole member form state.
@Composable
private fun MemberDialog(
    viewModel: RoomViewModel,
    title: String,
    showRoomTitle: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (MemberForm, (Boolean) -> Unit) -> Unit,
) {
    var roomTitle by remember { mutableStateOf("") }
    var memberName by remember { mutableStateOf("") }
    var slug by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var toolId by remember { mutableStateOf("opencode") }
    var providerId by remember { mutableStateOf<String?>(null) }
    var modelId by remember { mutableStateOf<String?>(null) }
    var slugTaken by remember { mutableStateOf(false) }

    val catalogState by viewModel.catalog.collectAsState()
    LaunchedEffect(toolId) {
        providerId = null
        modelId = null
        if (!RoomTools.isManual(toolId)) viewModel.loadCatalog(toolId)
    }

    val slugValid =
        slug.matches(Regex("[\\p{L}\\p{N}_-]+")) &&
            slug != MentionParser.ALL_SLUG_AR &&
            !slug.equals(MentionParser.ALL_SLUG_EN, ignoreCase = true)
    val canConfirm = memberName.isNotBlank() && slugValid && role.isNotBlank()
    val sourceLabel = sourceLabelFor(toolId)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                if (showRoomTitle) {
                    OutlinedTextField(
                        value = roomTitle,
                        onValueChange = { roomTitle = it },
                        label = { Text(stringResource(R.string.sod_room_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                ToolPicker(toolId = toolId, onPick = { toolId = it })
                MemberFields(
                    memberName = memberName,
                    onMemberNameChange = { memberName = it },
                    slug = slug,
                    onSlugChange = {
                        slug = it.trim()
                        slugTaken = false
                    },
                    slugValid = slugValid,
                    slugTaken = slugTaken,
                    role = role,
                    onRoleChange = { role = it },
                )
                if (!RoomTools.isManual(toolId)) {
                    ProviderModelPickers(
                        catalogState = catalogState,
                        toolId = toolId,
                        providerId = providerId,
                        modelId = modelId,
                        onProviderPick = { picked ->
                            providerId = picked
                            modelId = null
                        },
                        onModelPick = { picked -> modelId = picked },
                    )
                }
                Text(
                    text = stringResource(R.string.sod_room_account_source) + ": " + sourceLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = canConfirm,
                onClick = {
                    val fixedProvider = RoomTools.fixedProviderId(toolId)
                    onConfirm(
                        MemberForm(
                            roomTitle = roomTitle,
                            memberName = memberName.trim(),
                            slug = slug,
                            role = role.trim(),
                            toolId = toolId,
                            // Both or neither for OpenCode; a fixed-provider tool
                            // always names its own provider with a picked model.
                            providerId =
                                when {
                                    RoomTools.isManual(toolId) -> null
                                    modelId == null -> null
                                    fixedProvider != null -> fixedProvider
                                    else -> providerId
                                },
                            modelId = if (RoomTools.isManual(toolId)) null else modelId,
                            sourceLabel = sourceLabel,
                        ),
                    ) { taken -> slugTaken = taken }
                },
            ) {
                Text(stringResource(R.string.sod_room_create_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.sod_room_cancel))
            }
        },
    )
}

@Composable
private fun ToolPicker(
    toolId: String,
    onPick: (String) -> Unit,
) {
    val toolIds = OFFICIAL_TOOLS + RoomTools.MANUAL_PRESETS.map { RoomTools.MANUAL_PREFIX + it }
    val options = mutableListOf<Pair<String?, String>>()
    for (id in toolIds) {
        options += id to toolLabel(id)
    }
    PickerField(
        label = stringResource(R.string.sod_room_tool),
        value = toolLabel(toolId),
        options = options,
        onPick = { picked -> picked?.let(onPick) },
    )
}

@Composable
private fun MemberFields(
    memberName: String,
    onMemberNameChange: (String) -> Unit,
    slug: String,
    onSlugChange: (String) -> Unit,
    slugValid: Boolean,
    slugTaken: Boolean,
    role: String,
    onRoleChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = memberName,
        onValueChange = onMemberNameChange,
        label = { Text(stringResource(R.string.sod_room_member_name)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = slug,
        onValueChange = onSlugChange,
        label = { Text(stringResource(R.string.sod_room_member_slug)) },
        singleLine = true,
        isError = (slug.isNotEmpty() && !slugValid) || slugTaken,
        supportingText = {
            when {
                slugTaken -> Text(stringResource(R.string.sod_room_slug_taken))
                slug.isNotEmpty() && !slugValid ->
                    Text(stringResource(R.string.sod_room_member_slug_invalid))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = role,
        onValueChange = onRoleChange,
        label = { Text(stringResource(R.string.sod_room_member_role)) },
        placeholder = { Text(stringResource(R.string.sod_room_role_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ProviderModelPickers(
    catalogState: RoomViewModel.CatalogState,
    toolId: String,
    providerId: String?,
    modelId: String?,
    onProviderPick: (String?) -> Unit,
    onModelPick: (String?) -> Unit,
) {
    val catalog = (catalogState as? RoomViewModel.CatalogState.Loaded)?.catalog
    val fixedProvider = RoomTools.fixedProviderId(toolId)
    val connectedProviders =
        catalog?.all?.filter { provider ->
            provider.id in catalog.connected &&
                provider.models.isNotEmpty() &&
                (fixedProvider == null || provider.id == fixedProvider)
        }.orEmpty()
    val selectedProvider =
        if (fixedProvider != null) {
            connectedProviders.firstOrNull()
        } else {
            connectedProviders.firstOrNull { it.id == providerId }
        }
    val models =
        selectedProvider?.models?.values
            ?.filter { it.status != "deprecated" }
            ?.sortedBy { it.name }
            .orEmpty()

    when (catalogState) {
        RoomViewModel.CatalogState.Loading, RoomViewModel.CatalogState.Idle ->
            Text(
                stringResource(R.string.sod_room_catalog_loading),
                style = MaterialTheme.typography.bodySmall,
            )
        is RoomViewModel.CatalogState.Failed ->
            Text(
                stringResource(R.string.sod_room_catalog_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        is RoomViewModel.CatalogState.Loaded -> {
            if (connectedProviders.isEmpty()) {
                Text(
                    stringResource(R.string.sod_room_catalog_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                if (fixedProvider == null) {
                    PickerField(
                        label = stringResource(R.string.sod_room_provider),
                        value =
                            selectedProvider?.name
                                ?: stringResource(R.string.sod_room_model_default),
                        options =
                            listOf(null to stringResource(R.string.sod_room_model_default)) +
                                connectedProviders.map { it.id to it.name },
                        onPick = onProviderPick,
                    )
                }
                if (selectedProvider != null) {
                    PickerField(
                        label = stringResource(R.string.sod_room_model),
                        value =
                            models.firstOrNull { it.id == modelId }?.name
                                ?: stringResource(R.string.sod_room_model_default),
                        options =
                            listOf(null to stringResource(R.string.sod_room_model_default)) +
                                models.map { it.id to it.name },
                        onPick = onModelPick,
                    )
                }
            }
        }
    }
}

@Composable
private fun PickerField(
    label: String,
    value: String,
    options: List<Pair<String?, String>>,
    onPick: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().clickable { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        expanded = false
                        onPick(id)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(
    room: RoomEntity,
    viewModel: RoomViewModel,
    onBack: () -> Unit,
) {
    val members by viewModel.members(room.id).collectAsState(initial = emptyList())
    val messages by viewModel.messages(room.id).collectAsState(initial = emptyList())
    val tasks by viewModel.tasks(room.id).collectAsState(initial = emptyList())
    val runningRooms by viewModel.runningRooms.collectAsState()
    val pendingApprovals by viewModel.pendingApprovals.collectAsState()
    val pendingManual by viewModel.pendingManualTasks.collectAsState()
    val taskCards by viewModel.taskCards.collectAsState()
    val usage by viewModel.usage.collectAsState()
    val interruptedRuns by viewModel.interruptedRuns(room.id).collectAsState(initial = emptyList())
    val running = room.id in runningRooms
    val roomApprovals = pendingApprovals.filter { it.roomId == room.id }
    val roomManual = pendingManual.filter { it.roomId == room.id }

    var input by remember { mutableStateOf("") }
    var showAddMember by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    // Quota refreshes when the room opens (and again as turns settle); the
    // card shows when the figures were taken, or that quota is not reported.
    LaunchedEffect(room.id) {
        viewModel.refreshUsage(room.id)
    }
    LaunchedEffect(running, messages.size, members.size) {
        viewModel.refreshUsage(room.id)
    }

    Scaffold(
        topBar = {
            RoomTopBar(
                title = room.title,
                onBack = onBack,
                onAddMember = { showAddMember = true },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().imePadding(),
        ) {
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
            MembersCard(members = members, viewModel = viewModel)
            TaskCard(live = taskCards[room.id], last = tasks.firstOrNull())
            UsageCard(members = members, usage = usage)
            interruptedRuns.forEach { run ->
                InterruptedRunCard(
                    run = run,
                    member = members.firstOrNull { it.id == run.memberId },
                    running = running,
                    onContinue = { viewModel.resumeInterrupted(run.id) },
                    onDismiss = { viewModel.dismissInterrupted(run.id) },
                )
            }
            RoomTranscript(
                messages = messages,
                members = members,
                listState = listState,
                modifier = Modifier.weight(1f),
            )
            roomManual.forEach { task ->
                ManualTaskCard(
                    task = task,
                    onDecide = { decision -> viewModel.decideManual(task.id, decision) },
                )
            }
            roomApprovals.forEach { approval ->
                RoomApprovalCard(
                    approval = approval,
                    onDecide = { decision -> viewModel.decide(approval.id, decision) },
                )
            }
            RoomInputRow(
                input = input,
                onInputChange = { input = it },
                running = running,
                onStop = { viewModel.stop(room.id) },
                onSend = {
                    if (viewModel.submit(room.id, input.trim())) input = ""
                },
            )
        }
    }

    if (showAddMember) {
        AddMemberDialog(
            viewModel = viewModel,
            roomId = room.id,
            onDismiss = { showAddMember = false },
        )
    }
}

@Composable
private fun AddMemberDialog(
    viewModel: RoomViewModel,
    roomId: String,
    onDismiss: () -> Unit,
) {
    MemberDialog(
        viewModel = viewModel,
        title = stringResource(R.string.sod_room_add_member),
        showRoomTitle = false,
        onDismiss = onDismiss,
        onConfirm = { form, onError ->
            viewModel.addMember(
                roomId = roomId,
                memberName = form.memberName,
                mentionSlug = form.slug,
                role = form.role,
                toolId = form.toolId,
                providerId = form.providerId,
                modelId = form.modelId,
                sourceLabel = form.sourceLabel,
                onResult = { added ->
                    if (added) onDismiss() else onError(true)
                },
            )
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomTopBar(
    title: String,
    onBack: () -> Unit,
    onAddMember: () -> Unit,
) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
        },
        actions = {
            IconButton(onClick = onAddMember) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.sod_room_add_member),
                )
            }
        },
    )
}

@Composable
private fun RoomTranscript(
    messages: List<RoomMessageEntity>,
    members: List<MemberEntity>,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            RoomMessageRow(message = message, members = members)
        }
    }
}

@Composable
private fun MembersCard(
    members: List<MemberEntity>,
    viewModel: RoomViewModel,
) {
    if (members.isEmpty()) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_members),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            members.forEach { member -> MemberLine(member = member, viewModel = viewModel) }
        }
    }
}

@Composable
private fun MemberLine(
    member: MemberEntity,
    viewModel: RoomViewModel,
) {
    val profile by produceState(initialValue = null as String?, member.accountProfileId) {
        value = viewModel.accountProfile(member.accountProfileId)?.sourceLabel
    }
    val modelLabel =
        listOfNotNull(member.providerId, member.modelId).joinToString("/")
            .ifBlank { stringResource(R.string.sod_room_model_default) }
    val badges = mutableListOf(toolLabel(member.toolId))
    if (RoomTools.isManual(member.toolId)) badges += stringResource(R.string.sod_room_manual_badge)
    if (member.isLeader) badges += stringResource(R.string.sod_room_leader_badge)
    val badgeText = badges.joinToString(" · ")
    Text(
        text =
            stringResource(R.string.sod_room_member_line, member.mentionSlug, modelLabel) +
                " · " + badgeText + " · " + member.role +
                (profile?.let { " · $it" } ?: ""),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun TaskCard(
    live: RoomTaskCard?,
    last: TaskEntity?,
) {
    if (live == null && last == null) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_task_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            if (live != null) {
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_task_running,
                            live.memberSlug,
                            toolLabel(live.toolId),
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (last != null) {
                Text(
                    text = last.title,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_task_state,
                            last.state,
                            last.turnsUsed,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun UsageCard(
    members: List<MemberEntity>,
    usage: Map<String, MemberUsage>,
) {
    if (members.isEmpty()) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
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

@Composable
private fun UsageLine(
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
                formatQuotaTime(resetsAt * 1000),
            )
    }
    val updatedAt = usage?.quotaUpdatedAtMillis
    parts +=
        if (updatedAt != null) {
            stringResource(R.string.sod_room_quota_updated, formatQuotaTime(updatedAt))
        } else {
            stringResource(R.string.sod_room_quota_update_unknown)
        }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ManualTaskCard(
    task: PendingManualTask,
    onDecide: (ManualTaskDecision) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var reply by remember(task.id) { mutableStateOf("") }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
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
            Text(
                text = task.packet,
                style = MaterialTheme.typography.bodySmall,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState()),
            )
            OutlinedButton(
                onClick = { clipboard.setText(AnnotatedString(task.packet)) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.sod_room_manual_copy))
            }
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

@Composable
private fun RoomInputRow(
    input: String,
    onInputChange: (String) -> Unit,
    running: Boolean,
    onStop: () -> Unit,
    onSend: () -> Unit,
) {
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
                enabled = input.isNotBlank(),
                onClick = onSend,
            ) {
                Text(stringResource(R.string.sod_room_send))
            }
        }
    }
}

@Composable
private fun RoomMessageRow(
    message: RoomMessageEntity,
    members: List<MemberEntity>,
) {
    val author =
        when (message.authorKind) {
            RoomAuthorKind.USER.name -> stringResource(R.string.sod_room_author_you)
            RoomAuthorKind.MEMBER.name ->
                members.firstOrNull { it.id == message.authorMemberId }
                    ?.let { "@${it.mentionSlug}" } ?: stringResource(R.string.sod_room_title)
            else -> stringResource(R.string.sod_room_author_system)
        }
    val isSystem = message.authorKind == RoomAuthorKind.SYSTEM.name
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            if (isSystem) {
                CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            } else {
                CardDefaults.cardColors()
            },
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                text = author,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(text = message.text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun RoomApprovalCard(
    approval: PendingRoomApproval,
    onDecide: (RoomApprovalDecision) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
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

/** Local time for quota freshness/reset labels; the date rides along off-day. */
private fun formatQuotaTime(millis: Long): String {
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
 * Phase 5d: an interrupted turn waiting on the owner. Continue first imports
 * a reply that completed after the baseline if one exists, else sends one
 * follow-up in the same session; dismiss re-sends nothing. Nothing here runs
 * automatically, and both actions claim the decision exactly once.
 */
@Composable
private fun InterruptedRunCard(
    run: RunEntity,
    member: MemberEntity?,
    running: Boolean,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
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
