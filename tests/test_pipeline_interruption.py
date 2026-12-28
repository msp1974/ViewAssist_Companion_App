"""Interrupting a voice command must not leave the next one marked as finished."""

import asyncio
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

from homeassistant.components.assist_pipeline import PipelineEvent, PipelineEventType

from custom_components.vaca import assist_satellite as vaca


class PipelineInterruptionTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.satellite = vaca.ViewAssistSatelliteEntity.__new__(
            vaca.ViewAssistSatelliteEntity
        )
        self.satellite.hass = Mock()
        self.satellite.device = Mock()
        self.satellite._client = Mock(write_event=AsyncMock())
        self.satellite._pipeline_ended_event = asyncio.Event()
        # As _run_pipeline_once leaves it for the new run
        self.satellite._is_pipeline_running = True
        self.satellite.config_entry = SimpleNamespace(
            async_create_background_task=lambda hass, coro, name: coro.close()
        )

    async def test_late_end_of_the_previous_run_does_not_finish_the_new_one(self):
        self.satellite.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))
        self.satellite.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_START))
        self.assertTrue(self.satellite._is_pipeline_running)
        self.assertFalse(self.satellite._pipeline_ended_event.is_set())

    async def test_the_new_run_still_ends(self):
        self.satellite.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_START))
        self.satellite.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))
        self.assertFalse(self.satellite._is_pipeline_running)
        self.assertTrue(self.satellite._pipeline_ended_event.is_set())
