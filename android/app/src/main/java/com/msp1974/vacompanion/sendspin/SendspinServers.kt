package com.msp1974.vacompanion.sendspin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The `sendspin_preferred_server` setting. It names the one server this device accepts, by the id
 * its hello carries ("id:<server id>"), which holds whatever address the server connects from -
 * a LAN address, a VPN address, a container. An older setting is the server's web URL, which
 * limits it to that address.
 */
object SendspinServerSetting {
    const val ID_PREFIX = "id:"

    fun forId(id: String) = ID_PREFIX + id.trim()

    /** The server id the setting names, or blank if it isn't an id (Auto, or an older URL). */
    fun idOf(setting: String): String =
        setting.trim().takeIf { it.startsWith(ID_PREFIX) }?.removePrefix(ID_PREFIX)?.trim().orEmpty()

    /** The older URL setting, or blank if the setting is Auto or an id. */
    fun urlOf(setting: String): String =
        setting.trim().takeIf { it.isNotEmpty() && !it.startsWith(ID_PREFIX) }.orEmpty()
}

/** A Sendspin server this device has seen connect, offered to pick from in Home Assistant. */
@Serializable
data class SeenServer(
    val id: String,
    val name: String,
    /** The address it last connected from, if that could be told; a hint for connecting out. */
    val address: String = "",
    val seenAt: Long = 0,
)

/** The servers seen, newest first, kept small. Pure so it can be tested. */
object SeenServers {
    const val MAX = 10

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<SeenServer> =
        try {
            if (text.isBlank()) emptyList() else json.decodeFromString<List<SeenServer>>(text)
        } catch (_: Exception) {
            emptyList()
        }

    fun encode(servers: List<SeenServer>): String = json.encodeToString(servers)

    /**
     * [servers] with [id] seen now. An address that couldn't be told keeps the last known one.
     * The result is the same list, unchanged, if nothing a user would see changed (so a server
     * reconnecting doesn't make the device resend its capabilities).
     */
    fun record(
        servers: List<SeenServer>,
        id: String,
        name: String,
        address: String,
        now: Long,
    ): List<SeenServer> {
        val existing = servers.firstOrNull { it.id == id }
        val updated = SeenServer(id, name, address.ifBlank { existing?.address.orEmpty() }, now)
        if (existing != null && existing.copy(seenAt = 0) == updated.copy(seenAt = 0)) {
            return servers
        }
        return (listOf(updated) + servers.filter { it.id != id }).take(MAX)
    }
}
