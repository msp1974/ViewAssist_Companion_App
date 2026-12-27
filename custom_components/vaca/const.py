"""Constants for the Wyoming integration."""

DOMAIN = "vaca"
MIN_APK_VERSION = "0.14.2"

CONF_HA_URL = "ha_url"
CONF_PAIRING_TOKEN = "pairing_token"
CONF_IMMICH_URL = "immich_url"
CONF_IMMICH_ALBUM = "immich_album"
CONF_IMMICH_API_KEY = "immich_api_key"

SAMPLE_RATE = 16000
SAMPLE_WIDTH = 2
SAMPLE_CHANNELS = 1

# For multi-speaker voices, this is the name of the selected speaker.
ATTR_SPEAKER = "speaker"

CONF_DEFAULT_DASHBOARD = "default_dashboard"

SERVICE_SEND_EVENT = "send_event"
ATTR_EVENT_NAME = "event_name"
ATTR_EVENT_VALUE = "event_value"
SEND_EVENT_NAMES = [
    "navigate",
    "alarm",
    "toast-message",
    "refresh",
    "wake",
    "interrupt",
    "get-logs",
]

INTENT_EVENT = f"{DOMAIN}_intent_event"

URL_BASE = DOMAIN
CUSTOM_PATH = "custom"
LOGS_PATH = "logs"
MWW_PATH = "microwakeword"
OWW_PATH = "openwakeword"
WW_SOUNDS_PATH = "wakeword_sounds"
ALARMS_PATH = "alarms"
# VACA app APKs for devices that cannot reach GitHub: served at /vaca/custom/apk/<file>
APK_PATH = "apk"
SUB_DIRS = [MWW_PATH, OWW_PATH, WW_SOUNDS_PATH, ALARMS_PATH, APK_PATH]
