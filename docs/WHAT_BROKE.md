# What broke

Real problems from building this, with their causes. Newest last.

## 1. "No session" right after creating a session
Every test that sent a message failed with `NoSessionException`, though the session had just been stored.

**Cause:** libsignal's two main classes take the same two addresses in opposite order.
`SessionBuilder(store, remote, local)`, but `SessionCipher(store, local, remote)`. Both are of type
`SignalProtocolAddress`, so the compiler had nothing to say. We were asking for a session with ourselves.

**Fix:** one private function, `Sessions.cipher`, is the only place that builds a `SessionCipher`, and it has a warning comment.

## 2. The newest libsignal doesn't install
Gradle refused 0.110.0: "only compatible with JVM runtime version 21 or newer". This project builds on Java 17.

**Cause:** libsignal requires Java 21 from 0.97 on. That appears in the Gradle module metadata, and we had only looked at the POM.

**Fix:** pinned to 0.96.4, the last release for Java 17, found by checking the metadata of 60 releases. It's
recorded as a debt in [ADR 0006](adr/0006-sessions-without-a-server.md).

## 3. The textbook broadcast-storm fix barely helped
Jitter plus "stay quiet if you heard 3 copies" is the standard answer. The simulator's first run showed sends per message
falling only from 2,194 to 1,722 in a dense crowd.

**Cause:** those techniques assume a radio where one transmission reaches everyone. GATT connections
are point to point: staying quiet saves one node's sends, but each node that does forward still sends once per neighbour.

