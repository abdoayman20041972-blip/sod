package com.yugahashimoto.andcode.data.room

import android.content.Context
import android.content.SharedPreferences
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import com.yugahashimoto.andcode.feature.room.ExternalConfigProvider
import com.yugahashimoto.andcode.feature.room.ExternalConfigState
import com.yugahashimoto.andcode.feature.room.ExternalMemberConfig
import com.yugahashimoto.andcode.feature.room.ExternalPreset
import com.yugahashimoto.andcode.feature.room.RoomMember

/**
 * Phase 12 setup storage for experimental external members, keyed by the
 * dedicated account profile the member is bound to.
 *
 * Holds only what the owner entered inside the app: the mused guest path, or
 * the Telegram peer plus the dedicated account's MTProto API id/hash. It
 * lives in encrypted preferences, is never logged or audited, and holds no
 * cookie, OTP, session token, or main-account credential. A member whose
 * profile has no saved setup resolves to [ExternalConfigState.NotConfigured]
 * with guidance, so its turn fails loudly and sends nothing.
 */
class ExternalMemberConfigStore(
    private val preferences: SharedPreferences,
) : ExternalConfigProvider {
    constructor(context: Context) : this(EncryptedPreferences.open(context, PREFERENCES_NAME))

    fun save(config: ExternalMemberConfig) {
        preferences.edit()
            .putString(key(config.profileId, KEY_PRESET), config.preset.presetId)
            .putString(key(config.profileId, KEY_ENDPOINT), config.endpoint.trim())
            .putString(key(config.profileId, KEY_TELEGRAM_API_ID), config.telegramApiId.trim())
            .putString(key(config.profileId, KEY_TELEGRAM_API_HASH), config.telegramApiHash.trim())
            .apply()
    }

    /**
     * Deletes the saved setup for [profileId] (member/room deletion or
     * account change), including the Telegram API credentials. Committed,
     * not applied: true only when the removal is durable, so cleanup can
     * report failure instead of claiming the credentials are gone.
     */
    fun remove(profileId: String): Boolean =
        preferences.edit()
            .remove(key(profileId, KEY_PRESET))
            .remove(key(profileId, KEY_ENDPOINT))
            .remove(key(profileId, KEY_TELEGRAM_API_ID))
            .remove(key(profileId, KEY_TELEGRAM_API_HASH))
            .commit()

    fun load(profileId: String): ExternalMemberConfig? {
        val presetId = preferences.getString(key(profileId, KEY_PRESET), null) ?: return null
        val preset = ExternalPreset.entries.firstOrNull { it.presetId == presetId } ?: return null
        return ExternalMemberConfig(
            profileId = profileId,
            preset = preset,
            endpoint = preferences.getString(key(profileId, KEY_ENDPOINT), "").orEmpty(),
            telegramApiId = preferences.getString(key(profileId, KEY_TELEGRAM_API_ID), "").orEmpty(),
            telegramApiHash = preferences.getString(key(profileId, KEY_TELEGRAM_API_HASH), "").orEmpty(),
        )
    }

    override fun configFor(member: RoomMember): ExternalConfigState {
        val preset =
            ExternalPreset.fromToolId(member.toolId)
                ?: return ExternalConfigState.NotConfigured(
                    "Member @${member.mentionSlug} is not an external member ('${member.toolId}'). Nothing was sent.",
                )
        val config = load(member.accountProfileId)
        return when {
            config == null || config.preset != preset ->
                ExternalConfigState.NotConfigured(ExternalBoundary.unboundGuidance(preset))
            else -> {
                val error = ExternalBoundary.endpointError(preset, config.endpoint)
                if (error != null) {
                    ExternalConfigState.NotConfigured(error)
                } else {
                    ExternalConfigState.Ready(config)
                }
            }
        }
    }

    private fun key(
        profileId: String,
        field: String,
    ): String = "$profileId:$field"

    private companion object {
        const val PREFERENCES_NAME = "sod-external-members"
        const val KEY_PRESET = "preset"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_TELEGRAM_API_ID = "telegram-api-id"
        const val KEY_TELEGRAM_API_HASH = "telegram-api-hash"
    }
}
