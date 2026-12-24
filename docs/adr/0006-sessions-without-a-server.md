# ADR 0006: libsignal sessions with prekeys exchanged over the mesh

**Status:** Accepted, 2026-12-23. Implements the "1:1 sessions" row of ADR 0003.

## Context
Signal's key agreement (PQXDH) needs the recipient's prekey bundle before the first message. Signal
fetches it from a server. We have no server, and the two phones may never be online together.

The obvious place for the bundle is the contact QR code. It doesn't fit: a Kyber-1024 public key is
1,569 bytes, so the whole card would be about 2,500 characters. That is close to the 2,953-byte limit of
the largest QR code, which phone cameras read badly.

## Decision
- **The card carries keys that don't change:** the Ed25519 root key and the Signal identity key,
  signed by the root key (`relaymesh:2:…`). Comparing one fingerprint therefore covers every session.
- **A `hello` carries the bundle.** Adding a contact sends them an ordinary sealed envelope with a
  prekey, a signed prekey and a Kyber prekey, signed by the root key over the recipient's root key too.
  If we lack the contact's bundle, the hello asks for one back.
- **Each bundle is for one contact and one use.** Its private keys are deleted when the first message
  arrives.
- **A hello never replaces a working session,** so replaying an old one does nothing.
- **Both people must add each other.** Envelopes from anyone else are dropped without a receipt.
- **Only post-quantum sessions count as sessions** (`hasSenderChain(1.0)`): there are no old clients to
  support.
- **libsignal is pinned to 0.96.4** from Signal's own Maven repository. It is the last release
  that runs on Java 17; 0.97 and later need Java 21. Signal stopped publishing to Maven Central after 0.86.5.
  The `libsignal-client` jar contains native libraries for Linux x64, macOS and Windows x64, so
  `core/` tests run the real thing on a PC.

## Consequences
- \+ Every session starts with one-time prekeys. Signal falls back to reusable ones when a user's supply
  on the server runs out.
- \+ No trust-on-first-use: a contact's Signal key is known, and signed, before the first message.
- − The first message waits for the hello to arrive. Until then the UI says "Waiting for their keys".
- − One phone per identity. There is no device list and no way to move an identity to a new phone.
- − If one side loses its session database but keeps its card, the pair can't recover without
  code we haven't written: the healthy side ignores the new hello.
- − The version pin is a security debt. Moving to Java 21 is the way out.

## Alternatives considered
- **X25519 prekeys in the card, Kyber later:** a smaller QR code, but the first messages would not be
  post-quantum, and it is a protocol of our own instead of PQXDH.
- **Several QR codes in sequence:** works in person only, and the bundle would be reused by everyone
  who saw the code.
- **A hand-written ratchet:** rejected in ADR 0003.
