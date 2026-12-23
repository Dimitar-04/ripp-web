# How RIPP shares chunks while a download is still running

**The key change is when a downloader becomes useful to another downloader.** As soon as Bob has verified and saved one chunk, Clara can request that chunk from Bob. Alice, the original seeder, can spend her upload bandwidth sending another part of the file. All three clients use the same rip ID and the same ordered list of expected hashes.

In a controlled test with one throttled seeder and three concurrent downloads, the original seeder's median upload fell from **3.00 file copies to 1.09**. The recipients still needed three copies between them. The other downloaders supplied the difference.

This guide follows the code in [ripp-client at `239d7d8`](https://github.com/rankchef/ripp-client/tree/239d7d873fe0b2034966f23a35998903309581a6) and [ripp-server at `c43294c`](https://github.com/rankchef/ripp-server/tree/c43294cbd5083a65aecf80fb67a892201518df7a). The links below open the relevant lines at those revisions. The [original plan](chunk-swarming-plan.md) describes the rollout, and the [experiment instructions](../tests/README.md#chunk-swarming) explain how to reproduce the tests.

## 1. What changed from the sequential downloader

The [previous transfer loop](https://github.com/rankchef/ripp-client/blob/3b7a45fa8c9902586909c5c42b4225265a0ba0a3/src/main/java/mk/ripp/peer/downloader/Downloader.java#L48-L103) selected one seeder and iterated over the missing sequences in file order. Its [request method](https://github.com/rankchef/ripp-client/blob/3b7a45fa8c9902586909c5c42b4225265a0ba0a3/src/main/java/mk/ripp/peer/downloader/Downloader.java#L132-L167) installed an observer, sent one request, waited for the complete response and removed the observer. Another seeder usually became involved only after a failure. A downloader registered its file for seeding after completion.

Three separate decisions now work together.

| Decision | Implementation | Effect |
| --- | --- | --- |
| Which chunk should I ask for? | [`ChunkScheduler.reserve`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/ChunkScheduler.java#L28-L59) counts other connected sources and randomizes ties. | Peers tend to start with different chunks and spread scarce ones. |
| Who can send it? | [`Downloader.Pool.refresh`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L123-L170) discovers sources. [`PartialSource`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/PartialSource.java#L10-L36) exposes verified ranges of a working file. | Downloaders can contribute upload capacity before finishing. |
| When can I ask again? | [`DownloadLink.hasCapacity`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L43-L69) and [`Downloader.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L79-L96) fill a bounded window across several channels. | A slow reply on one connection need not stop requests on another. |

Randomizing the order on its own would still leave Alice sending all three copies if she were the only available uploader. Pipelining alone could improve throughput while leaving her byte count unchanged. **Partial uploads are what shift work away from Alice.**

## 2. Follow one chunk from Alice to Bob to Clara

Suppose a file has six chunks, numbered 0 through 5. Alice holds all six. Bob and Clara are both downloading. Bob happens to request chunk 4 first. The diagram assumes the peers support the upgraded protocol and omits the WebRTC offer and answer details.

```mermaid
sequenceDiagram
    participant A as Alice (complete)
    participant T as Tracker
    participant B as Bob (downloading)
    participant C as Clara (downloading)
    B->>T: GET /rips/{id}/peers
    T-->>B: Alice, complete, version 2
    B->>A: HELLO
    A-->>B: ALL
    B->>A: REQUEST ticket 1, chunk 4
    A-->>B: DATA ticket 1, chunk 4
    B->>B: Verify, write range, save bit 4
    B->>T: swarm with this rip in partial
    T-->>B: announceResult with Bob's peer ID
    C->>T: GET /rips/{id}/peers
    T-->>C: Alice complete, Bob partial
    C->>B: HELLO
    B-->>C: BITFIELD with bit 4 set
    par Two independent connections
        C->>B: REQUEST ticket 7, chunk 4
        B-->>C: DATA ticket 7, chunk 4
    and
        C->>A: REQUEST ticket 8, chunk 2
        A-->>C: DATA ticket 8, chunk 2
    end
    C->>C: Verify each response and write its own offset
    B-->>C: HAVE chunk 5 after Bob verifies it
```

The tracker introduces the peers and forwards signaling. The data channels carry the chunk maps and file bytes directly. A **peer ID** identifies a tracker socket. A **rip ID** identifies the publication. A **sequence** identifies a range within the file. A **ticket ID** identifies one attempt to fetch that range. Ticket 1 on Bob's download has no relationship to ticket 1 on Clara's.

### The code that turns Bob into an uploader

1. [`DesktopDownload.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopDownload.java#L95-L111) constructs a `PartialSource` when the tracker supports swarming. A fresh download begins with no advertised chunks. A resumed download can advertise previously rechecked chunks immediately.
2. [`Downloader.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L48-L74) polls the connections. It calls `writer.write`, finishes the reservation and invokes the verified-chunk callback only on success.
3. [`PartialSource.verified`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/PartialSource.java#L24-L36) sets the bit under synchronization and calls `seeder.have(sequence)`. [`TrackerSession.share`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/TrackerSession.java#L109-L146) registers the partial source on its first contribution. Subsequent chunks travel as availability updates to connected peers without a tracker announcement per chunk.
4. When Clara connects, [`TrackerSession.connector`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/TrackerSession.java#L68-L102) routes the incoming channel by rip ID to the partial or complete seeder. [`Seeder.serve`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L39-L54) rejects legacy channels for partial files because those clients assume the source holds every chunk.

## 3. Discovering partial peers without changing catalogue counts

### Tracker registration

The client uses one WebSocket per tracker. [`TrackerSession.announce`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/TrackerSession.java#L239-L283) combines the complete files and the active partial file in one replacement snapshot. This matters because a later periodic refresh containing only the complete files would otherwise unregister Bob's active download.

For example, Bob's first registration for this rip can look like this.

```json
{
  "type": "swarm",
  "complete": [],
  "partial": ["3f2a7c2e-4b19-4d5a-9c1e-0a6b8d44e211"]
}
```

The server's [`TrackerSocket.swarm`](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/ws/TrackerSocket.java#L83-L102) rejects a rip listed in both roles, separates unknown IDs and records the accepted entries. The acknowledgement includes `peerId`, `accepted` and `missing`. The [client socket](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/tracker/TrackerSocket.java#L114-L138) checks the acknowledgement against the requested IDs. The downloader uses the returned peer ID to filter itself out of discovery.

[`SeedStore.replace`](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/stores/SeedStore.java#L27-L46) updates the in-memory registration and per-rip index under one lock. The registration expires after one hour without renewal. A normal successful desktop registration schedules renewal after 30 minutes. [Disconnect cleanup](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/ws/TrackerSocket.java#L169-L182) removes both roles. Reconnecting creates a new socket identity.

### Two views of the same rip

| Query | With Alice complete and Bob partial | Consumer |
| --- | --- | --- |
| `GET /rips/{id}/peers` | Alice and Bob, each with `id`, `complete` and `version` | Upgraded downloaders |
| `GET /rips/{id}/seeders` | Only Alice's ID | Legacy downloaders |
| `GET /rips/search?q=...` | `seederCount = 1` | Catalogue display and ranking |

See [`RipController`](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/controller/RipController.java#L55-L93), [`SeedStore.counts`, `seeders` and `peers`](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/stores/SeedStore.java#L48-L70), and [the offer routing check](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/main/java/mk/ripp/ws/TrackerSocket.java#L104-L137). The server allows an offer to either registered role for the requested rip and rejects self-offers.

A zero seeder count can coexist with a recoverable download. If Bob has chunks 0–2 and Clara has 3–5, they can finish together. If nobody has chunk 5, discovery alone cannot recover it. The tracker has no per-chunk inventory from which to answer that question.

## 4. How connected peers exchange availability

[`PeerConnector.connect`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/PeerConnector.java#L33-L50) sets the WebRTC data channel protocol to `ripp/2` for version 2 sources. [`DownloadLink.check`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L47-L63) waits for the connection future to complete, installs a persistent observer and initiates the exchange. An older complete source is treated as having all chunks and receives the original request format.

| Message | Direction | Meaning |
| --- | --- | --- |
| `HELLO` (1) | Requester → source | The requester is ready to receive availability. |
| `ALL` (2) | Source → requester | The source advertises the full file. |
| `BITFIELD` (3) | Source → requester | A four-byte byte offset followed by a segment of the verified bitmap. |
| `HAVE` (4) | Source → requester | One newly verified sequence, encoded as a four-byte integer. |
| `REQUEST` (5) | Requester → source | Eight-byte ticket ID followed by the original 20-byte rip ID and sequence request. |
| `DATA` (6) | Source → requester | The matching ticket ID followed by one original response frame. |

[`SwarmCodec`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/SwarmCodec.java#L8-L40) adds a one-byte type. The type and ticket ID together add nine bytes to a request or data frame. [`RipDataCodec`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/RipDataCodec.java#L42-L86) limits the frames according to the remote SDP and the local 256 KiB ceiling. The original response header takes 33 bytes. At the ceiling, a version 2 frame therefore carries up to **262,102 payload bytes**. A default 262,111-byte chunk needs a second frame for its final nine bytes.

[`SwarmCodec.Availability.accept`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/SwarmCodec.java#L42-L80) expects consecutive bitmap segments totaling `ceil(chunkCount / 8)` bytes. For six chunks, Bob's bit 4 alone fits in one byte, `0x10`. Bits outside the file are invalid. The scheduler waits for the full snapshot before assigning work. A later `HAVE` updates that connection's copy of the bitmap. Repeating a bit is harmless.

The source queues availability changes while the snapshot is being sent. [`Seeder.Upload`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L99-L165) records updates in a synchronized bitmap and drains them after the initial map. A chunk completed during the exchange can appear in both the snapshot and an update without being lost.

## 5. How rarest-first selection works

Rarity is local to the requesting client. [`Downloader.Pool.refresh`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L123-L169) shuffles eligible candidates, tries to include a complete source and fills the remaining slots with a preference for partial sources. It excludes the client's own ID, existing connections, peers on cooldown and partial sources that lack version 2 support. When the pool is full, it can replace an idle connection that offers no currently missing work.

The coordinator then visits **partial sources first**. For each source with capacity, it asks [`ChunkScheduler.reserve`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/ChunkScheduler.java#L28-L59) to select a chunk that source can actually deliver. This is a per-source choice among the connected peers with known availability. Other downloaders can see different counts.

### Worked example

Bob still needs chunks 0, 1, 2 and 3. No tickets are outstanding. Three connected sources have sent their maps.

| Chunk | Alice, complete | Clara, partial | Dan, partial | Known copies |
| ---: | :---: | :---: | :---: | ---: |
| 0 | ✓ | ✓ | ✓ | 3 |
| 1 | ✓ | ✓ | | 2 |
| 2 | ✓ | | | 1 |
| 3 | ✓ | | ✓ | 2 |

Suppose Clara has one open request slot. She can send 0 or 1. The scheduler chooses **1** because only Alice also has it. Dan can send 0 or 3 and gets **3** for the same reason. When Alice's turn comes, the remaining options are 0 and 2. Alice gets **2**, the only chunk no other connected source holds. If every source has every eligible chunk, the tie is broken randomly.

The scheduler represents each group as a Java `BitSet`. This excerpt starts the selection.

```java
BitSet eligible = (BitSet) missing.clone();
eligible.and(available);
if (eligible.isEmpty()) return null;
```

Bucket zero initially contains all eligible sequences. For every other peer, the scheduler moves each shared bit from bucket `i` to `i + 1`. It visits the buckets in descending order so one peer cannot increment the same chunk twice. The first nonempty bucket at the end is the rarest group. The scheduler chooses a random ordinal within that group, clears the chosen bit from `missing` and creates a ticket.

### Why a reservation needs an ID

[`ChunkScheduler.finish`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/ChunkScheduler.java#L55-L65) removes the pending entry only if both the sequence and the ticket match.

```java
if (!pending.remove(ticket.sequence(), ticket)) return false;
if (!verified) missing.set(ticket.sequence());
return true;
```

Imagine request 12 for chunk 4 times out. The coordinator releases the reservation and assigns the same chunk to request 19 on another connection. A stale attempt to finish request 12 cannot release request 19. On the wire, [`DownloadLink.poll`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L75-L101) also requires a live ticket on that link, the expected rip ID, the correct sequence and an OK status. An unsolicited reply fails the link.

The reservation prevents duplicate work **within one download**. Bob and Clara can still independently request the same chunk from Alice before learning about each other. Random tie-breaking reduces synchronized requests without requiring the tracker to dictate which chunk every peer should download.

## 6. Concurrency, storage and upload limits

### Many connections, one writer

Each [`DownloadLink`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L16-L45) owns an incoming queue and a map of pending responses. The [WebRTC callback](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L111-L134) copies the incoming buffer into that queue and wakes the coordinator. A separate [assembler](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/RipDataCodec.java#L91-L151) per ticket collects frames, checks their identities and bounds, and rejects duplicates. Frames from two requests can arrive interleaved.

The [coordinator loop](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L37-L99) polls each connection for a completed response before refilling request windows. Only that loop modifies reservations, writes the file and advances progress. No network callback needs to hold a file lock while waiting for another connection.

| Limit | Value | Where enforced |
| --- | ---: | --- |
| Simultaneous source links per file | 4 | [`Downloader` and `Pool`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L14-L18) |
| Pending requests per source | 2 upgraded, 1 legacy | [`DownloadLink.hasCapacity`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L43-L45) |
| Requested payload budget | 8 MiB | [Request window](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L79-L86) |
| Incoming queue per link | 256 frames and 2 MiB | [Queue checks](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/DownloadLink.java#L119-L125) |
| Upload channels per `Seeder` instance | 64 | [`Seeder.serve`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L14-L50) |
| Concurrent source reads across seeder instances | 4 | [Fair semaphore and read path](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L179-L194) |
| Queued requests per upload channel | 4 | [`Seeder.Upload` fields](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L76-L93) |
| Send buffer threshold | 512 KiB | [`Seeder.Upload.send`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L196-L208) |

With four upgraded sources, the request count cannot exceed eight. The byte budget may reduce it further. For example, 2 MiB chunks limit the coordinator to four outstanding requests. A declared chunk size over 8 MiB fails an unfinished transfer. The budget covers requested payload, while metadata, queues, WebRTC buffers and temporary copies consume additional memory.

### When a chunk is safe to share

The following order matters because an out-of-order write can extend a file past ranges that have never arrived.

1. [`RipDataWriter.write`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/RipDataWriter.java#L24-L56) checks the rip ID, sequence, status, expected length and SHA-256 hash against the saved metadata. The expected length is the smaller of the normal chunk size and the bytes remaining in the file.
2. [`writeAt`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/RipDataWriter.java#L86-L98) seeks to `(long) sequence * chunkSize` in the working file. Chunk 4 of a 32 KiB rip begins at byte **131,072**, even if chunks 0–3 have yet to arrive.
3. The writer saves the updated completion bitmap with [`DownloadingRipStore.saveCompleted`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/store/DownloadingRipStore.java#L137-L150). It then updates the in-memory bit. File writing and SQLite persistence are separate operations. If interrupted between them, the client may download that range again.
4. Only after success does Bob advertise the verified chunk. On each upload, [`RipDataSource.read`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/RipDataSource.java#L33-L53) checks the availability predicate and hashes the range again. An unverified hole is unavailable. If a saved range has changed, the source returns an error instead of sending the changed bytes.

On the sending side, each upload channel has an ordered worker. [`Seeder.Upload.onMessage` and `run`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L117-L176) separate decoding and queueing from file reads and sends. The worker releases the shared read permit before waiting on the channel buffer. A slow receiver therefore does not keep a disk-read permit occupied while its send queue drains.

## 7. Failure, pause and completion

| Event | What the implementation does |
| --- | --- |
| A connection, initial availability map or request times out | Each stage has a 30-second deadline. [`Pool.fail`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L172-L185) releases that link's pending tickets, closes the channel and puts its peer on a three-second cooldown. Discovery runs again. |
| A peer sends a bad hash or a malformed response | The coordinator returns the affected work to the missing set and drops the faulty link. Already verified ranges remain saved. |
| A peer joins later | Discovery runs asynchronously, backing off to a five-second interval. New peers can supply ranges the initial pool lacked. |
| No chunk is verified for 45 seconds | The coordinator reports a stall. [`DesktopClient.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopClient.java#L167-L202) normally schedules a retry after 20 seconds while preserving saved progress. |
| Bob pauses | The coordinator checks cancellation before writing a reply. The [cleanup block](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopDownload.java#L98-L112) withdraws the partial registration. [`Seeder.stop`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/Seeder.java#L56-L74) waits for workers to finish so they release file handles. |
| Bob resumes | [`DesktopDownload.prepare`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopDownload.java#L155-L178) calls [`RipDataWriter.verifySaved`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/RipDataWriter.java#L58-L84). Only saved bits whose file ranges still match their hashes survive. |
| Bob completes | After withdrawal, [`DesktopDownload.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopDownload.java#L113-L128) checks the size, moves the working file, saves its final path and removes the download record. The next session refresh advertises the complete copy under the same rip ID. |

### Compatibility and rollback

[`TrackerClient.peers`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/tracker/TrackerClient.java#L73-L103) probes the upgraded endpoint. A 404 or 405 permits a fallback to `/seeders` when that lookup succeeds. Other HTTP failures surface as discovery errors. A legacy tracker has no way to advertise partial files. An upgraded tracker continues to expose complete seeders to older clients.

To disable partial sharing and use complete-source discovery, restart the desktop client with the JVM option `-Dripp.disableSwarm=true`. This setting retains the new scheduler. It does **not** recreate the original sequential benchmark.

## 8. What the experiment demonstrates

The [Java fixture](../tests/SwarmPeer.java) generates an 8,388,765-byte file with 256 full 32 KiB chunks and a 157-byte tail. The origin serializes 10 ms delays before reads. The [Node runner](../tests/swarm.cjs) starts isolated processes, collects per-route payload counters and checks each output against the original bytes. The default experiment uses the legacy channel format on the origin and upgraded channels between downloaders.

| Median of five trials per version | Sequential | Swarming |
| --- | ---: | ---: |
| Original seeder payload | 25,166,295 bytes | 9,142,429 bytes |
| File copies sent by the origin | 3.00 | 1.09 |
| Time for all three downloads | 10.153 s | 4.806 s |

The reduction in original-seeder payload is `1 − 9,142,429 / 25,166,295 ≈ 63.7%`. The three recipients still required 25,166,295 bytes of useful content in total. The counters measure file payload submitted to the channels. They exclude signaling, headers and transport retransmissions. Timing includes download-process startup. This local experiment demonstrates redistribution of upload work under a throttled origin. It does not predict completion time on an arbitrary Internet connection.

### How to verify the behavior

From the workspace containing the three repositories, follow the [build and test instructions](../tests/README.md#chunk-swarming). After packaging the client and server, run `node ripp-web/tests/swarm.cjs 5`. Look for lower `originBytes`, positive `peerBytes` from still-incomplete sources, verified chunks from multiple peer IDs and byte-identical output. The following checks answer different questions.

| Question | Evidence to inspect |
| --- | --- |
| Can peers finish without the origin? | The `departed` scenario starts from complementary saved ranges, disconnects the origin before resume, pauses one peer and requires zero additional origin bytes. |
| What if one range is missing everywhere? | The `missing` scenario withholds the tail, checks that all three peers remain incomplete, then restores the origin. |
| Does pipelining work with one upgraded source? | `UPGRADED_ORIGIN=1` uses the default chunk size and checks a peak of two requests on one upgraded link. |
| Can a partial peer inflate catalogue rankings? | [Catalogue regression](../tests/federated-search.test.cjs#L223-L248) covers partial registration, conflicting roles, promotion and disconnect. |
| Can I inspect the algorithm without a network? | [Scheduler tests](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/test/java/mk/ripp/peer/downloader/ChunkSchedulerTest.java), [codec tests](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/test/java/mk/ripp/peer/SwarmCodecTest.java), [writer tests](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/test/java/mk/ripp/peer/downloader/RipDataWriterTest.java), [partial source tests](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/test/java/mk/ripp/peer/seeder/PartialSourceTest.java) and [tracker tests](https://github.com/rankchef/ripp-server/blob/c43294cbd5083a65aecf80fb67a892201518df7a/src/test/java/mk/ripp/stores/SeedStoreTest.java) isolate each responsibility. |

**A short code walkthrough for a demonstration** starts with [`Downloader.transfer`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/Downloader.java#L48-L95), steps into [`ChunkScheduler.reserve`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/downloader/ChunkScheduler.java#L28-L59), then follows the [verified callback](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/desktop/DesktopDownload.java#L99-L110) into [`PartialSource.verified`](https://github.com/rankchef/ripp-client/blob/239d7d873fe0b2034966f23a35998903309581a6/src/main/java/mk/ripp/peer/seeder/PartialSource.java#L30-L36). Those four stops show how RIPP chooses a chunk, prevents duplicate requests locally and makes the result available to another downloader.
