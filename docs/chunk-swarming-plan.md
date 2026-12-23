# RIPP chunk swarming implementation plan

**Goal** — Reduce the bytes the original seeder uploads when several people download the same rip at the same time. A downloader should be able to give another downloader a verified chunk while both files are still incomplete.

**Status** — Implemented locally. See [test scenarios and benchmark results](../tests/README.md#chunk-swarming). Work on `feature/chunk-swarming` in each repository. Keep the existing file format, metadata, chunk hashes, desktop queue and catalogue ranking.

| Repository | Local starting commit | Scope |
| --- | --- | --- |
| ripp-client | `3b7a45f` | Chunk selection, peer connections, verified partial uploads and transfer limits |
| ripp-server | `d03df45` | Discover partial peers and route offers while preserving complete seeder counts |
| ripp-web | `88a1a28` | Cross-repository tests, demo instructions and study guide. No catalogue UI changes planned |

## 1. Establish a baseline and separate chunk selection

- Add a repeatable transfer fixture using one tracker, one original seeder and three downloaders with isolated state directories. Use a generated file with hundreds of chunks and a short final chunk. Start the downloads together and throttle the original uploader so they overlap.
- Record payload bytes per uploader and recipient, verified chunks by source, retries, completion time and peak outstanding requests. Capture the current sequential behavior before changing it. Count actual payload sent, including retries.
- In `Downloader`, replace iteration over the ascending `DownloadingRipStore.Download.missing()` list with a per-download scheduler. Keep `missing()` deterministic for other callers. Start with randomized selection without replacement and inject a random seed in tests.
- Track each chunk as missing, reserved by a specific request, or verified. Serialize reservation and completion decisions. Keep the reservation through verification and disk write. Only advance progress once after `RipDataWriter` writes the correct offset and persists the completion bit. Release failed reservations for retry.

**Checkpoint** — A single legacy seeder can supply a file out of order. Verify byte equality, pause/resume, empty files, one chunk and a short last chunk. Shuffling alone is expected to leave the original seeder's total workload roughly unchanged.

## 2. Discover partial peers without changing legacy counts

- Extend `SeedStore`, server `TrackerSocket`, `RipController` and route registration. Add `GET /rips/{id}/peers` with peer ID, complete/partial status and supported transfer version. Keep `/seeders` and search `seederCount` exclusive to complete sources. Keep chunk maps off the tracker.
- Add a versioned WebSocket announcement carrying separate complete and partial rip lists. Acknowledge it with the socket's peer ID and accepted or missing IDs. Apply each snapshot atomically, validate disjoint roles and expire both on disconnect or TTL. Preserve legacy `announce` behavior. Allow signaling offers to registered partial sources for that rip and retain self-connection rejection.
- In client `TrackerClient`, `TrackerSocket` and `TrackerSession`, probe for support before advertising partial files. Use one combined snapshot so a periodic seeding refresh cannot erase active downloads. Reannounce after reconnect, exclude the local peer and refresh discovery during transfers with backoff. An empty complete-seeder list can still have useful partial peers.
- Fall back to complete sources and the existing wire format on an older tracker. Distinguish unsupported endpoints from temporary errors. A legacy client on a new tracker must see only complete seeders.

**Checkpoint** — Test both client/tracker version combinations, replacement announcements, promotion, removal, reconnect, expiry and isolation between trackers with the same rip ID.

## 3. Exchange availability and serve verified ranges

- Use a distinct negotiated WebRTC data channel protocol for upgraded connections. Keep legacy channels unchanged. Have the requester initiate the exchange after its observer is installed. Reply with a bounded, segmented `BITFIELD` of verified chunks and send incremental `HAVE` updates. Subscribe and snapshot consistently so no completion is missed. A complete source can advertise all chunks at once.
- Extend `RipDataCodec` with typed control and data messages. Check rip ID, sequence, bitmap bounds, frame counts and lengths against metadata and negotiated message limits before allocation. Reject malformed or unsolicited data. Treat advertised availability as a scheduling hint and verify every received chunk locally.
- In `TrackerSession`, `Seeder` and `RipDataSource`, expose the active partial file after its first verified chunk. On resume, use only bits that survive `RipDataWriter.verifySaved`. Check the bit and hash before sending any range. Return unavailable for holes or invalid ranges. Notify peers only after a successful write and completion update.
- Make partial upload activity visible in the desktop client. On pause, cancellation, failure or shutdown, stop accepting requests, withdraw the partial registration and drain or close outstanding reads. Preserve resume state. Before `DesktopDownload` moves the file, release partial file handles, then register the final path as complete. Never count both roles.

**Checkpoint** — With two incomplete peers holding complementary chunks, each can supply the other. Missing, corrupted and unverified chunks never leave the machine. Test pause and completion during an active upload on Windows.

## 4. Schedule across peers and bound concurrency

- Start with up to four source connections and one outstanding request per source. Use the existing desktop limit of one active file. Respect `PeerConnector`'s single pending connection per peer. Refresh the pool as new downloaders advertise chunks.
- Choose the rarest eligible missing chunk among connected sources, breaking ties randomly. Prefer partial sources for chunks they can supply. Give the original seeder priority for chunks no partial peer has advertised. Keep a usable complete source when available.
- On timeout, disconnect, unavailable data or hash mismatch, release affected work, update availability and try another source. Back off repeatedly failing peers. If no source has a needed chunk, refresh discovery for a bounded interval, then report stalled progress and retain the partial file.
- Once multi-peer transfers pass, try a window of two requests per upgraded source. Keep one observer per channel and one `RipDataCodec.Assembler` per outstanding request. Match responses by request ID, rip and sequence. Discard late replies after reassignment. Keep legacy peers at one outstanding request.
- Bound aggregate in-flight bytes as well as request counts. Queue upload work fairly across peers, move file reads and hashing off WebRTC callbacks, and pause sending when the channel buffer is full. Tune the proposed limits from measurements.

**Checkpoint** — Exercise interleaved frames, duplicate and late replies, slow consumers, simultaneous failures and cancellation. Assert bounded queues, no duplicate progress, no leaked reservations and no writes after pause completes.

## 5. Prove the benefit and roll out

1. Add scheduler, codec and tracker unit tests to the two Maven projects. Extend `ripp-web/tests` with the multi-client WebRTC scenario and catalogue count assertions.
2. Repeat the baseline and upgraded runs under the same bandwidth, file and startup conditions at least five times each. Compare median original-seeder payload divided by file size, completion time and retries. Report total traffic separately because peer uploads still consume bandwidth.
3. Require byte-identical results for every downloader, a verified transfer between two incomplete peers, and lower median original-seeder payload than the baseline. Record the actual reduction. One uploaded copy is an ideal lower bound for an initially unique file.
4. Disconnect the original seeder once the remaining peers jointly hold all chunks and verify completion. Repeat with one chunk absent everywhere, verify a resumable stall and restore the source. Run the legacy single-seeder and catalogue tests again.
5. Update the study guide and demo with measured results. Deploy the backward-compatible tracker first, then enable upgraded clients. Keep a client switch to revert to complete-source transfers and withdraw partial announcements during rollback.
