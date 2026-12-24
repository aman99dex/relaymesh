# LEARN M3: getting a message across a crowd

## 1. Flooding
Tell everyone near you; they tell everyone near them. It needs no map of the network, and it works as long as
*any* path exists. Two rules keep it from going on forever:
- **TTL:** each hop lowers a counter, and at zero the message stops.
- **Deduplication:** each phone remembers what it has seen and ignores copies.

## 2. The broadcast storm
In a crowd where everyone has 20 neighbours, one message is sent over 2,000 times in our simulation. Three brakes:
- **Jitter:** wait a random moment before forwarding. Others go first, and you hear them.
- **Suppression:** if you heard 3 copies while waiting, stay quiet.
- **Fan-out:** forward to 5 random neighbours, not all.

The first two are the textbook answer, and they barely helped: 2,194 sends became 1,722. They
were designed for radios where one transmission reaches everyone. GATT links go to one phone each. Limiting the fan-out brought it to 675, or 1,012
with the syncs described next.
**Lesson: measure the standard solution in your own conditions.**

## 3. Store-and-forward
If the recipient isn't reachable now, someone may walk towards them later. Phones keep envelopes and, when they meet,
compare lists: "Between 1 and 5, I have 1, 2, 3." "Between 1 and 5, I have 2, 4." Each hands over what the other lacks. The range matters: without it,
"4 isn't on your list" could mean that you lack it, or that your list was too long to fit. It's how
an epidemic spreads, so it's called **epidemic routing**.

In the simulated walking crowd, flooding alone delivered 22%. With store-and-forward it was 100%, after a median wait of 24 seconds.

## 4. Receipts clean up
Without them, a delivered message would be copied around until it expires. Bob publishes the
message's secret, any phone can check it against the tag, and deletes its copy.

## 5. Virtual time
`Router` never looks at a clock. It is *told* the time and says when it wants to be called again. The simulator jumps
from event to event, so 15 minutes of 40 walking people take seconds, and the same seed gives the same result to the last byte.
This style is called **sans-IO**, and it's how you test a protocol without `sleep`.

One test compares the simulator with something independent: naive flooding on a perfect static network must
deliver exactly the pairs that a graph search says are within 7 hops.

## Quiz
1. A hostile relay sends your message on with TTL 1. Why doesn't that stop it?
2. Why does "seen" have to last until the envelope expires?
3. Why evict from the neighbour that filled the most storage, instead of the oldest envelope?
4. Limiting each neighbour to one new message per second sounds like a fix for junk floods. Why did it make things worse?

<details><summary>Answers</summary>

1. When an honest copy with a higher TTL arrives later, each phone forwards it once more.
2. If it were forgotten earlier, a replayed envelope would look new and flood again. After expiry it's rejected by its date.
3. Oldest-first lets a flooder push out everyone else's mail. This way the flooder pushes out its own.
4. An honest neighbour relays for the whole crowd, so it hits the limit as well, and real messages get dropped with the junk.
</details>
