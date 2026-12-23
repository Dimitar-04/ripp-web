# RIPP Study Guide From Publishing to Downloading

For a worked example of rarest-first selection, a WebRTC message diagram and direct links to the implementation, see [How RIPP shares chunks while a download is still running](RIPP-swarming-implementation.md).

RIPP is a file sharing system with direct transfers between peers. The tracker stores rip metadata, tracks advertised availability, and forwards connection setup messages. The web catalogue searches registered trackers when someone submits a query. The clients read, verify, and write the actual file bytes.

Throughout this guide, **Alice already has the file and seeds it; Bob wants to download it**. They run the same client application but choose different actions. Follow sections 1 through 12 for the complete execution flow. Use sections 13 through 15 when you need a quick reminder about observers, futures, or a particular source file.

The explanations describe the current implementation, including the places where registering an intention does not yet make the corresponding operation happen. The most useful distinction to keep in mind is **setup code runs now; a registered callback runs later when its event occurs**.

## 1 The three communication paths

| Path | Used for | Carries |
| --- | --- | --- |
| Client to tracker over HTTP | Create and retrieve rips; find seeders | JSON metadata and peer IDs |
| Client to tracker over WebSocket at `/ws` | Announce availability; exchange offers and answers | JSON control messages, with SDP inside offers and answers |
| Bob to Alice over a WebRTC data channel | Request and deliver file chunks | The application's binary request and response format |

`TrackerClient` is the HTTP client. `TrackerSocket` maintains the WebSocket connection. Creating both does **not** mean Alice has two tracker WebSockets.

WebRTC is a set of real time communication technologies and APIs. This project uses the `dev.onvoid.webrtc` Java library, and its own `Rtc` class wraps some of that library's operations. A WebRTC data channel is a separate transport from a WebSocket. The standard data channel stack uses SCTP over DTLS over ICE/UDP: SCTP provides message transport, DTLS secures it, and ICE helps establish a working network path. The application does not create raw UDP sockets itself. See [WebRTC data channel transport](https://www.rfc-editor.org/rfc/rfc8831.html).

```mermaid
flowchart LR
    B["Bob downloader"] <-->|"HTTP metadata and WebSocket signaling"| T["Tracker"]
    A["Alice seeder"] <-->|"HTTP metadata and WebSocket signaling"| T
    B <-->|"WebRTC data channel carrying chunks"| A
    C["Clara downloader"] <-->|"Metadata and signaling"| T
    C <-->|"Verified chunks"| B
    C <-->|"Verified chunks"| A
```

### The identifiers have different jobs

- **Rip ID:** identifies a published file description on the tracker. It is a UUID, not the file bytes or its hash.

- **Seeder or peer ID:** identifies a client's current tracker WebSocket session. The tracker uses it to find the recipient socket.

- **Chunk sequence:** the zero based position of a chunk within the file.

- **Frame index:** the position of a smaller message within one chunk response.

Knowing Alice's seeder ID does not give Bob a direct network connection to Alice. Bob sends that ID to the tracker so the tracker can route his offer to the right existing WebSocket.

## 2 Alice publishes and announces a file

**Code to follow:** [client Main](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/Main.java), [RipCreator](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/rip/RipCreator.java), [FileSplitter](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/file/FileSplitter.java).

Publishing starts with the original file on Alice's disk. `FileSplitter` reads it in chunks of **262,111 bytes** by default, calculates a SHA256 hash for each chunk, and builds metadata containing the file name, file size, chunk size, and ordered chunk hashes. Splitting here means reading logical ranges of the original file; it does not produce a directory of separate chunk files.

`RipCreator.create(file)` sends the metadata to `POST /rips/create`. `RipStore.publish()` inserts a new row with a fresh UUID on every successful publication. The tracker returns HTTP `201` with the new rip metadata. Even identical files published on the same tracker receive independent IDs and seeder counts.

Alice saves the returned ID alongside her original local file path and metadata with `SeedingRipStore.save(...)`. Reseeding the same ID updates that local record. To join an existing rip, a peer can announce a partial copy once it verifies the first chunk. Publishing the file again creates a separate listing. The tracker receives the filename and file metadata. The full path stays in the seeder's local database.

If the program says:

```text
Could not save the tracker rip <id> locally
```

the tracker returned an ID successfully and Alice's local database write failed. The tracker has the rip description. Alice needs a successful local save before that run can continue to announcement. These operations are independent across the two machines.

### Preparing to receive requests

The desktop opens one `TrackerSession` per tracker. Its `PeerAcceptor` handles incoming offers before the client advertises any files. The callback routes an incoming connection to the active partial file or to a verified complete source for the requested rip.

### What announce means

On an upgraded tracker, `socket.swarm(complete, partial)` sends one replacement snapshot over the tracker WebSocket. The acknowledgement returns the session's peer ID and the accepted and missing rip IDs. The downloader uses the ID to skip itself during discovery. The older `announce` format advertises complete files only. Both operations change discovery. Peers still need a WebRTC connection to exchange data.

## 3 What survives in each database

