"""Media player entity for VA Wyoming."""

from __future__ import annotations

import asyncio
import logging
from datetime import timedelta
from typing import TYPE_CHECKING, Any

from homeassistant.components import media_source
from homeassistant.components.media_player import (
    BrowseMedia,
    MediaPlayerDeviceClass,
    MediaPlayerEnqueue,
    MediaPlayerEntity,
    MediaPlayerEntityDescription,
    MediaPlayerEntityFeature,
    MediaPlayerState,
    async_process_play_media_url,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import STATE_UNAVAILABLE, STATE_UNKNOWN, EntityCategory
from homeassistant.core import HomeAssistant
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback
from homeassistant.helpers.event import async_track_time_interval
from homeassistant.helpers.restore_state import RestoreEntity
from homeassistant.helpers.start import async_at_started

from .const import DOMAIN
from .custom import CustomActions
from .devices import VASatelliteDevice
from .entity import VASatelliteEntity
from .screensaver_media import (
    async_browse_folders,
    async_folder_title,
    async_get_image_urls,
)

if TYPE_CHECKING:
    from homeassistant.components.wyoming import DomainDataItem

_LOGGER = logging.getLogger(__name__)


async def async_setup_entry(
    hass: HomeAssistant,
    config_entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up media_player entities."""
    item: DomainDataItem = hass.data[DOMAIN][config_entry.entry_id]
    device: VASatelliteDevice = item.device  # type: ignore[assignment]

    # Setup is only forwarded for satellites
    assert item.device is not None

    async_add_entities([WyomingMediaPlayer(device), WyomingScreenSaverMediaPlayer(device)])

    # The "Screen saver folder" select that this player replaced.
    registry = er.async_get(hass)
    if old := registry.async_get_entity_id(
        "select", DOMAIN, f"{device.satellite_id}-screen_saver_media"
    ):
        registry.async_remove(old)


class WyomingMediaPlayer(VASatelliteEntity, MediaPlayerEntity, RestoreEntity):
    """Represents a hassmic media player."""

    _listener_class = "status_update"

    entity_description = MediaPlayerEntityDescription(
        key="media_player",
        translation_key="media_player",
        device_class=MediaPlayerDeviceClass.SPEAKER,
        name="Media player",
    )

    _attr_state = MediaPlayerState.IDLE
    _attr_volume_level = 0.9
    _attr_supported_features = (
        MediaPlayerEntityFeature(0)
        | MediaPlayerEntityFeature.MEDIA_ANNOUNCE
        | MediaPlayerEntityFeature.PAUSE
        | MediaPlayerEntityFeature.PLAY
        | MediaPlayerEntityFeature.PLAY_MEDIA
        | MediaPlayerEntityFeature.STOP
        | MediaPlayerEntityFeature.VOLUME_SET
        | MediaPlayerEntityFeature.BROWSE_MEDIA
        | MediaPlayerEntityFeature.SEARCH_MEDIA
        # | MediaPlayerEntityFeature.MEDIA_ENQUEUE
        # | MediaPlayerEntityFeature.NEXT_TRACK
    )

    async def async_added_to_hass(self) -> None:
        """Call when entity about to be added to hass."""
        await super().async_added_to_hass()

        if last_state := await self.async_get_last_state():
            if "volume_level" in last_state.attributes:
                self._attr_volume_level = last_state.attributes["volume_level"]

        self.async_on_remove(
            async_dispatcher_connect(
                self.hass,
                f"{DOMAIN}_{self._device.device_id}_{self._listener_class}",
                self.status_update,
            )
        )

    async def status_update(self, status: dict[str, Any]) -> None:
        """Handle status updates from the device."""
        if state := status.get("media_player"):
            _LOGGER.info("Received status update: %s", state)
            self._attr_state = (
                MediaPlayerState.IDLE
                if not state.get("playing", False)
                else MediaPlayerState.PLAYING
            )
            self.async_write_ha_state()

    async def async_play_media(
        self,
        media_type: str,
        media_id: str,
        enqueue: MediaPlayerEnqueue | None = None,
        announce: bool | None = None,
        **kwargs: Any,
    ):
        """Play a piece of media."""
        _LOGGER.info(
            "Playing media: type=%s, id=%s, enq=%s, announce=%s, args=%s",
            media_type,
            media_id,
            enqueue,
            announce,
            kwargs,
        )

        # resolve a media_source_id into a URL
        # https://developers.home-assistant.io/docs/core/entity/media-player/#play-media

        if media_source.is_media_source_id(media_id):
            play_item = await media_source.async_resolve_media(
                self.hass, media_id, self.entity_id
            )
            media_id = async_process_play_media_url(self.hass, play_item.url)

        _LOGGER.info("Playing media: '%s', announce=%s", media_id, bool(announce))
        self._device.send_custom_action(
            command=CustomActions.MEDIA_PLAY_MEDIA,
            payload={
                "url": media_id,
                "volume": (self._attr_volume_level or 0) * 100,
                "announce": bool(announce),
            },
        )

        # Announcements play on a separate device player over any current media,
        # so leave the media state and metadata unchanged
        if announce:
            return

        self._attr_state = MediaPlayerState.PLAYING

        # Handle metadata if available
        meta_data = {}
        if "extra" in kwargs:
            extra = kwargs["extra"]
            meta_data = extra.get("metadata", {})

        await self.async_process_metadata(metadata=meta_data)

        self.async_write_ha_state()

    async def async_media_play(self):
        """Send a play command."""
        _LOGGER.info("Playing")
        self._device.send_custom_action(
            command=CustomActions.MEDIA_PLAY,
            payload={"volume": (self._attr_volume_level or 0) * 100},
        )
        self._attr_state = MediaPlayerState.PLAYING
        self.async_write_ha_state()

    async def async_media_pause(self):
        """Send a pause command."""
        _LOGGER.info("Pausing playback")
        self._device.send_custom_action(
            command=CustomActions.MEDIA_PAUSE,
        )
        self._attr_state = MediaPlayerState.PAUSED
        self.async_write_ha_state()

    async def async_media_stop(self):
        """Send a stop command."""
        _LOGGER.info("Stopping playback")
        self._device.send_custom_action(
            command=CustomActions.MEDIA_STOP,
        )
        self._attr_state = MediaPlayerState.IDLE
        await self.async_process_metadata({})
        self.async_write_ha_state()

    async def async_set_volume_level(self, volume: float) -> None:
        """Set the volume level."""
        _LOGGER.info("Setting playback volume to %f", volume)
        self._device.send_custom_action(
            command=CustomActions.MEDIA_SET_VOLUME,
            payload={"volume": int(volume * 100)},
        )
        self._attr_volume_level = volume
        self.async_write_ha_state()

    async def async_volume_up(self):
        """Increase the volume level."""
        return await self.async_set_volume_level((self._attr_volume_level or 0) + 0.1)

    async def async_volume_down(self):
        """Decrease the volume level."""
        return await self.async_set_volume_level((self._attr_volume_level or 0) - 0.1)

    # https://developers.home-assistant.io/docs/core/entity/media-player/#browse-media
    async def async_browse_media(
        self, media_content_type: str | None = None, media_content_id: str | None = None
    ) -> BrowseMedia:
        """Implement the websocket media browsing helper."""
        return await media_source.async_browse_media(
            self.hass,
            media_content_id,
            content_filter=lambda item: item.media_content_type.startswith("audio/"),
        )

    async def async_search_media(
        self,
        query: str,
        media_content_type: str | None = None,
        media_content_id: str | None = None,
    ) -> list[BrowseMedia]:
        """Implement the websocket media search helper."""
        return []

    async def async_process_metadata(self, metadata: dict[str, Any]) -> None:
        """Process metadata from the media player."""
        self._attr_media_title = metadata.get("title")
        self._attr_media_artist = metadata.get("artist")
        self._attr_media_album_name = metadata.get("albumName")
        self._attr_media_image_url = metadata.get("imageUrl")
        self.async_write_ha_state()


class WyomingScreenSaverMediaPlayer(VASatelliteEntity, MediaPlayerEntity, RestoreEntity):
    """Chooses the media source folder the Media Source screen savers show pictures from.

    It plays nothing. Its device class is projector, it can only browse media and "play" media:
    browse the media sources (cameras, radio and speech are hidden) in the media browser, and play
    a folder to make it the screen saver folder. The device is sent signed addresses of some of the
    pictures in that folder, refreshed every hour, so it needs no access to the media source.
    The chosen folder is the state of the entity, and its media content id and media title.
    """

    entity_description = MediaPlayerEntityDescription(
        key="screen_saver_media",
        translation_key="screen_saver_media",
        device_class=MediaPlayerDeviceClass.PROJECTOR,
        entity_category=EntityCategory.CONFIG,
        icon="mdi:folder-image",
    )
    _attr_state = MediaPlayerState.IDLE
    _attr_supported_features = (
        MediaPlayerEntityFeature.PLAY_MEDIA | MediaPlayerEntityFeature.BROWSE_MEDIA
    )
    _SETTING = "screen_saver_images"
    _IMAGES_EVERY = timedelta(hours=1)

    @property
    def state(self) -> str | None:  # type: ignore[override]
        """The chosen folder (the player never plays, so a playing state would say nothing).

        Home Assistant stores any text as a state; this player only browses and chooses, so the
        browse/choose controls don't depend on it. Idle while nothing is chosen.
        """
        if self._attr_media_title:
            return str(self._attr_media_title)[:255]
        return MediaPlayerState.IDLE

    def __init__(self, device: VASatelliteDevice) -> None:
        """Initialize."""
        super().__init__(device)
        self._busy = asyncio.Lock()

    async def async_added_to_hass(self) -> None:
        """When entity is added to Home Assistant."""
        await super().async_added_to_hass()

        state = await self.async_get_last_state()
        if state is not None and state.state not in (STATE_UNKNOWN, STATE_UNAVAILABLE):
            self._attr_media_content_id = state.attributes.get("media_content_id")
            self._attr_media_title = state.attributes.get("media_title")

        # Nothing chosen: the device has no pictures. (When something is chosen the device keeps
        # the pictures it has until new ones are ready.)
        if not self._attr_media_content_id:
            self._device.set_custom_setting(self._SETTING, [], send_to_device=False)

        self.async_on_remove(async_at_started(self.hass, self._async_started))
        self.async_on_remove(
            async_track_time_interval(self.hass, self._async_timer, self._IMAGES_EVERY)
        )

    async def _async_started(self, _hass: HomeAssistant) -> None:
        """Home Assistant has started (so the media sources have): send the pictures."""
        self._run()

    async def _async_timer(self, _now: Any) -> None:
        self._run()

    def _run(self) -> None:
        """Send the pictures in the background so a slow media source never holds anything up."""
        self.hass.async_create_background_task(
            self._async_send_images(), "vaca screen saver media"
        )

    async def async_browse_media(
        self, media_content_type: str | None = None, media_content_id: str | None = None
    ) -> BrowseMedia:
        """Browse the media sources, to choose the folder."""
        return await async_browse_folders(self.hass, media_content_id)

    async def async_play_media(
        self, media_type: str, media_id: str, **kwargs: Any
    ) -> None:
        """Choose the folder (media_id is its media source id)."""
        self._attr_media_content_id = media_id
        self._attr_media_title = await async_folder_title(self.hass, media_id) or media_id
        self.async_write_ha_state()
        self._run()

    async def _async_send_images(self) -> None:
        """Send the device pictures from the chosen folder."""
        async with self._busy:
            if not (media_id := self._attr_media_content_id):
                self._device.set_custom_setting(self._SETTING, [])
                return
            urls = await async_get_image_urls(self.hass, media_id)
            if not urls:
                _LOGGER.warning(
                    "No pictures found in %s for the screen saver", self._attr_media_title
                )
            self._device.set_custom_setting(self._SETTING, urls)
