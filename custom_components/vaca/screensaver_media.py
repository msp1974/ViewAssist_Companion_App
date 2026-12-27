"""Pictures for the Media Source screen savers.

Any Home Assistant media source that has pictures can be used (for example a photo library
integration or the local media). The folders of all media sources are listed for a select entity, and the
pictures in the chosen folder are turned into signed addresses that the device downloads from Home
Assistant, so the device needs no key or other access of its own to the source.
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

# The most folders offered, and how deep (the root's children are depth 1; a photo library's
# albums are typically 4 down).
MAX_FOLDERS = 150
MAX_DEPTH = 4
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


async def _browse(hass: HomeAssistant, media_content_id: str | None) -> BrowseMedia | None:
    """Browse a media source folder, or return None if it can't be browsed."""
    try:
        async with asyncio.timeout(_BROWSE_TIMEOUT):
            return await media_source.async_browse_media(hass, media_content_id)
    except (HomeAssistantError, TimeoutError, ValueError, KeyError, AttributeError) as err:
        _LOGGER.debug("Could not browse %s: %s", media_content_id, err)
        return None


async def async_list_folders(hass: HomeAssistant) -> dict[str, str]:
    """List the folders of every media source that can be browsed.

    Returns a title (a path such as "Photos / Home / albums / Holiday") for each folder's
    media content id, in the order found. A folder with nothing in it is left out. Titles are made
    unique.
    """
    folders: dict[str, str] = {}
    used: set[str] = set()

    async def walk(media_content_id: str | None, path: list[str], depth: int) -> None:
        if len(folders) >= MAX_FOLDERS:
            return
        item = await _browse(hass, media_content_id)
        if item is None or not item.children:
            return
        children = item.children
        if media_content_id is not None:
            title = " / ".join(path)
            unique = title
            number = 2
            while unique in used:
                unique = f"{title} ({number})"
                number += 1
            used.add(unique)
            folders[unique] = media_content_id
        if depth >= MAX_DEPTH:
            return
        for child in children:
            if child.can_expand and child.media_content_id:
                await walk(child.media_content_id, [*path, str(child.title)], depth + 1)

    await walk(None, [], 0)
    return folders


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
        return async_process_play_media_url(hass, play.url)
    except Exception as err:  # noqa: BLE001 - one bad picture must not stop the rest
        _LOGGER.debug("Could not get %s: %s", media_content_id, err)
        return None


def describe(value: Any) -> str:
    """A short description of a setting for the logs (the signed addresses are long)."""
    return f"{len(value)} pictures" if isinstance(value, list) else str(value)
