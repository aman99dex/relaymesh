# ADR 0007: What relays can see, and receipts they can check

**Status:** Accepted, 2026-12-23. Makes ADR 0002 concrete.

## Context
Relays need enough information to deduplicate, expire and drop messages. Each field we give them is a
field a hostile relay can read, track or forge.

## Decision
```
version u8 | type u8 | ttl u8 | expiresAt u32 | tag 16 bytes | payload (512, 1024, 2048 or 4096 bytes)
```

- **The message ID is not sent.** It is the first 128 bits of SHA-256 over everything except the TTL. If the sender
  chose the ID, an attacker could send garbage under a real message's ID, and nodes that saw the
  garbage first would drop the real message as a duplicate.
- **No sender and no recipient.** The payload is sealed with HPKE to the recipient's Signal identity
  key, and the sender's name is inside. Every node tries to open every envelope; failing is the
  normal case.
- **The header is authenticated** as HPKE associated data, so a relay can't change the expiry without
  making the message unreadable. The TTL can't be protected, because relays have to change it.
- **Receipts are a revealed secret.** The payload contains 16 random bytes, and `tag` is their hash.
  The recipient publishes the secret in a RECEIPT envelope. The sender learns that the message
  arrived. Every relay can check the hash and delete its stored copy. Nobody else can produce it.
- **Padding is inside the sealed payload**, up to the next bucket.

## Consequences
- \+ A receipt is 39 bytes, needs no session, and can't be forged by a relay to make others drop a message.
- \+ Storage is freed as soon as a message is delivered, not when it expires.
- − Relays can link a message to its receipt, and so learn *that* and roughly *when* it was delivered.
  Someone listening in several places could locate the recipient by where the receipt started.
- − HPKE uses a long-term key. Whoever steals a phone's identity key can find out who wrote to it in
  recorded traffic. They can't read the texts, which are inside the Double Ratchet.
- − Trying to open every envelope costs CPU on every relay.
- − A short text costs at least 535 bytes on air.

## Alternatives considered
- **A recipient hint in the header** (a hash of the key, rotated daily): saves the trial decryption,
  but anyone who has seen the contact's card can follow their traffic.
- **Encrypted receipts:** relays couldn't act on them, and stored copies would live until expiry.
- **libsignal's sealed sender:** built around certificates issued by Signal's server.