**Fix:** forward to at most 5 random neighbours, and let the periodic sync reach anyone that was missed. That gave 793. (Today it's 1,012: see 12.)

## 4. Rate limiting made junk floods worse
Each neighbour was limited to one new message per second, to contain a flooder. In a one-seed trial with three flooders among 100 nodes, delivery
*fell* from 60% to 52%, and with a tighter limit to 45%.

**Cause:** honest neighbours relay for the whole network, so they hit the same limit, and real messages were dropped with the junk.
An envelope doesn't say who made it, so a relay can't tell the difference.

**Fix:** none. The limit was removed, a byte limit that protects CPU and memory stayed, and the weakness
is in the [threat model](../THREAT_MODEL.md) with its measured effect.

## 5. A message could leave before it was saved
The app wrapped `Messenger.send` in its own database transaction, so that the chat row would be saved together with the session.

**Cause:** nested transactions. The messenger sends "after its commit", but its commit was now the inner one. A crash before the outer
commit would have rolled back the ratchet after its key had been used on air. Found by rereading, not by a test.

**Fix:** the app no longer opens a transaction. The messenger reports `onQueued` from inside its own, and the app writes the row there.

## 6. Discovery reached only one network
Broadcasts to 255.255.255.255 leave through one interface. The relay in the Docker demo sits on two networks, and
an isolated Docker network has no default route, so there the send fails completely.

**Fix:** send to the broadcast address of every interface. The Docker demo now runs without a single address in its configuration.

## 7. CI rejected a benchmark file that looked identical
CI re-runs the simulator and compares the file byte for byte. All tables matched between Windows and Linux; one line of prose didn't.

**Cause:** a script had written "×" in the Windows code page instead of UTF-8.

**Fix:** corrected the byte. The strict comparison stays: it also proved that the simulator gives the same results on both systems.

## 8. One phone counted as two
The first Bluetooth test between two emulators failed, although both logged "link up". One side timed out waiting for "1 device in range".

**Cause:** the emulators also share a simulated Wi-Fi network, so they had found each other over LAN as well. The screen counted links and called
them devices. The test was also weaker than intended: messages could have gone over Wi-Fi.

**Fix:** the app now says "Connected, 2 links", and the test turns Wi-Fi off, so that only Bluetooth can carry the messages.

## 9. Setting the clock back would have frozen the mesh
Timers were stored as wall-clock times. If the phone's clock was corrected by an hour, every pending forward and sync would have waited an hour.

**Fix:** when time goes backwards, the router moves its timers by the same amount. Test: `setting the clock back does not stall the mesh`.

## 10. Two holes for a hostile neighbour
Rereading the router as an attacker would, after everything worked:

- **Five bytes for 64 KB.** A sync list that says "I have nothing" makes a node push what it stores. Nothing stopped a neighbour from
  saying it again at once, and getting it all again.
- **Receipts for messages that never existed.** Every receipt's tag was remembered until it expired. The list of envelope IDs had
  a size limit, but this list next to it didn't.

**Fix:** a limit on what sync lists can make a node send, and the same size limit for both lists. Each has a test that failed before the fix.

---

The rest was found by an independent review after everything above was done and all tests passed. That is the most useful lesson on this page.

## 11. One socket could take down a node in 15 seconds
**Cause:** the network threads handed frames to the mesh thread through a queue without a limit. The byte limit was checked *after* the queue, so
frames that would be rejected still took up memory. A frame of zero bytes cost the sender nothing at all.

**Why the tests missed it:** the hostile tests called `Router` directly, so the queue in front of it wasn't there. The threat model said
"bounded memory", and that was only true for the part we had tested.

**Fix:** at most 128 waiting frames per link. After that the TCP reader waits, which makes the sender wait. BLE drops the frame. The new
test floods a real socket and checks how much gets accepted.

## 12. Sync stopped working after 1,000 messages
Two phones that knew more than 1,000 envelopes could each lack one and never find out, while sending 64 KB of duplicates every round.

**Cause:** the list held the *newest* 1,000 IDs, but the answer went through the store from the *oldest*. Anything the list had no room for
looked like something the neighbour lacked.

**Why the tests missed it:** the largest test and simulation had a few hundred messages. The limit was a constant in the code, and nothing went past it.

**Fix:** a list states the range of IDs it covers, and only that range is answered. Lists also carry the TTL now, because a copy whose TTL
had been cut to 1 used to block honest carriers for good. That second change raised delivery in the simulator from 75.5% to
81% at 8 neighbours, which is everything the hop limit allows. It costs more sends: 1,012 instead of 793 in the dense crowd. A simulation with 3,000 messages
was added: the old code delivered 68.4% of them, the new code all of them.

## 13. The app crashed when Android restarted it
**Cause:** Android restarts a foreground service by itself, on the main thread, with no screen open. The service was then the first to touch the
node, whose constructor read the database. Room refuses that on the main thread and throws.

**Why the tests missed it:** every test opens the app's screen first, and the screen happened to create the node on another thread.

**Fix:** the node reads its store only on its own thread, and the service does its setup in the background.

## 14. A flooder could erase other people's mail, and ours
**Cause:** the store evicted from the neighbour that used the most, but the list of known IDs dropped the oldest, whoever it came from. 50,000 tiny receipts
pushed out everything, including the user's own unsent messages. And "neighbour" meant connection, so reconnecting reset every limit.

**Fix:** both follow the same rule now, our own mail is never evicted, and limits belong to an address. Someone who keeps changing
Bluetooth address still gets around that. The threat model says so.

## 15. A contact code could crash the app
A card with a correct signature but an unusable Signal key was accepted. The crash came later, when the app first encrypted to it.

**Cause:** the signature proves who made the card, not that its contents make sense. Checking that the key *parses* wasn't enough either: 32 zero bytes
parse, and then libsignal panics with an `AssertionError`, which `catch (e: Exception)` doesn't catch.

**Fix:** decoding a card encrypts one byte to its key. If that fails, it isn't a valid card.

## 16. Security checks that no test would miss
The reviewer removed checks one by one and ran the tests. Everything still passed without the identity check, without the recipient in the signed hello, without the rule that a hello
can't replace a working session, without the list of received IDs, and without the database transaction.

**Cause:** the hostile tests sent mostly garbage, which fails for many reasons. They never sent a message that was right in every way but one.

**Fix:** a test for each, checked the same way: take the check out, see the test fail, put it back.

## 17. The fix for 14 opened a new hole
A contact could fill a node's memory and stop it from relaying for others. Found by the second review.

**Cause:** "our own mail is never evicted" was applied to everything this device creates. But a receipt is created because someone else sent something.
A hostile contact could seal one hello again and again, each copy counted as new, and each drew a receipt that was kept until it expired. With a limit of 1,000 IDs, 1,600 copies
left 1,601 entries. From then on every stranger's message was evicted on arrival. While fixing it we found that hellos asking for an answer were worse: each drew a new 2 KB envelope.

**Why the tests missed it:** they checked that a flooder couldn't push out our mail, but not what else counted as ours.

**Fix:** a receipt counts for the address whose message it answers, and is evicted with the rest of that address's traffic. A contact gets an answer to a hello at most twice in
a message lifetime. The question to ask about an exemption is who can add to it.
