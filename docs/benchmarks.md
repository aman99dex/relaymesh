# Benchmarks

**These numbers come from a simulator, not from phones.** The routing code is the same `Router` class
the app runs; the radios are a model. Reproduce them with one command (about a minute of CPU time on a laptop):

```
./gradlew :sim:run
```

It rewrites the tables below. The seeds are fixed, and CI fails if the file it produces differs from this one.

## The model

| Assumption | Value |
|---|---|
| Range | 30 m, all or nothing |
| Links | Point to point, like BLE GATT connections. No broadcast. No limit on the number of connections, though real phones hold about 7. |
| Frame size | 185 bytes, plus 14 bytes of overhead |
| Radio | 100 kbit/s per node, one frame at a time, 15 ms added latency. No interference between nodes. |
| Traffic | One 512-byte envelope every 3 s between random pairs, answered by a receipt. 5 seeds × 40 messages per row (3 seeds for junk floods). |
| Time allowed | 3 minutes after the last message, except where stated |

The 100 kbit/s, 15 ms and 14 bytes are assumptions, not measurements. Treat latencies as useful for comparing
rows, not as predictions. "Sends" and "KB" include receipts, sync lists and fragment headers.

## What the numbers say

- **Store-and-forward is what makes a mesh of people useful.** In the walking crowd, flooding alone
  delivers 22%; the default delivers all of it, with a median wait of 24 s.
- **In a dense crowd, limiting fan-out matters most.** With 20 neighbours, the default makes 793 envelope
  sends per message where naive flooding makes 2,194. Jitter and suppression alone only get to 1,722.
  They are designed for broadcast radios, and GATT links aren't.
- **Sync lists are expensive.** They double the bytes in dense networks (366 KB against 177 KB at 20 neighbours).
- **The TTL costs deliveries.** Even with no loss, some pairs at most 7 hops apart don't get through: a
  copy that took a longer route arrives first with less TTL left.
- **Junk floods hurt, and we have no good answer.** One flooder in 100 nodes makes the network carry 12 times the
  traffic. The per-neighbour byte limit doesn't help, because a BLE radio is slower than the limit.
  Stricter limits of 1 and 0.5 new envelopes per second per neighbour were tried and removed. In a one-seed
  trial, delivery fell from 60% to 52% and 45%, because honest relays hit the limit too.

## Results

<!-- results: written by ./gradlew :sim:run, do not edit -->

### Hops in a line

Default configuration, no loss, 40 messages per seed from one end to the other.

| Hops | Delivered | Median | p95 | Envelope sends per message | KB sent per message |
|---|---|---|---|---|---|
| 1 | 100.0% | 0.06 s | 0.06 s | 2.0 | 0.8 |
| 2 | 100.0% | 0.18 s | 0.22 s | 4.0 | 1.6 |
| 3 | 100.0% | 0.29 s | 0.36 s | 6.0 | 2.4 |
| 4 | 100.0% | 0.40 s | 0.49 s | 8.0 | 3.2 |
| 5 | 100.0% | 0.51 s | 0.61 s | 10.0 | 4.0 |
| 6 | 100.0% | 0.62 s | 0.74 s | 12.0 | 4.8 |
| 7 | 100.0% | 0.74 s | 0.85 s | 14.0 | 5.6 |
| 8 | 0.0% | n/a | n/a | 7.0 | 4.6 |

### Density

100 nodes standing still at random positions. "Possible" is the share of sender/recipient pairs joined by a path of at most 7 hops.

