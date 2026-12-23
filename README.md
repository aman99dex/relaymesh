# RelayMesh: an encrypted Android messenger that hops from phone to phone

[![CI](https://github.com/aman99dex/relaymesh/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/aman99dex/relaymesh/actions/workflows/ci.yml)
[![BLE](https://github.com/aman99dex/relaymesh/actions/workflows/ble.yml/badge.svg?branch=main)](https://github.com/aman99dex/relaymesh/actions/workflows/ble.yml)

RelayMesh sends end-to-end encrypted messages without internet, accounts or servers. If the person you're writing
to is out of range, other phones carry the message towards them. Those phones can't read it, and can't
see who wrote it or who it's for.

```mermaid
flowchart LR
  A["Alice<br/>writes"] -- "sealed envelope" --> B["Bob, a stranger<br/>stores it, can't open it"]
  B -. "minutes or hours later" .-> C["Carol<br/>reads"]
  C -- "receipt" --> B -- "receipt" --> A
```

![Two emulators chatting over simulated Bluetooth](docs/images/two-phones-ble.png)

*Two Android emulators with Wi-Fi off, chatting over the emulator's simulated Bluetooth. Pictures taken by the CI test.*

It's a personal project. It has **not been audited** and has **never run on physical phones**. If you need such an app
today, use [Briar](https://briarproject.org).

## What works

| Part | State | Evidence |
|---|---|---|
| Identity, signed QR contact cards, encrypted storage | Works | Unit tests; device tests on an emulator |
| Sessions with libsignal (PQXDH, Double Ratchet with post-quantum keys) | Works | [`MessengerTest`](core/src/test/kotlin/io/github/aman99dex/relaymesh/core/MessengerTest.kt) |
| Multi-hop relaying, store-and-forward, receipts | Works over LAN | Three processes, and three containers on two isolated networks, in CI |
| Android app: contacts, chat, delivery states | Works on an emulator | [`ChatOnDeviceTest`](app/src/androidTest/kotlin/io/github/aman99dex/relaymesh/ChatOnDeviceTest.kt) chats through a relay over TCP, in CI |
| App to a desktop process, through a second process | Works on an emulator | [`phone-and-desktop.sh`](demo/phone-and-desktop.sh), in CI |
| Bluetooth LE, one hop | Works between two emulators. **Never tried on real radios** | [`two-phones.sh`](demo/two-phones.sh), in CI, with Wi-Fi off |
| Crowds of 40 to 100 nodes, movement, loss, attackers | **Simulated only** | [benchmarks](docs/benchmarks.md) |
| Battery use, range, throughput on real radios | Not measured | |
| Encryption of neighbour links (Noise) | Not built | Message contents don't depend on it; [some metadata does](THREAT_MODEL.md) |
| Internet transport (Nostr), Wi-Fi Aware, voice, groups, several devices per person | Not built | [Roadmap](docs/ROADMAP.md) |

## See it run

Needs JDK 17 and nothing else. The first run also downloads and compiles, so give it a few minutes.

```
./gradlew :node:demo
```

This starts Alice, Bob and Carol as separate processes. Alice and Carol can only reach Bob. Shortened output:

```
[3] Alice writes to Carol. The only way there is through Bob.
     carol> RECV alice: meet at the north gate  (276 ms after it was written)
     alice> STATUS c6c6e7b5-… DELIVERED
[4] Carol's process is killed. Alice writes anyway, then Alice's process is killed as well.
[5] Only Bob is left, carrying a message he can't read. Carol comes back; Alice stays off.
     carol> RECV alice: gate closed, use the south one  (3687 ms after it was written)
[7] Looking for anything readable in the raw bytes Bob received.
     13012 bytes captured; none of these appear: message 1, message 2, "alice", "carol", …
PASS
```

With Docker, Alice and Carol sit on networks that have no route to each other, and the script checks that first:

```
./gradlew :node:installDist && demo/docker-demo.sh
```

To type messages yourself, run `node/build/install/relaymesh/bin/relaymesh --name alice --listen 7001 --discover` on two computers on
the same Wi-Fi. Then use `card`, `add CARD` and `msg NAME TEXT`.

## Numbers

From the simulator, which runs the app's own routing code over modelled radios (30 m range, 100 kbit/s, 185-byte frames).
`./gradlew :sim:run` reproduces them exactly, and CI checks that it does.

| 40 people walking, 1.5 neighbours on average | Delivered | Median wait |
|---|---|---|
| Naive flooding | 22% | 0.2 s |
| RelayMesh | 100% | 24 s |

| 100 people standing, 20 neighbours on average | Delivered | Sends per message |
|---|---|---|
| Naive flooding | 99.5% | 2,194 |
| RelayMesh | 100% | 1,012 |

**A phone can't hold 20 Bluetooth connections; about 7 is the limit.** The second table shows how the routing behaves in a dense network, not what
phones would do in one. With 8 neighbours, which is closer to real, 81% get through. That's every pair within the 7-hop limit, and no more.
One device flooding junk makes the others send 11 times as many envelopes and 15 times as many bytes. [All results and assumptions](docs/benchmarks.md).

## How it works

- **Contact exchange.** You scan each other's QR code. It holds an Ed25519 identity key, a Signal identity key and your name, signed.
- **Sessions.** Prekeys don't fit in a readable QR code, so phones send them through the mesh, and Signal's protocol takes over from there.
- **Envelopes.** Each message is padded, then sealed to the recipient. It has no sender, no recipient and no ID on the outside.
- **Routing.** Limited flooding for speed. Neighbours also compare what they hold every 30 seconds or so, which repairs losses and
  carries messages between groups that never meet.
- **Receipts.** Carol publishes a secret from inside the message. Relays check it against the envelope and delete their copies.

The reasoning, including what was rejected: [architecture](docs/ARCHITECTURE.md), [decision records](docs/adr),
[threat model](THREAT_MODEL.md). What went wrong along the way: [WHAT_BROKE](docs/WHAT_BROKE.md).

**Where it's weaker than Signal and Briar:** relays can link a message to its receipt; the first hop can guess the author; there is one
device per person, with no way to recover it; and strangers relay for each other, so they can observe and flood. Briar avoids the last one by
only connecting contacts.

## Run the app

Download `relaymesh-debug-apk` from a [CI run](https://github.com/aman99dex/relaymesh/actions), or build it with JDK 17 and the Android SDK:

```
./gradlew :app:installDebug
```

Both people scan each other's code. Phones on the same Wi-Fi, or in Bluetooth range, connect on their own. An emulator can't receive broadcasts
from your computer; use "Connect to an address" with `10.0.2.2:PORT` to reach a node running there.

Android screenshots of the app come out black on purpose (`FLAG_SECURE`).

**Have two Android phones?** This runs the Bluetooth test on them (it reinstalls the app and turns Wi-Fi off meanwhile):

```
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
demo/two-phones.sh SERIAL_A SERIAL_B
```

## Tests

```
./gradlew :core:test :sim:test                # protocol, hostile input, fuzzing, real libsignal; no device needed
./gradlew :app:connectedDebugAndroidTest      # needs an emulator or phone
```

## More

- [Learning notes](docs/learn): the ideas behind each milestone, with quizzes
- [Transport research](RESEARCH.md): BLE, Wi-Fi Aware, LoRa, and whether calls are possible
- [Decentralised-P2P-File-Sharing](https://github.com/aman99dex/Decentralised-P2P-File-Sharing): a related project in Go

AGPL-3.0, because libsignal is. See [ADR 0005](docs/adr/0005-license-agpl.md).
