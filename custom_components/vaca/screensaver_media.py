"""Pictures for the Media Source screen savers.

The media sources that hold pictures (see ALLOWED_SOURCES: my media, AI generated images, images,
uploaded images and Immich if it is installed) are listed for a select entity, and the pictures in
the chosen folder are turned into signed addresses that the device downloads from Home Assistant,
so the device needs no key or other access of its own to the source.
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

# The media sources that are offered, in this order. Only ones that hold pictures: there is no
# need to look inside them to find that out (which is what made the list slow), and sources of
# music, radio, speech and camera streams are left out.
#   media_source = "My media" (the media folders), ai_task = AI generated images,
#   image = image entities, image_upload = uploaded images, immich = the Immich integration.
ALLOWED_SOURCES = ("media_source", "ai_task", "image", "image_upload", "immich")
# The most folders offered.
MAX_FOLDERS = 200
# How far down folders are looked in (the sources are depth 1). Folders at depth MAX_BROWSE_DEPTH + 1
# are offered but not opened, so a big album is never loaded just to list it.
MAX_BROWSE_DEPTH = 3
# The most folders opened when listing, so a big media library can't keep it busy for long.
MAX_VISITS = 80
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


async def async_list_folders(hass: HomeAssistant, deep: bool = True) -> dict[str, str]:
    """List the folders of the media sources that hold pictures.

    Returns a title (a path such as "Immich / Home / albums / Holiday") for each folder's media
    content id, in the order found. With deep False only the sources themselves are listed, which
    takes one quick call; the folders inside them are added with deep True, opening a limited number
    of folders and yielding between them so Home Assistant is never held up. Titles are unique.
    """
    root = await _browse(hass, None)
    if root is None or not root.children:
        return {}

    sources = {
        _source_domain(child.media_content_id): child
        for child in root.children
        if _source_domain(child.media_content_id) in ALLOWED_SOURCES
    }
    folders: dict[str, str] = {}
    used: set[str] = set()
    visits = 0

    def add(path: list[str], media_content_id: str) -> None:
        title = " / ".join(path)
        unique = title
        number = 2
        while unique in used:
            unique = f"{title} ({number})"
            number += 1
        used.add(unique)
        folders[unique] = media_content_id

    async def walk(media_content_id: str, path: list[str], depth: int) -> None:
        nonlocal visits
        if depth > MAX_BROWSE_DEPTH or visits >= MAX_VISITS:
            return
        visits += 1
        # Let anything else waiting get on with it between folders.
        await asyncio.sleep(0)
        item = await _browse(hass, media_content_id)
        if item is None or not item.children:
            return
        for child in item.children:
            if len(folders) >= MAX_FOLDERS:
                return
            if child.can_expand and child.media_content_id:
                child_path = [*path, str(child.title)]
                add(child_path, child.media_content_id)
                await walk(child.media_content_id, child_path, depth + 1)

    for domain in ALLOWED_SOURCES:
        if (child := sources.get(domain)) is None or not child.media_content_id:
            continue
        path = [str(child.title)]
        add(path, child.media_content_id)
        if deep:
            await walk(child.media_content_id, path, 1)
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