| Average neighbours | Strategy | Possible | Delivered | Median | p95 | Envelope sends per message | KB sent per message |
|---|---|---|---|---|---|---|---|
| 4 | naive flood | 21.0% | 21.0% | 0.34 s | 0.66 s | 64.0 | 26.9 |
| 4 | + jitter and suppression | 21.0% | 21.0% | 0.39 s | 0.89 s | 55.5 | 24.4 |
| 4 | + fan-out of 5 | 21.0% | 21.0% | 0.42 s | 0.89 s | 54.5 | 23.9 |
| 4 | + store-and-forward (default) | 21.0% | 21.0% | 0.44 s | 1.02 s | 56.7 | 30.2 |
| 6 | naive flood | 53.0% | 49.5% | 0.50 s | 0.95 s | 256.5 | 88.5 |
| 6 | + jitter and suppression | 53.0% | 50.0% | 0.62 s | 1.23 s | 219.7 | 81.9 |
| 6 | + fan-out of 5 | 53.0% | 49.0% | 0.59 s | 1.17 s | 188.4 | 69.9 |
| 6 | + store-and-forward (default) | 53.0% | 52.0% | 0.63 s | 1.12 s | 203.5 | 95.4 |
| 8 | naive flood | 81.0% | 74.0% | 0.56 s | 1.08 s | 535.1 | 158.0 |
| 8 | + jitter and suppression | 81.0% | 77.0% | 0.72 s | 1.33 s | 439.4 | 145.3 |
| 8 | + fan-out of 5 | 81.0% | 68.0% | 0.67 s | 1.24 s | 325.9 | 106.9 |
| 8 | + store-and-forward (default) | 81.0% | 75.5% | 0.74 s | 1.33 s | 366.4 | 161.8 |
| 12 | naive flood | 99.0% | 93.5% | 0.58 s | 1.05 s | 1167.6 | 306.5 |
| 12 | + jitter and suppression | 99.0% | 96.5% | 0.76 s | 1.33 s | 947.4 | 277.0 |
| 12 | + fan-out of 5 | 99.0% | 89.5% | 0.71 s | 1.17 s | 532.4 | 152.5 |
| 12 | + store-and-forward (default) | 99.0% | 94.5% | 0.73 s | 1.31 s | 606.2 | 261.9 |
| 20 | naive flood | 100.0% | 99.5% | 0.61 s | 1.13 s | 2194.2 | 528.6 |
| 20 | + jitter and suppression | 100.0% | 100.0% | 0.73 s | 1.38 s | 1722.3 | 470.2 |
| 20 | + fan-out of 5 | 100.0% | 99.5% | 0.62 s | 1.10 s | 675.3 | 177.0 |
| 20 | + store-and-forward (default) | 100.0% | 99.5% | 0.62 s | 1.09 s | 793.0 | 366.2 |

### Frame loss

100 nodes, 8 neighbours on average. One 512-byte envelope is 4 frames, and losing any of them loses the envelope on that link.

| Loss per frame | Strategy | Delivered | Median | p95 | Envelope sends per message | KB sent per message |
|---|---|---|---|---|---|---|
| 0.0% | naive flood | 74.0% | 0.56 s | 1.08 s | 535.1 | 158.0 |
| 0.0% | + store-and-forward (default) | 75.5% | 0.74 s | 1.33 s | 366.4 | 161.8 |
| 5.0% | naive flood | 65.0% | 0.58 s | 1.10 s | 476.8 | 145.3 |
| 5.0% | + store-and-forward (default) | 72.5% | 0.73 s | 24.95 s | 347.4 | 151.8 |
| 10.0% | naive flood | 55.0% | 0.59 s | 1.19 s | 413.3 | 131.9 |
| 10.0% | + store-and-forward (default) | 66.0% | 0.82 s | 39.03 s | 333.6 | 145.1 |
| 20.0% | naive flood | 43.0% | 0.63 s | 1.13 s | 309.3 | 99.8 |
| 20.0% | + store-and-forward (default) | 60.0% | 1.11 s | 104.54 s | 289.8 | 123.8 |

### Sparse crowd on the move

40 people walking at 1.4 m/s in a field where the average person has 1.5 neighbours, so there is rarely a complete path. 15 minutes; all messages are sent in the first two.

| Strategy | Delivered | Median | p95 | Envelope sends per message | KB sent per message | Receipt came back |
|---|---|---|---|---|---|---|
| naive flood | 22.0% | 0.22 s | 0.59 s | 30.0 | 10.4 | 22.0% |
| + jitter and suppression | 22.0% | 0.24 s | 0.77 s | 25.4 | 9.1 | 21.5% |
| + fan-out of 5 | 22.0% | 0.25 s | 0.77 s | 24.1 | 8.7 | 21.5% |
| + store-and-forward (default) | 100.0% | 24.28 s | 117.34 s | 105.4 | 62.7 | 100.0% |

### Hostile relays

100 nodes, 8 neighbours on average. Hostile nodes are never the sender or recipient, and their own traffic is not counted.

| Attack | Hostile nodes | Delivered | Median | p95 | Envelope sends per message | KB sent per message |
|---|---|---|---|---|---|---|
| black hole | 0 | 75.5% | 0.74 s | 1.33 s | 366.4 | 161.8 |
| black hole | 10 | 71.0% | 0.81 s | 1.50 s | 328.0 | 144.8 |
| black hole | 30 | 53.5% | 0.75 s | 12.86 s | 202.2 | 89.9 |
| black hole | 50 | 43.5% | 0.81 s | 26.79 s | 118.7 | 52.5 |
| cuts TTL to 1 | 10 | 77.0% | 0.82 s | 1.36 s | 331.8 | 148.2 |
| cuts TTL to 1 | 30 | 78.0% | 0.84 s | 1.77 s | 219.8 | 103.7 |
| floods junk | 1 | 71.7% | 0.92 s | 33.20 s | 4593.0 | 2672.9 |
| floods junk | 3 | 71.7% | 3.60 s | 63.05 s | 8764.2 | 5085.9 |

<!-- end of results -->
