"""Tests ensuring PipelineEnded is not sent before TTS AudioStart."""

import asyncio
import struct
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from homeassistant.components.assist_pipeline import PipelineEvent, PipelineEventType
from wyoming.audio import AudioStart

from custom_components.vaca import assist_satellite as vaca


def _make_wav_bytes() -> bytes:
    """Build a minimal valid 22050 Hz 16-bit mono WAV payload."""
    sample_rate = 22050
    channels = 1
    bits_per_sample = 16
    byte_rate = sample_rate * channels * (bits_per_sample // 8)
    block_align = channels * (bits_per_sample // 8)
    pcm = b"\x00" * 64
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + len(pcm),
        b"WAVE",
        b"fmt ",
        16,
        1,
        channels,
        sample_rate,
        byte_rate,
        block_align,
        bits_per_sample,
        b"data",
        len(pcm),
    )
    return header + pcm


class _NormalTtsStream:
    extension = "wav"

    async def async_stream_result(self):
        await asyncio.sleep(0)
        yield _make_wav_bytes()


class _EmptyTtsStream:
    extension = "wav"

    async def async_stream_result(self):
        await asyncio.sleep(0)
        if False:
            yield b""


class PipelineEndedOrderTests(unittest.IsolatedAsyncioTestCase):
    def _make_satellite(self):
        written: list[str] = []
        tasks: list[asyncio.Task] = []
        sat = vaca.ViewAssistSatelliteEntity.__new__(vaca.ViewAssistSatelliteEntity)

        class _FakeClient:
            async def write_event(self, event):
                written.append(event.type)
                await sat.on_after_send_event_callback(event)

        class _FakeConfigEntry:
            def async_create_background_task(self, _hass, coro, name=""):
                if name == "wyoming TTS timeout":
                    coro.close()
                    return None
                task = asyncio.create_task(coro, name=name)
                tasks.append(task)
                return task

        sat.hass = None
        sat.entity_id = "assist_satellite.test"
        sat._client = _FakeClient()
        sat.config_entry = _FakeConfigEntry()
        sat.device = SimpleNamespace(
            set_is_active=lambda _: None, stt_listener=None, tts_listener=None
        )
        sat._is_pipeline_running = True
        sat._pipeline_ended_event = asyncio.Event()
        sat._tts_stream_token = "tok"
        sat._is_tts_streaming = False
        sat._pipeline_run_count = 1
        sat._run_loop_id = "loop1"
        sat._tts_active_run = None
        sat._tts_audio_started = False
        sat._pending_pipeline_ended_run = None
        return sat, written, tasks

    async def test_normal_tts_sends_audio_start_before_pipeline_ended(self) -> None:
        sat, written, tasks = self._make_satellite()
        with patch(
            "homeassistant.components.wyoming.assist_satellite.tts.async_get_stream",
            return_value=_NormalTtsStream(),
        ):
            sat.on_pipeline_event(
                PipelineEvent(PipelineEventType.RUN_START, {"tts_output": {"token": "tok"}})
            )
            sat.on_pipeline_event(
                PipelineEvent(PipelineEventType.TTS_END, {"tts_output": {"token": "tok"}})
            )
            sat.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))

        await asyncio.wait_for(asyncio.gather(*tasks), timeout=5.0)
        self.assertLess(written.index("audio-start"), written.index("pipeline-ended"))
        self.assertIn("audio-chunk", written)
        self.assertIn("audio-stop", written)
        self.assertEqual(written.count("pipeline-ended"), 1)

    async def test_no_tts_pipeline_sends_pipeline_ended_immediately(self) -> None:
        sat, written, tasks = self._make_satellite()
        sat.on_pipeline_event(
            PipelineEvent(PipelineEventType.RUN_START, {"tts_output": {"token": "tok"}})
        )
        sat.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))

        await asyncio.wait_for(asyncio.gather(*tasks), timeout=5.0)
        self.assertEqual(written, ["pipeline-ended"])

    async def test_empty_tts_stream_still_sends_pipeline_ended(self) -> None:
        sat, written, tasks = self._make_satellite()
        with patch(
            "homeassistant.components.wyoming.assist_satellite.tts.async_get_stream",
            return_value=_EmptyTtsStream(),
        ):
            sat.on_pipeline_event(
                PipelineEvent(PipelineEventType.RUN_START, {"tts_output": {"token": "tok"}})
            )
            sat.on_pipeline_event(
                PipelineEvent(PipelineEventType.TTS_END, {"tts_output": {"token": "tok"}})
            )
            sat.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))

        await asyncio.wait_for(asyncio.gather(*tasks), timeout=5.0)
        self.assertEqual(written.count("pipeline-ended"), 1)
        self.assertIn("audio-stop", written)

    async def test_streaming_tts_before_run_end_sends_pipeline_ended_once(self) -> None:
        sat, written, tasks = self._make_satellite()
        with patch(
            "homeassistant.components.wyoming.assist_satellite.tts.async_get_stream",
            return_value=_NormalTtsStream(),
        ):
            sat.on_pipeline_event(
                PipelineEvent(PipelineEventType.RUN_START, {"tts_output": {"token": "tok"}})
            )
            sat.on_pipeline_event(
                PipelineEvent(
                    PipelineEventType.INTENT_PROGRESS, {"tts_start_streaming": True}
                )
            )
            await asyncio.wait_for(asyncio.gather(*tasks), timeout=5.0)
            sat.on_pipeline_event(PipelineEvent(PipelineEventType.RUN_END))

        await asyncio.wait_for(asyncio.gather(*tasks), timeout=5.0)
        self.assertLess(written.index("audio-start"), written.index("pipeline-ended"))
        self.assertEqual(written.count("pipeline-ended"), 1)

    async def test_announcement_audio_start_does_not_emit_pipeline_ended(self) -> None:
        sat, written, _tasks = self._make_satellite()
        await sat._client.write_event(
            AudioStart(rate=22050, width=2, channels=1, timestamp=0).event()
        )
        self.assertEqual(written, ["audio-start"])


if __name__ == "__main__":
    unittest.main()
