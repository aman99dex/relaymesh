# LEARN M1: sessions, prekeys and the sealed envelope

## 1. Why one shared key isn't enough
Two people could agree on a key once and use it forever. Then stealing that key opens every message,
past and future. The **Double Ratchet** changes the key for every message:

- A **hash ratchet** turns key 5 into key 6 and deletes key 5. You can go forward, never back. That is
  *forward secrecy*: today's phone can't open last month's messages.
- A **Diffie-Hellman ratchet** mixes in fresh random keys whenever the conversation changes direction.
  That is *post-compromise security*: a thief who copied your keys is locked out again after a reply.

libsignal does all of this. Our code calls `encrypt` and `decrypt` and stores the bytes it is given
(`SignalStore.kt`). Nothing in this repo computes a ratchet step.

## 2. Prekeys: agreeing on a key with someone who is asleep
A normal key agreement needs both sides online. **PQXDH** lets Bob prepare his half in advance: he publishes
public keys (prekeys), and Alice finishes the calculation whenever she likes. It mixes in a Kyber key, so
that recording traffic today and breaking elliptic curves with a quantum computer later isn't enough.

Signal keeps prekeys on a server. We have none, so each phone sends its prekeys in a **hello** envelope
after you scan a card (`Sessions.hello`).

```
Alice scans Bob ── hello (Alice's prekeys, "send me yours") ──▶ Bob (ignored until he scans Alice)
Bob scans Alice ── hello (Bob's prekeys, "send me yours")  ──▶ Alice: session ready
                ◀── hello (Alice's prekeys) ──                  Bob: session ready
```

**Try it:** run the test `messages written before keys arrive are sent once they do`, then change
`addContact` so it doesn't send a hello, and see which tests fail.

## 3. Two layers, two jobs
```
Envelope: version | type | TTL | expiry | tag | payload      ← relays read this
  └─ HPKE to Bob: receipt secret | kind | "from Alice" | padding      ← hides who is talking
       └─ Double Ratchet message                                      ← protects the text
```
If you only had the inner layer, relays would see who writes to whom. If you only had the outer one,
stealing Bob's long-term key would open everything he ever received.

## 4. The commit order matters
Each encryption uses up a key. `Messenger.commit` saves the new ratchet state *and* the envelope in one
database transaction, and sends only after that:

- Send first, then save: a crash in between makes the phone reuse a message key. That breaks the cipher.
- Acknowledge first, then save: a crash loses a message the sender believes was delivered.

## 5. An ID you compute instead of believe
The envelope has no ID field. The ID is a hash of the content. Suppose it were a field: an attacker who
sees message `42` go by sends garbage labelled `42` around the crowd faster, and every phone drops the real one as a
duplicate. When the ID is a hash, different content always has a different ID.

## Quiz
1. Why must Bob delete a prekey's private half after its first use?
2. A relay raises the expiry of an envelope. What happens at the recipient?
3. Alice's phone crashes right after the database commit but before the envelope is sent. Is the message lost?
4. Why does the receipt secret work as proof of delivery, although it isn't signed?

<details><summary>Answers</summary>

1. If he kept it, someone who stole his phone later could redo the key agreement and open the first messages.
2. Opening fails: the header is authenticated data for HPKE. To the network it's a new envelope that nobody can open.
3. No. The outbox still has the envelope, and `Messenger.start` puts it back into the mesh.
4. Only someone who opened the payload has seen the secret, and only Bob can open it. (Alice knows it too, but she has nobody to fool except herself.)
</details>
