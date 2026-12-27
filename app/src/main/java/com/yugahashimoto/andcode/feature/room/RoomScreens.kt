package com.yugahashimoto.andcode.feature.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity

/**
 * Phase 5b/5c/5e room UI: room list, create a room, add many members (official tools
 * on the owner's ordinary account — OpenCode/Codex/Antigravity/Claude Code — and
 * manual experimental services the owner carries by hand), and the room itself:
 * members, live task card, honest usage counter, transcript, in-room approval
 * card (approve once / reject, never "always"), manual task card (copy packet,
 * paste reply), send/stop. Phase 13 ACP doors sit beside the direct doors;
 * acp:muse-code is Meta's coding agent, not personal Muse.
 */
private val OFFICIAL_TOOLS =
    listOf(
        "opencode",
        "codex",
        "antigravity",
        "claude-code",
        "acp:claude-code",
        "acp:codex",
        "acp:muse-code",
    )

/** Every selectable member tool: official, phase 12 external, manual, phase 11 web, GLM API key. */
private fun allToolIds(): List<String> =
    OFFICIAL_TOOLS +
        RoomTools.EXTERNAL_PRESETS.map { RoomTools.EXTERNAL_PREFIX + it } +
        RoomTools.MANUAL_PRESETS.map { RoomTools.MANUAL_PREFIX + it } +
        RoomTools.WEB_PRESETS.map { RoomTools.WEB_PREFIX + it } +
        RoomTools.GLM_API_TOOL

private val TOOL_LABELS =
    mapOf(
        "opencode" to R.string.sod_room_tool_opencode,
        "codex" to R.string.sod_room_tool_codex,
        "antigravity" to R.string.sod_room_tool_antigravity,
        "claude-code" to R.string.sod_room_tool_claude_code,
        "external:muse" to R.string.sod_room_external_muse,
        "external:instinct" to R.string.sod_room_external_instinct,
        "acp:claude-code" to R.string.sod_room_tool_claude_code,
        "acp:codex" to R.string.sod_room_tool_codex,
        "acp:muse-code" to R.string.sod_room_tool_muse_code_acp,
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
        "web:glm" to R.string.sod_room_web_glm,
        "web:qwen" to R.string.sod_room_web_qwen,
        "web:deepseek" to R.string.sod_room_web_deepseek,
        "web:kimi" to R.string.sod_room_web_kimi,
        "web:claude" to R.string.sod_room_web_claude,
        "web:chatgpt" to R.string.sod_room_web_chatgpt,
        RoomTools.GLM_API_TOOL to R.string.sod_room_glm_api,
    )

@Composable
internal fun toolLabel(toolId: String): String {
    val label = stringResource(TOOL_LABELS[toolId] ?: R.string.sod_room_manual_service)
    // The ACP door is named as such; Muse Code's own label already says ACP.
    return if (RoomTools.isAcp(toolId) && toolId != "acp:muse-code") "$label · ACP" else label
}

@Composable
private fun sourceLabelFor(toolId: String): String =
    stringResource(
        when (RoomTools.baseToolId(toolId)) {
            "codex" -> R.string.sod_room_source_codex
            "antigravity" -> R.string.sod_room_source_antigravity
            "claude-code" -> R.string.sod_room_source_claude_code
            "muse-code" -> R.string.sod_room_tool_muse_code_acp
            "opencode" -> R.string.sod_room_account_source_default
            RoomTools.GLM_API_TOOL -> R.string.sod_room_source_glm_api
            "external:muse", "external:instinct" -> R.string.sod_room_source_external
            else ->
                if (RoomTools.isWeb(toolId)) {
                    R.string.sod_room_source_web
                } else {
                    R.string.sod_room_source_manual
                }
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
    var deletingRoom by remember { mutableStateOf<RoomEntity?>(null) }
    var deleteRoomError by remember { mutableStateOf<RoomDeleteResult?>(null) }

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
                        onDeleteRoom = { deletingRoom = room },
                    )
                }
            }
        }
    }

    RoomDeleteDialogs(
        room = deletingRoom,
        error = deleteRoomError,
        onDismissRoom = { deletingRoom = null },
        onDelete = { roomId, onResult -> viewModel.deleteRoom(roomId, onResult) },
        onError = { deleteRoomError = it },
        onDismissError = { deleteRoomError = null },
    )

    if (showCreate) {
        CreateRoomDialog(
            viewModel = viewModel,
            onDismiss = { showCreate = false },
            onCreated = { roomId ->
                showCreate = false
                onOpenRoom(roomId)
            },
        )
    }
}

/** Create-room entry into the two-step member setup dialog. */
@Composable
private fun CreateRoomDialog(
    viewModel: RoomViewModel,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    MemberSetupDialog(
        viewModel = viewModel,
        mode = MemberSetupMode.CREATE_ROOM,
        title = stringResource(R.string.sod_room_create),
        confirmLabel = stringResource(R.string.sod_room_create_action),
        roomName = "",
        initialMember = null,
        initialProfile = null,
        roomMembers = emptyList(),
        onDismiss = onDismiss,
        onConfirm = { setup, roomTitle, onResult ->
            viewModel.createRoom(
                title = roomTitle,
                setup = setup,
                onCreated = { roomId ->
                    onResult(MemberSetupResult.SUCCESS)
                    onCreated(roomId)
                },
                onError = onResult,
            )
        },
    )
}

/**
 * Delete-room confirmation and its refusal dialog. Confirming disables
 * both buttons until the deletion answers, so a double tap cannot launch
 * a second deletion; a room that is already gone counts as deleted, and a
 * running room or a failed deletion is reported back as an error.
 */
