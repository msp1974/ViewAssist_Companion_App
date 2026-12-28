"""Select entities for Wyoming integration."""

import asyncio
import logging
from dataclasses import replace
from datetime import timedelta
from typing import TYPE_CHECKING, Any, Final

from homeassistant.components.assist_pipeline import (
    AssistPipelineSelect,
    VadSensitivity,
    VadSensitivitySelect,
)
from homeassistant.components.select import SelectEntity, SelectEntityDescription
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import (
    CONF_URL,
    STATE_UNAVAILABLE,
    STATE_UNKNOWN,
    EntityCategory,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers import restore_state
from homeassistant.helpers.event import async_track_time_interval
from homeassistant.helpers.start import async_at_started
from homeassistant.helpers.dispatcher import (
    async_dispatcher_connect,
    async_dispatcher_send,
)
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from .const import DOMAIN
from .devices import VASatelliteDevice
from .entity import VASatelliteEntity
from .screensaver_media import async_get_image_urls, async_list_folders

if TYPE_CHECKING:
    from homeassistant.components.wyoming import DomainDataItem

_NOISE_SUPPRESSION_LEVEL: Final = {
    "off": 0,
    "low": 1,
    "medium": 2,
    "high": 3,
    "max": 4,
}
_DEFAULT_NOISE_SUPPRESSION_LEVEL: Final = "off"
_NO_MUSIC_ASSISTANT: Final = "None"

_LOGGER = logging.getLogger(__name__)


async def async_setup_entry(
    hass: HomeAssistant,
    config_entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up select entities."""
    item: DomainDataItem = hass.data[DOMAIN][config_entry.entry_id]
    device: VASatelliteDevice = item.device  # type: ignore[assignment]

    # Setup is only forwarded for satellites
    assert item.device is not None

    entities = [
        WyomingSatellitePipelineSelect(hass, device),
        WyomingSatellitePipeline2Select(hass, device),
        WyomingSatelliteNoiseSuppressionLevelSelect(device),
        WyomingSatelliteVadSensitivitySelect(hass, device),
        WyomingSatelliteWakeWordEngineSelect(device),
        WyomingSatelliteWakeWordSelect(device),
        WyomingSatelliteWakeWord2Select(device),
        WyomingSatelliteWakeWordSoundSelect(device),
        WyomingSatelliteWakeWordSound2Select(device),
        WyomingSatelliteAlarmSoundSelect(device),
        WyomingSatelliteScreenTimeoutSelect(device),
        WyomingSatelliteActivityTimeoutSelect(device),
        WyomingSatelliteScreenSaverTypeSelect(device),
        WyomingSatelliteScreenSaverIntervalSelect(device),
        WyomingSatelliteScreenSaverMediaSelect(device),
        WyomingSatelliteScreenOrientationModeSelect(device),
        WyomingSatelliteAudioInputSelect(device),
        WyomingSatelliteAudioOutputSelect(device),
    ]

    if len(hass.config_entries.async_entries("music_assistant")) > 1:
        entities.append(WyomingSatelliteMusicAssistantServerSelect(device))

    if device.capabilities and device.capabilities.get("has_front_camera"):
        entities.append(WyomingSatelliteMotionDetectionModeSelect(device))
        entities.append(WyomingSatelliteCameraOrientationOffsetSelect(device))

    if entities:
        async_add_entities(entities)


class WyomingSatellitePipelineSelect(VASatelliteEntity, AssistPipelineSelect):
    """Pipeline selector for Wyoming satellites."""

    def __init__(self, hass: HomeAssistant, device: VASatelliteDevice) -> None:
        """Initialize a pipeline selector."""
        self.device = device

        VASatelliteEntity.__init__(self, device)
        AssistPipelineSelect.__init__(self, hass, DOMAIN, device.satellite_id)

    async def async_select_option(self, option: str) -> None:
        """Select an option."""
        await super().async_select_option(option)
        self.device.set_pipeline_name(option)


class WyomingSatellitePipeline2Select(VASatelliteEntity, AssistPipelineSelect):
    """Assistant 2 (pipeline) selector, used when the second wake word is heard."""

    def __init__(self, hass: HomeAssistant, device: VASatelliteDevice) -> None:
        """Initialize the Assistant 2 selector."""
        self.device = device

        VASatelliteEntity.__init__(self, device)
        AssistPipelineSelect.__init__(self, hass, DOMAIN, device.satellite_id)
        # Same select, second slot. Set here, not through the index argument, so it doesn't
        # depend on the Home Assistant version having one.
        self.entity_description = replace(
            self.entity_description, key="assistant_2", translation_key="assistant_2"
        )
        self._attr_unique_id = f"{device.satellite_id}-assistant_2"


class WyomingSatelliteNoiseSuppressionLevelSelect(
    VASatelliteEntity, SelectEntity, restore_state.RestoreEntity
):
    """Entity to represent noise suppression level setting."""

    entity_description = SelectEntityDescription(
        key="noise_suppression_level",
        translation_key="noise_suppression_level",
        entity_category=EntityCategory.CONFIG,
    )
    _attr_should_poll = False
    _attr_current_option = _DEFAULT_NOISE_SUPPRESSION_LEVEL
    _attr_options = list(_NOISE_SUPPRESSION_LEVEL.keys())

    async def async_added_to_hass(self) -> None:
        """When entity is added to Home Assistant."""
        await super().async_added_to_hass()

        state = await self.async_get_last_state()
        if state is not None and state.state in self.options:
            self._attr_current_option = state.state

    async def async_select_option(self, option: str) -> None:
        """Select an option."""
        self._attr_current_option = option
        self.async_write_ha_state()
        self._device.set_noise_suppression_level(_NOISE_SUPPRESSION_LEVEL[option])


class WyomingSatelliteVadSensitivitySelect(VASatelliteEntity, VadSensitivitySelect):
    """VAD sensitivity selector for Wyoming satellites."""

    def __init__(self, hass: HomeAssistant, device: VASatelliteDevice) -> None:
        """Initialize a VAD sensitivity selector."""
        self.device = device

        VASatelliteEntity.__init__(self, device)
        VadSensitivitySelect.__init__(self, hass, device.satellite_id)

    async def async_select_option(self, option: str) -> None:
        """Select an option."""
        await super().async_select_option(option)
        self.device.set_vad_sensitivity(VadSensitivity(option))


class BaseSelectEntity(VASatelliteEntity, SelectEntity, restore_state.RestoreEntity):
    """Base class for Wyoming satellite select entities that restore state."""

    _attr_should_poll = False
    _attr_current_option = None
    _attr_default_option = None
    _attr_options = []
    # Selects whose options come from the device or Home Assistant keep the list they had last time
    # (so they are there before it has reported). Selects with a fixed list set this False, so a
    # change to the list in a new version isn't hidden by the old one.
    _restore_options = True

    async def async_added_to_hass(self) -> None:
        """When entity is added to Home Assistant."""
        await super().async_added_to_hass()

        state = await self.async_get_last_state()
        attributes = state.attributes if state else {}
        # Restore available options
        if self._restore_options and (stored_options := attributes.get("options")):
            self._attr_options = stored_options

        if state is not None and state.state in self.options:
            await self.async_select_option(state.state)
        elif (
            self._attr_default_option is not None
            and self._attr_default_option in self.options
        ):
            await self.async_select_option(self._attr_default_option)
        elif self.options:
            await self.async_select_option(self.options[0])

        # Register device listener for this select entity
        if hasattr(self, "_attr_device_listeners"):
            for key in self._attr_device_listeners:
                self._register_device_listener(key)

    @property
    def options(self) -> list[str]:
        """Return the list of available options."""
        options = []
        if hasattr(self, "_attr_options_fn"):
            options_fn = getattr(self, self._attr_options_fn, None)
            if callable(options_fn):
                options = options_fn()
        elif hasattr(self, "_attr_options"):
            options = self._attr_options
        elif (
            hasattr(self, "entity_description")
            and self.entity_description.options is not None
        ):
            options = self.entity_description.options

        # Ensure options are all str
        return [str(option) for option in options]

    async def async_select_option(
        self, option: str, send_to_device: bool = True
    ) -> None:
        """Select an option."""
        self._attr_current_option = option
        self.async_write_ha_state()
        if send_to_device:
            self._device.set_custom_setting(
                self.entity_description.key, self._option_value_convert(option)
            )

    def _option_value_convert(self, option: str) -> str:
        """Convert the option value to the format expected by the device."""
        return option

    async def _update_options_list(self, _data: dict[str, Any]) -> None:
        """Method to trigger state update."""
        self.async_write_ha_state()

    def _register_device_listener(self, key: str):
        async_dispatcher_connect(
            self.hass,
            f"{DOMAIN}_{self._device.device_id}_{key}",
            self._update_options_list,
        )


class BaseFeedbackSelectEntity(BaseSelectEntity):
    """Base class for select entities that receive feedback from device."""

    _listener_class = "settings_update"

    async def async_added_to_hass(self) -> None:
        """Call when entity about to be added to hass."""
        await super().async_added_to_hass()

        self.async_on_remove(
            async_dispatcher_connect(
                self.hass,
                f"{DOMAIN}_{self._device.device_id}_{self._listener_class}",
                self.setting_update,
            )
        )

    async def setting_update(self, data: dict[str, Any]) -> None:
        """Handle status update."""
        settings = data.get("settings")
        if settings and self.entity_description.key in settings:
            setting_value = settings[self.entity_description.key]
            if hasattr(self, "_option_setting_value_convert"):
                setting_value = self._option_setting_value_convert(setting_value)
            await self.async_select_option(setting_value, send_to_device=False)


class WyomingSatelliteMotionDetectionModeSelect(BaseFeedbackSelectEntity):
    """Entity to represent motion detection mode setting."""

    entity_description = SelectEntityDescription(
        key="motion_detection_mode",
        translation_key="motion_detection_mode",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:motion-sensor",
    )
    _attr_options = ["none", "motion", "face"]


class WyomingSatelliteWakeWordSelect(BaseFeedbackSelectEntity):
    """Entity to represent wake word setting."""

    entity_description = SelectEntityDescription(
        key="wake_word",
        translation_key="wake_word",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:account-voice",
    )
    _attr_options = ["hey_jarvis"]
    _attr_options_fn = "get_wake_word_options"
    _attr_device_listeners = ["info_update", "wakewords_update"]

    def get_wake_word_options(self) -> list[str]:
        """Return the list of available wake word options."""
        wake_options: list[str] = ["None"]
        if self._device.info and self._device.info.wake:
            for wake_program in self._device.info.wake:
                if wake_program.name == "available_wake_words":
                    wake_options.extend(
                        [
                            model.name.replace("_", " ").title()
                            for model in wake_program.models
                            if model.attribution.name
                            in [self._device.wakeword_engine, ""]
                        ]
                    )
        return wake_options

    def _option_value_convert(self, option: str) -> str:
        """Convert the option value to the format expected by the device."""
        return option.lower().replace(" ", "_")

    def _option_setting_value_convert(self, setting_value: str) -> str:
        """Convert the setting value to the format expected by the device."""
        return setting_value.lower().replace("_", " ").title()


class WyomingSatelliteWakeWord2Select(WyomingSatelliteWakeWordSelect):
    """Entity to represent the optional Wake word 2.

    It runs on the same engine as the first wake word. Hearing it starts the second assistant.
    """

    entity_description = SelectEntityDescription(
        key="wake_word_2",
        translation_key="wake_word_2",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:account-voice",
    )
    _attr_default_option = "None"


class WyomingSatelliteWakeWordSoundSelect(BaseFeedbackSelectEntity):
    """Entity to represent wake word sound setting."""

    entity_description = SelectEntityDescription(
        key="wake_word_sound",
        translation_key="wake_word_sound",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:bell-circle-outline",
    )
    _attr_options = ["None"]
    _attr_device_listeners = ["capabilities_update"]

    @property
    def options(self) -> list[str]:
        """Return the list of available wake word sound options."""
        options = ["None"]
        options.extend(self.get_wake_word_sound_options())
        return options

    def get_wake_word_sound_options(self) -> list[str]:
        """Return the list of available wake word sound options."""
        wake_sound_options: list[str] = []
        if self._device.capabilities and self._device.capabilities.get("wake_sounds"):
            wake_sound_options = [
                wake_sound.get("name", "Unknown")
                for wake_sound in self._device.capabilities["wake_sounds"]
            ]
        return wake_sound_options

    def _option_value_convert(self, option: str) -> str:
        """Convert the option value to the format expected by the device."""
        return option.lower().replace(" ", "_")

    def _option_setting_value_convert(self, setting_value: str) -> str:
        """Convert the setting value to the format expected by the device."""
        return setting_value.lower().replace("_", " ").title()


class WyomingSatelliteActivityTimeoutSelect(BaseFeedbackSelectEntity):
    """Entity for how long with nothing happening before the Activity sensor goes off."""

    entity_description = SelectEntityDescription(
        key="activity_timeout",
        translation_key="activity_timeout",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:timer-outline",
    )
    _attr_default_option = "60"
    _restore_options = False
    # Seconds; 0 means never go off.
    _attr_options = ["0", "15", "30", "60", "120", "300", "600", "1200", "1800", "2700", "3600"]

    def _option_value_convert(self, option: str) -> int:
        """Convert the option to the number of seconds the device expects."""
        return int(option)

    def _option_setting_value_convert(self, setting_value: Any) -> str:
        """Convert the number of seconds the device reports to an option."""
        return str(setting_value)


class WyomingSatelliteScreenSaverTypeSelect(BaseFeedbackSelectEntity):
    """Entity for what the screen saver shows."""

    entity_description = SelectEntityDescription(
        key="screen_saver_type",
        translation_key="screen_saver_type",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:monitor-star",
    )
    _attr_default_option = "black"
    _restore_options = False
    # The app ignores a value it doesn't know, so more can be added here as the app gains them.
    _attr_options = ["black", "clock", "media_source", "media_source_clock"]


class WyomingSatelliteScreenSaverIntervalSelect(BaseFeedbackSelectEntity):
    """Entity for how long each photo of a photo screen saver shows."""

    entity_description = SelectEntityDescription(
        key="screen_saver_interval",
        translation_key="screen_saver_interval",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:image-multiple",
    )
    _attr_default_option = "30"
    _restore_options = False
    # Seconds.
    _attr_options = ["10", "15", "30", "60", "120", "300"]

    def _option_value_convert(self, option: str) -> int:
        """Convert the option to the number of seconds the device expects."""
        return int(option)

    def _option_setting_value_convert(self, setting_value: Any) -> str:
        """Convert the number of seconds the device reports to an option."""
        return str(setting_value)


class WyomingSatelliteScreenSaverMediaSelect(
    VASatelliteEntity, SelectEntity, restore_state.RestoreEntity
):
    """Entity for the media source folder the Media Source screen savers show pictures from.

    The options are the media sources and folders that hold pictures, down to five levels (every
    media source except cameras, radio and speech). They are looked for in the background, filling
    the select up one media source at a time, when the entity is added, once Home Assistant has
    started and every few hours. The device is sent signed addresses of some of the pictures in the
    chosen folder, refreshed every hour, so it needs no access to the media source itself.
    """

    entity_description = SelectEntityDescription(
        key="screen_saver_media",
        translation_key="screen_saver_media",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:folder-image",
    )
    _attr_should_poll = False
    _SETTING = "screen_saver_images"
    _FOLDERS_EVERY = timedelta(hours=6)
    _IMAGES_EVERY = timedelta(hours=1)

    def __init__(self, device: VASatelliteDevice) -> None:
        """Initialize."""
        super().__init__(device)
        self._folders: dict[str, str] = {}
        # What was chosen (a title from the folders), kept even if the folders haven't been
        # listed yet or the source is not there for now.
        self._selected: str | None = None
        # Whether the media sources have been looked through at least once.
        self._listed = False
        self._busy = asyncio.Lock()

    @property
    def options(self) -> list[str]:
        """The folders found, with the chosen one even if it hasn't been found (yet)."""
        options = list(self._folders)
        if self._selected and self._selected not in options:
            options.append(self._selected)
        return options

    @property
    def current_option(self) -> str | None:
        """The chosen folder."""
        return self._selected

    async def async_added_to_hass(self) -> None:
        """When entity is added to Home Assistant."""
        await super().async_added_to_hass()

        state = await self.async_get_last_state()
        if state is not None and state.state not in (STATE_UNKNOWN, STATE_UNAVAILABLE):
            self._selected = state.state

        # Not chosen: the device has no pictures. (When something is chosen the device keeps the
        # pictures it has until new ones are ready.)
        if not self._selected:
            self._device.set_custom_setting(self._SETTING, [], send_to_device=False)

        # Listed in the background, filling the select up one media source at a time.
        self._run(self._async_refresh(list_folders=True))
        self.async_on_remove(async_at_started(self.hass, self._async_started))
        self.async_on_remove(
            async_track_time_interval(
                self.hass, self._async_folders_timer, self._FOLDERS_EVERY
            )
        )
        self.async_on_remove(
            async_track_time_interval(
                self.hass, self._async_images_timer, self._IMAGES_EVERY
            )
        )

    async def _async_started(self, _hass: HomeAssistant) -> None:
        """Home Assistant has started (so all the media sources have): look through them again."""
        self._run(self._async_refresh(list_folders=True))

    async def _async_folders_timer(self, _now: Any) -> None:
        self._run(self._async_refresh(list_folders=True))

    async def _async_images_timer(self, _now: Any) -> None:
        self._run(self._async_refresh(list_folders=False))

    def _run(self, coro: Any) -> None:
        """Run something in the background so a slow media source never holds anything up."""
        self.hass.async_create_background_task(coro, "vaca screen saver media")

    async def async_select_option(self, option: str) -> None:
        """Select a folder."""
        self._selected = option
        self.async_write_ha_state()
        self._run(self._async_refresh(list_folders=False))

    def _folders_found(self, found: dict[str, str]) -> None:
        """Some more folders have been found: offer them."""
        self._folders = found
        self.async_write_ha_state()

    async def _async_refresh(self, list_folders: bool) -> None:
        """Look for the folders (if asked) and send the device pictures from the chosen one."""
        async with self._busy:
            if list_folders:
                found = await async_list_folders(self.hass, self._folders_found)
                if found:
                    self._folders = found
                self._listed = True
                self.async_write_ha_state()

            if not self._selected:
                self._device.set_custom_setting(self._SETTING, [])
                return
            media_id = self._folders.get(self._selected)
            if media_id is None:
                # Not found (the sources may not have started yet): leave the device with the
                # pictures it has. Once they have been looked through and it is still not there,
                # the folder is gone.
                if self._listed and self._folders:
                    _LOGGER.warning(
                        "The screen saver folder %s is not in the media sources any more",
                        self._selected,
                    )
                    self._device.set_custom_setting(self._SETTING, [])
                return
            urls = await async_get_image_urls(self.hass, media_id)
            if not urls:
                _LOGGER.warning(
                    "No pictures found in %s for the screen saver", self._selected
                )
            self._device.set_custom_setting(self._SETTING, urls)


class WyomingSatelliteScreenTimeoutSelect(BaseFeedbackSelectEntity):
    """Entity to represent screen timeout setting."""

    entity_description = SelectEntityDescription(
        key="screen_timeout",
        translation_key="screen_timeout",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:timer-sand",
    )
    _attr_default_option = "60"
    _attr_options = ["15", "30", "60", "120", "300", "600", "1800"]

    def _option_value_convert(self, option: str) -> str:
        """Convert the option value to the format expected by the device."""
        return int(option)


class WyomingSatelliteWakeWordSound2Select(WyomingSatelliteWakeWordSoundSelect):
    """Entity to represent the wake word sound for the second wake word."""

    entity_description = SelectEntityDescription(
        key="wake_word_sound_2",
        translation_key="wake_word_sound_2",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:bell-circle-outline",
    )


class WyomingSatelliteAlarmSoundSelect(BaseFeedbackSelectEntity):
    """Entity to represent alarm sound setting."""

    entity_description = SelectEntityDescription(
        key="alarm_sound",
        translation_key="alarm_sound",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:alarm",
    )
    _attr_options = ["Default"]
    _attr_options_fn = "get_alarm_sound_options"
    _attr_device_listeners = ["capabilities_update"]

    @property
    def options(self) -> list[str]:
        """Return the list of available alarm sound options."""
        options = []
        options.extend(self.get_alarm_sound_options())
        return options

    def get_alarm_sound_options(self) -> list[str]:
        """Return the list of available alarm sound options."""
        alarm_sound_options: list[str] = []
        if self._device.capabilities and self._device.capabilities.get("alarms"):
            alarm_sound_options = [
                alarm_sound.get("name", "Unknown")
                for alarm_sound in self._device.capabilities["alarms"]
            ]
        return alarm_sound_options

    def _option_value_convert(self, option: str) -> str:
        """Convert the option value to the format expected by the device."""
        return option.lower().replace(" ", "_")


class WyomingSatelliteWakeWordEngineSelect(BaseFeedbackSelectEntity):
    """Entity to represent wake word engine setting."""

    entity_description = SelectEntityDescription(
        key="wake_word_engine",
        translation_key="wake_word_engine",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:microphone-settings",
    )
    _attr_options = ["openwakeword", "openwakeword_rt", "microwakeword"]

    async def async_select_option(
        self, option: str, send_to_device: bool = True
    ) -> None:
        """Select an option."""
        self._device.wakeword_engine = option
        async_dispatcher_send(
            self.hass,
            f"{DOMAIN}_{self._device.device_id}_wakewords_update",
            {"engine": option},
        )
        await super().async_select_option(option, send_to_device=send_to_device)


class WyomingSatelliteMusicAssistantServerSelect(BaseFeedbackSelectEntity):
    """Entity to select the Music Assistant (Sendspin) server.

    Auto accepts any server. Choosing one makes the device accept only the server with that id,
    which holds whatever address it connects from (LAN, VPN, container). The choices are the
    servers the device has seen connect, reported in its capabilities, so a server appears here
    after it has connected once.

    The setting sent to the device is "id:<server id>". An older choice was a Music Assistant
    config entry, sent as its url: the device switches that to the server's id once it has
    accepted the server, and sends the id back, which this entity then shows by name.
    """

    entity_description = SelectEntityDescription(
        key="sendspin_preferred_server",
        translation_key="sendspin_preferred_server",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:music-box-multiple",
    )
    _attr_options = ["Auto"]
    _attr_device_listeners = ["capabilities_update"]

    # The server chosen, by id, and the name it was last shown under (kept for when the device
    # hasn't reported it, e.g. just after a restart).
    _selected_id: str | None = None
    _selected_label: str | None = None

    async def async_added_to_hass(self) -> None:
        """Restore the chosen server's id before the base class restores the option."""
        state = await self.async_get_last_state()
        if state is not None and (server_id := state.attributes.get("server_id")):
            self._selected_id = server_id
            self._selected_label = state.state
        await super().async_added_to_hass()

    def _reported_servers(self) -> dict[str, str]:
        """Return the servers the device has seen as id -> display name."""
        servers = (self._device.capabilities or {}).get("sendspin_servers") or []
        names = [str(s.get("name") or s.get("id")) for s in servers if s.get("id")]
        result: dict[str, str] = {}
        for server in servers:
            if not (server_id := server.get("id")):
                continue
            name = str(server.get("name") or server_id)
            # Two servers can share a name: tell them apart by the start of their id.
            result[server_id] = f"{name} ({server_id[:6]})" if names.count(name) > 1 else name
        return result

    def _legacy_servers(self) -> dict[str, str]:
        """Return Music Assistant config entries as title -> url (the older way to choose)."""
        return {
            entry.title: entry.data.get(CONF_URL, "")
            for entry in self.hass.config_entries.async_entries("music_assistant")
        }

    def _label_for(self, server_id: str) -> str:
        """Name to show for a server id."""
        return (
            self._reported_servers().get(server_id)
            or self._selected_label
            or f"Unknown server ({server_id[:6]})"
        )

    @property
    def options(self) -> list[str]:
        """Return Auto and the servers the device has seen."""
        options = ["Auto", *self._reported_servers().values()]
        if self._selected_id and (label := self._label_for(self._selected_id)) not in options:
            options.append(label)
        elif self._attr_current_option and self._attr_current_option not in options:
            # An older choice still showing, until the device pins it to an id.
            options.append(self._attr_current_option)
        return options

    @property
    def current_option(self) -> str | None:
        """Return the chosen server, shown by its current name."""
        if self._selected_id:
            return self._label_for(self._selected_id)
        return self._attr_current_option

    @property
    def extra_state_attributes(self) -> dict[str, Any] | None:
        """Keep the chosen server's id, so it survives a restart before the device reports."""
        return {"server_id": self._selected_id} if self._selected_id else None

    async def async_select_option(self, option: str, send_to_device: bool = True) -> None:
        """Select a server."""
        ids = {label: sid for sid, label in self._reported_servers().items()}
        if option in ids:
            self._selected_id = ids[option]
            self._selected_label = option
        elif option == self._selected_label and self._selected_id:
            pass  # the server restored from before, not reported yet
        else:
            self._selected_id = None
            self._selected_label = None
        await super().async_select_option(option, send_to_device)

    def _option_value_convert(self, option: str) -> str:
        """Convert the selected option to the setting the device is sent."""
        if self._selected_id and option == self._label_for(self._selected_id):
            return f"id:{self._selected_id}"
        return self._legacy_servers().get(option, "")

    def _option_setting_value_convert(self, setting_value: str) -> str:
        """Convert the device's setting to the option to show."""
        setting_value = str(setting_value or "").strip()
        if setting_value.startswith("id:"):
            server_id = setting_value.removeprefix("id:").strip() or None
            if server_id != self._selected_id:
                self._selected_label = None  # the old name belongs to another server
            self._selected_id = server_id
            if self._selected_id:
                self._selected_label = self._reported_servers().get(
                    self._selected_id, self._selected_label
                )
                return self._label_for(self._selected_id)
        if setting_value:
            # An older url setting: show the matching Music Assistant entry.
            for title, url in self._legacy_servers().items():
                if url == setting_value:
                    return title
        self._selected_id = None
        self._selected_label = None
        return "Auto"


class _WyomingSatelliteAudioDeviceSelect(BaseFeedbackSelectEntity):
    """Base for audio device selects populated from hardware capabilities."""

    _attr_options = []
    _attr_device_listeners = ["capabilities_update"]
    _capabilities_key = ""
    _known_devices: dict[str, Any] = {}

    def _get_known_devices(self) -> dict[int, Any]:
        """Return available audio devices as id -> name."""
        audio = (self._device.capabilities or {}).get("audio") or {}
        devices: dict[int, Any] = {}
        for item in audio.get(self._capabilities_key) or []:
            if isinstance(item, dict):
                device_id = item.get("id", 0)
                device_type = item.get("type", "0")
                if device_type == 15:
                    # Build in mic - diff name structure
                    name = f"Built-in Mic ({item.get('address')})"
                else:
                    name = f"{item.get('product_name')} ({item.get('type_name')})"

                if name and device_id not in devices:
                    devices[device_id] = name
        return devices

    @property
    def options(self) -> list[str]:
        """Return the audio devices reported by the satellite."""
        return list(self._get_known_devices().values())

    def _option_value_convert(self, option: str) -> Any:
        """Get the id of the audio device corresponding to the selected name."""
        return {v: k for k, v in self._get_known_devices().items()}.get(option, option)

    def _option_setting_value_convert(self, setting_value: int) -> str:
        """Convert the setting value to the corresponding option value."""
        return self._get_known_devices().get(setting_value, setting_value)


class WyomingSatelliteAudioInputSelect(_WyomingSatelliteAudioDeviceSelect):
    """Entity to select the audio input."""

    entity_description = SelectEntityDescription(
        key="audio_input",
        translation_key="audio_input",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:microphone",
    )
    _capabilities_key = "inputs"


class WyomingSatelliteAudioOutputSelect(_WyomingSatelliteAudioDeviceSelect):
    """Entity to select the audio output."""

    entity_description = SelectEntityDescription(
        key="audio_output",
        translation_key="audio_output",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:speaker",
    )
    _capabilities_key = "outputs"


class WyomingSatelliteScreenOrientationModeSelect(BaseFeedbackSelectEntity):
    """Entity to represent screen orientation mode setting."""

    entity_description = SelectEntityDescription(
        key="screen_orientation_mode",
        translation_key="screen_orientation_mode",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:screen-rotation",
    )
    _attr_options = [
        "auto",
        "portrait",
        "landscape",
        "reverse_portrait",
        "reverse_landscape",
    ]


class WyomingSatelliteCameraOrientationOffsetSelect(BaseFeedbackSelectEntity):
    """Entity to represent video stream orientation setting."""

    entity_description = SelectEntityDescription(
        key="camera_rotation_offset",
        translation_key="camera_rotation_offset",
        entity_category=EntityCategory.CONFIG,
        icon="mdi:screen-rotation",
    )
    _attr_options = [0, 90, 180, 270]
