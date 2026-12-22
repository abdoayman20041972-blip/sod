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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity

/**
 * Phase 5b minimal room UI: room list, create a room with one OpenCode member on the
 * owner's connected account, and the room itself — transcript, in-room approval card,
 * send/stop. Multi-member management is a later step; nothing here pretends otherwise.
 */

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
                            if (room.id in runningRooms) {
                                Text(
                                    text = stringResource(R.string.sod_room_running),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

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

@Composable
private fun CreateRoomDialog(
    viewModel: RoomViewModel,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val catalogState by viewModel.catalog.collectAsState()
    LaunchedEffect(Unit) { viewModel.loadCatalog() }

    var title by remember { mutableStateOf("") }
    var memberName by remember { mutableStateOf("") }
    var slug by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var providerId by remember { mutableStateOf<String?>(null) }
    var modelId by remember { mutableStateOf<String?>(null) }

    val slugValid =
        slug.matches(Regex("[\\p{L}\\p{N}_-]+")) &&
            slug != MentionParser.ALL_SLUG_AR &&
            !slug.equals(MentionParser.ALL_SLUG_EN, ignoreCase = true)
    val canCreate = memberName.isNotBlank() && slugValid && role.isNotBlank()

    val sourceLabel = stringResource(R.string.sod_room_account_source_default)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sod_room_create)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CreateRoomFields(
                    title = title,
                    onTitleChange = { title = it },
                    memberName = memberName,
                    onMemberNameChange = { memberName = it },
                    slug = slug,
                    onSlugChange = { slug = it.trim() },
                    slugValid = slugValid,
                    role = role,
                    onRoleChange = { role = it },
                )
                ProviderModelPickers(
                    catalogState = catalogState,
                    providerId = providerId,
                    modelId = modelId,
                    onProviderPick = { picked ->
                        providerId = picked
                        modelId = null
                    },
                    onModelPick = { picked -> modelId = picked },
                )
                Text(
                    text = stringResource(R.string.sod_room_account_source) + ": " + sourceLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = canCreate,
                onClick = {
                    viewModel.createRoom(
                        title = title,
                        memberName = memberName.trim(),
                        mentionSlug = slug,
                        role = role.trim(),
                        // Both or neither: a provider without a model would silently
                        // run something other than what the owner picked.
                        providerId = if (modelId != null) providerId else null,
                        modelId = modelId,
                        sourceLabel = sourceLabel,
                        onCreated = onCreated,
                    )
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
private fun CreateRoomFields(
    title: String,
    onTitleChange: (String) -> Unit,
    memberName: String,
    onMemberNameChange: (String) -> Unit,
    slug: String,
    onSlugChange: (String) -> Unit,
    slugValid: Boolean,
    role: String,
    onRoleChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = title,
        onValueChange = onTitleChange,
        label = { Text(stringResource(R.string.sod_room_title_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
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
        isError = slug.isNotEmpty() && !slugValid,
        supportingText = {
            if (slug.isNotEmpty() && !slugValid) {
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
    providerId: String?,
    modelId: String?,
    onProviderPick: (String?) -> Unit,
    onModelPick: (String?) -> Unit,
) {
    val catalog = (catalogState as? RoomViewModel.CatalogState.Loaded)?.catalog
    val connectedProviders =
        catalog?.all?.filter { provider ->
            provider.id in catalog.connected && provider.models.isNotEmpty()
        }.orEmpty()
    val selectedProvider = connectedProviders.firstOrNull { it.id == providerId }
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
    val runningRooms by viewModel.runningRooms.collectAsState()
    val pendingApprovals by viewModel.pendingApprovals.collectAsState()
    val running = room.id in runningRooms
    val roomApprovals = pendingApprovals.filter { it.roomId == room.id }

    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(room.title)
                        members.firstOrNull()?.let { member ->
                            MemberLine(member = member, viewModel = viewModel)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().imePadding(),
        ) {
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages, key = { it.id }) { message ->
                    RoomMessageRow(message = message, members = members)
                }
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
    Text(
        text =
            stringResource(R.string.sod_room_member_line, member.mentionSlug, modelLabel) +
                (profile?.let { " · $it" } ?: ""),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
