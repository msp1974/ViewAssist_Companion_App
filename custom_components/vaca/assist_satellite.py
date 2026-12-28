"""Assist satellite entity for Wyoming integration."""

import asyncio
import logging
from collections.abc import Coroutine
from contextvars import ContextVar
from inspect import Parameter, signature
from pathlib import Path
from typing import Any, Final

from wyoming.audio import AudioChunk, AudioStart, AudioStop
from wyoming.event import Event
from wyoming.handle import Handled
from wyoming.info import Describe, Info
from wyoming.pipeline import PipelineStage, RunPipeline
from wyoming.satellite import RunSatellite
from wyoming.wake import Detection

from homeassistant.components import assist_pipeline, ffmpeg, intent
from homeassistant.components.assist_pipeline import (
    PipelineEvent,
    async_get_pipelines,
)
from homeassistant.components.assist_satellite import (
    AssistSatelliteAnnouncement,
    AssistSatelliteEntityDescription,
    AssistSatelliteEntityFeature,
)
from homeassistant.components.wyoming import DomainDataItem, WyomingService
from homeassistant.components.wyoming.assist_satellite import WyomingAssistSatellite
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import CoreState, HomeAssistant, callback
from homeassistant.helpers import area_registry as ar, device_registry as dr
from homeassistant.helpers.dispatcher import async_dispatcher_send
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback
from homeassistant.helpers.instance_id import async_get as async_get_instance_id
from homeassistant.helpers.start import async_at_started
from homeassistant.util import dt as dt_util, slugify

from .client import VAAsyncTcpClient
from .const import (
    CONF_DEFAULT_DASHBOARD,
    CONF_HA_URL,
    DOMAIN,
    LOGS_PATH,
    MIN_APK_VERSION,
    SAMPLE_CHANNELS,
    SAMPLE_RATE,
    SAMPLE_WIDTH,
)
from .custom import (
    ACTION_EVENT_TYPE,
    INSTANCE_INFO_EVENT_TYPE,
    LOGS_EVENT_TYPE,
    SETTINGS_EVENT_TYPE,
    STATUS_EVENT_TYPE,
    Capabilities,
    CustomEvent,
    PipelineEnded,
    get_custom_files_data,
    get_staged_apk,
    getIntegrationVersion,
    getVADashboardPath,
)
from .devices import VASatelliteDevice
from .entity import VASatelliteEntity

try:
    from homeassistant.components import voice_support
except ImportError:
    voice_support = None

_LOGGER = logging.getLogger(__name__)

_RECONNECT_SECONDS: Final = 10
_RESTART_SECONDS: Final = 3
_TTS_SAMPLE_RATE: Final = 22050
_ANNOUNCE_CHUNK_BYTES: Final = 2048  # 1024 samples
_HA_START_TIMEOUT_SECONDS: Final = 30  # fallback if HA never reports started
_TTS_TIMEOUT_EXTRA: Final = 1.0  # matches HA wyoming fallback idle timer

# TimerListEventType value -> intent.TimerEventType name. The values are strings so this works
# on Home Assistant versions that have no timer list. REMOVED is handled separately.
# (The timer list exists from HA 2026.12; the intent timer handler is DEPRECATED-HA, see
# _handle_timer.)
_TIMER_LIST_TO_INTENT: Final = {
    "created": "STARTED",
    "paused": "UPDATED",
    "unpaused": "UPDATED",
    "time_changed": "UPDATED",
    "cancelled": "CANCELLED",
    "finished": "FINISHED",
}
_WAKE_WORD_AUDIO_EVENT: Final = "wake-word-audio"
_MAX_WAKE_AUDIO_SAMPLES: Final = 2 * SAMPLE_RATE
_WAKE_AUDIO_BOUNDARY: ContextVar[tuple[VAAsyncTcpClient, int] | None] = ContextVar(
    "vaca_wake_audio_boundary", default=None
)
_WAKE_AUDIO_PARAMETER = signature(
    WyomingAssistSatellite.async_accept_pipeline_from_satellite
).parameters.get("wake_word_audio_ms")
_SUPPORTS_WAKE_AUDIO = _WAKE_AUDIO_PARAMETER is not None and (
    _WAKE_AUDIO_PARAMETER.kind
    in (Parameter.KEYWORD_ONLY, Parameter.POSITIONAL_OR_KEYWORD)
)


