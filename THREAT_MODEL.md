# Threat model

RelayMesh is a student-sized project that **has had no security audit**. Don't rely on it where being
found out would hurt you. This page says what it tries to protect, how, and where it falls short.

## What we protect

| Asset | From whom |
|---|---|
| Message text | Everyone except the two people talking |
| Who is talking to whom | Relays, and anyone listening to the radio |
| Keys and history on the phone | Someone who copies the storage |
| Delivery | Relays that drop, delay, alter or replay |

## Who we assume is out there

1. **A hostile relay.** Any neighbour can be one. It can drop, delay, copy, change, replay and invent traffic, and
   can run many devices.
2. **A radio listener** nearby, or on the same Wi-Fi. Sees what a relay sees.
3. **A hostile contact.** You added them, so they know your card.
4. **A thief** with a locked phone.

Out of scope: malware on the phone, a thief with an unlocked phone, Android or libsignal vulnerabilities, radio jamming.

## What holds, and what checks it

| Attack | Why it fails | Checked by |
|---|---|---|
| Read a message | PQXDH and Double Ratchet from libsignal, then HPKE | `relay never sees plaintext, names or keys`; the demo searches a relay's raw traffic |
| Read old messages after stealing current keys | Ratchet keys are deleted after use; so are prekeys | `prekeys are used once and then deleted`; the ratchet itself is libsignal's |
| Record now, decrypt with a quantum computer later | Text: Kyber-1024 in the key agreement and in the ratchet. **Not sender identity**, see below | Sessions without it are refused (`hasSenderChain(1.0)`) |
| Swap keys during contact exchange | The card is signed and both people compare fingerprints. If they skip the comparison, this attack works | `card with swapped Signal key is rejected` |
| Pretend to be another contact | Hellos are signed by the root key; messages authenticate through the session | `a contact cannot impersonate another contact` |
| Alter a message or its expiry | Authenticated encryption, with the header as associated data | `tampered envelopes are ignored…` |
| Show a message twice by replaying it | The ratchet rejects reused keys; message IDs are remembered too | `a replay after the router forgot it…` |
| Forge a delivery receipt | Needs a secret from inside the message | `forged receipt is rejected` |
| Crash a node with malformed bytes | Decoders check sizes and return null | Fixed-seed fuzz tests in `WireTest` and `RouterTest` |
| Exhaust memory or threads | Limits per link on queued frames and fragments, per address on bytes, and in total on storage, remembered IDs, links and dials. Only messages the user wrote are outside the storage and ID limits; receipts and answers to hellos are not. A LAN neighbour that sends too fast is made to wait; BLE frames are dropped | `a neighbour that sends faster than we work has to wait`, `reassembler memory stays bounded…`, `made-up receipts cannot fill the memory`, `a contact cannot fill the memory with our receipts` (and `…hellos`), `fake beacons cannot start many threads` |
| Push our own unsent mail out of the store | Our own mail is never evicted | `our own mail stays even when…` |
| Crash the app with a crafted contact code | The key inside is tried out before the card is accepted | `a signed card with an unusable Signal key is rejected` |
| Trigger large answers with tiny requests | Per address and 15 s: at most 64 KB of answers to sync lists, and 8 lists of our own | `asking for a sync again and again…`, `reconnecting does not draw sync lists without end` |
| Block a message by sending garbage under its ID | IDs are hashes of the content | `garbage cannot take a real message's place…` |
| Copy the storage of a locked phone | SQLCipher, with a key sealed by the Android Keystore | By design; not tested against forensic tools |

## What does not hold

**Metadata**
- **Your first hop can guess that you wrote a message.** It arrives from you with the full TTL. We don't add
  cover traffic or random delays at the origin.
- **Receipts show where the recipient is.** A receipt starts at the recipient and can be linked to the message.
  Listeners in several places could trace both ends of a conversation.
- **Hellos have a recognisable size** (2 KB, like a first message), so "these two just became contacts" may be visible.
- **A stolen identity key exposes past senders.** The outer HPKE layer has no forward secrecy and isn't post-quantum.
  Texts stay safe.
- **Bluetooth tracking.** Android rotates the radio address, but our advertisement contains a random number that
  stays the same until the service restarts, so a listener can follow a phone across address changes. The
  service UUID also tells everyone nearby that you run RelayMesh.
- **Neighbour links are not encrypted.** ADR 0003 plans Noise for them. Until then a listener can read the
  sync lists, which show which envelopes two phones hold.

**Availability**
- **Junk floods work.** Nothing tells a relay which envelopes are junk. In simulation, one flooder among 100
  nodes makes the others send 11 times as many envelopes and 15 times as many bytes.
- **A flooder that keeps changing its address can push other people's mail out of a relay.** Storage and byte limits are counted
  per Bluetooth or IP address, the only name a neighbour has. One address evicts its own junk first. But BLE addresses are made to
  rotate, and each new one starts with fresh limits. Only our own mail is safe from this.
- **One device can take all 32 LAN connections**, or the 8 dials that discovery may have in progress, and keep others out.
- **Relays can drop everything.** In simulation, delivery falls from 81% to 55% when 30 of 100 nodes do.
- **A contact can burn your battery** with valid messages. There is no way to block or remove a contact yet.

**On the phone**
- There is no app lock, panic wipe or disappearing messages.
- An identity can't be moved to another phone or revoked. A lost phone means a new identity.
- The CLI node stores its keys **unencrypted**.

## Compared with others

| | RelayMesh | Signal | Briar |
|---|---|---|---|
| Works without internet | Yes, through strangers' phones | No | Yes, through contacts only |
| Text encryption | libsignal | libsignal | Its own protocols, audited |
| Who relays | Anyone. More reach, more exposure | Signal's servers | Only people you added, so strangers can't flood or observe |
| Hides who talks to whom | From relays, not from someone watching many places | Partly, from its servers | Tor for internet traffic |
| Audited | **No** | Yes | Yes |
| Multiple devices, groups, backups | No | Yes | Groups |

If you need this kind of app today, use Briar.
