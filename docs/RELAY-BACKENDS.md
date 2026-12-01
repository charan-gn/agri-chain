# Relay backends: Wi-Fi, Bluetooth, SMS and LoRa

AgriChain v3 carries one client-signed envelope per message. The ledger is the
only orderer; the relay never changes signed bytes. The wire format is defined
in `contracts/MESSAGE_SPEC.md` (message <= 198 bytes, envelope <= 199 bytes,
big-endian, P-256 raw `r||s`).

| Transport | Link | Framing | File |
|-----------|------|---------|------|
| Wi-Fi | NSD `_agrimesh._tcp` + TCP | 4-byte length prefix | `WifiTransport.kt` |
| Bluetooth LE | GATT service + characteristic | 14-byte `AB` header + chunks | `BleV3Codec.kt`, `BleTransport.kt` |
| GSM SMS | configured gateway phone | `AM1:` chunks, CRC-checked | `SmsV3Codec.kt`, `SmsTransport.kt` |
| Meshtastic LoRa | private portnum 257 | `LM1:` frames, <= 231 bytes | `LoRaV3Codec.kt`, `LoRaTransport.kt` |

SMS and LoRa are optional. Wi-Fi and BLE are attached together whenever the
relay service runs; the Settings screen shows the BLE switch checked and
disabled because there is no longer a one-radio selector. The stored
`bleEnabled` value is kept only for compatibility.

## Relay core

`RelayCore` is the radio-independent router:

- `Transport` is the seam. Each transport reports its links and delivers
  inbound envelopes with a link id and transport id.
- One seen-set (10k msgIds / 24 hours) is shared across radios. An envelope that
  arrives over Wi-Fi and then BLE is processed once and relayed once.
- `originate`, relayed traffic and ledger injections fan out to every attached
  transport. A sparse mesh sends per link and excludes only the arrival link; a
  mesh with five or more links sends one broadcast per transport and clamps the
  TTL to 5.
- Pending state is capped at 500 entries; relayed entries expire after 72 hours
  and are evicted first. Own uplinks are never evicted or expired, and are
  re-offered whenever a new link appears.
- Ledger-signed receipts, notices, price tables and beacons are verified with
  the pinned ledger key before injection, then flooded over every radio.

`RelayRuntime` owns the process-wide core and the foreground
`RelayService`; activities only read snapshots and call `originate`. The
service keeps the gateway loop and outbox alive while the screen is off.

## Gateway and ledger discovery

`GatewayLoop` is independent of the radios. It posts whole envelopes to
`POST /v3/messages`, pulls `POST /v3/outbox/pull` for the local actors, and
injects ledger-signed messages into the relay. A phone with no peer can still
reach the ledger over HTTP, and a phone with no internet still relays locally
and drains later.

`LedgerDiscovery` probes:

1. the saved host,
2. `http://127.0.0.1:8000` (USB `adb reverse`),
3. `http://10.0.2.2:8000` (emulator),
4. a UDP broadcast to `255.255.255.255:8100` that `ledger/discovery.py` answers.

A candidate is accepted only when `GET /health` returns `{"ok":true,"version":3}`
so an unrelated web server is not mistaken for a ledger. The relay discovers
on start and rechecks every 25 seconds. A changed host is saved and swapped
into the live HTTP client without restarting the radios only when
`GET /v3/ledger` returns the already pinned key; an unknown host or a different
key is discarded, so the previous host stays live and saved. The ledger key is
trust-on-first-use: use
**Fetch and pin ledger key** in Settings when deliberately moving a phone to a
different ledger.

The Wi-Fi relay and SMS/LoRa gateway share the same store-and-forward rules:
dedupe by `msgId`, TTL passed unchanged except for the dense-mesh cap, and
signed ACKs clear only messages actually sent to that peer.

## Clean-room provenance

The BLE link layer and flood-control policy were informed by BitChat, but no
BitChat code, Noise session, Curve25519 identity or binary packet was copied;
the wire formats are intentionally incompatible. Wi-Fi discovery/TCP framing
was informed by the offline mesh-chat sample. AgriChain traffic is event flood
+ signed ACK over its own v3 envelopes.

Not ported: CoreBluetooth, Noise/Ed25519, packet padding, source routing and
topology neighbour claims.

## Device checks (pending)

- Two phones on one Wi-Fi LAN: confirm peers appear and messages flow.
- Two phones with Bluetooth only: confirm BLE peers appear and messages flow.
- Both radios present: confirm both transports appear in the relay snapshot and
  a single `msgId` arriving on both is relayed once.
- With the ledger running: confirm the app finds the host without a manual URL
  and that receipts and notices arrive over both meshes.
- SMS and LoRa: confirm with a configured gateway phone and 865-867 MHz
  Meshtastic boards (India region).
- Pull `adb logcat -s AgriMesh` and quote it before marking any check done.
