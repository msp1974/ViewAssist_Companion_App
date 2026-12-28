"""Pictures for the Media Source screen savers.

A media player entity (device class projector) lets the user browse the media sources (except
cameras, radio and speech) and choose a folder, and the pictures in the chosen folder are turned into signed
addresses that the device downloads from Home Assistant, so the device needs no key or other access
of its own to the source.
"""

from __future__ import annotations

import asyncio
import logging
import random
from typing import Any

from homeassistant.components import media_source
from homeassistant.components.media_player import BrowseMedia
from homeassistant.components.media_player.browse_media import (
    async_process_play_media_url,
)
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError

_LOGGER = logging.getLogger(__name__)

# Media sources that are never offered: streams of cameras, radio and speech, which have no
# pictures to show.
EXCLUDED_SOURCES = ("camera", "radio_browser", "tts")
# How many pictures are sent to the device, out of how many are looked at to choose them.
MAX_IMAGES = 40
MAX_CANDIDATES = 300
# Folders inside the chosen one that are searched for pictures (an "albums" folder holds albums).
MAX_IMAGE_DEPTH = 3
# What the device can show.
IMAGE_TYPES = ("image/jpeg", "image/png", "image/webp")
_BROWSE_TIMEOUT = 20


def _is_image(item: BrowseMedia) -> bool:
    """Whether a browse item is a picture the device can show."""
    return (
        not item.can_expand
        and (item.media_content_type or "").lower() in IMAGE_TYPES
    )


def _source_domain(media_content_id: str | None) -> str:
    """The media source a media content id belongs to (media-source://<domain>/...)."""
    rest = (media_content_id or "").removeprefix("media-source://")
    return rest.split("/", 1)[0]


async def _browse(hass: HomeAssistant, media_content_id: str | None) -> BrowseMedia | None:
    """Browse a media source folder, or return None if it can't be browsed."""
    try:
        async with asyncio.timeout(_BROWSE_TIMEOUT):
            return await media_source.async_browse_media(hass, media_content_id)
    except (HomeAssistantError, TimeoutError, ValueError, KeyError, AttributeError) as err:
        _LOGGER.debug("Could not browse %s: %s", media_content_id, err)
        return None


async def async_browse_folders(hass: HomeAssistant, media_content_id: str | None) -> BrowseMedia:
    """Browse the media sources for the screen saver folder picker.

    The same as the media browser of any media player, except that the sources in
    EXCLUDED_SOURCES (cameras, radio, speech) are hidden, only pictures the device can show are
    listed, and every folder can be "played" (chosen as the screen saver folder).
    """
    item = await media_source.async_browse_media(
        hass,
        media_content_id,
        content_filter=lambda child: (child.media_content_type or "").lower() in IMAGE_TYPES,
    )
    if media_content_id is None and item.children:
        item.children = [
            child
            for child in item.children
            if _source_domain(child.media_content_id) not in EXCLUDED_SOURCES
        ]
    if media_content_id is not None:
        item.can_play = item.can_expand
    for child in item.children or []:
        if child.can_expand:
            child.can_play = True
    return item


async def async_folder_title(hass: HomeAssistant, media_content_id: str) -> str | None:
    """The title of a media source folder, or None if it can't be found."""
    item = await _browse(hass, media_content_id)
    return str(item.title) if item is not None else None


async def async_get_image_urls(hass: HomeAssistant, media_content_id: str) -> list[str]:
    """Return signed addresses of some pictures in a media source folder.

    The folder's own pictures, and those in the folders inside it, are looked at (up to
    MAX_CANDIDATES) and MAX_IMAGES are picked at random. The addresses are valid for a day.
    """
    candidates: list[BrowseMedia] = []

    async def collect(folder_id: str, depth: int) -> None:
        if len(candidates) >= MAX_CANDIDATES:
            return
        item = await _browse(hass, folder_id)
        if item is None or not item.children:
            return
        subfolders = []
        for child in item.children:
            if child.can_expand:
                subfolders.append(child)
            elif _is_image(child):
                candidates.append(child)
        if depth < MAX_IMAGE_DEPTH:
            for child in subfolders:
                await collect(child.media_content_id, depth + 1)

    await collect(media_content_id, 1)
    if not candidates:
        return []

    urls: list[str] = []
    for child in random.sample(candidates, min(MAX_IMAGES, len(candidates))):
        url = await _async_signed_url(hass, child.media_content_id)
        if url:
            urls.append(url)
    return urls


async def _async_signed_url(hass: HomeAssistant, media_content_id: str) -> str | None:
    """Resolve a media source item to an address the device can download."""
    try:
        # None is passed (rather than leaving it out) as it is required on newer versions.
        play = await media_source.async_resolve_media(hass, media_content_id, None)
        url = play.url
        # An image entity resolves to a never-ending stream of its pictures; the device wants one.
        url = url.replace("/api/image_proxy_stream/", "/api/image_proxy/", 1)
        return async_process_play_media_url(hass, url)
    except Exception as err:  # noqa: BLE001 - one bad picture must not stop the rest
        _LOGGER.debug("Could not get %s: %s", media_content_id, err)
        return None


def describe(value: Any) -> str:
    """A short description of a setting for the logs (the signed addresses are long)."""
    return f"{len(value)} pictures" if isinstance(value, list) else str(value)
