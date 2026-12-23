# Following a device to a new IP address (pairing token)

Home Assistant connects to the device (Wyoming), so the config entry stores `host` and `port`. If
the device gets a new IP address (DHCP lease change, router swap) the entry keeps trying the old
one. This is how it finds the device again when it was added by mDNS discovery.

## The token

- `APPConfig.pairingToken`: 128 random bits as hex, created the first time it is read, kept in
  SharedPreferences (`pairing_token`). It is an **identifier, not a secret**: the mDNS record is
  public and any client can ask the device for its capabilities.
- Advertised in the `_vaca._tcp` record as TXT `pairing_token` (`wyoming/Zeroconf.kt`) and reported
  in the `capabilities` event (`pairing_token`, `WyomingCapabilitiesBuilder`).
- It is separate from the `uuid` because the mDNS *name* can be changed by Android (name clash
  gives "name (2)"), and the token can be rotated later without touching anything else.

## Home Assistant (`custom_components/vaca`)

1. **Learning it.** `async_setup_entry` reads `pairing_token` from the capabilities and saves it in
   the entry data if it is missing or changed (done before the update listener is added, so it
   doesn't cause a reload). This covers new entries, entries added before this feature, and
   entries added by hand with host/port.
2. **Following it.** `VAWyomingConfigFlow.async_step_zeroconf` first looks for an entry with the
   advertised token (`_async_follow_pairing_token`):
   - same host/port: `already_configured`, nothing to do.
   - new host/port: connect to it, and only continue if it reports the same token (a stale or
     spoofed record is ignored). Then, if the *old* address still answers with the same token, two
     devices share a token (a restored backup, a cloned device): leave the entry alone and log a
     warning. Otherwise update `host`/`port` and reload the entry.
   - no entry has the token: the normal discovery flow runs, unchanged.
3. **mDNS blocked.** Nothing changes: the entry keeps its `host`/`port` and the integration connects
   exactly as before. If the address changes the entry can be corrected with Reconfigure (core's
   `async_step_reconfigure`, inherited). Entries added by hand are never moved automatically
   unless the device is also discovered by mDNS.

## Limits

- The token is public, so a device on the LAN that copies a real device's record *and* its
  capabilities can redirect the entry. This is the same trust as zeroconf discovery itself, and the
  device still only starts a satellite for the HA server it is paired with.
- HA only sees a new address when mDNS announces it, which Android NSD does on network change.
- Not done: the device telling HA its new address when mDNS is blocked (it knows HA's URL and
  holds a token). That would need an HA webhook and is a possible next step.
