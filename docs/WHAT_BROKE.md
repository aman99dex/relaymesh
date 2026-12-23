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

**Fix:** forward to at most 5 random neighbours, and let the periodic sync reach anyone that was missed. That gave 793.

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

**Fix:** one answer per 15 seconds and link, and the same size limit for both lists. Each has a test that failed before the fix. The benchmark
results didn't change by a byte, so honest traffic never hits the limit there.
