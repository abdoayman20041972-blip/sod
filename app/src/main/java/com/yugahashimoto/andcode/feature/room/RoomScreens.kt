package com.yugahashimoto.andcode.feature.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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

/**
 * Phase 12 wizard gate for external setup: a new dedicated profile must name
 * a valid endpoint (and, for Instinct, its MTProto API credentials); editing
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

private enum class WizardMode { CREATE_ROOM, ADD_MEMBER, EDIT_MEMBER }

/**
 * Phase 5e member wizard, reused for creating a room (with its first member),
 * adding a member, and editing one: step 1 tool + account profile, step 2 the
 * member, step 3 the model. The owner picks everything manually; an official
 * member cannot be confirmed until a model or the account default has been
 * chosen explicitly.
 */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod") // One wizard holding the whole setup state.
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
    val toolIds = allToolIds()
    val defaultSources = toolIds.associateWith { sourceLabelFor(it) }

    var step by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(0) }
    var roomTitle by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var toolId by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.toolId ?: "opencode") }
    var profileId by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialProfile?.id) }
    var profileName by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialProfile?.displayName ?: "") }
    var sourceLabel by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(initialProfile?.sourceLabel ?: defaultSources["opencode"].orEmpty())
    }
    var slug by remember(initialMember?.id, initialProfile?.id) { mutableStateOf(initialMember?.mentionSlug ?: "") }
    var slugTouched by remember(initialMember?.id, initialProfile?.id) {
        mutableStateOf(initialMember != null)
    }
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
    var glmApiKey by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    // Phase 12 external setup; blank on edit keeps the saved dedicated-account setup.
    var externalEndpoint by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var telegramApiId by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var telegramApiHash by remember(initialMember?.id, initialProfile?.id) { mutableStateOf("") }
    var errorResult by remember(initialMember?.id, initialProfile?.id) { mutableStateOf<MemberSetupResult?>(null) }

    LaunchedEffect(toolId) {
        // ACP members run the account default model; no catalog is loaded.
        if (!isExperimentalTool(toolId) && !RoomTools.isExternal(toolId) && !RoomTools.isAcp(toolId)) {
            viewModel.loadCatalog(toolId)
        }
    }

    // Phase 10 auto naming: the member's name is its mention name, derived
    // from the account the owner picked (الأول، الثاني، ...) until the
    // owner edits the slug by hand.
    LaunchedEffect(profileName, slugTouched) {
        if (!slugTouched) {
            suggestedSlugForAccountName(
                profileName,
                roomMembers.filter { it.id != initialMember?.id }.map { it.mentionSlug },
            )?.let { slug = it }
        }
    }

    val slugValid = isValidMentionSlug(slug)
    val slugTaken = slug.isNotEmpty() && isSlugTaken(roomMembers, slug, initialMember?.id)
    val stepValid =
        when (step) {
            0 ->
                profileName.isNotBlank() && sourceLabel.isNotBlank() &&
                    externalSetupValid(toolId, externalEndpoint, telegramApiId, telegramApiHash, profileId != null)
            1 -> slugValid && !slugTaken
            else ->
                isExperimentalTool(toolId) || RoomTools.isExternal(toolId) ||
                    modelChoice != ModelChoice.Undecided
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
                                        if (isExperimentalTool(picked) || RoomTools.isExternal(picked)) {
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
                            glmApiKey = glmApiKey,
                            onGlmApiKeyChange = { glmApiKey = it },
                            externalEndpoint = externalEndpoint,
                            onExternalEndpointChange = { externalEndpoint = it },
                            telegramApiId = telegramApiId,
                            onTelegramApiIdChange = { telegramApiId = it },
                            telegramApiHash = telegramApiHash,
                            onTelegramApiHashChange = { telegramApiHash = it },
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
                            slug = slug,
                            onSlugChange = {
                                slug = it.trim()
                                slugTouched = true
                            },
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
                                // Auto-derived: member name = mention name.
                                memberName = slug,
                                mentionSlug = slug,
                                role = role.trim().ifBlank { slug },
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
                                glmApiKey = if (RoomTools.isGlmApi(toolId)) glmApiKey else "",
                                externalEndpoint = externalEndpoint.trim(),
                                telegramApiId = telegramApiId.trim(),
                                telegramApiHash = telegramApiHash.trim(),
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

@Suppress("LongParameterList") // External account fields, hoisted from the wizard step.
@Composable
private fun WizardExternalFields(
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

@Suppress("LongParameterList", "LongMethod") // Wizard step state, hoisted from the dialog.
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
    glmApiKey: String,
    onGlmApiKeyChange: (String) -> Unit,
    externalEndpoint: String,
    onExternalEndpointChange: (String) -> Unit,
    telegramApiId: String,
    onTelegramApiIdChange: (String) -> Unit,
    telegramApiHash: String,
    onTelegramApiHashChange: (String) -> Unit,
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
    if (RoomTools.isWeb(toolId)) {
        Text(
            text = stringResource(R.string.sod_room_web_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (RoomTools.isExternal(toolId)) {
        WizardExternalFields(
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
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.sod_room_glm_api_key_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        text =
            if (RoomTools.isManual(toolId) || RoomTools.isExternal(toolId)) {
                stringResource(R.string.sod_room_profile_manual_no_signin)
            } else if (RoomTools.isWeb(toolId)) {
                stringResource(R.string.sod_room_profile_web_signin)
            } else if (RoomTools.isGlmApi(toolId)) {
                stringResource(R.string.sod_room_source_glm_api)
            } else if (selectedProfile == null || isProfileIsolated(selectedProfile)) {
                // Phase 8: a new profile gets its own isolated account home.
                stringResource(R.string.sod_room_profile_isolated) + "\n" +
                    stringResource(R.string.sod_room_isolation_limit)
            } else {
                stringResource(R.string.sod_room_profile_not_isolated) + "\n" +
                    stringResource(R.string.sod_room_isolation_limit)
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

@Suppress("LongParameterList", "LongMethod") // Wizard step state, hoisted from the dialog.
@Composable
private fun WizardMemberStep(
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
@Suppress("LongParameterList", "LongMethod") // Wizard step state, hoisted from the dialog.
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
            profiles = profiles,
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

/** Add/edit/delete member dialogs for the room screen (5e wizard, unchanged). */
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
        MemberWizardDialog(
            viewModel = viewModel,
            mode = WizardMode.ADD_MEMBER,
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
        MemberWizardDialog(
            viewModel = viewModel,
            mode = WizardMode.EDIT_MEMBER,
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
