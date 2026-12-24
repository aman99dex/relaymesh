# ADR 0009: Transports provide links to neighbours, over LAN and BLE

**Status:** Accepted, 2026-12-23. Refines the `Transport` interface sketched in ADR 0002.

## Context
ADR 0002 planned `send(bytes)`, `incoming: Flow<bytes>` and `isAvailable`. Building the router showed that this isn't
enough: rate limits, fragment buffers, "who already has this" and sync lists all exist *per neighbour*. A transport
that hides its neighbours makes all four impossible.

## Decision
- A `Transport` reports `onUp(link)`, `onFrame(link, bytes)` and `onDown(link)`. A `Link` has an MTU and a
  `send` that never blocks and may drop frames when its queue is full; the next sync repairs that.
- **LAN:** TCP with length-prefixed frames. Neighbours are found by UDP broadcast on every interface, or by address.
- **BLE:** each phone advertises, scans, and is GATT server and client at once. Writes without response one way,
  notifications the other way, one operation in flight. Of two phones, the one with the lower random number dials.
- Neither link is encrypted yet. The Noise handshake from ADR 0003 is still to do; what its absence exposes is in the
  [threat model](../../THREAT_MODEL.md).
- LAN was built first, because it can be tested with ordinary processes, in CI, and between an emulator and a PC.

## Consequences
- \+ The multi-hop demo runs on one laptop with real processes and real sockets.
- \+ A new radio is one class. `Router` and `Messenger` don't change.
- − TCP hides losses that BLE would show, so the LAN demo says nothing about radio behaviour.
- − Networks that block broadcast need an address typed in. mDNS would face the same block.

- − A phone reachable over both radios is two neighbours, and gets everything twice. Deduplication hides it; only bandwidth is lost.
  Recognising it needs the authenticated handshake that Noise will bring.

## Alternatives considered
- **Google Nearby Connections:** solves discovery on both radios, but needs Play Services and its source is closed.
- **BLE advertisements only, without connections:** no connection limits and a true broadcast, but at most a few
  hundred bytes per packet and no delivery feedback. An envelope of 535 bytes doesn't fit well.
- **L2CAP channels:** faster than GATT, but need Android 10; we support 8.