async def async_setup_entry(
    hass: HomeAssistant,
    config_entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up Wyoming Assist satellite entity."""
    domain_data: DomainDataItem = hass.data[DOMAIN][config_entry.entry_id]
    assert domain_data.device is not None

    device: VASatelliteDevice = domain_data.device  # type: ignore[assignment]

    async_add_entities(
        [ViewAssistSatelliteEntity(hass, domain_data.service, device, config_entry)]
    )


class ViewAssistSatelliteEntity(WyomingAssistSatellite, VASatelliteEntity):
    """View Assist satellite entity for Wyoming devices."""

    entity_description = AssistSatelliteEntityDescription(
        key="assist_satellite", translation_key="assist_satellite"
    )

    _attr_name = None
    _attr_supported_features = (
        AssistSatelliteEntityFeature.ANNOUNCE
        | AssistSatelliteEntityFeature.START_CONVERSATION
    )
    _tts_active_run: int | None = None
    _tts_audio_started: bool = False
    _pending_pipeline_ended_run: int | None = None

    def __init__(
        self,
        hass: HomeAssistant,
        service: WyomingService,
        device: VASatelliteDevice,
        config_entry: ConfigEntry,
    ) -> None:
        """Initialize a View Assist satellite."""
        WyomingAssistSatellite.__init__(self, hass, service, device, config_entry)
        VASatelliteEntity.__init__(self, device)
        self._client: VAAsyncTcpClient | None = None
        self.device: VASatelliteDevice = device

        self.device.set_custom_settings_listener(self._custom_settings_changed)
        self.device.set_custom_action_listener(self._send_custom_action)

        # Make info accessible from entities
        self.device.info = service.info

        # Init custom settings
        self.device.custom_settings = {}

        # stream tts var to allow interupt and cancel remaining response
        self.stream_tts = False
        self._full_settings_pending = False

        # Incremented on every pipeline run so stale TTS timeouts can be ignored
        self._pipeline_run_count = 0
        self._tts_active_run = None
        self._tts_audio_started = False
        self._pending_pipeline_ended_run = None
        # The wake word that started the current voice interaction. It picks the assistant:
        # the second wake word runs the second pipeline.
        self._run_wake_word: str | None = None
        self._reset_wake_audio()

    async def async_added_to_hass(self) -> None:
        """Watch for changes to HA's wake word verification support."""
        if _SUPPORTS_WAKE_AUDIO and callable(
            subscribe := getattr(voice_support, "async_on_wake_words_changed", None)
        ):
            self.async_on_remove(
                subscribe(self.hass, self._schedule_wake_audio_refresh)
            )
        await super().async_added_to_hass()

    def _reset_wake_audio(self) -> None:
        """Forget negotiation and pending run data for this connection."""
        self._wake_audio_active = False
        self._wake_audio_capable = False
        self._wake_audio_models: tuple[str, ...] = ()
        self._wake_audio_sent: tuple[str, ...] | None = None
        self._wake_audio_advertised: set[str] = set()
        self._wake_audio_detection: str | None = None
        self._pending_wake_audio: tuple[str, int] | None = None
        self._wake_audio_run = False

    @callback
    def _schedule_wake_audio_refresh(self) -> None:
        """Refresh negotiation on the active satellite connection."""
        if (
            _SUPPORTS_WAKE_AUDIO
            and self._wake_audio_active
            and (client := self._client) is not None
        ):
            self.config_entry.async_create_background_task(
                self.hass,
                self._async_refresh_wake_audio(client),
                "refresh satellite wake word audio support",
            )

    async def _async_refresh_wake_audio(self, client: VAAsyncTcpClient) -> None:
        """Advertise the currently verifiable phrases to this app."""
        verifies = getattr(voice_support, "async_verifies_wake_word", None)
        if (
            client is not self._client
            or not self._wake_audio_active
            or not client.can_write_event()
            or not callable(verifies)
            or (not self._wake_audio_capable and self._wake_audio_sent is None)
        ):
            return

        phrases = tuple(
            phrase
            for phrase in self._wake_audio_models
            if self._wake_audio_capable and verifies(self.hass, phrase)
        )
        if phrases == self._wake_audio_sent:
            return

        # A run sent before a revocation reaches the app still carries a prefix.
        self._wake_audio_advertised.update(phrase.casefold() for phrase in phrases)
        self._wake_audio_sent = phrases
        await client.write_event(
            CustomEvent(_WAKE_WORD_AUDIO_EVENT, {"phrases": list(phrases)}).event()
        )

    def _capture_wake_audio(self, event: Event) -> None:
        """Capture the boundary from a spoken wake and its matching run request."""
        self._pending_wake_audio = None
        data = event.data or {}
        if Detection.is_type(event.type):
            self._wake_audio_run = False
            name = data.get("name")
            self._wake_audio_detection = name if isinstance(name, str) else None
        elif RunPipeline.is_type(event.type):
            detection, self._wake_audio_detection = self._wake_audio_detection, None
            wake_audio = data.get("wake_word_audio")
            if (
                detection is None
                or not isinstance(wake_audio, dict)
                or wake_audio.get("phrase") != detection
                or detection.strip().casefold() not in self._wake_audio_advertised
                or data.get("start_stage") != PipelineStage.ASR
                or data.get("end_stage") != PipelineStage.TTS
                or data.get("restart_on_end") is not False
            ):
                return

            samples = wake_audio.get("boundary_samples")
            if (
                type(samples) is int
                and SAMPLE_RATE // 1000 <= samples <= _MAX_WAKE_AUDIO_SAMPLES
            ):
                self._pending_wake_audio = (detection, samples * 1000 // SAMPLE_RATE)
        elif (
            AudioStart.is_type(event.type)
            or AudioChunk.is_type(event.type)
            or AudioStop.is_type(event.type)
        ):
            self._wake_audio_detection = None

    async def on_restart(self) -> None:
        """Block until pipeline loop will be restarted."""
        self._run_wake_word = None
        self._tts_active_run = None
        self._tts_audio_started = False
        self._pending_pipeline_ended_run = None
        self._reset_wake_audio()
        _LOGGER.debug(
            "Satellite %s has been disconnected. Reconnecting in %s second(s)",
            self.entity_id.replace("assist_satellite.", ""),
            _RESTART_SECONDS,
        )
        await asyncio.sleep(_RESTART_SECONDS)

    async def on_reconnect(self) -> None:
        """Block until a reconnection attempt should be made."""
        _LOGGER.debug(
            "Failed to connect to %s satellite. Reconnecting in %s second(s)",
            self.entity_id.replace("assist_satellite.", ""),
            _RECONNECT_SECONDS,
        )
        await asyncio.sleep(_RECONNECT_SECONDS)

    async def on_before_send_event_callback(self, event: Event) -> None:
        """Allow injection of events before event sent."""

    async def on_after_send_event_callback(self, event: Event) -> None:
        """Allow injection of events after event sent."""
        if Describe().is_type(event.type) and self._client:
            await self._client.write_event(Capabilities().event())

        elif RunSatellite().is_type(event.type):
            if self._client is not None and self._client.can_write_event():
                self._wake_audio_active = True
                self._schedule_wake_audio_refresh()
            # Don't block the satellite loop while waiting for HA to start
            self.config_entry.async_create_background_task(
                self.hass,
                self._async_send_full_settings(update_device_info=True),
                "send full settings",
            )

        elif AudioStart.is_type(event.type):
            if self._tts_active_run == self._pipeline_run_count:
                self._tts_audio_started = True
                if self._pending_pipeline_ended_run == self._pipeline_run_count:
                    self._pending_pipeline_ended_run = None
                    if self._client is not None:
                        await self._client.write_event(PipelineEnded().event())

    async def _async_wait_for_ha_started(self) -> None:
        """Wait until Home Assistant has finished starting."""
        if self.hass.state is CoreState.running:
            return

        started = asyncio.Event()

        @callback
        def _set_started(_: HomeAssistant) -> None:
            started.set()

        unsub = async_at_started(self.hass, _set_started)
        try:
            async with asyncio.timeout(_HA_START_TIMEOUT_SECONDS):
                await started.wait()
        except TimeoutError:
            _LOGGER.warning(
                "Home Assistant not started after %s seconds, sending settings anyway",
                _HA_START_TIMEOUT_SECONDS,
            )
        finally:
            if unsub and not started.is_set():
                unsub()

    async def _async_send_full_settings(self, update_device_info: bool = False) -> None:
        """Wait for HA to start, then build and send all settings."""
        if self._full_settings_pending:
            _LOGGER.debug("Full settings already pending, ignoring duplicate request")
            return

        self._full_settings_pending = True
        try:
            await self._async_build_and_send_full_settings(update_device_info)
        finally:
            self._full_settings_pending = False

    async def _async_build_and_send_full_settings(
        self, update_device_info: bool
    ) -> None:
        """Build and send all settings once HA has started."""
        await self._async_wait_for_ha_started()

        if update_device_info and self.device and self.device.custom_settings:
            self.device.custom_settings[
                "integration_version"
            ] = await getIntegrationVersion(self.hass)
            self.device.custom_settings["min_required_apk_version"] = MIN_APK_VERSION
            # APK staged in /config/vaca/custom/apk, for devices without internet access
            staged_apk = await self.hass.async_add_executor_job(
                get_staged_apk, self.hass
            )
            self.device.custom_settings["apk_update_version"] = (
                staged_apk[0] if staged_apk else ""
            )
            self.device.custom_settings["apk_update_file"] = (
                staged_apk[1] if staged_apk else ""
            )
            # Update url and port
            self.device.custom_settings["ha_port"] = (
                self.hass.config.api.port if self.hass.config.api else 8123
            )
            self.device.custom_settings["ha_url"] = (
                self.config_entry.options.get(CONF_HA_URL)
                or self.hass.config.internal_url
                or ""
            )
            home = getVADashboardPath(
                self.hass, self.device.satellite_id
            ) or self.config_entry.options.get(CONF_DEFAULT_DASHBOARD, "")
            self.device.custom_settings["ha_dashboard"] = home.removeprefix("/")
            self.device.custom_settings["area"] = self._get_area_name()

            # Keep what the Music Assistant server select chose: a server id, or an older url
            # until the device pins it to an id. Never fill it in from the Music Assistant
            # config entry's url, which may be an address (e.g. a VPN one) the server doesn't
            # connect from. Otherwise send a blank, which accepts any server.
            self.device.custom_settings.setdefault("sendspin_preferred_server", "")
        # Add custom files data
        self.device.custom_settings[
            "custom_files"
        ] = await self.hass.async_add_executor_job(get_custom_files_data, self.hass)

        await self._async_write_settings()

    def _get_area_name(self) -> str:
        """Return the name of the area this satellite belongs to, or empty string."""
        area_id = self.registry_entry.area_id if self.registry_entry else None
        if (
            area_id is None
            and self.registry_entry
            and self.registry_entry.device_id
            and (
                device_entry := dr.async_get(self.hass).async_get(
                    self.registry_entry.device_id
                )
            )
        ):
            area_id = device_entry.area_id
        if area_id and (area := ar.async_get(self.hass).async_get_area(area_id)):
            return area.name
        return ""

    async def _async_save_logs(self, payload: bytes | None) -> None:
        """Write logs received from the satellite to a file."""
        name = self.device.info.satellite.name
        if not payload:
            _LOGGER.warning("Received empty logs from %s", name)
            return

        timestamp = dt_util.utcnow().strftime("%Y-%m-%dT%H-%M-%SZ")
        log_file = Path(
            self.hass.config.path(DOMAIN, LOGS_PATH),
            f"logcat_{slugify(name)}_{timestamp}.log",
        )

        def _write() -> None:
            log_file.parent.mkdir(parents=True, exist_ok=True)
            log_file.write_bytes(payload)

        try:
            await self.hass.async_add_executor_job(_write)
        except OSError as err:
            _LOGGER.error("Unable to save logs from %s: %s", name, err)
        else:
            _LOGGER.info("Saved logs from %s to %s", name, log_file)

    async def on_handle_settings_request(self) -> None:
        """Handle settings request from satellite."""
        _LOGGER.debug(
            "Satellite %s requested settings update",
            self.entity_id.replace("assist_satellite.", ""),
        )
        await self._async_send_full_settings()

    @callback
    def on_receive_event_callback(
        self, event: Event | None
    ) -> tuple[bool, Event | None]:
        """Handle received custom events."""
        if event is None:
            self._reset_wake_audio()
            return True, None

        if self._wake_audio_advertised:
            self._capture_wake_audio(event)

        if (
            self._wake_audio_run
            and not self._is_pipeline_running
            and AudioChunk.is_type(event.type)
        ):
            # Trailing PCM after a rejected wake must not trigger Wyoming's
            # implicit pipeline start while it still holds the detection.
            return False, None

        if AudioStop.is_type(event.type):
            self.stream_tts = False
            return not self.stream_tts, event

        if Capabilities.is_type(event.type):
            self.device.capabilities = event.data
            self._wake_audio_capable = (event.data or {}).get("wake_word_audio") is True
            self._schedule_wake_audio_refresh()
            async_dispatcher_send(
                self.hass,
                f"{DOMAIN}_{self.device.device_id}_capabilities_update",
                event.data or {},
            )
            return False, None

        if Info.is_type(event.type):
            self.device.info = Info.from_event(event)
            self._wake_audio_models = tuple(
                dict.fromkeys(
                    phrase
                    for service in self.device.info.wake or ()
                    for model in service.models
                    if (phrase := (model.phrase or "").strip() or model.name.strip())
                )
            )
            self._schedule_wake_audio_refresh()
            async_dispatcher_send(
                self.hass,
                f"{DOMAIN}_{self.device.device_id}_info_update",
                event.data or {},
            )
            return False, None

        if CustomEvent.is_type(event.type):
            # Custom event
            evt = CustomEvent.from_event(event)

            if evt.event_type == LOGS_EVENT_TYPE:
                self.config_entry.async_create_background_task(
                    self.hass,
                    self._async_save_logs(event.payload),
                    "save satellite logs",
                )

            if evt.event_type in (STATUS_EVENT_TYPE, SETTINGS_EVENT_TYPE):
                _LOGGER.debug(
                    "Received %s event from %s: %s",
                    evt.event_type,
                    self.device.info.satellite.name,
                    evt.event_data,
                )
                if evt.event_type == STATUS_EVENT_TYPE:
                    status = evt.event_data or {}
                    if "rtsp_url" in status:
                        rtsp_url = status["rtsp_url"]
                        self.device.rtsp_url = (
                            rtsp_url if isinstance(rtsp_url, str) and rtsp_url else None
                        )
                if evt.event_type == SETTINGS_EVENT_TYPE and not evt.event_data:
                    # Handle settings request from satellite
                    self.config_entry.async_create_background_task(
                        self.hass,
                        self.on_handle_settings_request(),
                        "handle settings request",
                    )

            async_dispatcher_send(
                self.hass,
                f"{DOMAIN}_{self.device.device_id}_{evt.event_type}_update",
                evt.event_data or {},
            )
            return False, None

        return True, event

    async def _connect(self) -> None:
        """Connect to satellite over TCP.  Uses custom TCP client to allow callbacks on send."""
        await self._disconnect()

        _LOGGER.debug(
            "Connecting VACA to satellite at %s:%s",
            self.service.host,
            self.service.port,
        )

        def receive_event(event: Event | None) -> tuple[bool, Event | None]:
            if self._client is client:
                return self.on_receive_event_callback(event)
            return True, None

        client = VAAsyncTcpClient(
            self.service.host,
            self.service.port,
            before_send_callback=self.on_before_send_event_callback,
            after_send_callback=self.on_after_send_event_callback,
            on_receive_callback=receive_event,
        )
        self._client = client
        await client.connect()
        self._set_connected(True)

        try:
            instance_uuid = await async_get_instance_id(self.hass)
            await self._client.write_event(
                CustomEvent(
                    INSTANCE_INFO_EVENT_TYPE,
                    {
                        "uuid": instance_uuid,
                        "name": self.hass.config.location_name,
                    },
                ).event()
            )
            _LOGGER.debug("Sent instance UUID to satellite: %s", instance_uuid)
        except Exception as ex:
            _LOGGER.warning("Could not send instance UUID to satellite: %s", ex)

    async def _disconnect(self) -> None:
        """Disconnect from satellite and update connected state."""
        self._reset_wake_audio()
        try:
            await super()._disconnect()
        finally:
            self._set_connected(False)

    def _set_connected(self, connected: bool) -> None:
        """Update device connected state and notify listeners."""
        if self.device.connected == connected:
            return
        self.device.connected = connected
        async_dispatcher_send(
            self.hass,
            f"{DOMAIN}_{self.device.device_id}_connection_update",
            connected,
        )

    def on_pipeline_event(self, event: PipelineEvent) -> None:
        """Handle pipeline events from the assist pipeline.

        To allow additional functionality, this method is overridden to handle
        specific events such as STT and TTS updates. This is necessary to ensure
        that the satellite can respond to these events appropriately, such as
        updating listeners for speech-to-text and text-to-speech outputs.
        MSP - Added by MSP1974 2025-07-08
        """
        if event.type == assist_pipeline.PipelineEventType.RUN_START:
            self._tts_active_run = None
            self._tts_audio_started = False
            self._pending_pipeline_ended_run = None
            if event.data and (tts_output := event.data.get("tts_output")):
                # Get stream token early.
                # If "tts_start_streaming" is True in INTENT_PROGRESS event, we
                # can start streaming TTS before the TTS_END event.
                self._tts_stream_token = tts_output["token"]
                self._is_tts_streaming = False
            return
        if event.type == assist_pipeline.PipelineEventType.RUN_END:
            # Pipeline ended; defer PipelineEnded until TTS AudioStart is sent
            # so the satellite does not reopen the mic before playback begins.
            if self._client is not None:
                if (
                    self._tts_active_run == self._pipeline_run_count
                    and not self._tts_audio_started
                ):
                    self._pending_pipeline_ended_run = self._pipeline_run_count
                else:
                    self.config_entry.async_create_background_task(
                        self.hass,
                        self._client.write_event(PipelineEnded().event()),
                        "send pipeline ended event",
                    )
        elif event.type == assist_pipeline.PipelineEventType.STT_END:
            # Speech-to-text transcript
            if event.data:
                # Inform client of transript
                stt_text = event.data["stt_output"]["text"]

                if self.device.stt_listener is not None:
                    self.device.stt_listener(stt_text)
        elif event.type == assist_pipeline.PipelineEventType.TTS_START:
            # Text-to-speech text
            if event.data:
                if self.device.tts_listener is not None:
                    self.device.tts_listener(event.data["tts_input"])
        elif event.type == assist_pipeline.PipelineEventType.INTENT_END:
            # Intent processing complete - update intent sensor
            # Remove speech slots as can contain datetime which will not transform to json
            event_data = event.data.copy() if event.data else {}
            if (
                event_data.get("intent_output", {})
                .get("response", {})
                .get("speech_slots")
            ):
                event_data["intent_output"]["response"].pop("speech_slots")

            if event_data:
                _LOGGER.debug("Intent %s complete: %s", event.type, event_data)
                # Update client with intent output structure
                self.config_entry.async_create_background_task(
                    self.hass,
                    self._client.write_event(
                        Handled(text=event.type, context=event_data).event(),
                    ),
                    f"{self.entity_id} {event.type}",
                )

                if (
                    event.data.get("intent_output", {})
                    .get("response", {})
                    .get("speech")
                ):
                    async_dispatcher_send(
                        self.hass,
                        f"{DOMAIN}_{self.device.device_id}_intent_output",
                        event.data,
                    )

        if event.type == assist_pipeline.PipelineEventType.WAKE_WORD_END and event.data:
            output = event.data.get("wake_word_output") or {}
            if "wake_word_audio_ms" in output and "wake_word_id" not in output:
                # The app already reported this detection. Wyoming's handler
                # expects the ID from a server-side wake word detector.
                self._wake_word_detected = True
                return

        super().on_pipeline_event(event)

    @callback
    def _resolve_pipeline(self) -> str | None:
        """Use the second assistant when the second wake word started this run."""
        if self._heard_wake_word_2() and (
            pipeline_entity_id := self.device.get_assistant_2_entity_id(self.hass)
        ):
            return self._selected_pipeline_id(pipeline_entity_id)
        return super()._resolve_pipeline()

    def _selected_pipeline_id(self, entity_id: str) -> str | None:
        """Return the pipeline a pipeline select chose; None means the preferred one.

        Done here rather than with Home Assistant's own helper, which older versions lack.
        """
        state = self.hass.states.get(entity_id)
        if state is None or state.state == "preferred":
            return None
        for pipeline in async_get_pipelines(self.hass):
            if pipeline.name == state.state:
                return pipeline.id
        return None

    def _heard_wake_word_2(self) -> bool:
        """Whether the wake word that started the current run is the second one."""
        if not self._run_wake_word or not self.device.custom_settings:
            return False
        second = self.device.custom_settings.get("wake_word_2")
        if not second or str(second).casefold() == "none":
            return False
        first = self.device.custom_settings.get("wake_word")
        heard = self._run_wake_word.strip().casefold().replace("_", " ")
        second_names = self.device.get_wake_word_phrases(str(second))
        first_names = (
            self.device.get_wake_word_phrases(str(first)) if first else set()
        )
        # Both set to the same word is one wake word: the first assistant answers.
        return heard in second_names and heard not in first_names

    def _run_pipeline_once(
        self, run_pipeline: RunPipeline, wake_word_phrase: str | None = None
    ) -> None:
        """Run a pipeline once, tracking the run for TTS timeout handling."""
        self._pipeline_run_count += 1
        # A follow-up run (continued conversation) has no wake word and keeps the assistant
        # that was woken; a new wake word, spoken or not, chooses again.
        if wake_word_phrase is not None:
            self._run_wake_word = wake_word_phrase
        wake_audio, self._pending_wake_audio = self._pending_wake_audio, None
        boundary = None
        if (
            wake_audio is not None
            and self._wake_audio_active
            and (client := self._client) is not None
            and wake_word_phrase == wake_audio[0]
            and run_pipeline.start_stage == PipelineStage.ASR
            and run_pipeline.end_stage == PipelineStage.TTS
            and not run_pipeline.restart_on_end
        ):
            boundary = (client, wake_audio[1])
        self._wake_audio_run = boundary is not None

        # Wyoming schedules the accept coroutine synchronously. Only that
        # task inherits the boundary, even if HA cancels an earlier run.
        token = _WAKE_AUDIO_BOUNDARY.set(boundary)
        try:
            super()._run_pipeline_once(run_pipeline, wake_word_phrase)
        finally:
            _WAKE_AUDIO_BOUNDARY.reset(token)

    async def async_accept_pipeline_from_satellite(
        self, *args: Any, **kwargs: Any
    ) -> None:
        """Pass the negotiated boundary through to HA when supported."""
        if (boundary := _WAKE_AUDIO_BOUNDARY.get()) is not None:
            _WAKE_AUDIO_BOUNDARY.set(None)
            client, boundary_ms = boundary
            if (
                _SUPPORTS_WAKE_AUDIO
                and self._wake_audio_active
                and self._client is client
            ):
                kwargs.setdefault("wake_word_audio_ms", boundary_ms)
        await super().async_accept_pipeline_from_satellite(*args, **kwargs)

    async def _tts_timeout(
        self, timeout_seconds: float, run_loop_id: str | None
    ) -> None:
        """Force idle if the played event is missed, unless a new run has started.

        HA only guards this against the connection loop id, which does not change
        between pipeline runs. The fallback timer can therefore fire during the
        next run (e.g. continued conversation) and wrongly set the state to idle.
        """
        run_count = self._pipeline_run_count
        await asyncio.sleep(timeout_seconds + _TTS_TIMEOUT_EXTRA)

        if run_loop_id != self._run_loop_id or run_count != self._pipeline_run_count:
            return

        self.tts_response_finished()

    def _stream_tts(self, tts_result: Any) -> Coroutine[Any, Any, None]:
        """Stream TTS audio, tracking start so PipelineEnded follows AudioStart."""
        run_count = self._pipeline_run_count
        client = self._client
        self._tts_active_run = run_count
        self._tts_audio_started = False

        async def _run() -> None:
            try:
                await super(ViewAssistSatelliteEntity, self)._stream_tts(tts_result)
            finally:
                if self._tts_active_run == run_count:
                    self._tts_active_run = None
                if self._pending_pipeline_ended_run == run_count:
                    self._pending_pipeline_ended_run = None
                    if (
                        self._client is client
                        and client is not None
                        and self._pipeline_run_count == run_count
                    ):
                        await client.write_event(PipelineEnded().event())

        return _run()

    async def async_announce(self, announcement: AssistSatelliteAnnouncement) -> None:
        """Announce media on the satellite.

        Should block until the announcement is done playing.
        MSP - Fixes that Wyoming announce does not play preannounce sound
        """
        if self._client is None:
            raise ConnectionError("Satellite is not connected")

        self._run_wake_word = None  # announcements use the first assistant

        if self._ffmpeg_manager is None:
            self._ffmpeg_manager = ffmpeg.get_ffmpeg_manager(self.hass)

        if self._played_event_received is None:
            self._played_event_received = asyncio.Event()

        self._played_event_received.clear()
        await self._client.write_event(
            AudioStart(
                rate=_TTS_SAMPLE_RATE,
                width=SAMPLE_WIDTH,
                channels=SAMPLE_CHANNELS,
                timestamp=0,
            ).event()
        )

        timestamp = 0

        # Play preannounce sound if set
        if announcement.preannounce_media_id:
            preannounce_proc = await asyncio.create_subprocess_exec(
                self._ffmpeg_manager.binary,
                "-i",
                announcement.preannounce_media_id,
                "-f",
                "s16le",
                "-ac",
                str(SAMPLE_CHANNELS),
                "-ar",
                str(_TTS_SAMPLE_RATE),
                "-nostats",
                "pipe:",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                close_fds=False,  # use posix_spawn in CPython < 3.13
            )
            assert preannounce_proc.stdout is not None
            while True:
                chunk_bytes = await preannounce_proc.stdout.read(_ANNOUNCE_CHUNK_BYTES)
                if not chunk_bytes:
                    break

                chunk = AudioChunk(
                    rate=_TTS_SAMPLE_RATE,
                    width=SAMPLE_WIDTH,
                    channels=SAMPLE_CHANNELS,
                    audio=chunk_bytes,
                    timestamp=timestamp,
                )
                await self._client.write_event(chunk.event())

                timestamp += chunk.milliseconds

        try:
            # Use ffmpeg to convert to raw PCM audio with the appropriate format
            proc = await asyncio.create_subprocess_exec(
                self._ffmpeg_manager.binary,
                "-i",
                announcement.media_id,
                "-f",
                "s16le",
                "-ac",
                str(SAMPLE_CHANNELS),
                "-ar",
                str(_TTS_SAMPLE_RATE),
                "-nostats",
                "pipe:",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                close_fds=False,  # use posix_spawn in CPython < 3.13
            )
            assert proc.stdout is not None
            while True:
                chunk_bytes = await proc.stdout.read(_ANNOUNCE_CHUNK_BYTES)
                if not chunk_bytes:
                    break

                chunk = AudioChunk(
                    rate=_TTS_SAMPLE_RATE,
                    width=SAMPLE_WIDTH,
                    channels=SAMPLE_CHANNELS,
                    audio=chunk_bytes,
                    timestamp=timestamp,
                )
                await self._client.write_event(chunk.event())

                timestamp += chunk.milliseconds
        finally:
            await self._client.write_event(AudioStop().event())
            if timestamp > 0:
                # Wait the length of the audio or until we receive a played event
                audio_seconds = timestamp / 1000
                try:
                    async with asyncio.timeout(audio_seconds + 0.5):
                        await self._played_event_received.wait()
                except TimeoutError:
                    # Older satellite clients will wait longer than necessary
                    _LOGGER.debug("Did not receive played event for announcement")

    async def async_start_conversation(
        self, start_announcement: AssistSatelliteAnnouncement
    ) -> None:
        """Start a conversation from the satellite."""
        await self.async_announce(start_announcement)
        self._run_pipeline_once(
            RunPipeline(
                start_stage=PipelineStage.ASR,
                end_stage=PipelineStage.TTS,
                restart_on_end=False,
            )
        )

    def _custom_settings_changed(
        self, setting: str | None = None, value: Any = None
    ) -> None:
        """Run when device screen settings change."""
        if self._client is not None and self._client.can_write_event():
            self.config_entry.async_create_background_task(
                self.hass,
                self._async_write_settings(setting, value),
                "custom settings event",
            )

    async def _async_write_settings(
        self, setting: str | None = None, value: Any = None
    ) -> None:
        """Wait for HA to start, then create and send a settings event."""
        await self._async_wait_for_ha_started()

        if self._client is None or not self._client.can_write_event():
            return

        await self._client.write_event(
            CustomEvent(
                SETTINGS_EVENT_TYPE,
                {
                    SETTINGS_EVENT_TYPE: dict(
                        sorted(self.device.custom_settings.items())
                    )
                    if setting is None
                    else {setting: value}
                },
            ).event()
        )

    def _send_custom_action(self, command: str, payload: Any = None) -> None:
        """Send a media player command to the satellite."""
        if self._client is not None and self._client.can_write_event():
            self.config_entry.async_create_background_task(
                self.hass,
                self._client.write_event(
                    CustomEvent(
                        ACTION_EVENT_TYPE,
                        {"action": command, "payload": payload},
                    ).event()
                ),
                "media player command",
            )

    @callback
    def _handle_timer(self, *args: Any) -> None:
        """Forward timer events to view assist.

        Home Assistant calls this in one of two forms:
        * ``(event_type, timer)`` - the intent timer handler. DEPRECATED-HA: HA 2026.12 and
          earlier; replaced by the timer list in HA 2027.1.
        * ``(timer_event,)`` - a ``TimerListEvent`` from the timer list, HA 2027.1 and later.

        Custom listeners always get ``(device_id, event_type, timer)`` with an
        ``intent.TimerEventType``; on the new design ``timer`` is the timer list item.
        """
        super()._handle_timer(*args)

        if len(args) == 1:
            timer_event = args[0]
            timer = timer_event.item
            name = _TIMER_LIST_TO_INTENT.get(str(timer_event.event_type))
            if name is None and str(timer_event.event_type) == "removed":
                # A timer removed while still running is a cancellation
                if str(getattr(timer, "status", "")) in ("active", "paused"):
                    name = "CANCELLED"
            if name is None:
                return
            event_type = intent.TimerEventType[name]
        else:
            # DEPRECATED-HA (2026.12 and earlier): the intent timer handler, replaced by the
            # timer list in HA 2027.1. Remove this branch, and the two-argument form in the
            # docstring, once the hacs.json minimum is 2027.1 or later.
            event_type, timer = args

        # Send timer event to custom listeners
        async_dispatcher_send(
            self.hass,
            f"{DOMAIN}_{self.device.device_id}_timer_event",
            self.device.device_id,
            event_type,
            timer,
        )
