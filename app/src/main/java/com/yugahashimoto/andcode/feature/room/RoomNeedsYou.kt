package com.yugahashimoto.andcode.feature.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.room.vault.MemberHealthState
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultOwnerSignal
import com.yugahashimoto.andcode.feature.room.vault.needsYouActionable

/*
 * Unified member surface: one state vocabulary and one "needs you" inbox
 * for every member, whatever link method runs behind it. No method words
 * (CLI, WebView, bridge, token) ever appear here; the owner sees who
 * needs them, what happened in plain words, and what happens by itself
 * once they finish.
 */

/** The one owner-facing label for a member health state. */
@Composable
internal fun memberStateLabel(state: MemberHealthState): String =
    stringResource(
        when (state) {
            MemberHealthState.READY -> R.string.sod_member_state_ready
            MemberHealthState.WORKING -> R.string.sod_member_state_working
            MemberHealthState.PREPARING -> R.string.sod_member_state_preparing
            MemberHealthState.NOT_ENROLLED -> R.string.sod_member_state_not_enrolled
            MemberHealthState.NEEDS_YOU -> R.string.sod_member_state_needs_you
            MemberHealthState.SIGNED_OUT -> R.string.sod_member_state_signed_out
            MemberHealthState.PAUSED -> R.string.sod_member_state_paused
            MemberHealthState.NOT_RESPONDING -> R.string.sod_member_state_not_responding
        },
    )

/** Dot plus word, never color alone, so the state reads in any theme. */
@Composable
internal fun MemberStateChip(
    state: MemberHealthState,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (state == MemberHealthState.READY) "●" else "○",
            style = MaterialTheme.typography.labelMedium,
        )
        Text(
            text = memberStateLabel(state),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/**
 * The "needs you" inbox: every request from every room in one place,
 * newest first. [onFinishYourself] opens the takeover window inside the
 * same frame (the service's own sign-in/challenge page); after the owner
 * finishes, the caller re-verifies with a real test message and queued
 * messages send by themselves.
 */
@Composable
internal fun NeedsYouInbox(
    items: List<NeedsYouItem>,
    onFinishYourself: (NeedsYouItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = stringResource(R.string.sod_needs_you_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        if (items.isEmpty()) {
            Text(
                text = stringResource(R.string.sod_needs_you_empty),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(items.sortedByDescending { it.createdAtMillis }, key = { it.memberId }) { item ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = item.memberName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(text = item.whatHappened, style = MaterialTheme.typography.bodyMedium)
                        Text(text = item.afterYouFinish, style = MaterialTheme.typography.bodySmall)
                        if (item.queuedMessages > 0) {
                            Text(
                                text = stringResource(R.string.sod_needs_you_queued, item.queuedMessages),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        // No finish button for a rate limit or a block:
                        // there is nothing for the owner to finish, and
                        // offering one invites the retry those states forbid.
                        if (needsYouActionable(item.failure)) {
                            OutlinedButton(onClick = { onFinishYourself(item) }) {
                                Text(text = stringResource(R.string.sod_needs_you_finish))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The vault's own owner signal, shown above the inbox whenever the
 * saved sign-ins were set aside (quarantined) or cannot be opened at
 * all. This is the visible state a quarantine used to lack: without
 * it, members whose sign-ins were moved aside simply looked
 * never-enrolled and nothing told the owner why. Plain words only —
 * no vault/quarantine vocabulary — and no finish button: there is no
 * single member to finish, the owner signs in again per member (or
 * waits out an unavailable vault), and the set-aside copy stays kept
 * on the device for repair.
 */
@Composable
internal fun VaultOwnerSignalBanner(
    signal: VaultOwnerSignal,
    modifier: Modifier = Modifier,
) {
    if (signal == VaultOwnerSignal.NONE) return
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_needs_you_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text =
                    stringResource(
                        when (signal) {
                            VaultOwnerSignal.QUARANTINED -> R.string.sod_vault_banner_quarantined
                            VaultOwnerSignal.UNAVAILABLE -> R.string.sod_vault_banner_unavailable
                            VaultOwnerSignal.QUARANTINED_UNAVAILABLE ->
                                R.string.sod_vault_banner_quarantined_unavailable
                            VaultOwnerSignal.CLEANUP_FAILED ->
                                R.string.sod_vault_banner_cleanup_failed
                            // Unreachable: NONE returned above; a real
                            // resource keeps this exhaustive without a
                            // hardcoded empty owner sentence.
                            VaultOwnerSignal.NONE -> R.string.sod_needs_you_empty
                        },
                    ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
