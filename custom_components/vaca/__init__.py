"""The Wyoming integration."""

import logging

from homeassistant.components.wyoming import (
    async_register_websocket_api,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import Platform
from homeassistant.core import HomeAssistant, callback
from homeassistant.exceptions import ConfigEntryNotReady, HomeAssistantError
from homeassistant.helpers import config_validation as cv, device_registry as dr
from homeassistant.helpers.typing import ConfigType

from .apk_updater import async_setup_apk_updates
from .const import ATTR_SPEAKER, CONF_PAIRING_TOKEN, DOMAIN
from .coordinator import WyomingInfoCoordinator
from .data import VAWyomingService
from .devices import VASatelliteDevice
from .http import HTTPManager
from .models import DomainDataItem
from .services import async_setup_services

_LOGGER = logging.getLogger(__name__)

CONFIG_SCHEMA = cv.empty_config_schema(DOMAIN)

SATELLITE_PLATFORMS = [
    Platform.ASSIST_SATELLITE,
    Platform.BINARY_SENSOR,
    Platform.BUTTON,
    Platform.CAMERA,
    Platform.EVENT,
    Platform.SELECT,
    Platform.SWITCH,
    Platform.MEDIA_PLAYER,
    Platform.NUMBER,
    Platform.SENSOR,
    Platform.TEXT,
]

__all__ = [
    "ATTR_SPEAKER",
    "DOMAIN",
    "async_setup",
    "async_setup_entry",
    "async_unload_entry",
]


class WyomingError(HomeAssistantError):
    """Base class for Wyoming errors."""


async def async_setup(hass: HomeAssistant, config: ConfigType) -> bool:
    """Set up the Wyoming integration."""
    async_register_websocket_api(hass)
    async_setup_services(hass)
    async_setup_apk_updates(hass)

    return True


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Load Wyoming."""
    service = await VAWyomingService.create(entry.data["host"], entry.data["port"])

    if service is None:
        raise ConfigEntryNotReady("Unable to connect")

    # Remember the device's pairing token so discovery can follow it to a new IP address
    # (config_flow). Done before the update listener is added, so it doesn't trigger a reload.
    token = ((service.capabilities.data if service.capabilities else None) or {}).get(CONF_PAIRING_TOKEN)
    if token and entry.data.get(CONF_PAIRING_TOKEN) != token:
        hass.config_entries.async_update_entry(
            entry, data={**entry.data, CONF_PAIRING_TOKEN: token}
        )

    coordinator = WyomingInfoCoordinator(
        hass, entry, entry.data["host"], entry.data["port"]
    )

    @callback
    def _async_update_service_info() -> None:
        service.info = coordinator.data

    # The coordinator only schedules refreshes while it has listeners, so this
    # also keeps it polling for platforms that read info without listening.
    entry.async_on_unload(coordinator.async_add_listener(_async_update_service_info))
    coordinator.async_set_updated_data(service.info)

    item = DomainDataItem(service=service, coordinator=coordinator)
    hass.data.setdefault(DOMAIN, {})[entry.entry_id] = item

    await hass.config_entries.async_forward_entry_setups(entry, service.platforms)
    entry.async_on_unload(entry.add_update_listener(update_listener))

    http = HTTPManager(hass, entry)
    await http.create_url_paths()

    if (satellite_info := service.info.satellite) is not None:
        # Create satellite device
        dev_reg = dr.async_get(hass)

        # Use config entry id since only one satellite per entry is supported
        satellite_id = entry.entry_id
        device = dev_reg.async_get_or_create(
            config_entry_id=entry.entry_id,
            identifiers={(DOMAIN, satellite_id)},
            name=satellite_info.name,
            suggested_area=satellite_info.area,
        )

        item.device = VASatelliteDevice(
            satellite_id=satellite_id,
            device_id=device.id,
        )

        # Add capabilities
        item.device.capabilities = item.service.capabilities.data

        # Set up sensors, switches, etc.
        await hass.config_entries.async_forward_entry_setups(entry, SATELLITE_PLATFORMS)

    return True


async def update_listener(hass: HomeAssistant, entry: ConfigEntry):
    """Handle options update."""
    await hass.config_entries.async_reload(entry.entry_id)


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    """Unload Wyoming."""
    item: DomainDataItem = hass.data[DOMAIN][entry.entry_id]

    platforms = list(item.service.platforms)
    if item.device is not None:
        platforms += SATELLITE_PLATFORMS

    unload_ok = await hass.config_entries.async_unload_platforms(entry, platforms)
    if unload_ok:
        del hass.data[DOMAIN][entry.entry_id]

    return unload_ok
