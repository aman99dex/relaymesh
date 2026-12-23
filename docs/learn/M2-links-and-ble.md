# LEARN M2: links, fragments and Bluetooth LE

## 1. A transport moves bytes and knows nothing
`Transport` and `Link` in `MeshNode.kt` are the whole contract: a neighbour appeared, here are bytes, a neighbour
left. LAN and BLE implement it. Neither imports any crypto, and the router never learns which radio it uses.

## 2. GATT in one paragraph
BLE devices **advertise** short packets (31 bytes) and **scan** for them. After connecting, one side is the
*client* and the other the *server*. The server owns **characteristics**, small values the client can write.
The server can push changes to the client with **notifications**. We use one characteristic in each direction:

```
 Phone A (client)                      Phone B (server)
   write to TO_SERVER     ───────▶
                          ◀───────     notify on TO_CLIENT
```

Every phone is a server and a client at the same time.

## 3. Who calls whom?
If A and B both see each other's advertisement, both would dial, and you'd have two connections carrying the same
traffic. Each phone advertises a random number, and the lower number dials. The LAN discovery uses the same trick.

## 4. One thing at a time
Android's GATT accepts one operation at a time. A second write before the first one's callback is refused.
So `BleLink` keeps a queue and sends the next frame from the callback. This is the most common bug in
Android BLE code.

## 5. Fragments
A BLE packet holds at most 512 bytes of data, often fewer (`requestMtu` asks, the phones decide). A sealed message
is 535 bytes or more. `Fragments.split` cuts it: `packetNo | index | count | data`.

The dangerous side is putting it back together. A stranger can say "fragment 1 of 255" a thousand times
and never send the rest. So `Reassembler`:
- keeps at most 8 unfinished packets per neighbour and forgets them after 30 s,
- never allocates memory for bytes that were only promised,
- lets the first copy of a fragment win.

## 6. Staying alive
Android stops scans and sockets of background apps within minutes. `MeshService` is a **foreground service**: it shows a
permanent notification, and in exchange Android keeps it running. From Android 14 it must declare a
type, here `connectedDevice`.

## Quiz
1. Why are fragments put back together at every relay instead of only at the recipient?
2. Why does the lower number dial instead of, say, whoever sees the other first?
3. What would a listener learn from the random number in the advertisement?
4. Android 12 requires three Bluetooth permissions. Why does ours say `neverForLocation`?

<details><summary>Answers</summary>

1. The next link may have a smaller MTU, and a relay must hash the whole envelope to recognise duplicates.
2. "First" isn't something two phones agree on; both can be first in their own view. Comparing two numbers
   gives both the same answer without talking.
3. That the same phone is still here, even after its Bluetooth address changed. It's a weakness, listed in the threat model.
4. Scans can reveal where you are, so Android asks for location access unless the app promises not to use them for that.
</details>
