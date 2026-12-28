"""Pictures for the Media Source screen savers.

The media sources and folders that hold pictures (every media source except cameras, radio and
speech) are listed for a select entity, and the pictures in the chosen folder are turned into signed
addresses that the device downloads from Home Assistant, so the device needs no key or other access
of its own to the source.
"""

from __future__ import annotations

import asyncio
import logging
import random
from collections.abc import Callable
from typing import Any

from homeassistant.components import media_source
from homeassistant.components.media_player import BrowseMedia
from homeassistant.components.media_player.browse_media import (
    async_process_play_media_url,
)
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError

_LOGGER = logging.getLogger(__name__)

# Media sources that are never looked in: streams of cameras, radio and speech, which have no
# pictures to show (and can be slow or endless to browse).
EXCLUDED_SOURCES = ("camera", "radio_browser", "tts")
# The most folders offered.
MAX_FOLDERS = 200
# How many folder levels are looked in under each media source for pictures.
MAX_BROWSE_DEPTH = 5
# The most folders opened when listing in total, so a huge library can't keep it busy for ever.
MAX_VISITS = 400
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


async def async_list_folders(
    hass: HomeAssistant,
    on_source: Callable[[dict[str, str]], None] | None = None,
) -> dict[str, str]:
    """List the folders of the media sources that have pictures in them.

    Every media source is looked in except EXCLUDED_SOURCES, down MAX_BROWSE_DEPTH levels. A
    source or folder is only listed if it holds a picture the device can show, directly or in a
    folder inside it. Returns a title (a path such as "Immich / Home / albums / Holiday") for each
    folder's media content id, in the order found, with unique titles. The sources are looked at one
    after another, yielding between folders so Home Assistant is never held up, and [on_source] is
    called with everything found so far after each one, so a select can fill up as it goes.
    """
    root = await _browse(hass, None)
    if root is None or not root.children:
        return {}

    folders: dict[str, str] = {}
    used: set[str] = set()
    visited = 0

    async def walk(media_content_id: str, path: list[str], depth: int, found: dict[str, str]) -> bool:
        """Walk a folder; return whether it has pictures."""
        nonlocal visited
        if visited >= MAX_VISITS:
            return False
        visited += 1
        # Let anything else waiting get on with it between folders.
        await asyncio.sleep(0)
        item = await _browse(hass, media_content_id)
        if item is None or not item.children:
            return False

        # Keep the order of the folders (the folder before the ones inside it), and drop it again
        # if nothing in it turns out to be a picture.
        title = " / ".join(path)
        unique = title
        number = 2
        while unique in used:
            unique = f"{title} ({number})"
            number += 1
        used.add(unique)
        found[unique] = media_content_id

        has_pictures = any(_is_image(child) for child in item.children)
        if depth < MAX_BROWSE_DEPTH:
            for child in item.children:
                if child.can_expand and child.media_content_id:
                    if await walk(child.media_content_id, [*path, str(child.title)], depth + 1, found):
                        has_pictures = True

        if not has_pictures:
            del found[unique]
            used.discard(unique)
        return has_pictures

    for source in root.children:
        if not source.media_content_id or not source.can_expand:
            continue
        if _source_domain(source.media_content_id) in EXCLUDED_SOURCES:
            continue
        found: dict[str, str] = {}
        await walk(source.media_content_id, [str(source.title)], 1, found)
        folders.update(found)
        if found and on_source is not None:
            on_source(dict(list(folders.items())[:MAX_FOLDERS]))
    return dict(list(folders.items())[:MAX_FOLDERS])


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
