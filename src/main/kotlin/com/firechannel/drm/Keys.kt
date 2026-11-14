package com.firechannel.drm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.readText

enum class Tier { SD, HD, UHD }

/** One content key. In production these come from a KMS; locally from a test-keys file. */
@Serializable
data class ContentKey(val kidHex: String, val keyHex: String, val titleId: String, val tier: Tier)

class KeyStore(keys: List<ContentKey>) {
    private val byKid = keys.associateBy { it.kidHex.lowercase() }
    fun find(kidHex: String): ContentKey? = byKid[kidHex.lowercase()]

    companion object {
        fun load(path: Path) = KeyStore(Json.decodeFromString<List<ContentKey>>(path.readText()))
    }
}

/**
 * Which key tiers each DRM security level may receive (docs/architecture.md §3.3).
 * ClearKey and Widevine L3 are software DRM: SD only in production. HD/UHD need hardware-backed DRM.
 */
class Policy(private val softwareMaxTier: Tier) {
    fun allows(securityLevel: String, key: ContentKey): Boolean = when (securityLevel) {
        "software" -> key.tier <= softwareMaxTier
        "hardware" -> true
        else -> false
    }
}
