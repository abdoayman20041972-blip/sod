package com.yugahashimoto.andcode.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R

/**
 * GitHub connection (Phase 5): device flow against the owner's registered
 * Sōd OAuth App, or a pasted personal access token that needs no OAuth App.
 * The client ID is a public identifier the owner can paste here — no rebuild
 * and no client secret anywhere. When neither a client ID nor a token is
 * present the screen says exactly what is missing instead of a dead button.
 */
@Composable
fun GitHubSettingsScreen(
    state: SettingsUiState,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSaveClientId: (String) -> Unit,
    onConnectWithToken: (String) -> Unit,
    onOpenVerification: (String) -> Unit,
    onBack: () -> Unit,
) {
    LaunchedEffect(state.githubVerificationUrl) {
        state.githubVerificationUrl?.let(onOpenVerification)
    }
    SettingsScaffold(
        title = stringResource(R.string.github_screen_title),
        onBack = onBack,
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .padding(padding)
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Default.Code, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.github_intro_scoped))
            Text(
                stringResource(R.string.github_scope_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(state.githubLogin ?: stringResource(R.string.github_not_connected))
            state.githubMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            if (state.githubLogin != null) {
                OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.github_disconnect))
                }
            } else {
                GitHubConnectSection(
                    state = state,
                    onConnect = onConnect,
                    onSaveClientId = onSaveClientId,
                    onConnectWithToken = onConnectWithToken,
                    onOpenVerification = onOpenVerification,
                )
            }
        }
    }
}

@Composable
private fun GitHubConnectSection(
    state: SettingsUiState,
    onConnect: () -> Unit,
    onSaveClientId: (String) -> Unit,
    onConnectWithToken: (String) -> Unit,
    onOpenVerification: (String) -> Unit,
) {
    if (!state.githubConfigured) {
        Text(
            stringResource(R.string.sod_github_client_id_missing),
            color = MaterialTheme.colorScheme.error,
        )
    }
    state.githubUserCode?.let { code ->
        GithubDeviceCodeCard(code, state.githubVerificationUrl, onOpenVerification)
    } ?: Button(
        onClick = onConnect,
        enabled = state.githubConfigured && !state.githubPolling,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            if (state.githubPolling) {
                stringResource(R.string.github_waiting_for_authorization)
            } else {
                stringResource(R.string.github_connect)
            },
        )
    }

    ClientIdField(state = state, onSaveClientId = onSaveClientId)
    TokenField(state = state, onConnectWithToken = onConnectWithToken)
}

@Composable
private fun ClientIdField(
    state: SettingsUiState,
    onSaveClientId: (String) -> Unit,
) {
    var clientId by remember(state.githubClientId) { mutableStateOf(state.githubClientId) }
    Text(
        stringResource(R.string.sod_github_client_id_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Text(
        stringResource(
            if (state.githubClientIdFromBuild) {
                R.string.sod_github_client_id_from_build
            } else {
                R.string.sod_github_client_id_help
            },
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = clientId,
        onValueChange = { clientId = it.trim() },
        label = { Text(stringResource(R.string.sod_github_client_id_label)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(
        onClick = { onSaveClientId(clientId) },
        enabled = clientId != state.githubClientId,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.sod_github_client_id_save))
    }
}

@Composable
private fun TokenField(
    state: SettingsUiState,
    onConnectWithToken: (String) -> Unit,
) {
    var token by remember { mutableStateOf("") }
    Text(
        stringResource(R.string.sod_github_token_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Text(
        stringResource(R.string.sod_github_token_help),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = token,
        onValueChange = { token = it },
        label = { Text(stringResource(R.string.sod_github_token_label)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(
        onClick = {
            onConnectWithToken(token)
            token = ""
        },
        enabled = token.isNotBlank() && !state.githubPolling,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.sod_github_token_connect))
    }
}
