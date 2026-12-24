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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        MemberWizardDialog(
            viewModel = viewModel,
            mode = WizardMode.CREATE_ROOM,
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

private enum class WizardMode { CREATE_ROOM, ADD_MEMBER, EDIT_MEMBER }

/**
 * Phase 5e member wizard, reused for creating a room (with its first member),
 * adding a member, and editing one: step 1 tool + account profile, step 2 the
 * member, step 3 the model. The owner picks everything manually; an official
 * member cannot be confirmed until a model or the account default has been
 * chosen explicitly.
 */
@Suppress("LongMethod", "LongParameterList") // One wizard holding the whole setup state.
@Composable
private fun MemberWizardDialog(
    viewModel: RoomViewModel,
    mode: WizardMode,
    title: String,
    confirmLabel: String,
    initialMember: MemberEntity?,
    initialProfile: AccountProfileEntity?,
    roomMembers: List<MemberEntity>,
    onDismiss: () -> Unit,
    onConfirm: (MemberSetup, String, (MemberSetupResult) -> Unit) -> Unit,
) {
    val profiles by viewModel.accountProfiles.collectAsState(initial = emptyList())
    val allMembers by viewModel.allMembers.collectAsState(initial = emptyList())
    val catalogState by viewModel.catalog.collectAsState()
    val toolIds = OFFICIAL_TOOLS + RoomTools.MANUAL_PRESETS.map { RoomTools.MANUAL_PREFIX + it }
    val defaultSources = toolIds.associateWith { sourceLabelFor(it) }

    var step by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(0) }
    var roomTitle by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var toolId by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.toolId ?: "opencode") }
    var profileId by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialProfile?.id) }
    var profileName by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialProfile?.displayName ?: "") }
    var sourceLabel by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(initialProfile?.sourceLabel ?: defaultSources["opencode"].orEmpty())
    }
    var memberName by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.displayName ?: "") }
    var slug by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.mentionSlug ?: "") }
    var role by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.role ?: "") }
    var permission by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(
            initialMember?.permission
                ?.let { runCatching { MemberPermission.valueOf(it) }.getOrNull() }
                ?: MemberPermission.WRITE_WITH_APPROVAL,
        )
    }
    var enabled by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.enabled ?: true) }
    var isLeader by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(initialMember?.isLeader ?: (mode == WizardMode.CREATE_ROOM))
    }
    var modelChoice by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(
            if (initialMember != null) {
                modelChoiceOf(initialMember.toolId, initialMember.providerId, initialMember.modelId)
            } else {
                ModelChoice.Undecided
            },
        )
    }
    var modelSearch by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var errorResult by remember(initialMember?.id, initialProfile?.id) { mutableStateOf<MemberSetupResult?>(null) }

    LaunchedEffect(toolId) {
        if (!RoomTools.isManual(toolId)) viewModel.loadCatalog(toolId)
    }

    val slugValid = isValidMentionSlug(slug)
    val slugTaken = slug.isNotEmpty() && isSlugTaken(roomMembers, slug, initialMember?.id)
    val stepValid =
        when (step) {
            0 -> profileName.isNotBlank() && sourceLabel.isNotBlank()
            1 -> memberName.isNotBlank() && slugValid && !slugTaken && role.isNotBlank()
            else -> RoomTools.isManual(toolId) || modelChoice != ModelChoice.Undecided
        }
    val stepTitle =
        stringResource(
            when (step) {
                0 -> R.string.sod_room_wizard_step_account
                1 -> R.string.sod_room_wizard_step_member
                else -> R.string.sod_room_wizard_step_model
            },
        )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(R.string.sod_room_wizard_step, step + 1, stepTitle),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                errorResult?.let { result ->
                    Text(
                        text = setupErrorText(result),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                when (step) {
                    0 ->
                        WizardAccountStep(
                            showRoomTitle = mode == WizardMode.CREATE_ROOM,
                            roomTitle = roomTitle,
                            onRoomTitleChange = { roomTitle = it },
                            toolId = toolId,
                            onToolPick = { picked ->
                                if (picked != toolId) {
                                    toolId = picked
                                    profileId = null
                                    profileName = ""
                                    sourceLabel = defaultSources[picked].orEmpty()
                                    modelChoice =
                                        if (RoomTools.isManual(picked)) {
                                            ModelChoice.AccountDefault
                                        } else {
                                            ModelChoice.Undecided
                                        }
                                    modelSearch = ""
                                    errorResult = null
                                }
                            },
                            profiles = profiles,
                            allMembers = allMembers,
                            profileId = profileId,
                            onProfilePick = { pickedId ->
                                profileId = pickedId
                                val picked = profiles.firstOrNull { it.id == pickedId }
                                profileName = picked?.displayName ?: ""
                                sourceLabel = picked?.sourceLabel ?: defaultSources[toolId].orEmpty()
                                errorResult = null
                            },
                            profileName = profileName,
                            onProfileNameChange = { profileName = it },
                            sourceLabel = sourceLabel,
                            onSourceLabelChange = { sourceLabel = it },
                            editingMemberId = initialMember?.id,
                            sessionReset =
                                initialMember != null &&
                                    needsNewSession(
                                        initialMember.toolId,
                                        initialMember.accountProfileId,
                                        toolId,
                                        profileId ?: "",
                                    ),
                        )
                    1 ->
                        WizardMemberStep(
                            memberName = memberName,
                            onMemberNameChange = { memberName = it },
                            slug = slug,
                            onSlugChange = { slug = it.trim() },
                            slugValid = slugValid,
                            slugTaken = slugTaken,
                            role = role,
                            onRoleChange = { role = it },
                            permission = permission,
                            onPermissionPick = { permission = it },
                            enabled = enabled,
                            onEnabledChange = { enabled = it },
                            isLeader = isLeader,
                            onLeaderChange = { isLeader = it },
                            leaderTransfer =
                                isLeader &&
                                    roomMembers.any { it.isLeader && it.id != initialMember?.id },
                        )
                    else ->
                        WizardModelStep(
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
                            editing = mode == WizardMode.EDIT_MEMBER,
                        )
                }
            }
        },
        confirmButton = {
            if (step < 2) {
                Button(enabled = stepValid, onClick = { step += 1 }) {
                    Text(stringResource(R.string.sod_room_wizard_next))
                }
            } else {
                Button(
                    enabled = stepValid,
                    onClick = {
                        val setup =
                            MemberSetup(
                                memberName = memberName.trim(),
                                mentionSlug = slug,
                                role = role.trim(),
                                toolId = toolId,
                                modelChoice = modelChoice,
                                profileChoice =
                                    profileId?.let { id ->
                                        ProfileChoice.Existing(
                                            profileId = id,
                                            displayName = profileName.trim(),
                                            sourceLabel = sourceLabel.trim(),
                                        )
                                    } ?: ProfileChoice.New(
                                        displayName = profileName.trim(),
                                        sourceLabel = sourceLabel.trim(),
                                    ),
                                permission = permission,
                                isLeader = isLeader,
                                enabled = enabled,
                            )
                        onConfirm(setup, roomTitle.trim()) { result ->
                            when (result) {
                                MemberSetupResult.SUCCESS -> errorResult = null
                                MemberSetupResult.SLUG_TAKEN,
                                MemberSetupResult.INVALID_SLUG,
                                -> {
                                    errorResult = result
                                    step = 1
                                }
                                MemberSetupResult.INVALID_MODEL_CHOICE -> {
                                    errorResult = result
                                    step = 2
                                }
                                else -> errorResult = result
                            }
                        }
                    },
                ) {
                    Text(confirmLabel)
                }
            }
        },
        dismissButton = {
            Row {
                if (step > 0) {
                    TextButton(onClick = { step -= 1 }) {
                        Text(stringResource(R.string.sod_room_wizard_back))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            }
        },
    )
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

@Suppress("LongParameterList") // Wizard step state, hoisted from the dialog.
@Composable
private fun WizardAccountStep(
    showRoomTitle: Boolean,
    roomTitle: String,
    onRoomTitleChange: (String) -> Unit,
    toolId: String,
    onToolPick: (String) -> Unit,
    profiles: List<AccountProfileEntity>,
    allMembers: List<MemberEntity>,
    profileId: String?,
    onProfilePick: (String?) -> Unit,
    profileName: String,
    onProfileNameChange: (String) -> Unit,
    sourceLabel: String,
    onSourceLabelChange: (String) -> Unit,
    editingMemberId: String?,
    sessionReset: Boolean,
) {
    if (showRoomTitle) {
        OutlinedTextField(
            value = roomTitle,
            onValueChange = onRoomTitleChange,
            label = { Text(stringResource(R.string.sod_room_title_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    ToolPicker(toolId = toolId, onPick = onToolPick)
    val toolProfiles = profiles.filter { it.toolId == toolId }
    val selectedProfile = toolProfiles.firstOrNull { it.id == profileId }
    PickerField(
        label = stringResource(R.string.sod_room_profile),
        value = selectedProfile?.displayName ?: stringResource(R.string.sod_room_profile_new),
        options =
            listOf(null to stringResource(R.string.sod_room_profile_new)) +
                toolProfiles.map { profile ->
                    profile.id to
                        profile.displayName +
                        if (profile.configDirRef == CONFIG_DIR_CURRENT) {
                            " · " + stringResource(R.string.sod_room_profile_not_isolated)
                        } else {
                            ""
                        }
                },
        onPick = onProfilePick,
    )
    OutlinedTextField(
        value = profileName,
        onValueChange = onProfileNameChange,
        label = { Text(stringResource(R.string.sod_room_profile_name)) },
        placeholder = { Text(stringResource(R.string.sod_room_profile_name_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = sourceLabel,
        onValueChange = onSourceLabelChange,
        label = { Text(stringResource(R.string.sod_room_account_source)) },
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text =
            if (RoomTools.isManual(toolId)) {
                stringResource(R.string.sod_room_profile_manual_no_signin)
            } else if (selectedProfile != null && isProfileIsolated(selectedProfile)) {
                selectedProfile.configDirRef
            } else {
                stringResource(R.string.sod_room_profile_not_isolated)
            },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val conflicts = currentSlotConflicts(profiles, toolId, excludingProfileId = profileId)
    if (conflicts.isNotEmpty()) {
        Text(
            text = stringResource(R.string.sod_room_profile_current_conflict, conflicts.size),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    val sharedUsers =
        profileId?.let { profileUsers(allMembers, it, editingMemberId).size } ?: 0
    if (sharedUsers > 0) {
        Text(
            text = stringResource(R.string.sod_room_profile_shared_users, sharedUsers),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (sessionReset) {
        Text(
            text = stringResource(R.string.sod_room_session_reset_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        text = stringResource(R.string.sod_room_profile_reuse_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Suppress("LongParameterList") // Wizard step state, hoisted from the dialog.
@Composable
private fun WizardMemberStep(
    memberName: String,
    onMemberNameChange: (String) -> Unit,
    slug: String,
    onSlugChange: (String) -> Unit,
    slugValid: Boolean,
    slugTaken: Boolean,
    role: String,
    onRoleChange: (String) -> Unit,
    permission: MemberPermission,
    onPermissionPick: (MemberPermission) -> Unit,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    isLeader: Boolean,
    onLeaderChange: (Boolean) -> Unit,
    leaderTransfer: Boolean,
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
            picked?.let { onPermissionPick(MemberPermission.valueOf(it)) }
        },
    )
    SwitchRow(
        label = stringResource(R.string.sod_room_member_enabled),
        checked = enabled,
        onCheckedChange = onEnabledChange,
    )
    SwitchRow(
        label = stringResource(R.string.sod_room_member_leader),
        checked = isLeader,
        onCheckedChange = onLeaderChange,
    )
    if (leaderTransfer) {
        Text(
            text = stringResource(R.string.sod_room_leader_transfer_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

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
 * Unified searchable provider/model picker (5e): every connected provider's
 * models in one list, so a model hiding under another provider's name is
 * found by searching the model. The account default is an explicit row,
 * always available; a catalog failure shows its real reason and a retry.
 */
@Suppress("LongParameterList") // Wizard step state, hoisted from the dialog.
@Composable
private fun WizardModelStep(
    toolId: String,
    catalogState: RoomViewModel.CatalogState,
    modelChoice: ModelChoice,
    onModelChoice: (ModelChoice) -> Unit,
    search: String,
    onSearchChange: (String) -> Unit,
    onRetry: () -> Unit,
    editing: Boolean,
) {
    if (RoomTools.isManual(toolId)) {
        Text(
            text = stringResource(R.string.sod_room_model_manual_note),
            style = MaterialTheme.typography.bodyMedium,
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
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sod_room_catalog_retry))
            }
        }
        loaded == null ->
            Text(
                stringResource(R.string.sod_room_catalog_loading),
                style = MaterialTheme.typography.bodySmall,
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
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (options.isEmpty()) {
                Text(
                    text = stringResource(R.string.sod_room_catalog_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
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
    if (editing) {
        Text(
            text = stringResource(R.string.sod_room_model_next_turn_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
    val running = room.id in runningRooms
    val roomApprovals = pendingApprovals.filter { it.roomId == room.id }
    val roomManual = pendingManual.filter { it.roomId == room.id }

    var input by remember { mutableStateOf("") }
    var showAddMember by remember { mutableStateOf(false) }
    var editingMember by remember { mutableStateOf<MemberEntity?>(null) }
    var deletingMember by remember { mutableStateOf<MemberEntity?>(null) }
    var deleteError by remember { mutableStateOf<MemberSetupResult?>(null) }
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
            MembersCard(
                members = members,
                profiles = profiles,
                running = running,
                onEdit = { editingMember = it },
                onDelete = { deletingMember = it },
            )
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
        MemberWizardDialog(
            viewModel = viewModel,
            mode = WizardMode.ADD_MEMBER,
            title = stringResource(R.string.sod_room_add_member),
            confirmLabel = stringResource(R.string.sod_room_add_member),
            initialMember = null,
            initialProfile = null,
            roomMembers = members,
            onDismiss = { showAddMember = false },
            onConfirm = { setup, _, onResult ->
                viewModel.addMember(room.id, setup) { result ->
                    onResult(result)
                    if (result == MemberSetupResult.SUCCESS) showAddMember = false
                }
            },
        )
    }

    editingMember?.let { member ->
        MemberWizardDialog(
            viewModel = viewModel,
            mode = WizardMode.EDIT_MEMBER,
            title = stringResource(R.string.sod_room_edit_member),
            confirmLabel = stringResource(R.string.sod_room_save),
            initialMember = member,
            initialProfile = profiles.firstOrNull { it.id == member.accountProfileId },
            roomMembers = members,
            onDismiss = { editingMember = null },
            onConfirm = { setup, _, onResult ->
                viewModel.updateMember(room.id, member.id, setup) { result ->
                    onResult(result)
                    if (result == MemberSetupResult.SUCCESS) editingMember = null
                }
            },
        )
    }

    deletingMember?.let { member ->
        AlertDialog(
            onDismissRequest = { deletingMember = null },
            title = {
                Text(stringResource(R.string.sod_room_delete_member_title, member.mentionSlug))
            },
            text = { Text(stringResource(R.string.sod_room_delete_member_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteMember(room.id, member.id) { result ->
                            deletingMember = null
                            if (result != MemberSetupResult.SUCCESS) deleteError = result
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_delete_member))
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingMember = null }) {
                    Text(stringResource(R.string.sod_room_cancel))
                }
            },
        )
    }

    deleteError?.let { result ->
        AlertDialog(
            onDismissRequest = { deleteError = null },
            title = { Text(stringResource(R.string.sod_room_delete_member)) },
            text = { Text(setupErrorText(result)) },
            confirmButton = {
                TextButton(onClick = { deleteError = null }) {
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
    profiles: List<AccountProfileEntity>,
    running: Boolean,
    onEdit: (MemberEntity) -> Unit,
    onDelete: (MemberEntity) -> Unit,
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
            members.forEach { member ->
                MemberLine(
                    member = member,
                    profile = profiles.firstOrNull { it.id == member.accountProfileId },
                    running = running,
                    onEdit = { onEdit(member) },
                    onDelete = { onDelete(member) },
                )
            }
        }
    }
}

@Composable
private fun MemberLine(
    member: MemberEntity,
    profile: AccountProfileEntity?,
    running: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val modelLabel =
        listOfNotNull(member.providerId, member.modelId).joinToString("/")
            .ifBlank { stringResource(R.string.sod_room_model_default) }
    val badges = mutableListOf(toolLabel(member.toolId))
    if (RoomTools.isManual(member.toolId)) badges += stringResource(R.string.sod_room_manual_badge)
    if (member.isLeader) badges += stringResource(R.string.sod_room_leader_badge)
    if (!member.enabled) badges += stringResource(R.string.sod_room_disabled_badge)
    if (profile != null && profile.configDirRef == CONFIG_DIR_CURRENT) {
        badges += stringResource(R.string.sod_room_profile_not_isolated)
    }
    Column {
        Text(
            text =
                stringResource(R.string.sod_room_member_line, member.mentionSlug, modelLabel) +
                    " · " + badges.joinToString(" · ") + " · " + member.role +
                    (profile?.let { " · ${it.displayName} · ${it.sourceLabel}" } ?: ""),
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
                    ?.let { "@${it.mentionSlug}" } ?: stringResource(R.string.sod_room_former_member)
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
