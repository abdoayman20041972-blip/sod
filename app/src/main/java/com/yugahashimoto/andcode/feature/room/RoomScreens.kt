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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Menu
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
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
internal fun toolLabel(toolId: String): String = stringResource(TOOL_LABELS[toolId] ?: R.string.sod_room_manual_service)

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
        MemberSetupDialog(
            viewModel = viewModel,
            mode = MemberSetupMode.CREATE_ROOM,
            title = stringResource(R.string.sod_room_create),
            confirmLabel = stringResource(R.string.sod_room_create_action),
            initialMember = null,
            initialProfile = null,
            roomMembers = emptyList(),
            onDismiss = { showCreate = false },
            onConfirm = { setup, roomTitle, onResult ->
                viewModel.createRoom(
                    title = roomTitle,
                    setup = setup,
                    onCreated = { roomId ->
                        onResult(MemberSetupResult.SUCCESS)
                        showCreate = false
                        onOpenRoom(roomId)
                    },
                    onError = onResult,
                )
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

private enum class MemberSetupMode { CREATE_ROOM, ADD_MEMBER, EDIT_MEMBER }

/** Preset roles offered as multi-select chips on the setup screen. */
private val ROLE_PRESET_LABELS =
    listOf(
        R.string.sod_room_role_coordinator,
        R.string.sod_room_role_planner,
        R.string.sod_room_role_architect,
        R.string.sod_room_role_implementer,
        R.string.sod_room_role_reviewer,
        R.string.sod_room_role_auditor,
        R.string.sod_room_role_tester,
        R.string.sod_room_role_debugger,
        R.string.sod_room_role_security,
        R.string.sod_room_role_researcher,
        R.string.sod_room_role_writer,
        R.string.sod_room_role_translator,
        R.string.sod_room_role_ui_designer,
        R.string.sod_room_role_devops,
        R.string.sod_room_role_data,
    )

/**
 * One simple setup screen for creating a room (with its first member), adding
 * a member, and editing one, in the owner's order (2026-12-25): provider on
 * top, then the account — picked by the name the owner wrote for it, or a
 * new account created simply by writing a new name in the same field, with
 * no profile screen, no source field, and no warning — then the mention
 * name, which is the member's name itself (@slug, one field), then preset
 * roles as multi-select chips plus a free-text function. Everything after
 * that is optional or automatic: the account default model is preselected
 * and changing it is optional on the same screen. Internally the account
 * profile still isolates the member's HOME.
 *
 * Movement: the dialog content has one fixed height and its own scroll
 * state, so loading models, an error line, or switching provider never
 * resizes or jumps the dialog; dropdowns are popups and never push the
 * content; ime padding keeps the keyboard from re-laying-out the screen.
 */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod") // One screen holding the whole setup state.
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun MemberSetupDialog(
    viewModel: RoomViewModel,
    mode: MemberSetupMode,
    title: String,
    confirmLabel: String,
    initialMember: MemberEntity?,
    initialProfile: AccountProfileEntity?,
    roomMembers: List<MemberEntity>,
    onDismiss: () -> Unit,
    onConfirm: (MemberSetup, String, (MemberSetupResult) -> Unit) -> Unit,
) {
    val profiles by viewModel.accountProfiles.collectAsState(initial = emptyList())
    val catalogState by viewModel.catalog.collectAsState()
    val presetLabels = ROLE_PRESET_LABELS.map { stringResource(it) }
    val stateKey = initialMember?.id
    var roomTitle by remember(stateKey) { mutableStateOf("") }
    var toolId by remember(stateKey) { mutableStateOf(initialMember?.toolId ?: "opencode") }
    var accountName by remember(stateKey) { mutableStateOf(initialProfile?.displayName ?: "") }
    // Editing starts from the member's own account; a new member starts
    // untouched so the first saved account of the provider is preselected.
    var accountTouched by remember(stateKey) { mutableStateOf(initialMember != null) }
    var slug by remember(stateKey) { mutableStateOf(initialMember?.mentionSlug ?: "") }
    var selectedRoles by remember(stateKey) {
        mutableStateOf(splitMemberRoles(initialMember?.role ?: "", presetLabels).first)
    }
    var customRole by remember(stateKey) {
        mutableStateOf(splitMemberRoles(initialMember?.role ?: "", presetLabels).second)
    }
    var permission by remember(stateKey) {
        mutableStateOf(
            initialMember?.permission
                ?.let { runCatching { MemberPermission.valueOf(it) }.getOrNull() }
                ?: MemberPermission.WRITE_WITH_APPROVAL,
        )
    }
    var enabled by remember(stateKey) { mutableStateOf(initialMember?.enabled ?: true) }
    var isLeader by remember(stateKey) {
        mutableStateOf(initialMember?.isLeader ?: (mode == MemberSetupMode.CREATE_ROOM))
    }
    var modelChoice by remember(stateKey) {
        mutableStateOf(
            if (initialMember != null) {
                modelChoiceOf(initialMember.toolId, initialMember.providerId, initialMember.modelId)
            } else {
                // Preselected: confirming never requires a model step.
                ModelChoice.AccountDefault
            },
        )
    }
    var modelSearch by remember(stateKey) { mutableStateOf("") }
    var errorResult by remember(stateKey) { mutableStateOf<MemberSetupResult?>(null) }

    LaunchedEffect(toolId) {
        if (!RoomTools.isManual(toolId)) viewModel.loadCatalog(toolId)
    }
    // Preselect the first account the owner saved for this provider until
    // they pick or write one themselves; typing is never overwritten.
    LaunchedEffect(toolId, profiles) {
        if (!accountTouched) {
            accountName =
                profiles.firstOrNull { it.toolId == toolId }?.displayName ?: ""
        }
    }

    val takenSlugs =
        roomMembers.filter { it.id != initialMember?.id }.map { it.mentionSlug }
    val slugTaken = slug.isNotBlank() && takenSlugs.any { it.equals(slug, ignoreCase = true) }
    val slugInvalid = slug.isNotBlank() && !isValidMentionSlug(slug)
    val canConfirm =
        canConfirmMemberSetup(slug, accountName, takenSlugs) &&
            (RoomTools.isManual(toolId) || modelChoice != ModelChoice.Undecided)
    // One fixed content height for every state of this dialog, capped so the
    // dialog itself still fits smaller screens; the content scrolls inside.
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val contentHeight = minOf(520, screenHeightDp - 180).coerceAtLeast(280).dp

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(contentHeight)
                        .imePadding()
                        .verticalScroll(rememberScrollState()),
            ) {
                // Reserved slot: an error appearing never pushes fields down.
                Text(
                    text = errorResult?.let { setupErrorText(it) } ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.heightIn(min = 18.dp),
                )
                ToolPicker(
                    toolId = toolId,
                    onPick = { picked ->
                        if (picked != toolId) {
                            toolId = picked
                            accountTouched = false
                            accountName = ""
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
                OutlinedTextField(
                    value = slug,
                    onValueChange = { slug = it.trim() },
                    label = { Text(stringResource(R.string.sod_room_member_slug)) },
                    singleLine = true,
                    supportingText = {
                        when {
                            slugTaken -> Text(stringResource(R.string.sod_room_slug_taken))
                            slugInvalid -> Text(stringResource(R.string.sod_room_member_slug_invalid))
                        }
                    },
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            focusedSupportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unfocusedSupportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.sod_room_member_role),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presetLabels.forEach { label ->
                        FilterChip(
                            selected = label in selectedRoles,
                            onClick = {
                                selectedRoles =
                                    if (label in selectedRoles) {
                                        selectedRoles - label
                                    } else {
                                        selectedRoles + label
                                    }
                            },
                            label = { Text(label) },
                        )
                    }
                }
                OutlinedTextField(
                    value = customRole,
                    onValueChange = { customRole = it },
                    placeholder = { Text(stringResource(R.string.sod_room_role_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (mode == MemberSetupMode.CREATE_ROOM) {
                    OutlinedTextField(
                        value = roomTitle,
                        onValueChange = { roomTitle = it },
                        label = { Text(stringResource(R.string.sod_room_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (!RoomTools.isManual(toolId)) {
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
                PickerField(
                    label = stringResource(R.string.sod_room_permission),
                    value =
                        stringResource(
                            if (permission == MemberPermission.READ_ONLY) {
                                R.string.sod_room_permission_read_only
                            } else {
                                R.string.sod_room_permission_write
                            },
                        ),
                    options =
                        listOf(
                            MemberPermission.WRITE_WITH_APPROVAL.name to
                                stringResource(R.string.sod_room_permission_write),
                            MemberPermission.READ_ONLY.name to
                                stringResource(R.string.sod_room_permission_read_only),
                        ),
                    onPick = { picked ->
                        picked?.let { permission = MemberPermission.valueOf(it) }
                    },
                )
                SwitchRow(
                    label = stringResource(R.string.sod_room_member_enabled),
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                )
                SwitchRow(
                    label = stringResource(R.string.sod_room_member_leader),
                    checked = isLeader,
                    onCheckedChange = { isLeader = it },
                )
                if (isLeader && roomMembers.any { it.isLeader && it.id != initialMember?.id }) {
                    Text(
                        text = stringResource(R.string.sod_room_leader_transfer_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canConfirm,
                onClick = {
                    val profileChoice =
                        resolveAccountChoice(
                            accountName = accountName,
                            toolId = toolId,
                            profiles = profiles,
                            currentProfileId = initialMember?.accountProfileId,
                        )
                    if (profileChoice != null) {
                        val setup =
                            MemberSetup(
                                // The mention name is the member's name itself.
                                memberName = slug,
                                mentionSlug = slug,
                                role =
                                    joinMemberRoles(
                                        selectedPresets = presetLabels.filter { it in selectedRoles },
                                        customRole = customRole,
                                    ),
                                toolId = toolId,
                                modelChoice = modelChoice,
                                profileChoice = profileChoice,
                                permission = permission,
                                isLeader = isLeader,
                                enabled = enabled,
                            )
                        onConfirm(setup, roomTitle.trim()) { result ->
                            errorResult =
                                if (result == MemberSetupResult.SUCCESS) null else result
                        }
                    }
                },
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.sod_room_cancel))
            }
        },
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
            MemberSetupResult.SUCCESS -> R.string.sod_room_save
        },
    )

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * Optional model change on the setup screen: the account default is already
 * selected, and every connected provider's models sit in one searchable list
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
    val profiles by viewModel.accountProfiles.collectAsState(initial = emptyList())
    val auditEvents by viewModel.auditEvents(room.id).collectAsState(initial = emptyList())
    val approvalRecords by viewModel.approvalRecords(room.id).collectAsState(initial = emptyList())
    val running = room.id in runningRooms
    val roomApprovals = pendingApprovals.filter { it.roomId == room.id }
    val roomManual = pendingManual.filter { it.roomId == room.id }

    var input by remember { mutableStateOf(TextFieldValue("")) }
    var showAddMember by remember { mutableStateOf(false) }
    var showMembersSheet by remember { mutableStateOf(false) }
    var showAuditSheet by remember { mutableStateOf(false) }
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
            RoomTimeline(
                messages = messages,
                members = members,
                interruptedRuns = interruptedRuns,
                manualTasks = roomManual,
                approvals = roomApprovals,
                running = running,
                listState = listState,
                onContinueInterrupted = { viewModel.resumeInterrupted(it.id) },
                onDismissInterrupted = { viewModel.dismissInterrupted(it.id) },
                onManualDecide = { task, decision -> viewModel.decideManual(task.id, decision) },
                onManualCopied = { viewModel.recordManualCopied(it) },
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
            IconButton(onClick = onAddMember) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.sod_room_add_member),
                )
            }
        },
    )
}
