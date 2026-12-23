# ADR 0008: Flooding for speed, sync for reliability

**Status:** Accepted, 2026-12-23

## Context
Phones in a crowd move, disappear and lie. Routing tables would be out of date before they were
useful, and a node that advertises a good route can swallow traffic. Envelopes have no recipient field either
(ADR 0007), so there is nothing to look up in a table.

## Decision
1. **Flood** with a TTL of 7. Each node forwards an envelope once, after a random wait of up to 100 ms, to at
   most 5 random neighbours that haven't sent it the same envelope. Hearing 3 copies while waiting
   cancels the forward.
2. **Store and sync.** Nodes keep envelopes until they expire or a receipt appears. On contact, and about every
   30 s after that, neighbours exchange lists of 8-byte ID prefixes and push what the other lacks
   (epidemic routing). This repairs losses and carries messages between groups that never meet.
3. **`Router` does no I/O.** It has no threads, sockets or clock. Frames and time go in, frames come out. The app, the CLI and
   the simulator run the same class.
4. **Fragments live for one hop.** Each relay reassembles, because MTUs differ per link and deduplication
   needs the whole envelope.

Against hostile neighbours:

| Attack | Defence |
|---|---|
| Replay | The seen-list lasts until expiry; after that the envelope is rejected as expired |
| Raising the TTL | Capped at 7, and each node forwards a given envelope at most twice |
| Cutting the TTL | If a copy with a higher TTL arrives later, it is forwarded once more |
| Garbage under a real message's ID | Impossible: the ID is a hash of the content |
| Expiry far in the future | Rejected beyond 24 h plus 1 h of clock skew |
| Fragment bombs | At most 8 partial packets of 8 KB per neighbour, 30 s each |
| Filling the store | 4 MB limit; evicts from whichever neighbour filled the most |
| Flooding with junk | A byte limit per neighbour protects CPU and memory. **It does not protect the airtime.** |

The effect of each part is measured in [benchmarks.md](../benchmarks.md).

## Consequences
- \+ Works with no knowledge of the network, and any single honest path is enough.
- − Cost grows with the size of the crowd: every message visits every node it can reach.
- − The seen-list reveals to a neighbour which envelopes we have, and so a little about where we have been.
- − The store is in memory. A relay that restarts forgets other people's messages (senders keep their own).
- − Someone with many devices can still fill stores and airtime. Making that expensive needs identities or proof
  of work, and both have costs we haven't accepted.
