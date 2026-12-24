# :sendspin

Native [Sendspin](https://www.sendspin-audio.com/) player support. The protocol, clock sync, FLAC/Opus
decoding and playback scheduling come from [sendspin-cpp](https://github.com/Sendspin/sendspin-cpp)
(player, metadata, controller and colour roles), pinned in `src/main/cpp/CMakeLists.txt`. `sendspin_jni.cpp` is the JNI bridge and
`NativeSendspin.kt` its Kotlin surface. The app side lives in
`app/.../sendspin/` (audio output, player session, mDNS advertiser, manager).

## Build

The first native build fetches sendspin-cpp and its dependencies with CMake `FetchContent`, so it needs
`git` and network access. `arm64-v8a`, `armeabi-v7a` and `x86_64` are built, matching `:app`.

## Third-party licenses

Fetched at build time and linked into `libsendspin_jni.so`:

- sendspin-cpp — Apache-2.0
- ArduinoJson — MIT
- micro-flac, micro-opus (libopus, libFLAC) — Apache-2.0 / BSD-3-Clause
- IXWebSocket — BSD-3-Clause

## Protocol version

The pinned sendspin-cpp (v0.8.0) speaks the plaintext Sendspin protocol: it has no Noise encryption
or pairing, so Music Assistant reports the device as connected in legacy mode. v0.9.0 and later add
encryption and pairing; moving to one means a bridge change (a persistence provider for the device
key and paired-server records, and the pairing callbacks).

## Preferred server

The preferred server is chosen by the **server id** in its hello (`sendspin_preferred_server` =
`id:<server id>`). The id is the same whatever address the server connects from (LAN, VPN such as
Tailscale, NAT, a container), so the connection no longer depends on an IP address. Any other server
is disconnected right after its hello; Auto (blank) accepts any server.

- The bridge reports every server whose hello arrives (`onServerSeen`: id, name, address if known,
  accepted or refused), including refused ones. `SendspinPlayer` keeps the latest ten
  (`sendspin_seen_servers`) and sends them to Home Assistant in the capabilities (`sendspin_servers`),
  which offers them by name in the "Sendspin Music Assistant Server" select. A server therefore appears
  there after it has connected once; leave the select on Auto until then.
- The address a server last connected from is only a hint for connecting out to it
  (`ws://<ip>:8927/sendspin`, `connect_to` with backoff); it never decides who is accepted.
- An older setting is the server's web URL (e.g. `http://192.168.200.240:8095`), which limits the
  device to that address (a hostname is resolved off the main thread and re-checked every 60 s; the
  peer address of the inbound socket is used to tell servers apart, and an ambiguous server is refused).
  As soon as such a server is accepted its id is known, so the device changes the setting to
  `id:<server id>` itself and sends that to Home Assistant, whose select then follows.
- The id is public (it is in the hello), like the pairing token: it identifies a server, it doesn't
  authenticate it. Sendspin 0.9+ pairing would.

The Sendspin port assumed for connecting out is 8927 (`SendspinPlayer.SERVER_SENDSPIN_PORT`).
