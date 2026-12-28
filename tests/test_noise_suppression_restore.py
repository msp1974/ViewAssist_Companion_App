"""Tests for restoring VACA noise_suppression_level onto the satellite device."""

import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock

from custom_components.vaca.devices import VASatelliteDevice
from custom_components.vaca.select import WyomingSatelliteNoiseSuppressionLevelSelect


class NoiseSuppressionRestoreTests(unittest.IsolatedAsyncioTestCase):
    def _make_entity(self) -> tuple[WyomingSatelliteNoiseSuppressionLevelSelect, VASatelliteDevice]:
        device = VASatelliteDevice(satellite_id="sat-1", device_id="dev-1")
        entity = WyomingSatelliteNoiseSuppressionLevelSelect.__new__(
            WyomingSatelliteNoiseSuppressionLevelSelect
        )
        entity._device = device
        entity._attr_current_option = "off"
        return entity, device

    async def test_restore_valid_option_updates_device(self) -> None:
        entity, device = self._make_entity()
        entity.async_get_last_state = AsyncMock(return_value=SimpleNamespace(state="max"))

        await entity.async_added_to_hass()

        self.assertEqual(entity.current_option, "max")
        self.assertEqual(device.noise_suppression_level, 4)

    async def test_restore_none_keeps_default(self) -> None:
        entity, device = self._make_entity()
        entity.async_get_last_state = AsyncMock(return_value=None)

        await entity.async_added_to_hass()

        self.assertEqual(entity.current_option, "off")
        self.assertEqual(device.noise_suppression_level, 0)

    async def test_restore_unrecognized_option_keeps_default(self) -> None:
        entity, device = self._make_entity()
        entity.async_get_last_state = AsyncMock(
            return_value=SimpleNamespace(state="unavailable")
        )

        await entity.async_added_to_hass()

        self.assertEqual(entity.current_option, "off")
        self.assertEqual(device.noise_suppression_level, 0)


if __name__ == "__main__":
    unittest.main()
