package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material.icons.filled.Info
import com.msp1974.vacompanion.ui.VAViewModel

private const val IMMICH = "Immich photo screen saver"

/**
 * The Immich server the photo screen savers use. Set in the options of the Home Assistant
 * integration and sent here, so these are shown but not changed on the device. The API key is
 * never shown, only whether it is set.
 */
fun immichConfig(vm: VAViewModel): ConfigSection {
    val c = vm.config
    return ConfigSection(
        "Immich", Icons.Default.Photo, listOf(
            ConfigItem.Info(IMMICH, "Set in Home Assistant", "Change these in the integration's options in Home Assistant, under Configure",
                icon = Icons.Default.Info, value = { "" }),
            ConfigItem.Info(IMMICH, "Server address", icon = Icons.Default.Photo,
                value = { c.immichUrl.ifBlank { "Not set" } }),
            ConfigItem.Info(IMMICH, "API key", icon = Icons.Default.Key,
                value = { if (c.immichApiKey.isBlank()) "Not set" else "Set" }),
            ConfigItem.Info(IMMICH, "Album", "Empty: random photos from the whole library", icon = Icons.Default.PhotoAlbum,
                value = { c.immichAlbum.ifBlank { "Not set" } }),
        )
    )
}