**Code to follow:** [SeedingRipStore](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/store/SeedingRipStore.java), [DownloadingRipStore](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/store/DownloadingRipStore.java), [server RipStore](https://github.com/rankchef/ripp-server/blob/main/src/main/java/mk/ripp/stores/RipStore.java), [server SeedStore](https://github.com/rankchef/ripp-server/blob/main/src/main/java/mk/ripp/stores/SeedStore.java).

| Storage | Contents | Purpose |
| --- | --- | --- |
| Tracker SQLite database | Rip ID, file name, size, chunk size, ordered hashes | Persistent tracker records for published rips |
| Tracker in memory | Connected sockets and expiring peer to rip registrations | Route signaling and list currently advertised seeders |
| Web catalogue SQLite database | Tracker ID, address and enabled flag | Remember registrations across restarts |
| Web catalogue memory | Last verified refresh and retry time | Skip unavailable trackers |
| Client seeding database | Rip ID, local file path, metadata | Find the local source file for an incoming chunk request |
| Client downloading database | Rip ID, working file path (`file_path`), metadata including `chunk_hashes`, completion bitmap (`completed`) | Find the partial data, verify chunks, and resume unfinished downloads |
| Client filesystem | Original source file or partially written destination file | Store the actual file bytes |

The hashes are packed into database blobs. Download completion is stored as a serialized `BitSet`: bit 7 means chunk 7 has been marked completed. Neither client database stores the whole file as a database blob. SDP is connection setup information and is not saved in these databases.

The desktop stores completed paths in a shared `seeding.db` keyed by tracker and rip ID. Each tracker's `downloads.db` points to the working `.part` file in the chosen folder. Identical rip UUIDs on different trackers retain separate progress.

### Restarting the tracker

After a tracker restart, SQLite still contains the rip metadata. The in memory seeder registrations and socket map are gone. Therefore the tracker can return a rip's metadata while returning an empty seeder list. Clients must establish new tracker connections and announce again to repopulate availability.

### One hour and ping pong

Seeder registrations have a **one hour TTL**. Expiry is checked when the seeder store performs relevant operations; there is no need for a timer to fire at the exact expiry instant.

WebSocket ping and pong are transport control messages that help maintain or check the WebSocket connection. They are separate from the application's `announce` message. In this code, ping/pong does **not** renew the seeder registration.

The desktop normally renews registrations every 30 minutes. Disconnecting removes both roles. Registration expiry alone leaves existing data channels intact.

## 4 Read asynchronous code in two timelines

This section explains the Java control flow needed for the connection walkthrough.

### Registering a callback versus running it

```java
tracker.onOffer(this::onOffer);
```

In the acceptor constructor, this passes a reference to a method. It means: “When an offer arrives, invoke my `onOffer` method with that offer.” It does not invoke the method now.

Later, the tracker socket receives and decodes a message:

```java
offers.accept(json.treeToValue(message, IncomingOffer.class));
```

`treeToValue` turns the JSON tree into an `IncomingOffer` Java object. `offers.accept(...)` invokes the previously stored `Consumer` callback with that object. The word `accept` here belongs to Java's callback interface; it does not by itself accept a network connection.

Likewise, `uploads.accept(peer)` invokes the lambda that Alice supplied in `TrackerSession`, and that lambda calls `seeder.serve(peer)`.

### A future is an object representing a later result

```java
CompletableFuture<PeerChannel> result = new CompletableFuture<>();
// Register callbacks that may complete result later.
return result;
```

Returning this object does not complete it. The caller and the callbacks can keep references to the **same future** after the method has returned.

The coordinator can start another connection while the first one opens. `DownloadLink.check()` checks whether the connection future is done before calling `join()`. The connector completes that future when its data channel opens.

### What the timeout line does

```java
result.orTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .whenComplete((open, error) -> {
          // Clean up bookkeeping, and close resources on failure.
      });
```

This schedules a deadline and registers a completion callback. **It does not pause execution for 30 seconds.** Execution continues toward `return result`.

If success occurs after two seconds, the caller can continue after those two seconds. If no result is available by the deadline, the future completes exceptionally. Another failure may complete it exceptionally sooner. The first completion wins, whether it supplies a value or an error.

| Operation | Meaning in this project |
| --- | --- |
| `thenAcceptAsync` | After successful completion, run an action asynchronously using the produced value |
| `thenCompose` | After one async operation succeeds, start another and follow its future |
| `exceptionally` | Handle exceptional completion of the preceding stage |
| `whenComplete` | Observe completion, whether success or failure |
| `complete(value)` | Supply the successful result |
| `completeExceptionally(error)` | Supply a failure |
| `join()` | Wait in the calling thread if the future is not complete |

In `whenComplete((open, error) -> ...)`, `error` describes the future's failure; it is not something the parameter itself throws. The callback's local variable `open` is the successful `PeerChannel` value, despite its name.

The cleanup callback and the caller resuming are both consequences of completion. Do not assume `join()` waits for every separate completion callback to finish.

## 5 Bob starts a download

Read `DesktopDownload.transfer`, `TrackerSession`, `Downloader`, `DownloadLink` and `ChunkScheduler` on the feature branch.

Bob resolves the tracker and rip from the catalogue link. Before requesting data, the desktop app saves the expected hashes and rechecks any ranges marked complete in the partial file. Corrupted or absent ranges go back into the missing set.

### How a download becomes a source

1. Bob looks up `GET /rips/{id}/peers`. The tracker reports which peers have complete files and which are still downloading. An older tracker supplies only `/seeders`.
2. Bob opens up to four source connections and requests availability on upgraded channels. If only Alice has the file, every chunk is equally rare, so Bob picks one at random.
3. The coordinator reserves that chunk, checks the returned length and SHA-256, writes its range and records completion. Bob can now announce a partial copy and serve that range to Clara.
4. Clara asks Bob directly which chunks he can send. Clara can take one of Bob's verified chunks while asking Alice for a chunk none of the other connected peers have. Alice's upload goes further because Bob contributes bandwidth.
5. Each client refreshes discovery during the download. A partial peer stays out of the catalogue's seeder count. Two partial peers can finish without Alice if together they have every remaining range.

See the [local experiment and recovery scenarios](../tests/README.md#chunk-swarming) for the measured effect.

## 6 The objects involved in a peer connection

**Code to follow:** [PeerConnector](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/PeerConnector.java), [PeerAcceptor](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/seeder/PeerAcceptor.java), [PeerChannel](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/PeerChannel.java), [Rtc](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/Rtc.java).

| Object | Responsibility |
| --- | --- |
| `PeerConnector` | Bob's application helper for initiating a connection and handling the incoming answer |
| `PeerAcceptor` | Alice's application helper for handling incoming offers and handing a received channel to the seeder |
| `Rtc` | Project wrapper around the WebRTC factory, configuration, and description operations |
| `RTCPeerConnection` | Library object managing the underlying peer connection and its transports |
| `RTCDataChannel` | Library object used to send and receive application messages over that connection |
| `PeerChannel` | Project record bundling peer ID, rip ID, data channel, and underlying peer connection |

A `PeerChannel` contains both `RTCDataChannel channel` and `RTCPeerConnection connection` because the application needs to **send messages through the channel and manage the lifetime of the underlying connection**. Constructing the record does not open another connection.

Bob obtains a `PeerChannel` when the connector's future completes, passes it to the chunk request logic, and eventually closes it. Alice constructs her own wrapper when the remote data channel arrives and passes it to `Seeder.serve`. Each wrapper belongs to its own client process, including when Alice and Bob run on the same computer.

The `PeerAcceptor` constructor only installs a handler. A WebRTC connection is created when its `onOffer` method runs. Bob creates his connection when `PeerConnector.connect` runs.

### Bob enters connect

Read the method in these stages:

1. `rtc.create(ignored -> {})` creates Bob's underlying peer connection with its observers. Bob ignores remotely created data channels here because he creates the application's channel himself.

2. `pc.createDataChannel(...)` creates Bob's local data channel object. Its existence does not mean it is open.

3. A `Pending` entry stores the connection and result future, keyed by seeder ID. This lets a later answer find the correct attempt.

4. Register a channel observer. When the library reports a state change, check whether the state is `OPEN`; if so, complete the result.

5. Start producing local SDP and send it as an offer through the tracker.

6. Attach a 30 second result timeout and completion cleanup.

7. Return the future.

The channel label is the rip ID string. That label is not an IP address or a replacement for tracker routing.

The pending map also rejects a second simultaneous pending connection to the same seeder. After completion, the pending entry is removed; failure additionally closes the connection resources.

## 7 SDP and ICE explain how peers can connect

**Code to follow:** [Rtc.Connection](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/Rtc.java), particularly `localSdp`, `applyRemote`, and `config`.

### What a local description describes

SDP is a text format describing a proposed or accepted communication session. In this application, it describes the WebRTC data connection. It includes information such as the data transport, ICE credentials and candidates, and a DTLS certificate fingerprint.

It does not describe the file's chunks or hashes. File metadata answers “What am I downloading?” SDP helps answer “How can these two peers establish their connection?”

The WebRTC library generates the description from the peer connection's state. The application does not invent Bob's SDP by looking up his seeder ID.

An illustrative, shortened SDP excerpt looks like this. Placeholders and omissions make this an explanation, not a complete usable SDP:

```text
m=application 9 UDP/DTLS/SCTP webrtc-datachannel
a=ice-ufrag:<ICE username fragment>
a=ice-pwd:<ICE password>
a=fingerprint:sha-256 <certificate fingerprint>
a=sctp-port:5000
a=candidate:<foundation> 1 udp <priority> <address> <port> typ host
```

### Local and remote are relative to the machine

| Description | On Bob | On Alice |
| --- | --- | --- |
| Bob's offer | Local description | Remote description |
| Alice's answer | Remote description | Local description |

`setLocalDescription` applies this side's description to its own connection. The overload used by this Java code can generate the appropriate offer or answer from the current signaling state.

`setRemoteDescription` applies the other side's received description to this side's connection. For example, Alice applies Bob's offer as remote before generating her answer.

Neither call sends an application message to the tracker. Sending happens separately in `tracker.offer(...)` or `tracker.answer(...)`. Description exchange and readiness of the peer connection are distinct steps; this is also the separation described in the [WebRTC peer connection guide](https://webrtc.org/getting-started/peer-connections).

### Why gather candidates

A machine may have a local network address that another machine cannot reach directly. ICE gathers candidate network endpoints and performs connectivity checks to find a usable pair between the peers.

- A **host candidate** comes from a local network interface.

- A **server reflexive candidate** describes a mapped address observed through STUN.

- A **relay candidate** uses a TURN server to relay traffic.

- A **peer reflexive candidate** can be discovered during connectivity checks.

STUN helps a peer discover how its address appears from outside its network. TURN can provide a relay when direct connectivity is unavailable. A STUN server does not relay the file, and neither role is the tracker in this project. See [ICE specification](https://www.rfc-editor.org/rfc/rfc8445.html).

The configuration specifies `stun:stun.l.google.com:19302`: a particular public STUN endpoint, using the `stun` scheme and port 19302. Google is not required by WebRTC; it is the configured provider. There is no TURN server configured in the current code.

`config()` is called inside `Rtc.create(...)`, for each new peer connection. Constructing `new Rtc()` creates the factory; it does not itself create Alice's or Bob's individual peer connection or finish ICE.

### What localSdp does step by step

The method coordinates **two separate futures**:

```java
CompletableFuture<Void> set = new CompletableFuture<>();
pc.setLocalDescription(observer(set));

return set.thenCompose(ignored -> gathered
    .orTimeout(GATHERING_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .handle((ok, error) -> {
        String sdp = pc.getLocalDescription().sdp;
        return sdp;
    }));
```

This shortened version omits logging but preserves the control flow.

1. Ask WebRTC to generate and set the local description.

2. Its description observer completes `set` when that operation succeeds, or fails it on error.

3. Setting the local description starts local ICE gathering for this new connection.

4. As candidates are found, WebRTC invokes `onIceCandidate`. This project logs those callbacks.

5. When the library reports gathering state `COMPLETE`, the peer connection observer completes `gathered`.

6. After the description is set and gathering finishes, read the local SDP containing the gathered information.

This implementation waits up to **five seconds for gathering** after description setting succeeds. Its `handle` callback also runs on gathering timeout and returns the SDP available at that moment. A gathering timeout therefore does not automatically fail the whole connection attempt.

This is a wait before sending SDP approach. The code does not separately send each candidate as it arrives. Late candidates after the SDP has been sent are not forwarded through a separate candidate message.

### What applyRemote does

```java
pc.setRemoteDescription(
    new RTCSessionDescription(type, sdp),
    observer(set)
);
```

This hands the received offer or answer to the local WebRTC library. The returned future reports whether applying that description succeeded. It does not mean ICE has succeeded or the data channel is open.

The distinction between the two setters matters: **local description setting starts this side's gathering; remote description setting supplies the other side's information for negotiation and connectivity checks**. They do not both represent the same gathering event. Gathering and connectivity activity can overlap.

### Why the tracker gets SDP

The peers need a way to exchange setup information before their data connection exists. The tracker already has a WebSocket to each peer, so it forwards the SDP string. It does not need to understand the ICE candidates or choose a route. Each recipient's WebRTC library interprets the received description and performs the networking.

## 8 Follow the offer and answer from Bob to Alice and back

**Code to follow:** [client TrackerSocket](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/tracker/TrackerSocket.java), [server TrackerSocket](https://github.com/rankchef/ripp-server/blob/main/src/main/java/mk/ripp/ws/TrackerSocket.java), [PeerAcceptor](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/seeder/PeerAcceptor.java), [PeerConnector](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/PeerConnector.java).

### Bob sends the offer

```java
connection.localSdp()
    .thenAcceptAsync(sdp -> tracker.offer(seederId, ripId, sdp))
    .exceptionally(error -> {
        result.completeExceptionally(error);
        return null;
    });
```

When Bob's local SDP future succeeds, the action receives that SDP string and sends an offer through Bob's tracker WebSocket. The recipient seeder ID tells the tracker which socket to use. It does not bypass the tracker.

An outgoing offer has the logical shape:

```json
{
  "type": "offer",
  "to": "<Alice peer UUID>",
  "ripId": "<rip UUID>",
  "sdp": "<Bob SDP text>"
}
```

The tracker assigns a peer ID to every connected WebSocket, including Bob's even if he has not announced any rips. That gives Alice a return address for her answer.

The tracker validates the request and looks up Alice's live session. It forwards the offer over **Alice's existing WebSocket**, using `from` to identify Bob in the forwarded message. Alice does not need a second WebSocket to receive it.

### How Alice reaches onOffer

The dispatch chain is:

```text
Tracker sends a text message to Alice
  -> Alice TrackerSocket.onText receives it
  -> complete JSON message is parsed
  -> message type "offer" selects onIncomingOffer
  -> JSON becomes an IncomingOffer object
  -> offers.accept(offer)
  -> PeerAcceptor.onOffer(offer)
```

The final connection in that chain was installed earlier by:

```java
tracker.onOffer(this::onOffer);
```

This is the link between “we defined the behavior” in the constructor and “it runs now” after a network message.

### Alice creates the answer and prepares to serve

Inside Alice's `PeerAcceptor.onOffer`:

```java
CompletableFuture<RTCDataChannel> arrived = new CompletableFuture<>();
Rtc.Connection connection = rtc.create(arrived::complete);

connection.applyRemote(RTCSdpType.OFFER, offer.sdp())
    .thenCompose(ignored -> connection.localSdp())
    .thenAcceptAsync(sdp -> tracker.answer(offer.from(), sdp));
```

The actual method also attaches failure handling.

Alice creates her peer connection, applies **Bob's offer as her remote description**, generates her own local answer, waits for local gathering as described above, then sends the answer to Bob through the tracker.

The `arrived::complete` callback is a separate branch of the flow. When Alice's WebRTC library reports the remote data channel through `onDataChannel`, that callback completes `arrived`. Its completion handler wraps the channel and calls:

```java
uploads.accept(new PeerChannel(
    offer.from(), offer.ripId(), channel, connection.pc()
));
```

That invokes the lambda in `TrackerSession`, which calls `seeder.serve(peer)`. The seeder installs the observer that will respond to chunk requests.

Alice's code reacts to **data channel arrival** here; it does not contain Bob's explicit “wait until state is OPEN” test in this branch.

### Bob receives the answer

The tracker forwards Alice's answer to Bob. Bob's socket decodes it and calls the answer handler registered by `PeerConnector`.

```java
Pending request = pending.get(answer.from());
request.connection().applyRemote(RTCSdpType.ANSWER, answer.sdp());
```

The actual method checks for a missing pending request and attaches failure handling.

This runs **on Bob**. It does not send another answer to Bob: Bob is already receiving Alice's answer and applying it as his remote description.

### When the channel becomes open

Both descriptions being set is necessary setup, not the event that directly opens the channel. WebRTC must establish connectivity and its secure data transport, including the data channel opening procedure. The library then changes the channel state and invokes the registered state observer.

On Bob:

```java
public void onStateChange() {
    if (channel.getState() == RTCDataChannelState.OPEN) {
        result.complete(
            new PeerChannel(seederId, ripId, channel, connection.pc())
        );
    }
}
```

The `if` checks a state set by WebRTC; it does not set that state. Completing `result` now allows Bob's waiting `join()` to return.

Alice must send an answer that Bob can apply before normal setup can finish. But do not infer an exact ordering of every Java callback or method return on two different machines. Sending, receiving, and network callbacks are asynchronous.

## 9 Connection setup as one sequence

This diagram shows the important causal steps. The library performs network work between them; the application does not call the remote machine's Java methods directly.

```mermaid
sequenceDiagram
    participant B as Bob client
    participant T as Tracker
    participant A as Alice client
    Note over A: Offer handler registered and rip announced
    Note over B,T: Bob has fetched rip metadata and opened his tracker WebSocket
    B->>T: HTTP GET peers for this rip
    T-->>B: Sources including Alice
    B->>B: Create peer connection and data channel
    B->>B: Set local offer and gather candidates
    B->>T: WebSocket offer to Alice with Bob SDP
    T->>A: Forward offer with Bob peer ID
    A->>A: Dispatch to registered onOffer callback
    A->>A: Create peer connection and apply remote offer
    A->>A: Set local answer and gather candidates
    A->>T: WebSocket answer to Bob with Alice SDP
    T->>B: Forward answer with Alice peer ID
    B->>B: Apply remote answer
    Note over B,A: WebRTC performs connectivity checks and transport setup
    A->>A: Remote channel callback enables seeder handling
    B->>B: Channel OPEN callback completes result
    B->>B: Caller join returns PeerChannel
    B->>A: Binary chunk request over data channel
```

The diagram groups the two library callback outcomes for readability; it does not promise that Alice's callback always runs before Bob's callback.

### What can fail the connection future

- A failure while preparing the local description or sending the offer can reach the offer chain's `exceptionally` handler.

- Applying Alice's answer can fail and complete Bob's pending result exceptionally.

- If the channel never opens and no earlier failure completes the result, the 30 second result timeout does.

- A duplicate pending attempt to the same seeder returns an already failed future.

Some failures are only logged. In particular, the client tracker socket prints tracker error messages rather than automatically correlating them with and failing a pending connection future. In that case Bob may observe the timeout instead of an immediate tracker error.

The 30 second deadline applies to a connection attempt after the timeout is attached, not to the whole file download. Chunk requests have their own timeout.

## 10 Requesting and sending a chunk

On a `ripp/2` channel the requester installs one `DownloadLink` observer and sends `HELLO`. A complete source replies with `ALL`. A partial source sends a segmented `BITFIELD` followed by `HAVE` notifications for newly verified chunks. Each segment carries its byte offset. The receiver checks offsets, length and the last bitmap byte against the expected chunk count.

The requester assigns a unique ID to each reservation and keeps a frame assembler for each pending response. One channel can have two outstanding requests. A legacy channel uses one. A coordinator processes the bounded queues, verifies responses and serializes writes. A native WebRTC callback only copies incoming response data and signals the coordinator.

On the sender, `Seeder` enqueues requests on a bounded per-channel queue. A worker reads and hashes the requested range, then sends the frames. A fair semaphore limits concurrent reads. The worker waits if the WebRTC send buffer exceeds 512 KiB. It closes a stalled upload after 30 seconds.

The file offset is `(long) sequence * chunkSize`. Alice can therefore read a requested chunk directly from the original file. She does not need to read every earlier chunk again to reach it.

`send` hands a message to the channel; it does not wait for Bob to verify the chunk or save it. Bob performs those later steps on his side.

### Binary encoding and response frames

The application has a custom binary protocol:

| Message | Fields |
| --- | --- |
| Request | Rip UUID 16 bytes, chunk sequence 4 bytes |
| Response frame header | Rip UUID 16 bytes, sequence 4, status 1, frame index 4, frame count 4, payload length 4 |
| Response frame payload | Negotiated message limit minus header and any envelope |

The original binary request is 20 bytes and the response frame header is 33 bytes. Version 2 adds a one-byte message type and an eight-byte request ID to requests and data frames. The negotiated limit is capped at 256 KiB with a 64 KiB fallback if the remote SDP omits the limit. Status values are `0 = OK`, `1 = NOT_FOUND` and `2 = ERROR`.

Do not confuse the two levels:

- A **chunk** is a file range with a sequence number and expected SHA256 hash.

- A **frame** is one application message carrying part of a chunk response.

These application frames are also distinct from UDP packets; the transport has its own packetization.

Bob's assembler checks frame headers and consistency, stores payloads by frame index, and returns a complete response only after all frames have arrived. Before that, it returns `null`. Duplicate frames and inconsistent response fields are rejected.

The binary flag in `new RTCDataChannelBuffer(frame, true)` tells the library that this is a binary message. WebSockets and WebRTC data channels can both carry text or binary data; this project chooses JSON text for tracker signaling and binary messages for peer transfers.

Encoding is not encryption. The codec defines how fields become bytes; DTLS supplies the data channel's transport security. Hash verification is another separate operation that checks a received chunk against its expected content.

```mermaid
sequenceDiagram
    participant B as Bob downloader
    participant A as Alice seeder
    participant F as Alice file
    participant W as Bob file and database
    B->>A: Binary request for rip and chunk sequence
    A->>F: Read range at sequence times chunk size
    F-->>A: Chunk bytes
    loop Each response frame
        A-->>B: Binary header and payload
        B->>B: Add frame to assembler
    end
    B->>B: Match assembled response to reservation
    B->>B: Check identity, length, and hash
    B->>W: Write bytes at the correct offset
    B->>W: Mark sequence completed
```

## 11 Verification writing and download progress

**Code to follow:** [RipDataWriter](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/RipDataWriter.java), [DownloadingRipStore](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/store/DownloadingRipStore.java).

Receiving every frame does not yet mean the chunk is valid. The downloader checks that the response succeeded and matches the expected rip and sequence. The writer uses the download's saved metadata, checks the sequence, checks the expected length, and compares the chunk's SHA256 hash with the corresponding saved hash.

The last chunk may be smaller. For a file of 1,200,000 bytes and chunk size 524,288 bytes:

| Sequence | File offset | Expected length |
| --- | --- | --- |
| 0 | 0 | 524,288 |
| 1 | 524,288 | 524,288 |
| 2 | 1,048,576 | 151,424 |

The writer then performs:

```java
file.seek((long) sequence * download.metadata().getChunkSize());
file.write(data);
```

Only after the write succeeds does it call:

```java
downloads.saveCompleted(download.id(), completed, metadata.getTotalChunks());
```

The saved bit means the application accepted and wrote that chunk. Hash comparison uses byte contents, rather than comparing two Java array references.

### Resuming after interruption

Suppose chunks 0, 1, and 3 are complete. The downloading database retains those bits alongside the working file path and metadata. The bytes themselves are still in the file. The scheduler starts with all bits set and clears completed chunks. Chunk 2 remains eligible.

**Pause** sets a shared flag. The coordinator checks it between operations and before accepting a response. It closes the source connections and withdraws the partial copy. **Resume** returns the job to the queue.

On desktop resume, `DesktopDownload.prepare(...)` checks that the partial file exists in the selected folder and that the stored file size, chunk size, and ordered hashes match the resolved metadata. `RipDataWriter.verifySaved(...)` reads and hashes the ranges marked complete, clears bits for missing or invalid chunks, and returns the corrected bitmap for the store to save. The next transfer fetches only the missing chunks. A missing partial or incompatible metadata starts a fresh partial. Bob can also confirm a fresh download in a different folder and keep the earlier partial.

Before moving the partial file, the client withdraws the partial registration and stops its upload workers. This releases file handles before the rename.

A 10 GiB file does not need to fit in RAM. Publishing hashes it incrementally. Seeding reads the requested range. Downloading assembles a bounded set of chunk responses and writes verified ranges to disk.

`RandomAccessFile` enables seeking directly to a chunk's offset. It is useful for both serving and assembling large files, but memory use is controlled by the surrounding chunk based design. Calling `RandomAccessFile` alone would not prevent some other code from allocating a whole file sized array.

Memory includes chunk buffers, frame copies, WebRTC buffering and metadata. The full list of hashes is held in metadata. At 512 KiB per chunk, a 10 GiB file has 20,480 chunks and 640 KiB of raw SHA256 hashes, before object and encoding overhead.

## 12 Completion, failures and multiple sources

The scheduler intersects each source's advertised chunks with the missing, unreserved set. It counts how many other connected sources have each candidate and chooses randomly from the rarest group. It gives partial peers the first opportunity to claim work. A request retains its reservation through hash verification and disk write.

At most eight requests can be pending, subject to an 8 MiB payload budget. A timeout, a disconnect, an unavailable range or a bad hash releases that peer's reservations. Discovery backs off to five seconds between lookups and a failed peer spends three seconds on cooldown. The desktop queue preserves verified ranges and retries after a 45-second stall.

A pause withdraws the partial registration and stops uploads. At completion, the desktop client drains reads before moving the file on Windows, records the final path and refreshes its complete registrations. The rip ID stays the same. A periodic refresh covers both kinds of registrations on one tracker socket.

## 13 Callback and future reference

### Which observer is used where

The library calls registered observer methods when their corresponding events occur. `@Override` only tells Java that a method implements or overrides an inherited method; it does not schedule the callback.

| Observer or callback location | Event | What our code does |
| --- | --- | --- |
| Client `TrackerSocket` implements `WebSocket.Listener` | Socket opened or text received | Saves the socket, requests further events, assembles text, and dispatches JSON |
| `PeerConnectionObserver` in `Rtc.create` | ICE candidate discovered | Logs it |
| Same peer connection observer | ICE gathering becomes `COMPLETE` | Completes `gathered` |
| Same peer connection observer | ICE or peer connection state changes; selected pair changes | Logs diagnostics |
| Same peer connection observer | Remote data channel arrives | Invokes `remoteChannels.accept(channel)` |
| `SetSessionDescriptionObserver` in `Rtc.Connection.observer` | Setting a description succeeds or fails | Completes or fails the associated `set` future |
| `RTCDataChannelObserver` in `PeerConnector.connect` | Channel state changes to `OPEN` | Completes Bob's connection result |
| `Seeder.Upload` | Request arrives | Queues it for an upload worker |
| `DownloadLink` | Response frame arrives | Queues the frame and wakes the coordinator |
| Same downloader channel observer | Channel becomes `CLOSED` while awaiting response | Marks the link failed so its reservations can be released |

The upload worker polls the channel's buffered amount before sending.

The `PeerAcceptor.onOffer` and `PeerConnector.onAnswer` methods are application callbacks invoked by the tracker socket dispatch code. They are not directly invoked by WebRTC.

### Link application calls to later library events

| Our call | Immediate meaning | Related later events |
| --- | --- | --- |
| `rtc.create(...)` | Create a configured peer connection and register its observer | That observer receives subsequent connection events |
| `pc.createDataChannel(...)` on Bob | Create the local channel object | After negotiation and transport setup, Alice receives the remote channel event |
| `pc.setLocalDescription(...)` | Generate and apply this side's description in the overload used here | Description observer completes; local gathering reports candidates and state |
| `pc.setRemoteDescription(...)` | Apply the received description | Description observer completes; network negotiation and connectivity may advance |
| `channel.registerObserver(...)` | Register event handling behavior | Does not itself generate an incoming message or an open state |
| `channel.send(...)` | Submit an application message to the transport | If delivered, the other side's channel observer receives `onMessage` |
| `channel.close()` | Start closing the local channel | Channel state changes are reported as closure progresses |

These are causal relationships, not a promise that one API call directly invokes exactly one callback next. Network success, failure, and concurrent work affect the events observed.

### The futures are waiting for different things

| Future | Completes when | What success does not mean |
| --- | --- | --- |
| `set` in description operations | WebRTC reports that description setting succeeded | The data channel is open |
| `gathered` in `Rtc.create` | Local ICE gathering reports `COMPLETE` | A candidate pair has connected |
| Returned `localSdp()` future | Local description is available after gathering completes or its wait times out | The other peer received the SDP |
| Bob's `result` in `connect` | His channel observer sees `OPEN` | A file chunk has arrived |
| Alice's `arrived` | Her peer connection observer reports a remote data channel | The whole file has been served |
| Peer discovery lookup | The tracker returned peer records | An advertised source is reachable |

Also distinguish `socket.sendText(...).join()` from `peers.connect(...).join()`. The first waits for the WebSocket send operation; it does not wait for the remote peer's answer. The second waits for the connector's result future.

For the internal data channel opening exchange, see [Data Channel Establishment Protocol](https://www.rfc-editor.org/rfc/rfc8832.html). Those protocol messages are handled by the WebRTC library, separately from the application's tracker offer and answer JSON.

## 14 Tracker and source code reading map

### Tracker endpoints

**Code to follow:** [server Main](https://github.com/rankchef/ripp-server/blob/main/src/main/java/mk/ripp/Main.java), [RipController](https://github.com/rankchef/ripp-server/blob/main/src/main/java/mk/ripp/controller/RipController.java).

| Endpoint | Purpose |
| --- | --- |
| `POST /rips/create` | Validate metadata and return a new rip ID with `201` |
| `GET /rips` | Return recent rip summaries |
| `GET /rips/{id}` | Return the full metadata for a rip |
| `GET /rips/{id}/seeders` | Return currently registered seeder IDs for a known rip |
| `GET /rips/{id}/peers` | Return complete and partial sources with protocol versions |
| WebSocket `/ws` | Handle announce, swarm, offer and answer messages |

Metadata validation checks fields such as file name, nonnegative file size, positive chunk size, the required number of hashes, and the 32 byte length of each SHA256 hash.

A known rip with no available seeders is different from a nonexistent rip. The first can return an empty seeder list while its metadata remains available.

On the WebSocket side, the server derives the sender's peer ID from the connection, checks an offer's target availability for the requested rip, and routes to the target socket. It forwards the SDP without interpreting its connection details.

### Reading order by responsibility

The source links open the corresponding files on GitHub. Method names are useful anchors if the files move later.

| Follow this question | Read these classes and methods |
| --- | --- |
| Which branch does Alice or Bob run | Client `Main`, seed and download paths |
| How does a file get a new rip ID | `RipCreator.create`, `FileSplitter`, `TrackerClient.create`, `RipStore.publish` |
| Where does Bob open signaling and look up seeders | `TrackerSession.connector`, `Downloader.transfer`, `TrackerClient.peers` |
| What does the tracker retain | Server `RipController`, `RipStore`, `SeedStore` |
| Where do signaling messages go | Client and server `TrackerSocket` |
| How does Bob establish a peer session | `PeerConnector.connect`, `onAnswer` |
| How does Alice respond | `PeerAcceptor` constructor and `onOffer` |
| How are SDP and ICE coordinated | `Rtc.create`, `config`, `Connection.localSdp`, `applyRemote` |
| What represents a usable peer in application code | `PeerChannel` |
| How are chunks requested and sent | `ChunkScheduler.reserve`, `DownloadLink.request`, `Seeder.serve`, `RipDataSource.read` |
| How are bytes represented on the channel | `RipDataCodec` and its `Assembler` |
| How are integrity and disk placement handled | `RipDataWriter.write`, `FileChunkHash` |
| How does resume and completion work | `DesktopDownload.prepare/transfer`, `DownloadingRipStore`, `RipDataWriter.verifySaved`, `TrackerSession.refresh` |

## 15 Fast refresher

Use these pairs to recover the distinctions that are easiest to mix up.

| Keep these separate | Reminder |
| --- | --- |
| Published rip and active seeder | Metadata can exist even when nobody is currently advertised as serving it |
| Local database record and file bytes | The database records metadata, paths, and progress; files hold the content |
| HTTP client and tracker socket | Metadata requests and persistent signaling use different communication mechanisms |
| Tracker WebSocket and peer data channel | The tracker routes setup; the peers carry chunk messages |
| Seeder ID and network endpoint | The ID routes signaling through the tracker; ICE finds usable endpoints |
| Register callback and invoke callback | Passing a lambda saves behavior; an event dispatch executes it later |
| Return future and complete future | Returning exposes the object; completing supplies its result later |
| Timeout and blocking wait | `orTimeout` schedules failure; `join` can block the caller |
| Description applied and gathering complete | Different observers complete different futures |
| Gathering complete and connection ready | Having candidates does not prove a working peer path |
| Both descriptions present and channel open | WebRTC still has transport setup to perform |
| Local and remote SDP | The names depend on whose machine is applying the description |
| Channel arrived and explicit open check | Alice reacts to arrival; Bob's connector explicitly waits for `OPEN` |
| Frame and chunk | Frames carry one chunk response in smaller messages |
| Response assembled and chunk accepted | Hash and length checks happen after assembly |
| Seeding registration and active serving | Database insertion and announce do not install a request handler |
| Ping pong and announce renewal | Transport liveness does not update the application's one hour registration |
| Resume support and automatic recovery | Persisted progress enables retry; it does not itself start one |

### Questions to check your understanding

1. Where is Alice's incoming offer behavior registered, and which later call invokes it?

2. Why can Bob's `connect` return before a `PeerChannel` exists?

3. What exact callback completes Bob's connection future successfully?

4. Whose description is remote when Alice applies Bob's offer?

5. Which future is completed by ICE gathering, and why is that not the connection future?

6. How does the tracker route Bob's offer without interpreting ICE?

7. Where did Bob obtain the expected hash before Alice sent the chunk?

8. Which operation happens first: writing chunk bytes or saving the completed bit?

9. Why can a tracker restart preserve metadata but lose seeder availability?

10. What does the desktop flow start after saving the file so Bob can serve the same rip?

11. How does Carol join Alice’s rip instead of publishing an independent copy?

The central flow to reconstruct is: **publish metadata → prepare handlers → announce → discover → exchange descriptions → establish the data channel → request and assemble chunks → verify and write → persist progress → finish**.