@Composable
private fun RoomDeleteDialogs(
    room: RoomEntity?,
    error: RoomDeleteResult?,
    onDismissRoom: () -> Unit,
    onDelete: (String, (RoomDeleteResult) -> Unit) -> Unit,
    onError: (RoomDeleteResult) -> Unit,
    onDismissError: () -> Unit,
) {
    var deleting by remember(room?.id) { mutableStateOf(false) }
    room?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!deleting) onDismissRoom() },
            title = {
                Text(stringResource(R.string.sod_room_delete_room_title, target.title))
            },
            text = { Text(stringResource(R.string.sod_room_delete_room_body)) },
            confirmButton = {
                Button(
                    enabled = !deleting,
                    onClick = {
                        deleting = true
                        onDelete(target.id) { result ->
                            deleting = false
                            onDismissRoom()
                            if (result == RoomDeleteResult.ROOM_RUNNING ||
                                result == RoomDeleteResult.FAILED
                            ) {
                                onError(result)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_delete_room))
                }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = onDismissRoom) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            },
        )
    }
    if (error != null) {
        AlertDialog(
            onDismissRequest = onDismissError,
            title = { Text(stringResource(R.string.sod_room_delete_room)) },
            text = {
                Text(
                    stringResource(
                        if (error == RoomDeleteResult.FAILED) {
                            R.string.sod_room_delete_room_failed
                        } else {
                            R.string.sod_room_delete_room_running
                        },
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = onDismissError) {
                    Text(stringResource(R.string.project_actions_close))
                }
            },
        )
    }
}

@Composable
private fun RoomCard(
    room: RoomEntity,
    running: Boolean,
    onOpenRoom: (String) -> Unit,
    onDeleteRoom: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable { onOpenRoom(room.id) },
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    room.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDeleteRoom) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription =
                            stringResource(R.string.sod_room_delete_room),
                    )
                }
            }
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

/**
 * Phase 12 gate for external setup on the setup screen: a new dedicated
 * profile must name a valid endpoint (and, for Instinct, its MTProto API credentials); editing
 * an existing profile may leave fields blank to keep the saved setup.
 */
private fun externalSetupValid(
    toolId: String,
    endpoint: String,
    telegramApiId: String,
    telegramApiHash: String,
    existingProfile: Boolean,
): Boolean {
    val preset = ExternalPreset.fromToolId(toolId) ?: return true
    val allBlank = endpoint.isBlank() && telegramApiId.isBlank() && telegramApiHash.isBlank()
    if (existingProfile && allBlank) return true
    if (ExternalBoundary.endpointError(preset, endpoint) != null) return false
    return preset != ExternalPreset.INSTINCT ||
        (telegramApiId.isNotBlank() && telegramApiHash.isNotBlank())
}

/**
 * Whether the model decision may confirm: experimental and external members
 * pick no model here, and everyone else must not still be undecided (the
 * account default is preselected, so this only guards a legacy edit).
 */
private fun modelChoiceReady(
    toolId: String,
    modelChoice: ModelChoice,
): Boolean =
    isExperimentalTool(toolId) || RoomTools.isExternal(toolId) ||
        modelChoice != ModelChoice.Undecided

/** The setup screen's starting model choice; a new member preselects the account default. */
private fun initialModelChoice(initialMember: MemberEntity?): ModelChoice =
    if (initialMember != null) {
        modelChoiceOf(initialMember.toolId, initialMember.providerId, initialMember.modelId)
    } else {
        // Preselected: confirming never requires a model step.
        ModelChoice.AccountDefault
    }

private enum class MemberSetupMode { CREATE_ROOM, ADD_MEMBER, EDIT_MEMBER }

/**
 * Preset roles offered as multi-select chips on the setup screen, as
 * stable preset id to localized label resource. The id is what gets
 * stored on the member, never the localized label, so a preset keeps
 * its meaning in every UI language (legacy stored labels are still
 * recognized by [RoomRoles]).
 */
internal val ROLE_PRESETS: List<Pair<String, Int>> =
    listOf(
        RoomRoles.COORDINATOR_ID to R.string.sod_room_role_coordinator,
        RoomRoles.PLANNER_ID to R.string.sod_room_role_planner,
        "architect" to R.string.sod_room_role_architect,
        RoomRoles.IMPLEMENTER_ID to R.string.sod_room_role_implementer,
        "reviewer" to R.string.sod_room_role_reviewer,
        RoomRoles.CODE_REVIEWER_ID to R.string.sod_room_role_code_reviewer,
        RoomRoles.UI_REVIEWER_ID to R.string.sod_room_role_ui_reviewer,
        "auditor" to R.string.sod_room_role_auditor,
        "tester" to R.string.sod_room_role_tester,
        "debugger" to R.string.sod_room_role_debugger,
        "security" to R.string.sod_room_role_security,
        "researcher" to R.string.sod_room_role_researcher,
        "writer" to R.string.sod_room_role_writer,
        "translator" to R.string.sod_room_role_translator,
        "ui-designer" to R.string.sod_room_role_ui_designer,
        "devops" to R.string.sod_room_role_devops,
        "data" to R.string.sod_room_role_data,
    )

