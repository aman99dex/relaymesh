# Roadmap

Each milestone ends with something that runs, a learning note in `docs/learn/`, and an ADR for every new decision.

| # | Milestone | State |
|---|---|---|
| **M0** | Identity, QR contact exchange, encrypted storage | Done |
| **M1** | 1:1 end-to-end encrypted chat | **Half done.** Sessions, envelopes and receipts work. The internet transport (Nostr relays, [ADR 0004](adr/0004-internet-nostr-webrtc.md)) is **not built** |
| **M2** | Chat over BLE, one hop | Works between two emulators, whose simulated radio has no interference, range or MTU trouble. **Not tried on real phones** |
| **M3** | Multi-hop mesh | Done over LAN and in simulation. Not tried with phones and radios. Choosing between internet and mesh waits for M1 |
| M4 | Voice notes (Codec2/Opus), then calls (WebRTC online, Wi-Fi Aware offline) | Not started |
| M5 | Hardening | Started: threat model, padding. Not started: panic wipe, reproducible build, F-Droid |
| M6 | MLS groups, Meshtastic LoRa bridge, Rust core | Not started |

## Next, in order

1. **Two, then three real phones** in a line, out of range of each other at the ends. Record latency per hop, throughput and battery drain. Nothing else
   matters as much.
2. **Noise handshake on neighbour links** (ADR 0003), so that listeners can't read sync lists.
3. **Rotate the BLE advertisement number** together with the radio address.
4. **Block and remove contacts**, and session recovery after one side loses its database.
5. **Java 21**, to follow current libsignal releases.
6. **Nostr transport.**

## Measure everything

Simulated results are in [benchmarks.md](benchmarks.md). Still to measure on hardware: latency per hop, delivery over N hops, and
battery drain per hour while relaying.
