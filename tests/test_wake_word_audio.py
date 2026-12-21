"""VACA wake word audio negotiation and Wyoming pipeline handoff."""

import asyncio
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from homeassistant.components.assist_pipeline import (
    AudioSettings,
    PipelineEvent,
    PipelineEventType,
)
from homeassistant.components.assist_pipeline import PipelineStage as HAStage
from homeassistant.components.wyoming.assist_satellite import WyomingAssistSatellite
from wyoming.audio import AudioChunk, AudioStop
from wyoming.event import Event
from wyoming.pipeline import PipelineStage, RunPipeline
from wyoming.satellite import RunSatellite
from wyoming.wake import Detection

from custom_components.vaca import assist_satellite as vaca


class WakeWordAudioTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.satellite = vaca.ViewAssistSatelliteEntity.__new__(
            vaca.ViewAssistSatelliteEntity
        )
        self.satellite.hass = Mock()
        self.satellite.device = Mock(
            noise_suppression_level=0, auto_gain=0, volume_multiplier=1.0
        )
        self.satellite._client = Mock(write_event=AsyncMock())
        self.satellite._reset_wake_audio()
        self.satellite._pipeline_ended_event = asyncio.Event()
        self.satellite._pipeline_run_count = 0
        self.satellite._is_pipeline_running = False
        self.tasks = []
        self.satellite.config_entry = SimpleNamespace(
            async_create_background_task=self.create_task
        )
        self.dispatcher = patch.object(vaca, "async_dispatcher_send")
        self.dispatcher.start()
        self.addCleanup(self.dispatcher.stop)

    def create_task(self, hass, coro, name):
        task = asyncio.create_task(coro, name=name)
        self.tasks.append(task)
        return task

    async def flush_tasks(self):
        await asyncio.gather(*self.tasks)
        self.tasks.clear()

    def receive(self, event):
        return self.satellite.on_receive_event_callback(event)

    def request(self, *, phrase="Okay Nabu", samples=24015, **run_overrides):
        event = RunPipeline(PipelineStage.ASR, PipelineStage.TTS).event()
        event.data["wake_word_audio"] = {"phrase": phrase, "boundary_samples": samples}
        event.data.update(run_overrides)
        return event

    def run_request(self, event, phrase=None):
        self.assertEqual(self.receive(event), (True, event))
        self.satellite._run_pipeline_once(RunPipeline.from_event(event), phrase)

    def enable_negotiation(self):
        self.satellite._wake_audio_active = True
        self.satellite._wake_audio_advertised.add("okay nabu")

    @staticmethod
    def info(*models):
        return Event(
            type="info",
            data={
                "wake": [
                    {
                        "name": "available_wake_words",
                        "attribution": {"name": "", "url": ""},
                        "installed": True,
                        "models": [
                            {
                                "name": name,
                                "phrase": phrase,
                                "attribution": {"name": "", "url": ""},
                                "installed": True,
                                "languages": ["en"],
                            }
                            for name, phrase in models
                        ],
                    }
                ]
            },
        )

    async def test_negotiation_updates_and_revocation_in_flight(self):
        supported = {"Okay Nabu", "Hey Jarvis"}
        verifies = Mock(side_effect=lambda hass, phrase: phrase in supported)
        voice_support = SimpleNamespace(async_verifies_wake_word=verifies)
        send = self.satellite._client.write_event
        caps = Event(type="capabilities", data={"wake_word_audio": True})
        with (
            patch.object(vaca, "_SUPPORTS_WAKE_AUDIO", True),
            patch.object(vaca, "voice_support", voice_support),
            patch.object(
                WyomingAssistSatellite,
                "async_accept_pipeline_from_satellite",
                new_callable=AsyncMock,
            ) as accept,
            patch.object(self.satellite, "_async_send_full_settings", new=AsyncMock()),
        ):
            self.receive(caps)
            await self.flush_tasks()
            send.assert_not_awaited()
            await self.satellite.on_after_send_event_callback(RunSatellite().event())
            await self.flush_tasks()
            self.assertEqual(send.await_args.args[0].data["phrases"], [])

            info = self.info(("nabu-id", " Okay Nabu "), ("Hey Jarvis", None))
            # Info stays with VACA, so the parent's detection phrase is the wire name.
            self.assertEqual(self.receive(info), (False, None))
            await self.flush_tasks()
            self.assertEqual(
                send.await_args.args[0],
                Event(
                    type="custom-event",
                    data={
                        "event_type": "wake-word-audio",
                        "phrases": ["Okay Nabu", "Hey Jarvis"],
                    },
                ),
            )

            self.receive(caps)
            await self.flush_tasks()
            self.assertEqual(send.await_count, 2)

            supported.clear()
            self.satellite._schedule_wake_audio_refresh()
            await self.flush_tasks()
            self.assertEqual(send.await_args.args[0].data["phrases"], [])

            self.receive(Detection(name="Okay Nabu").event())
            self.run_request(self.request(), "Okay Nabu")
            await self.flush_tasks()
            self.assertEqual(accept.await_args.kwargs["wake_word_audio_ms"], 1500)

            self.receive(None)
            self.receive(Detection(name="Okay Nabu").event())
            self.run_request(self.request(), "Okay Nabu")
            await self.flush_tasks()
            self.assertNotIn("wake_word_audio_ms", accept.await_args.kwargs)

    async def test_run_boundary_is_bound_to_one_scheduled_task(self):
        self.enable_negotiation()
        with (
            patch.object(vaca, "_SUPPORTS_WAKE_AUDIO", True),
            patch.object(
                WyomingAssistSatellite,
                "async_accept_pipeline_from_satellite",
                new_callable=AsyncMock,
            ) as accept,
        ):
            self.receive(Detection(name=" okay NABU ").event())
            self.run_request(
                self.request(phrase=" okay NABU ", samples=32000), " okay NABU "
            )
            self.run_request(RunPipeline(PipelineStage.ASR, PipelineStage.TTS).event())
            await self.flush_tasks()

            spoken, followup = accept.await_args_list
            self.assertEqual(spoken.kwargs["wake_word_phrase"], " okay NABU ")
            self.assertEqual(spoken.kwargs["wake_word_audio_ms"], 2000)
            self.assertNotIn("wake_word_audio_ms", followup.kwargs)
            self.assertEqual(self.satellite._pipeline_run_count, 2)

    async def test_unmatched_or_malformed_requests_do_not_pass_a_boundary(self):
        self.enable_negotiation()
        detection = Detection(name="Okay Nabu").event()
        with (
            patch.object(vaca, "_SUPPORTS_WAKE_AUDIO", True),
            patch.object(
                WyomingAssistSatellite,
                "async_accept_pipeline_from_satellite",
                new_callable=AsyncMock,
            ) as accept,
        ):
            self.run_request(self.request(), "Okay Nabu")  # No detection received
            for request in (
                self.request(phrase="Hey Jarvis"),
                self.request(samples=True),
                self.request(samples=0),
                self.request(samples=-1),
                self.request(samples=32001),
                self.request(samples=24000.0),
                self.request(restart_on_end=True),
                self.request(end_stage="asr"),
                self.request(wake_word_audio=[]),
                RunPipeline(PipelineStage.ASR, PipelineStage.TTS).event(),
            ):
                self.receive(detection)
                self.run_request(request, "Okay Nabu")
                self.run_request(self.request(), "Okay Nabu")  # Detection was consumed

            self.receive(detection)
            self.receive(AudioStop().event())
            self.run_request(self.request(), "Okay Nabu")

            self.receive(Detection(name="Hey Jarvis").event())
            self.run_request(self.request(phrase="Hey Jarvis"), "Hey Jarvis")
            await self.flush_tasks()
            for call in accept.await_args_list:
                self.assertNotIn("wake_word_audio_ms", call.kwargs)

    async def test_old_ha_never_negotiates_or_receives_new_keyword(self):
        self.enable_negotiation()
        with (
            patch.object(vaca, "_SUPPORTS_WAKE_AUDIO", False),
            patch.object(
                WyomingAssistSatellite,
                "async_accept_pipeline_from_satellite",
                new_callable=AsyncMock,
            ) as accept,
        ):
            self.receive(Event(type="capabilities", data={"wake_word_audio": True}))
            self.receive(self.info(("nabu-id", "Okay Nabu")))
            self.receive(Detection(name="Okay Nabu").event())
            self.run_request(self.request(), "Okay Nabu")
            await self.flush_tasks()
            self.satellite._client.write_event.assert_not_awaited()
            self.assertNotIn("wake_word_audio_ms", accept.await_args.kwargs)

    async def test_disconnect_invalidates_boundary_in_scheduled_task(self):
        self.enable_negotiation()
        with (
            patch.object(vaca, "_SUPPORTS_WAKE_AUDIO", True),
            patch.object(
                WyomingAssistSatellite,
                "async_accept_pipeline_from_satellite",
                new_callable=AsyncMock,
            ) as accept,
        ):
            self.receive(Detection(name="Okay Nabu").event())
            self.run_request(self.request(), "Okay Nabu")
            self.receive(None)
            await self.flush_tasks()
            self.assertNotIn("wake_word_audio_ms", accept.await_args.kwargs)

    def test_only_server_side_wake_events_are_forwarded_to_wyoming(self):
        with patch.object(WyomingAssistSatellite, "on_pipeline_event") as parent:
            self.satellite.on_pipeline_event(
                PipelineEvent(
                    PipelineEventType.WAKE_WORD_END,
                    {
                        "wake_word_output": {
                            "wake_word_phrase": "Okay Nabu",
                            "wake_word_audio_ms": 1500,
                        }
                    },
                )
            )
            parent.assert_not_called()
            self.assertTrue(self.satellite._wake_word_detected)
            server_wake = PipelineEvent(
                PipelineEventType.WAKE_WORD_END,
                {"wake_word_output": {"wake_word_id": "nabu-id"}},
            )
            self.satellite.on_pipeline_event(server_wake)
            parent.assert_called_once_with(server_wake)

    def test_trailing_pcm_cannot_restart_a_finished_negotiated_run(self):
        self.satellite._wake_audio_run = True
        pcm = AudioChunk(rate=16000, width=2, channels=1, audio=b"\0\0").event()
        self.assertEqual(self.receive(pcm), (False, None))
        self.satellite._is_pipeline_running = True
        self.assertEqual(self.receive(pcm), (True, pcm))

    @unittest.skipUnless(vaca._SUPPORTS_WAKE_AUDIO, "Requires HA wake word audio")
    async def test_ha_strips_prefix_when_verifier_cannot_start(self):
        from homeassistant.components.assist_pipeline import default_pipeline

        chunk_size = default_pipeline.BYTES_PER_CHUNK
        boundary_ms = default_pipeline.MS_PER_CHUNK
        command = b"\x01" * chunk_size

        async def pcm():
            yield b"\0" * chunk_size
            yield command

        async def transcribe(metadata, stream):
            self.assertEqual(
                [(chunk.audio, chunk.timestamp_ms) async for chunk in stream],
                [(command, boundary_ms)],
            )
            return ""

        host = SimpleNamespace(
            start_stage=HAStage.STT,
            end_stage=HAStage.STT,
            audio_settings=AudioSettings(is_vad_enabled=False),
            accept_wake_word=Mock(),
            process_event=self.satellite.on_pipeline_event,
        )
        processor = default_pipeline._DefaultPipelineProcessor(host)
        processor.speech_to_text = AsyncMock(side_effect=transcribe)
        request = SimpleNamespace(
            wake_word_phrase="Okay Nabu",
            wake_word_audio_ms=boundary_ms,
            stt_stream=pcm(),
            stt_metadata=Mock(),
            intent_input=None,
        )
        with patch.object(processor, "_async_start_audio_run", return_value=None):
            await processor.async_execute(request)
        host.accept_wake_word.assert_called_once_with("Okay Nabu")
        processor.speech_to_text.assert_awaited_once()