/**
 * Member setup in two sequential steps (owner order 2026-12-26), creating a
 * room, adding a member, and editing one alike. Step one: room name (when
 * creating), tool/service at the front, account, tool-specific setup, and
 * model. Step two: role (preset multi-select plus a free-text function),
 * the editable mention/call name, and the plan/build permission. Back and
 * Next only switch the visible step; every choice lives in this dialog's
 * state, so navigating never loses one. The account is picked by the name
 * the owner wrote for it, or a new account is created simply by writing a
 * new name in the same field; a new internal profile is named after the
 * room automatically, with no field for it, no source field, and no profile
 * warning. The mention name starts derived from the account/room and stays
 * editable, checked for format and duplication before confirming. The
 * account default model is preselected and changing it is optional.
 * Enabled and leadership are not fields: defaults for a new member (leader
 * for a room's first), preserved when editing; the external
 * read-only/never-leader ceiling is enforced by the coordinator.
 *
 * The phase 11/12/13 tools sit in the same provider list: a web tool shows
 * its warning under the account, an external tool shows its endpoint (and
 * Instinct's Telegram API credentials) there, and the GLM API tool shows
 * its key field — all on step one, under the account.
 *
 * Movement: the dialog content has one fixed height and one scroll state,
 * so loading models, an error line, or switching provider never resizes
 * or jumps the dialog; dropdowns are popups and never push the
 * content; ime padding keeps the keyboard from re-laying-out the screen.
 */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod") // Two steps, one dialog holding all setup state.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemberSetupDialog(
    viewModel: RoomViewModel,
    mode: MemberSetupMode,
    title: String,
    confirmLabel: String,
    roomName: String,
    initialMember: MemberEntity?,
    initialProfile: AccountProfileEntity?,
    roomMembers: List<MemberEntity>,
    onDismiss: () -> Unit,
    onConfirm: (MemberSetup, String, (MemberSetupResult) -> Unit) -> Unit,
) {
    val profiles by viewModel.accountProfiles.collectAsState(initial = emptyList())
    val catalogState by viewModel.catalog.collectAsState()
    val presets = ROLE_PRESETS.map { (id, labelRes) -> id to stringResource(labelRes) }
    val stateKey = initialMember?.id
    var roomTitle by remember(stateKey) { mutableStateOf(roomName) }
    var toolId by remember(stateKey) { mutableStateOf(initialMember?.toolId ?: "opencode") }
    var accountName by remember(stateKey) { mutableStateOf(initialProfile?.displayName ?: "") }
    // Editing starts from the member's own account; a new member starts
    // untouched so the first saved account of the provider is preselected.
    var accountTouched by remember(stateKey) { mutableStateOf(initialMember != null) }
    val initialRoles = remember(stateKey) { splitMemberRoles(initialMember?.role ?: "") }
    var selectedRoles by remember(stateKey) { mutableStateOf(initialRoles.first) }
    var customRole by remember(stateKey) { mutableStateOf(initialRoles.second) }
    var modelChoice by remember(stateKey) { mutableStateOf(initialModelChoice(initialMember)) }
    var permission by remember(stateKey) {
        mutableStateOf(initialMemberPermission(initialMember?.permission))
    }
    var modelSearch by remember(stateKey) { mutableStateOf("") }
    var glmApiKey by remember(stateKey) { mutableStateOf("") }
    // Phase 12 external setup; blank on edit keeps the saved dedicated-account setup.
    var externalEndpoint by remember(stateKey) { mutableStateOf("") }
    var telegramApiId by remember(stateKey) { mutableStateOf("") }
    var telegramApiHash by remember(stateKey) { mutableStateOf("") }
    var errorResult by remember(stateKey) { mutableStateOf<MemberSetupResult?>(null) }
    // Two sequential steps; all choices above live across both.
    var step by remember(stateKey) { mutableStateOf(1) }
    var mentionSlug by remember(stateKey) {
        mutableStateOf(initialMember?.mentionSlug ?: "")
    }
    var mentionSlugTouched by remember(stateKey) {
        mutableStateOf(initialMember != null)
    }

    LaunchedEffect(toolId) {
        // ACP members run the account default model; no catalog is loaded.
        if (!isExperimentalTool(toolId) && !RoomTools.isExternal(toolId) && !RoomTools.isAcp(toolId)) {
            viewModel.loadCatalog(toolId)
        }
    }

    // Preselect the first account the owner saved for this provider until
    // they pick or write one themselves; typing is never overwritten.
    LaunchedEffect(toolId, profiles) {
        if (!accountTouched) {
            accountName =
                profiles.firstOrNull { it.toolId == toolId }?.displayName ?: ""
        }
    }

    // The mention name starts derived from the account (or room) name and
    // follows it until the owner edits the name itself on step two.
    LaunchedEffect(accountName, roomTitle, roomMembers) {
        if (!mentionSlugTouched) {
            mentionSlug =
                deriveMentionSlug(
                    name = accountName.ifBlank { roomTitle },
                    takenSlugs = roomMembers.map { it.mentionSlug },
                )
        }
    }

    // The account the typed/picked name resolves to right now: an existing
    // account keeps its saved external setup when the fields stay blank,
    // while a new external account must name a valid endpoint (and, for
    // Instinct, its Telegram API credentials) before confirming.
    val accountChoice =
        resolveAccountChoice(
            accountName = accountName,
            toolId = toolId,
            profiles = profiles,
            currentProfileId = initialMember?.accountProfileId,
            // A new profile is named after the room, automatically.
            newProfileName = roomTitle,
        )
    // No source field on this screen; a new profile still records where the
    // account lives (official/web/external/GLM/ACP), as the wizard did.
    val autoSourceLabel = sourceLabelFor(toolId)
    val firstStepReady =
        memberSetupFirstStepReady(
            roomName = roomTitle,
            accountName = accountName,
            roomNameRequired = mode == MemberSetupMode.CREATE_ROOM,
            externalSetupValid =
                externalSetupValid(
                    toolId,
                    externalEndpoint,
                    telegramApiId,
                    telegramApiHash,
                    accountChoice is ProfileChoice.Existing,
                ),
            modelReady = modelChoiceReady(toolId, modelChoice),
        )
    val slugError =
        mentionSlugError(mentionSlug, roomMembers, excludingMemberId = initialMember?.id)
    val canConfirm = firstStepReady && slugError == null
    // One fixed content height for every state of this dialog, capped so the
    // dialog itself still fits smaller screens; the content scrolls inside.
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val contentHeight = minOf(520, screenHeightDp - 180).coerceAtLeast(280).dp
    val scrollState = rememberScrollState()
    // Each step opens at its top; choices are kept, scroll position is not.
    LaunchedEffect(step) { scrollState.scrollTo(0) }

    AlertDialog(
        // Back press or outside tap on step two returns to step one with
        // every choice kept; only step one dismisses the dialog.
        onDismissRequest = { if (step == 2) step = 1 else onDismiss() },
        title = { Text("$title · $step/2") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(contentHeight)
                        .imePadding()
                        .verticalScroll(scrollState),
            ) {
                // Reserved slot: an error appearing never pushes fields down.
                Text(
                    text = errorResult?.let { setupErrorText(it) } ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.heightIn(min = 18.dp),
                )
                if (step == 1 && mode == MemberSetupMode.CREATE_ROOM) {
                    OutlinedTextField(
                        value = roomTitle,
                        onValueChange = { roomTitle = it },
                        label = { Text(stringResource(R.string.sod_room_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (step == 1) {
                    ToolPicker(
                        toolId = toolId,
                        onPick = { picked ->
                            if (picked != toolId) {
                                toolId = picked
                                accountTouched = false
                                accountName = ""
                                glmApiKey = ""
                                externalEndpoint = ""
                                telegramApiId = ""
                                telegramApiHash = ""
                                modelChoice = ModelChoice.AccountDefault
                                modelSearch = ""
                                errorResult = null
                            }
                        },
                    )
                    AccountField(
                        accountName = accountName,
                        accountNames =
                            profiles.filter { it.toolId == toolId }
                                .map { it.displayName }
                                .distinct(),
                        onAccountNameChange = {
                            accountName = it
                            accountTouched = true
                        },
                    )
                    ToolSetupFields(
                        toolId = toolId,
                        glmApiKey = glmApiKey,
                        onGlmApiKeyChange = { glmApiKey = it },
                        externalEndpoint = externalEndpoint,
                        onExternalEndpointChange = { externalEndpoint = it },
                        telegramApiId = telegramApiId,
                        onTelegramApiIdChange = { telegramApiId = it },
                        telegramApiHash = telegramApiHash,
                        onTelegramApiHashChange = { telegramApiHash = it },
                    )
                }
                if (step == 2) {
                    MemberRoleSection(
                        presets = presets,
                        selectedRoles = selectedRoles,
                        onSelectedRolesChange = { selectedRoles = it },
                        customRole = customRole,
                        onCustomRoleChange = { customRole = it },
                    )
                    OutlinedTextField(
                        value = mentionSlug,
                        onValueChange = {
                            mentionSlug = it
                            mentionSlugTouched = true
                        },
                        label = {
                            Text(stringResource(R.string.sod_room_member_slug))
                        },
                        singleLine = true,
                        isError = slugError != null,
                        supportingText = {
                            slugError?.let { Text(setupErrorText(it)) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MemberPermissionSection(
                        permission = permission,
                        onPermissionChange = { permission = it },
                    )
                }
                if (step == 1 && !RoomTools.isManual(toolId)) {
                    ModelSection(
                        toolId = toolId,
                        catalogState = catalogState,
                        modelChoice = modelChoice,
                        onModelChoice = {
                            modelChoice = it
                            errorResult = null
                        },
                        search = modelSearch,
                        onSearchChange = { modelSearch = it },
                        onRetry = { viewModel.loadCatalog(toolId) },
                    )
                }
            }
        },
        confirmButton = {
            if (step == 1) {
                Button(
                    enabled = firstStepReady,
                    onClick = { step = 2 },
                ) {
                    Text(stringResource(R.string.sod_room_wizard_next))
                }
            } else {
                Button(
                    enabled = canConfirm,
                    onClick = {
                        val draft =
                            MemberSetupDraft(
                                mode = mode,
                                toolId = toolId,
                                accountChoice = accountChoice,
                                autoSourceLabel = autoSourceLabel,
                                initialMember = initialMember,
                                presetIds = presets.map { it.first },
                                selectedRoles = selectedRoles,
                                customRole = customRole,
                                modelChoice = modelChoice,
                                permission = permission,
                                mentionSlug = mentionSlug.trim(),
                                glmApiKey = glmApiKey,
                                externalEndpoint = externalEndpoint,
                                telegramApiId = telegramApiId,
                                telegramApiHash = telegramApiHash,
                            )
                        buildMemberSetup(draft)?.let { setup ->
                            onConfirm(setup, roomTitle.trim()) { result ->
                                errorResult = result.takeUnless { it == MemberSetupResult.SUCCESS }
                            }
                        }
                    },
                ) {
                    Text(confirmLabel)
                }
            }
        },
        dismissButton = {
            if (step == 2) {
                TextButton(onClick = { step = 1 }) {
                    Text(stringResource(R.string.sod_room_wizard_back))
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            }
        },
    )
}

/**
 * The tool-specific fields under the account on the setup screen: a web
 * tool's warning, an external tool's dedicated-account setup, or the GLM API
 * tool's key field. Official, manual, and ACP tools show none of these.
 */
@Suppress("LongParameterList") // Tool-specific fields, hoisted from the setup dialog.
@Composable
private fun ToolSetupFields(
    toolId: String,
    glmApiKey: String,
    onGlmApiKeyChange: (String) -> Unit,
    externalEndpoint: String,
    onExternalEndpointChange: (String) -> Unit,
    telegramApiId: String,
    onTelegramApiIdChange: (String) -> Unit,
    telegramApiHash: String,
    onTelegramApiHashChange: (String) -> Unit,
) {
    if (RoomTools.isWeb(toolId)) {
        Text(
            text = stringResource(R.string.sod_room_web_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (RoomTools.isExternal(toolId)) {
        ExternalSetupFields(
            toolId = toolId,
            externalEndpoint = externalEndpoint,
            onExternalEndpointChange = onExternalEndpointChange,
            telegramApiId = telegramApiId,
            onTelegramApiIdChange = onTelegramApiIdChange,
            telegramApiHash = telegramApiHash,
            onTelegramApiHashChange = onTelegramApiHashChange,
        )
    }
    if (RoomTools.isGlmApi(toolId)) {
        OutlinedTextField(
            value = glmApiKey,
            onValueChange = onGlmApiKeyChange,
            label = { Text(stringResource(R.string.sod_room_glm_api_key)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.sod_room_glm_api_key_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The plan/build choice for this member: plan is read-only, build writes
 * with the owner's approval. Shown for every member so a read-only member
 * can always be switched back to build (and the reverse) on this screen.
 */
@Composable
private fun MemberPermissionSection(
    permission: MemberPermission,
    onPermissionChange: (MemberPermission) -> Unit,
) {
    Text(
        text = stringResource(R.string.sod_room_permission),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = permission == MemberPermission.READ_ONLY,
            onClick = { onPermissionChange(MemberPermission.READ_ONLY) },
            label = {
                Text("plan — " + stringResource(R.string.sod_room_permission_read_only))
            },
        )
        FilterChip(
            selected = permission == MemberPermission.WRITE_WITH_APPROVAL,
            onClick = { onPermissionChange(MemberPermission.WRITE_WITH_APPROVAL) },
            label = {
                Text("build — " + stringResource(R.string.sod_room_permission_write))
            },
        )
    }
}

/**
 * The function section of the setup screen: preset roles as a multi-select
 * plus a free-text function. None of it is required.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemberRoleSection(
    presets: List<Pair<String, String>>,
    selectedRoles: Set<String>,
    onSelectedRolesChange: (Set<String>) -> Unit,
    customRole: String,
    onCustomRoleChange: (String) -> Unit,
) {
    Text(
        text = stringResource(R.string.sod_room_member_role),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        presets.forEach { (id, label) ->
            FilterChip(
                selected = id in selectedRoles,
                onClick = {
                    onSelectedRolesChange(
                        if (id in selectedRoles) {
                            selectedRoles - id
                        } else {
                            selectedRoles + id
                        },
                    )
                },
                label = { Text(label) },
            )
        }
    }
    OutlinedTextField(
        value = customRole,
        onValueChange = onCustomRoleChange,
        placeholder = { Text(stringResource(R.string.sod_room_role_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Everything the setup screen holds when the owner confirms, before it is built. */
private data class MemberSetupDraft(
    val mode: MemberSetupMode,
    val toolId: String,
    val accountChoice: ProfileChoice?,
    val autoSourceLabel: String,
    val initialMember: MemberEntity?,
    val presetIds: List<String>,
    val selectedRoles: Set<String>,
    val customRole: String,
    val modelChoice: ModelChoice,
    val permission: MemberPermission,
    val mentionSlug: String,
    val glmApiKey: String,
    val externalEndpoint: String,
    val telegramApiId: String,
    val telegramApiHash: String,
)

/**
 * Builds the confirmed [MemberSetup] from the setup screen's [draft], or
 * null when no account resolves (confirming is disabled then, so this is
 * only a guard). The member name is the owner-written mention name; an edit
 * keeps the member's leadership and
 * enabled state. Tool-specific secrets ride along only for their own tool.
 */
private fun buildMemberSetup(draft: MemberSetupDraft): MemberSetup? {
    val profileChoice =
        when (val choice = draft.accountChoice) {
            is ProfileChoice.New -> choice.copy(sourceLabel = draft.autoSourceLabel)
            else -> choice
        } ?: return null
    // The owner-written call name from step two, already format- and
    // duplication-checked on that step and rechecked by the coordinator.
    val slug = draft.mentionSlug
    return MemberSetup(
        memberName = slug,
        mentionSlug = slug,
        role =
            joinMemberRoles(
                selectedPresets = draft.presetIds.filter { it in draft.selectedRoles },
                customRole = draft.customRole,
            ),
        toolId = draft.toolId,
        modelChoice = draft.modelChoice,
        profileChoice = profileChoice,
        permission = draft.permission,
        isLeader =
            draft.initialMember?.isLeader
                ?: (draft.mode == MemberSetupMode.CREATE_ROOM),
        enabled = draft.initialMember?.enabled ?: true,
        glmApiKey = if (RoomTools.isGlmApi(draft.toolId)) draft.glmApiKey else "",
        externalEndpoint =
            if (RoomTools.isExternal(draft.toolId)) draft.externalEndpoint.trim() else "",
        telegramApiId =
            if (RoomTools.isExternal(draft.toolId)) draft.telegramApiId.trim() else "",
        telegramApiHash =
            if (RoomTools.isExternal(draft.toolId)) draft.telegramApiHash.trim() else "",
    )
}

/**
 * The account field: the names the owner wrote for this provider's accounts,
 * pickable from the dropdown, and writing a new name in the same field
 * creates that account on save. No profile screen behind it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountField(
    accountName: String,
    accountNames: List<String>,
    onAccountNameChange: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = accountName,
            onValueChange = {
                onAccountNameChange(it)
                expanded = accountNames.isNotEmpty()
            },
            label = { Text(stringResource(R.string.sod_room_account)) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryEditable).fillMaxWidth(),
        )
        if (accountNames.isNotEmpty()) {
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                accountNames.forEach { name ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        onClick = {
                            expanded = false
                            onAccountNameChange(name)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun setupErrorText(result: MemberSetupResult): String =
    stringResource(
        when (result) {
            MemberSetupResult.SLUG_TAKEN -> R.string.sod_room_slug_taken
            MemberSetupResult.INVALID_SLUG -> R.string.sod_room_member_slug_invalid
            MemberSetupResult.INVALID_MODEL_CHOICE -> R.string.sod_room_setup_error_model
            MemberSetupResult.PROFILE_NOT_FOUND,
            MemberSetupResult.PROFILE_TOOL_MISMATCH,
            -> R.string.sod_room_setup_error_profile
            MemberSetupResult.MEMBER_NOT_FOUND -> R.string.sod_room_setup_error_member_gone
            MemberSetupResult.ROOM_RUNNING -> R.string.sod_room_setup_error_running
            MemberSetupResult.FAILED -> R.string.sod_room_setup_error_cleanup_failed
            MemberSetupResult.CREDENTIAL_SAVE_FAILED -> R.string.sod_room_setup_error_credential_save_failed
            MemberSetupResult.SUCCESS -> R.string.sod_room_save
        },
    )

@Suppress("LongParameterList") // External account fields, hoisted from the setup dialog.
@Composable
private fun ExternalSetupFields(
    toolId: String,
    externalEndpoint: String,
    onExternalEndpointChange: (String) -> Unit,
    telegramApiId: String,
    onTelegramApiIdChange: (String) -> Unit,
    telegramApiHash: String,
    onTelegramApiHashChange: (String) -> Unit,
) {
    // Phase 12 dedicated-account setup, entered by the owner here and
    // saved encrypted under the profile; never shown again or audited.
    OutlinedTextField(
        value = externalEndpoint,
        onValueChange = onExternalEndpointChange,
        label = {
            Text(
                stringResource(
                    if (toolId == "external:instinct") {
                        R.string.sod_room_external_endpoint_instinct
                    } else {
                        R.string.sod_room_external_endpoint_muse
                    },
                ),
            )
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (toolId == "external:instinct") {
        OutlinedTextField(
            value = telegramApiId,
            onValueChange = onTelegramApiIdChange,
            label = { Text(stringResource(R.string.sod_room_external_telegram_api_id)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = telegramApiHash,
            onValueChange = onTelegramApiHashChange,
            label = { Text(stringResource(R.string.sod_room_external_telegram_api_hash)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Text(
        text = stringResource(R.string.sod_room_external_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * Optional model change on the setup screen. Manual members show no model
 * section at all (the dialog skips it); web, GLM API, and external members
 * show why no model is picked here; ACP members run the account default.
 * Otherwise the account default is already selected, and every connected provider's models sit in one searchable list
 * below it, so a model hiding under another provider's name is found by
 * searching the model. Catalog problems are stated in a neutral color with a
 * retry — nothing here blocks confirming with the default.
 */
@Suppress("LongParameterList", "LongMethod") // Setup-screen state, hoisted from the dialog.
@Composable
private fun ModelSection(
    toolId: String,
    catalogState: RoomViewModel.CatalogState,
    modelChoice: ModelChoice,
    onModelChoice: (ModelChoice) -> Unit,
    search: String,
    onSearchChange: (String) -> Unit,
    onRetry: () -> Unit,
) {
    if (isExperimentalTool(toolId) || RoomTools.isExternal(toolId)) {
        Text(
            text =
                stringResource(
                    if (RoomTools.isExternal(toolId)) {
                        R.string.sod_room_model_external_note
                    } else if (RoomTools.isManual(toolId)) {
                        R.string.sod_room_model_manual_note
                    } else {
                        R.string.sod_room_model_web_note
                    },
                ),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    if (RoomTools.isAcp(toolId)) {
        if (modelChoice == ModelChoice.Undecided) {
            Text(
                text = stringResource(R.string.sod_room_model_choose_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        ModelChoiceRow(
            title = stringResource(R.string.sod_room_model_default),
            subtitle = stringResource(R.string.sod_room_model_default_note),
            selected = modelChoice == ModelChoice.AccountDefault,
            onClick = { onModelChoice(ModelChoice.AccountDefault) },
        )
        return
    }
    if (modelChoice == ModelChoice.Undecided) {
        Text(
            text = stringResource(R.string.sod_room_model_choose_required),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    ModelChoiceRow(
        title = stringResource(R.string.sod_room_model_default),
        subtitle = stringResource(R.string.sod_room_model_default_note),
        selected = modelChoice == ModelChoice.AccountDefault,
        onClick = { onModelChoice(ModelChoice.AccountDefault) },
    )
    val loaded =
        (catalogState as? RoomViewModel.CatalogState.Loaded)?.takeIf { it.toolId == toolId }
    val failed =
        (catalogState as? RoomViewModel.CatalogState.Failed)?.takeIf { it.toolId == toolId }
    when {
        failed != null -> {
            Text(
                text = stringResource(R.string.sod_room_catalog_failed_reason, failed.message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sod_room_catalog_retry))
            }
        }
        loaded == null ->
            Text(
                stringResource(R.string.sod_room_catalog_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        else -> {
            val options = catalogModelOptions(loaded.catalog, toolId)
            val specific = modelChoice as? ModelChoice.Specific
            if (specific != null &&
                options.none { it.providerId == specific.providerId && it.modelId == specific.modelId }
            ) {
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_model_current_not_in_catalog,
                            "${specific.providerId}/${specific.modelId}",
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (options.isEmpty()) {
                Text(
                    text = stringResource(R.string.sod_room_catalog_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.sod_room_catalog_retry))
                }
            } else {
                Text(
                    text = stringResource(R.string.sod_room_catalog_count, options.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = search,
                    onValueChange = onSearchChange,
                    label = { Text(stringResource(R.string.sod_room_model_search_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val matches = searchCatalogModels(options, search)
                matches.take(MAX_MODEL_ROWS).forEach { option ->
                    ModelChoiceRow(
                        title = option.modelName,
                        subtitle = "${option.providerName} · ${option.providerId}/${option.modelId}",
                        selected =
                            specific?.providerId == option.providerId &&
                                specific.modelId == option.modelId,
                        onClick = {
                            onModelChoice(ModelChoice.Specific(option.providerId, option.modelId))
                        },
                    )
                }
                if (matches.size > MAX_MODEL_ROWS) {
                    Text(
                        text =
                            stringResource(
                                R.string.sod_room_catalog_refine_search,
                                MAX_MODEL_ROWS,
                            ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private const val MAX_MODEL_ROWS = 50

@Composable
private fun ModelChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(vertical = 6.dp, horizontal = 4.dp),
    ) {
        Text(
            text = if (selected) "✓ $title" else title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color =
                if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToolPicker(
    toolId: String,
    onPick: (String) -> Unit,
) {
    val toolIds = allToolIds()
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

/**
 * Dropdown field on the Material3 exposed-menu pattern (menuAnchor), the
 * same one VoiceSettingsScreen uses. The pre-5e clickable read-only text
 * field could swallow the tap and never open the menu.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickerField(
    label: String,
    value: String,
    options: List<Pair<String?, String>>,
    onPick: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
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

/**
 * Phase 5f room screen: one conversation timeline (bubbles, cards in-flow),
 * members/usage and the audit trail in sheets from the top bar, mention
 * completion and a pre-send secret warning in the input. See
 * RoomConversation.kt and RoomSheets.kt.
 */
@Suppress("LongMethod") // Screen state collection plus timeline/sheets wiring.
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    val pendingWeb by viewModel.pendingWebTasks.collectAsState()
    val taskCards by viewModel.taskCards.collectAsState()
    val usage by viewModel.usage.collectAsState()
    val interruptedRuns by viewModel.interruptedRuns(room.id).collectAsState(initial = emptyList())
    val profiles by viewModel.accountProfiles.collectAsState(initial = emptyList())
    val auditEvents by viewModel.auditEvents(room.id).collectAsState(initial = emptyList())
    val approvalRecords by viewModel.approvalRecords(room.id).collectAsState(initial = emptyList())
    val running = room.id in runningRooms
    val roomApprovals = pendingApprovals.filter { it.roomId == room.id }
    val roomManual = pendingManual.filter { it.roomId == room.id }
    val roomWeb = pendingWeb.filter { it.roomId == room.id }
    // The room's live "needs you" items, re-read whenever the things
    // that can create or clear one change: members, transcript (a reply
    // clears its item), and the running state. The vault's own signal
    // (saved sign-ins set aside or unavailable) is read with them so a
    // quarantine is bannered in the room, never silent.
    val needsYouItems =
        remember(members, running, messages.size, taskCards) { viewModel.needsYouItems(room.id, members) }
    val memberHealth =
        remember(members, running, messages.size, taskCards) { viewModel.memberHealthStates(room.id, members) }
    val vaultSignal by viewModel.vaultOwnerSignalFlow.collectAsState()

    var input by remember { mutableStateOf(TextFieldValue("")) }
    var showAddMember by remember { mutableStateOf(false) }
    var showMembersSheet by remember { mutableStateOf(false) }
    var showAuditSheet by remember { mutableStateOf(false) }
    var showLimitsDialog by remember { mutableStateOf(false) }
    var editingMember by remember { mutableStateOf<MemberEntity?>(null) }
    var deletingMember by remember { mutableStateOf<MemberEntity?>(null) }
    var deleteError by remember { mutableStateOf<MemberSetupResult?>(null) }
    val listState = rememberLazyListState()
    // Quota refreshes when the room opens (and again as turns settle); the
    // sheet shows when the figures were taken, or that quota is not reported.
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
                onShowMembers = { showMembersSheet = true },
                onShowAudit = { showAuditSheet = true },
                onShowLimits = { showLimitsDialog = true },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().imePadding(),
        ) {
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
            taskCards[room.id]?.let { live ->
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_task_running,
                            live.memberSlug,
                            toolLabel(live.toolId),
                        ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            VaultOwnerSignalBanner(
                signal = vaultSignal,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (members.isNotEmpty()) {
                // Every member's one health state, in the room itself —
                // the same vocabulary the needs-you inbox uses, so a
                // signed-out or not-responding member is visible before
                // the owner sends anything to it.
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    members.forEach { member ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = member.displayName,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            memberHealth[member.id]?.let { state -> MemberStateChip(state) }
                        }
                    }
                }
            }
            if (needsYouItems.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    NeedsYouInbox(
                        items = needsYouItems,
                        // No takeover window exists yet; finishing opens
                        // the member's own setup, where the account/key
                        // behind the failure is fixed. The button itself
                        // is gated inside the inbox: rate limits and
                        // blocks offer nothing to finish.
                        onFinishYourself = { item ->
                            editingMember = members.firstOrNull { it.id == item.memberId }
                        },
                        modifier = Modifier.heightIn(max = 260.dp),
                    )
                }
            }
            RoomTimeline(
                messages = messages,
                members = members,
                interruptedRuns = interruptedRuns,
                manualTasks = roomManual,
                webTasks = roomWeb,
                approvals = roomApprovals,
                running = running,
                listState = listState,
                onContinueInterrupted = { viewModel.resumeInterrupted(it.id) },
                onDismissInterrupted = { viewModel.dismissInterrupted(it.id) },
                onManualDecide = { task, decision -> viewModel.decideManual(task.id, decision) },
                onManualCopied = { viewModel.recordManualCopied(it) },
                onWebDecide = { task, decision -> viewModel.decideWeb(task.id, decision) },
                onApprovalDecide = { approval, decision ->
                    viewModel.decide(approval.id, decision)
                },
                modifier = Modifier.weight(1f),
            )
            RoomInputRow(
                input = input,
                onInputChange = { input = it },
                members = members,
                running = running,
                onStop = { viewModel.stop(room.id) },
                onSend = { text -> viewModel.submit(room.id, text) },
            )
        }
    }

    if (showMembersSheet) {
        MembersUsageSheet(
            members = members,
            usage = usage,
            liveTask = taskCards[room.id],
            lastTask = tasks.firstOrNull(),
            running = running,
            onEdit = {
                showMembersSheet = false
                editingMember = it
            },
            onDelete = {
                showMembersSheet = false
                deletingMember = it
            },
            onDismiss = { showMembersSheet = false },
        )
    }

    if (showAuditSheet) {
        RoomAuditSheet(
            events = auditEvents,
            approvals = approvalRecords,
            members = members,
            onExport = { format, filter, onExported ->
                viewModel.exportAudit(room.id, room.title, format, filter, onExported)
            },
            onDismiss = { showAuditSheet = false },
        )
    }

    if (showLimitsDialog) {
        RoomLimitsDialog(
            room = room,
            onDismiss = { showLimitsDialog = false },
            onSave = { maxHops, maxTurns ->
                viewModel.setRoomLimits(room.id, maxHops, maxTurns)
                showLimitsDialog = false
            },
        )
    }

    RoomMemberDialogs(
        room = room,
        viewModel = viewModel,
        members = members,
        profiles = profiles,
        showAddMember = showAddMember,
        onDismissAdd = { showAddMember = false },
        editingMember = editingMember,
        onDismissEdit = { editingMember = null },
        deletingMember = deletingMember,
        onDismissDelete = { deletingMember = null },
        onDeleteError = { deleteError = it },
        deleteError = deleteError,
        onDismissDeleteError = { deleteError = null },
    )
}

/** Add/edit/delete member dialogs for the room screen (one simple setup screen). */
@Suppress("LongParameterList") // Dialog state hoisted from RoomScreen.
@Composable
private fun RoomMemberDialogs(
    room: RoomEntity,
    viewModel: RoomViewModel,
    members: List<MemberEntity>,
    profiles: List<AccountProfileEntity>,
    showAddMember: Boolean,
    onDismissAdd: () -> Unit,
    editingMember: MemberEntity?,
    onDismissEdit: () -> Unit,
    deletingMember: MemberEntity?,
    onDismissDelete: () -> Unit,
    onDeleteError: (MemberSetupResult) -> Unit,
    deleteError: MemberSetupResult?,
    onDismissDeleteError: () -> Unit,
) {
    if (showAddMember) {
        MemberSetupDialog(
            viewModel = viewModel,
            mode = MemberSetupMode.ADD_MEMBER,
            title = stringResource(R.string.sod_room_add_member),
            confirmLabel = stringResource(R.string.sod_room_add_member),
            roomName = room.title,
            initialMember = null,
            initialProfile = null,
            roomMembers = members,
            onDismiss = onDismissAdd,
            onConfirm = { setup, _, onResult ->
                viewModel.addMember(room.id, setup) { result ->
                    onResult(result)
                    if (result == MemberSetupResult.SUCCESS) onDismissAdd()
                }
            },
        )
    }

    editingMember?.let { member ->
        MemberSetupDialog(
            viewModel = viewModel,
            mode = MemberSetupMode.EDIT_MEMBER,
            title = stringResource(R.string.sod_room_edit_member),
            confirmLabel = stringResource(R.string.sod_room_save),
            roomName = room.title,
            initialMember = member,
            initialProfile = profiles.firstOrNull { it.id == member.accountProfileId },
            roomMembers = members,
            onDismiss = onDismissEdit,
            onConfirm = { setup, _, onResult ->
                viewModel.updateMember(room.id, member.id, setup) { result ->
                    onResult(result)
                    if (result == MemberSetupResult.SUCCESS) onDismissEdit()
                }
            },
        )
    }

    deletingMember?.let { member ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            title = {
                Text(stringResource(R.string.sod_room_delete_member_title, member.mentionSlug))
            },
            text = { Text(stringResource(R.string.sod_room_delete_member_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteMember(room.id, member.id) { result ->
                            onDismissDelete()
                            if (result != MemberSetupResult.SUCCESS) onDeleteError(result)
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_delete_member))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDelete) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            },
        )
    }

    deleteError?.let { result ->
        AlertDialog(
            onDismissRequest = onDismissDeleteError,
            title = { Text(stringResource(R.string.sod_room_delete_member)) },
            text = { Text(setupErrorText(result)) },
            confirmButton = {
                TextButton(onClick = onDismissDeleteError) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomTopBar(
    title: String,
    onBack: () -> Unit,
    onAddMember: () -> Unit,
    onShowMembers: () -> Unit,
    onShowAudit: () -> Unit,
    onShowLimits: () -> Unit,
) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
        },
        actions = {
            IconButton(onClick = onShowMembers) {
                Icon(
                    Icons.Default.Groups,
                    contentDescription = stringResource(R.string.sod_room_members_usage),
                )
            }
            IconButton(onClick = onShowAudit) {
                Icon(
                    Icons.Default.History,
                    contentDescription = stringResource(R.string.sod_room_audit),
                )
            }
            IconButton(onClick = onShowLimits) {
                Icon(
                    Icons.Default.Settings,
                    contentDescription =
                        stringResource(R.string.sod_room_coordinator_settings),
                )
            }
            IconButton(onClick = onAddMember) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.sod_room_add_member),
                )
            }
        },
    )
}

/**
 * Coordinator settings for one room (owner order 2026-12-27): the handoff
 * limit and the turn limit per owner message, each 0 = unlimited, saved
 * only on the explicit Save tap. An emptied field saves as 0. Input is
 * digits only, capped at nine digits so parsing can never overflow into
 * a silent unlimited.
 */
@Composable
private fun RoomLimitsDialog(
    room: RoomEntity,
    onDismiss: () -> Unit,
    onSave: (maxHops: Int, maxTurns: Int) -> Unit,
) {
    var handoffText by remember(room.id) { mutableStateOf(room.maxHops.toString()) }
    var turnText by remember(room.id) {
        mutableStateOf(room.maxTurnsPerUserMessage.toString())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sod_room_coordinator_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.sod_room_limit_hint),
                    style = MaterialTheme.typography.bodyMedium,
                )
                RoomLimitField(
                    value = handoffText,
                    label = stringResource(R.string.sod_room_handoff_limit),
                    onValueChange = { handoffText = it },
                )
                RoomLimitField(
                    value = turnText,
                    label = stringResource(R.string.sod_room_turn_limit),
                    onValueChange = { turnText = it },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        handoffText.toIntOrNull() ?: 0,
                        turnText.toIntOrNull() ?: 0,
                    )
                },
            ) {
                Text(stringResource(R.string.sod_room_save))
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
private fun RoomLimitField(
    value: String,
    label: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { input ->
            onValueChange(input.filter { it.isDigit() }.take(9))
        },
        label = { Text(label) },
        supportingText = {
            if (value.isEmpty() || value.toIntOrNull() == 0) {
                Text(stringResource(R.string.sod_room_limit_unlimited))
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}
