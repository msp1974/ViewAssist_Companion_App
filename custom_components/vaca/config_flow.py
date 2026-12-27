"""Config flow for Wyoming integration."""

from __future__ import annotations

import logging
from typing import Any

import voluptuous as vol

# pylint: disable-next=hass-component-root-import
from homeassistant.components.wyoming.config_flow import WyomingConfigFlow
from homeassistant.config_entries import ConfigEntry, ConfigFlowResult, OptionsFlow
from homeassistant.const import CONF_HOST, CONF_PORT
from homeassistant.core import callback
from homeassistant.helpers.selector import (
    TextSelector,
    TextSelectorConfig,
    TextSelectorType,
)
from homeassistant.helpers.service_info.zeroconf import ZeroconfServiceInfo

from .const import (
    CONF_DEFAULT_DASHBOARD,
    CONF_HA_URL,
    CONF_IMMICH_ALBUM,
    CONF_IMMICH_API_KEY,
    CONF_IMMICH_URL,
    CONF_PAIRING_TOKEN,
    DOMAIN,
)
from .data import load_wyoming_info

_LOGGER = logging.getLogger(__name__)


class VAWyomingConfigFlow(WyomingConfigFlow, domain=DOMAIN):
    """Handle a config flow for Wyoming integration."""

    async def async_step_zeroconf(
        self, discovery_info: ZeroconfServiceInfo
    ) -> ConfigFlowResult:
        """Handle discovery without treating an mDNS rename as a new device."""
        token = (discovery_info.properties or {}).get(CONF_PAIRING_TOKEN)
        if token and discovery_info.port is not None:
            if (result := await self._async_follow_pairing_token(discovery_info, token)):
                return result

        if discovery_info.port is not None:
            for _entry in self._iter_entries(discovery_info.host, discovery_info.port):
                return self.async_abort(reason="already_configured")

        return await super().async_step_zeroconf(discovery_info)

    async def _async_follow_pairing_token(
        self, discovery_info: ZeroconfServiceInfo, token: str
    ) -> ConfigFlowResult | None:
        """Re-point a configured device at its new address, found by its pairing token.

        Returns None if no configured device has this token (normal discovery carries on).
        """
        # One flow at a time per device, so two announcements of the same device (e.g. on both
        # IPv4 and IPv6) don't race to update the entry. Normal discovery sets its own id after.
        await self.async_set_unique_id(f"{DOMAIN}_{token}")

        entry = next(
            (
                e
                for e in self._async_current_entries(include_ignore=False)
                if e.data.get(CONF_PAIRING_TOKEN) == token
            ),
            None,
        )
        if entry is None:
            return None

        host, port = discovery_info.host, discovery_info.port
        if (entry.data[CONF_HOST], entry.data[CONF_PORT]) == (host, port):
            return self.async_abort(reason="already_configured")

        # Only follow it if the device really answers there with the same token.
        if not await _async_has_token(host, port, token):
            _LOGGER.debug("%s advertised %s:%s but did not confirm its token", entry.title, host, port)
            return self.async_abort(reason="cannot_connect")

        # Two devices with one token (e.g. a restored backup) would otherwise keep taking the
        # entry from each other: leave it where it is while the old address still answers.
        if await _async_has_token(entry.data[CONF_HOST], entry.data[CONF_PORT], token, retries=0):
            _LOGGER.warning(
                "%s and %s:%s report the same pairing token; leaving %s where it is",
                entry.data[CONF_HOST], host, port, entry.title,
            )
            return self.async_abort(reason="already_configured")

        _LOGGER.info(
            "%s moved from %s to %s:%s, updating", entry.title, entry.data[CONF_HOST], host, port
        )
        return self.async_update_reload_and_abort(
            entry,
            data_updates={CONF_HOST: host, CONF_PORT: port},
            reason="already_configured",
            reload_even_if_entry_is_unchanged=False,
        )

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> VAOptionsFlowHandler:
        """Create the options flow."""
        return VAOptionsFlowHandler()


async def _async_has_token(host: str, port: int, token: str, *, retries: int = 1) -> bool:
    """True if the Wyoming device at host:port reports this pairing token."""
    info, capabilities = await load_wyoming_info(host, port, retries=retries)
    return (
        info is not None
        and capabilities is not None
        and (capabilities.data or {}).get(CONF_PAIRING_TOKEN) == token
    )


class VAOptionsFlowHandler(OptionsFlow):
    """Handle an options flow for the Wyoming integration."""

    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Manage the options."""
        if user_input is not None:
            return self.async_create_entry(data=user_input)

        schema = vol.Schema(
            {
                vol.Optional(
                    CONF_HA_URL,
                    description={
                        "suggested_value": self.config_entry.options.get(CONF_HA_URL)
                    },
                ): str,
                vol.Optional(
                    CONF_DEFAULT_DASHBOARD,
                    description={
                        "suggested_value": self.config_entry.options.get(
                            CONF_DEFAULT_DASHBOARD
                        )
                    },
                ): str,
                # The Immich photo screen savers. The API key is a secret: it is hidden here, goes
                # to the device only, and is redacted from diagnostics.
                vol.Optional(
                    CONF_IMMICH_URL,
                    description={
                        "suggested_value": self.config_entry.options.get(CONF_IMMICH_URL)
                    },
                ): str,
                vol.Optional(
                    CONF_IMMICH_API_KEY,
                    description={
                        "suggested_value": self.config_entry.options.get(
                            CONF_IMMICH_API_KEY
                        )
                    },
                ): TextSelector(TextSelectorConfig(type=TextSelectorType.PASSWORD)),
                vol.Optional(
                    CONF_IMMICH_ALBUM,
                    description={
                        "suggested_value": self.config_entry.options.get(
                            CONF_IMMICH_ALBUM
                        )
                    },
                ): str,
            }
        )
        return self.async_show_form(step_id="init", data_schema=schema)
