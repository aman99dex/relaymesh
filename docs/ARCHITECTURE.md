# Architecture

```mermaid
flowchart TB
  subgraph app["app/ (Android)"]
    UI["Compose UI<br/>contacts, chat"]
    DB[("SQLCipher database<br/>history + protocol state")]
    BLE["BleTransport"]
  end
  subgraph node["node/ (JVM CLI)"]
    CLI["commands, demo"]
    FS[("FileStore")]
  end
  subgraph core["core/ (pure Kotlin)"]
    M["Messenger<br/>contacts, outbox, receipts"]
    S["Sessions<br/>libsignal: PQXDH + Double Ratchet"]
    SEAL["Seal<br/>HPKE + padding"]
    R["Router<br/>flood, dedup, store and sync"]
    F["Fragments"]
    LAN["LanTransport"]
  end
  SIM["sim/<br/>virtual radios"]
  UI --> M
  CLI --> M
  M --> S --> SEAL --> R --> F
  F --> LAN
  F --> BLE
  M -.->|KeyValueStore| DB
  M -.->|KeyValueStore| FS
  SIM --> R
```

## The one rule

**A message is encrypted into an envelope before any transport sees it.** Transports move opaque bytes and
nothing else. The same message can travel over Wi-Fi, over a stranger's phone, or later over LoRa, and
every one of those paths is equally untrusted.

## Modules

| Module | Contains | Runs on |
|---|---|---|
| `core/` | Identity, sessions, envelopes, routing, the LAN transport. No Android imports | Android and any JVM |
| `app/` | UI, Keystore, database, BLE, foreground service | Android 8+ |
| `node/` | Command-line node and the three-process demo | JVM 17 |
| `sim/` | Simulated radios in virtual time, driving the real `Router` | JVM 17 |

## Life of a message

```mermaid
sequenceDiagram
  participant A as Alice
  participant B as Bob (stranger)
  participant C as Carol
  Note over A: one transaction: advance ratchet,<br/>seal, save to outbox
  A->>B: DATA envelope, TTL 7
  Note over B: can't open it.<br/>Stores it, waits up to 100 ms
  Note over B,C: Carol may only appear hours later
  B->>C: DATA envelope, TTL 6
  Note over C: one transaction: open, decrypt,<br/>save to history
  C->>B: RECEIPT (the secret from inside)
  Note over B: hash matches the tag:<br/>deletes its copy
  B->>A: RECEIPT
  Note over A: Delivered
```

## Bytes on the wire

```
Frame     packetNo u16 | index u8 | count u8 | data                     one link's MTU
Packet    1 | envelope      or      2 | from i64 | to i64 | (ID prefix i64, ttl u8)*      at most 8 KB
Envelope  version u8 | type u8 | ttl u8 | expiresAt u32 | tag 16 | payload
  DATA      payload = HPKE(secret 16 | kind u8 | sender 32 | length u16 | body | padding), 512 to 4096 bytes
  RECEIPT   payload = secret 16
Body      hello: prekey bundle + Ed25519 signature      or      libsignal message
Text      message ID 16 | written at u64 | UTF-8
```

Integers are big endian. `Envelope.kt`, `Fragments.kt` and `Sessions.kt` are the reference.

## Threads

`MeshNode` runs the router and the messenger on one thread. Transports call in from their own threads and only post
to it. `Router` and `Messenger` therefore need no locks, and the simulator can run them without threads at all.

## Where data lives

Everything stays on the device. Nothing is stored on a server.

| Data | Where | Protected by |
|---|---|---|
| Identity private key | `files/identity.key` | AES-256-GCM, using a Keystore master key that can't be exported (StrongBox when available) |
| Messages, contacts, sessions, prekeys, outbox | `databases/relaymesh.db` | SQLCipher (whole-file AES-256); its random key is sealed the same way |
| Other people's envelopes | Memory, at most 4 MB | They're sealed. Lost on restart |
| Display name, LAN address | SharedPreferences | Not secret |
| Backups | None | `allowBackup=false` + data-extraction rules |
| CLI node: everything | `--data` directory | **Nothing.** It is a test tool |

See the decision records in [`adr/`](adr) for why each choice was made, the [`learn/`](learn) notes for the concepts,
and the [threat model](../THREAT_MODEL.md) for what an attacker can still do.
