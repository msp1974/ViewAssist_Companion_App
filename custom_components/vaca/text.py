"""Text entities for the View Assist Companion App integration."""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

from homeassistant.components.text import TextEntity, TextEntityDescription
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import STATE_UNAVAILABLE, STATE_UNKNOWN, EntityCategory
from homeassistant.core import HomeAssistant
from homeassistant.helpers import restore_state
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from .const import DOMAIN
from .devices import VASatelliteDevice
from .entity import VASatelliteEntity

if TYPE_CHECKING:
    from homeassistant.components.wyoming import DomainDataItem


async def async_setup_entry(
    hass: HomeAssistant,
    config_entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up text entities."""
    item: DomainDataItem = hass.data[DOMAIN][config_entry.entry_id]
    device: VASatelliteDevice = item.device  # type: ignore[assignment]

    # Setup is only forwarded for satellites
    assert item.device is not None

    async_add_entities(
        [
            WyomingSatelliteImmichUrlText(device),
            WyomingSatelliteImmichAlbumText(device),
        ]
    )


# RestoreEntity is used rather than HA's RestoreText: it is not in the text component of every
# supported HA version (it is not in 2026.9.0).
class BaseTextEntity(VASatelliteEntity, restore_state.RestoreEntity, TextEntity):
    """Base class for text entities whose value is a device setting.

    The value is whatever was last set here or reported by the device. With nothing stored it is
    empty and nothing is sent, so a value typed on the device isn't wiped.
    """

    entity_description: TextEntityDescription
    _attr_native_value = ""
    _listener_class = "settings_update"

    async def async_added_to_hass(self) -> None:
        """Call when entity about to be added to hass."""
        await super().async_added_to_hass()

        state = await self.async_get_last_state()
        if state is not None and state.state not in (STATE_UNKNOWN, STATE_UNAVAILABLE):
            await self.update_text(state.state)

        self.async_on_remove(
            async_dispatcher_connect(
                self.hass,
                f"{DOMAIN}_{self._device.device_id}_{self._listener_class}",
                self.status_update,
            )
        )

    async def async_set_value(self, value: str) -> None:
        """Set a new value."""
        await self.update_text(value)

    async def update_text(self, value: str, send_to_device: bool = True) -> None:
        """Update the value."""
        self._attr_native_value = value
        self.async_write_ha_state()
        self._device.set_custom_setting(
            self.entity_description.key, value, send_to_device
        )

    async def status_update(self, data: dict[str, Any]) -> None:
        """Handle a setting reported by the device."""
        if settings := data.get("settings"):
            if self.entity_description.key in settings:
                await self.update_text(
                    str(settings[self.entity_description.key]), send_to_device=False
                )


class WyomingSatelliteImmichUrlText(BaseTextEntity):
    """Entity for the address of the Immich server used by the photo screen savers."""

    entity_description = TextEntityDescription(
        key="immich_url",
        translation_key="immich_url",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:server-network",
    )
    _attr_native_max = 255


class WyomingSatelliteImmichAlbumText(BaseTextEntity):
    """Entity for the Immich album the photo screen savers show (empty: random photos)."""

    entity_description = TextEntityDescription(
        key="immich_album",
        translation_key="immich_album",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:image-album",
    )
    _attr_native_max = 255
