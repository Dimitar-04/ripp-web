# RIPP Study Guide From Publishing to Downloading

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
```

### The identifiers have different jobs

- **Rip ID:** identifies a published file description on the tracker. It is a UUID, not the file bytes or its hash.

- **Seeder or peer ID:** identifies a client's current tracker WebSocket session. The tracker uses it to find the recipient socket.

- **Chunk sequence:** the zero based position of a chunk within the file.

- **Frame index:** the position of a smaller message within one chunk response.

Knowing Alice's seeder ID does not give Bob a direct network connection to Alice. Bob sends that ID to the tracker so the tracker can route his offer to the right existing WebSocket.

## 2 Alice publishes and announces a file

**Code to follow:** [client Main](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/Main.java), [RipCreator](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/rip/RipCreator.java), [FileSplitter](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/file/FileSplitter.java).

Publishing starts with the original file on Alice's disk. `FileSplitter` reads it in chunks of **512 KiB**, calculates a SHA256 hash for each chunk, and builds metadata containing the file name, file size, chunk size, and ordered chunk hashes. Splitting here means reading logical ranges of the original file; it does not produce a directory of separate chunk files.

`RipCreator.create(file)` sends the metadata to `POST /rips/create`. `RipStore.publish()` inserts a new row with a fresh UUID on every successful publication. The tracker returns HTTP `201` with the new rip metadata. Even identical files published on the same tracker receive independent IDs and seeder counts.

Alice saves the returned ID alongside her original local file path and metadata with `SeedingRipStore.save(...)`. Reseeding the same ID updates that local record. To join an existing rip, a peer announces that ID after downloading it. Publishing the file again creates a separate listing. The tracker receives the filename and file metadata. The full path stays in the seeder's local database.

If the program says:

```text
Could not save the tracker rip <id> locally
```

the tracker returned an ID successfully and Alice's local database write failed. The tracker has the rip description. Alice needs a successful local save before that run can continue to announcement. These operations are independent across the two machines.

### Preparing to receive requests

The next part of Alice's setup is:

```java
TrackerSocket socket = new TrackerSocket(TRACKER);
Seeder seeder = new Seeder(new RipDataSource(seeding, new FileSplitter()));

new PeerAcceptor(socket, rtc, peer -> {
    System.out.println("Peer " + peer.peerId() + " connected for " + peer.ripId());
    seeder.serve(peer);
});

socket.connect();
socket.announce(seeding.ids());
```

Read this as a sequence of preparations:

1. Construct the object that will communicate with the tracker.

2. Construct the service that can read requested chunks from local files.

3. Register what to do when an incoming peer connection becomes available.

4. Open the tracker WebSocket.

5. Tell the tracker which rip IDs Alice currently advertises.

The `PeerAcceptor` constructor registers the incoming offer handler. It does not open a WebRTC connection or execute `seeder.serve(peer)` immediately. The lambda is saved for later.

This is why registering the handler **before announcing** is sensible: once Alice is discoverable, Bob may immediately try to connect.

### What announce means

`socket.announce(seeding.ids())` means: “For this tracker connection, these are the rips I say I can serve.”

It sends an `announce` JSON message over the already open **WebSocket endpoint `/ws`**. There is no separate HTTP announce endpoint. The tracker associates the announced rip IDs with the peer ID assigned to that socket. A new announce replaces that peer's previous set and renews its registration lifetime.

Announce does not upload the file or establish a peer connection. It changes discoverability.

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

The current menu uses `data/seeder.db` for seed mode, `data/downloads.db` for active downloads, and `data/downloader-seeding.db` for files registered by the downloader after completion. These paths are relative to the process working directory.

The desktop download flow keeps its `downloads.db` and `seeding.db` in a separate local folder for each tracker ID. This keeps progress distinct when two trackers use the same rip UUID. Its download record points to a `.part` file in Bob's selected folder.

### Restarting the tracker

After a tracker restart, SQLite still contains the rip metadata. The in memory seeder registrations and socket map are gone. Therefore the tracker can return a rip's metadata while returning an empty seeder list. Clients must establish new tracker connections and announce again to repopulate availability.

### One hour and ping pong

Seeder registrations have a **one hour TTL**. Expiry is checked when the seeder store performs relevant operations; there is no need for a timer to fire at the exact expiry instant.

WebSocket ping and pong are transport control messages that help maintain or check the WebSocket connection. They are separate from the application's `announce` message. In this code, ping/pong does **not** renew the seeder registration.

The current client has no periodic reannounce scheduler. An open WebSocket alone therefore does not guarantee continued discovery after the registration expires. Disconnecting also removes that session's registration. Expiry does not itself tear down an already established peer data channel.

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

Likewise, `uploads.accept(peer)` invokes the lambda that Alice supplied in `Main`, and that lambda calls `seeder.serve(peer)`.

### A future is an object representing a later result

```java
CompletableFuture<PeerChannel> result = new CompletableFuture<>();
// Register callbacks that may complete result later.
return result;
```

Returning this object does not complete it. The caller and the callbacks can keep references to the **same future** after the method has returned.

The caller does:

```java
PeerChannel peer = peers.connect(seederId, ripId).join();
```

`connect(...)` returns a future. `join()` waits on that future if it is still incomplete. A callback running through the WebRTC library can later call:

```java
result.complete(new PeerChannel(seederId, ripId, channel, connection.pc()));
```

That makes the result available and allows `join()` to return. If the future already completed before `join()` was called, there is no waiting.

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

**Code to follow:** [DownloadSession](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/DownloadSession.java), [Downloader](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/Downloader.java), especially `download`, `transfer`, `fresh`, and `pull`.

Bob chooses one result identified by tracker ID and rip ID. The catalogue sends one query per available tracker in parallel. Each tracker returns its best 25 matching summaries with current seeder counts. The web service orders the combined rows by seeder count and shows up to 25. Identical names remain separate. The selected tracker supplies the full metadata and hashes directly to Bob.

A tracker registers on startup and repeats the same request every 60 seconds. The web server verifies a short-lived value at the advertised endpoint. After 180 seconds without a refresh, the tracker drops out of searches until it registers again. A failed lookup also causes a 30-second cooldown. After a web restart, existing IDs return to search on the next refresh. These timers are independent of the one-hour peer announcement lifetime.

### What runs before the shared transfer loop

- **Menu.** `Main` creates the stores and a `DownloadSession`, then `session.connect()` opens the tracker WebSocket and returns the `Downloader`. `Downloader.download(ripId, directory)` fetches metadata, calls `downloads.start(...)` to create or reuse a download record, then calls `transfer(...)`.
- **Desktop.** After fetching metadata and confirming the folder, `DesktopDownload.prepare(...)` creates or verifies the partial file and its download record. It opens a `DownloadSession` and passes that prepared record directly to `Downloader.transfer(...)`.

### What the shared transfer loop does

1. Read the saved completion count and return early if all chunks are already complete.
2. Ask the tracker for active seeder IDs with `GET /rips/{id}/seeders`. An empty list means this rip currently has no advertised seeders.
3. Choose a seeder from that list and call `peers.connect(seederId, ripId).join()`.
4. Once connected, call `pull(...)` to request missing chunks, verify and write them, and report completed progress.

**Bob persists the expected chunk hashes before requesting any chunks from Alice.** Those are the hashes the writer uses to check each response.

### What fresh actually does

```java
private DownloadingRipStore.Download fresh(UUID ripId) {
    return downloads.find(ripId)
        .orElseThrow(() -> new IllegalStateException("No download " + ripId));
}
```

`fresh` simply reads the latest persisted download record. It does not contact a seeder, discover peers, download data, or refresh tracker metadata.

A previously returned `Download` object is a snapshot. Updating the database does not automatically update that old object's bitmap. Calling `fresh` again gives the code an updated snapshot.

```java
var download = fresh(ripId);
for (int sequence : download.missing()) {
    // Request and process this chunk.
}
```

The missing list is obtained once on entry to that loop, not reloaded before every iteration. In the current sequential downloader, it supplies the chunk indices still needed when that pull begins.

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

That invokes the lambda in `Main`, which calls `seeder.serve(peer)`. The seeder installs the observer that will respond to chunk requests.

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
    B->>T: HTTP GET seeders for this rip
    T-->>B: Live seeder IDs including Alice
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

**Code to follow:** [Downloader.request](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/Downloader.java), [Seeder](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/seeder/Seeder.java), [RipDataSource](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/seeder/RipDataSource.java), [RipDataCodec](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/RipDataCodec.java).

### Bob asks for one sequence number

For each missing chunk, `pull` creates a `RipDataRequest(ripId, sequence)` and calls `request`.

That method creates a reply future and a frame assembler, then registers a data channel observer. It sends the encoded request and waits using:

```java
return reply.orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
```

Here the caller waits up to 30 seconds because of `join()` and the request timeout. Meanwhile, the library can deliver incoming messages to the observer. Once the assembler has a complete response, the observer completes `reply`. The request unregisters its observer in a `finally` block, so the next request or channel closure starts without that observer.

The earlier connector observer watched for the channel opening. The request observer now handles incoming response data and closure while waiting for that response. They serve different phases of the same channel's lifetime.

### Alice handles the request

`Seeder.serve(peer)` registers the message observer on Alice's channel. When WebRTC invokes its `onMessage`:

1. Decode the binary request.

2. Find the requested rip in Alice's seeding database.

3. Use its saved file path and chunk size to read the requested range from disk.

4. Produce an `OK`, `NOT_FOUND`, or `ERROR` response.

5. Encode that response into frames.

6. Call the library's `channel.send(...)` for each frame.

The file offset is `(long) sequence * chunkSize`. Alice can therefore read a requested chunk directly from the original file. She does not need to read every earlier chunk again to reach it.

`send` hands a message to the channel; it does not wait for Bob to verify the chunk or save it. Bob performs those later steps on his side.

### Binary encoding and response frames

The application has a custom binary protocol:

| Message | Fields |
| --- | --- |
| Request | Rip UUID 16 bytes, chunk sequence 4 bytes |
| Response frame header | Rip UUID 16 bytes, sequence 4, status 1, frame index 4, frame count 4, payload length 4 |
| Response frame payload | At most 16 KiB of chunk data |

A request is 20 bytes. A response frame header is 33 bytes. The codec uses Java `ByteBuffer` integer operations with the default big endian order. Status values are `0 = OK`, `1 = NOT_FOUND`, and `2 = ERROR`.

A full 512 KiB chunk is split into 32 payload frames of 16 KiB each. This keeps individual data channel messages smaller. **16 KiB is this application's framing choice, not a universal WebRTC maximum.**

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
    B->>B: Complete response future
    B->>B: Check identity, length, and hash
    B->>W: Write bytes at the correct offset
    B->>W: Mark sequence completed
```

## 11 Verification writing and download progress

**Code to follow:** [RipDataWriter](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/RipDataWriter.java), [DownloadingRipStore](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/store/DownloadingRipStore.java).

Receiving every frame does not yet mean the chunk is valid. The downloader checks that the response succeeded and matches the expected rip and sequence. The writer looks up the saved metadata, checks the sequence, checks the expected length, and compares the chunk's SHA256 hash with the corresponding saved hash.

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
downloads.markCompleted(response.ripId(), sequence);
```

The saved bit means the application accepted and wrote that chunk. Hash comparison uses byte contents, rather than comparing two Java array references.

### Resuming after interruption

Suppose chunks 0, 1, and 3 are complete. The downloading database retains those bits alongside the working file path and metadata. The bytes themselves are still in the file. `missing()` supplies the indices that still need to be requested, including chunk 2.

In the **desktop flow**, Stop sets a shared flag. The worker checks it between operations, throws a cancellation exception when it observes the flag, and closes the session as it unwinds. A request already in progress can finish or time out before the worker stops. The popup can then start a new session with **Resume**. Opening the same rip again also lets Bob resume from the stored partial path.

On desktop resume, `DesktopDownload.prepare(...)` checks that the partial file exists in the selected folder and that the stored file size, chunk size, and ordered hashes match the resolved metadata. `RipDataWriter.verifySaved(...)` reads and hashes the ranges marked complete, clears bits for missing or invalid chunks, and returns the corrected bitmap for the store to save. The next transfer fetches only the missing chunks. A missing partial or incompatible metadata starts a fresh partial. Bob can also confirm a fresh download in a different folder and keep the earlier partial.

The **menu flow** calls `downloads.start(...)`, which reuses the stored path and bitmap for that rip ID. It trusts the saved bits. In both flows, writing a chunk and committing its completion bit are separate operations, so a chunk written just before an interruption may still be requested again if its bit was never saved.

### Large files and memory

A 10 GiB file does not need to fit in RAM. Publishing hashes it incrementally. Seeding reads the requested range. Downloading assembles one chunk response, verifies it, and writes that range to disk.

`RandomAccessFile` enables seeking directly to a chunk's offset. It is useful for both serving and assembling large files, but memory use is controlled by the surrounding chunk based design. Calling `RandomAccessFile` alone would not prevent some other code from allocating a whole file sized array.

Memory includes chunk buffers, frame copies, WebRTC buffering, and metadata; it is not literally one 16 KiB frame. The full list of hashes is held in metadata. At 512 KiB per chunk, a 10 GiB file has 20,480 chunks and 640 KiB of raw SHA256 hashes, before object and encoding overhead.

## 12 Completion failures and using multiple seeders

**Code to follow:** [Downloader.download and finish](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/peer/downloader/Downloader.java), [client Main](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/Main.java).

### A connection lasts for a pull

The relevant scope is:

```java
PeerChannel peer = peers.connect(seederId, ripId).join();
try {
    advanced = pull(peer, ripId, progress, cancelled);
} finally {
    peer.close();
}
```

`pull` loops over the missing chunks, requesting them sequentially. The connection closes after that pull returns or throws. It is **not deliberately closed after every successful chunk**.

A pull may stop early because a response is missing, invalid, or unsuccessful. Then the outer loop can try another seeder.

### Fallback behavior

The downloader fetches a seeder list once and selects from it using an index. Connection errors, response timeouts, channel closure, and invalid responses can cause an attempt to stop. Saved completed chunks remain available for the next attempt.

This is basic sequential fallback. The current invocation does not continuously refresh discovery, wait indefinitely for new peers, or automatically reconnect to the tracker. The failure threshold can end the download attempt.

The counter tracks unsuccessful attempts. A connection or transfer exception adds one failure. A pull that returns `false` also adds one, while a successful pull resets the counter. The downloader stops when the counter reaches the size of the seeder list. Cancellation exits the transfer separately.

### When Bob can become a seeder

Once all chunks are verified, the **desktop flow** moves the `.part` file to the final path, saves that path in its seeding database, and removes the in-progress record. The window starts `DesktopDownload.seed(...)` in the background. That method creates a `Seeder` and a `PeerAcceptor`, opens a new tracker WebSocket, and announces the seeding database's IDs. Bob serves the **same rip ID** he downloaded. Closing the window ends that seeding session, and the tracker removes Bob from its live list.

The **menu download flow** uses `Downloader.finish(...)` to record the file if needed, remove the active download row, and announce the seeding database's IDs on the existing socket. That branch currently installs no `PeerAcceptor` or `Seeder`, so the tracker can list the peer even though this menu branch has no serving handler. [DesktopDownload](https://github.com/rankchef/ripp-client/blob/main/src/main/java/mk/ripp/handoff/DesktopDownload.java)

### Could several seeders download chunks at once

Yes, the representation can support it: every chunk has an index, expected hash, and destination offset, so chunks need not arrive in file order. The existing random access writer provides the basic placement mechanism.

The current downloader still requests one chunk at a time from one connected seeder. Parallel downloading would require additional coordination, such as:

- Assign different missing chunks to different connected peers.

- Track missing, in flight, and completed chunks separately.

- Reassign work when a peer fails.

- Bound memory and the number of outstanding requests.

- Coordinate progress updates and file writes.

- Match responses to requests without replacing another pending request's observer.

A straightforward extension would keep one outstanding request per peer while using several peers concurrently. Simply calling the existing request method concurrently on the same channel is insufficient because it installs an observer for each request.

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
| `RTCDataChannelObserver` in `Seeder.serve` | Request message arrives | Reads and sends the requested chunk |
| `RTCDataChannelObserver` in `Downloader.request` | Response frame arrives | Assembles the response and completes `reply` when ready |
| Same downloader channel observer | Channel becomes `CLOSED` while awaiting response | Fails `reply` |

The buffered amount callbacks are empty in these application observers. They are not being used to implement send queue backpressure.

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
| Bob's `reply` in `request` | A complete response has been assembled | Its payload passed hash verification and was written |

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
| WebSocket `/ws` | Handle announce, offer, and answer messages |

Metadata validation checks fields such as file name, nonnegative file size, positive chunk size, the required number of hashes, and the 32 byte length of each SHA256 hash.

A known rip with no available seeders is different from a nonexistent rip. The first can return an empty seeder list while its metadata remains available.

On the WebSocket side, the server derives the sender's peer ID from the connection, checks an offer's target availability for the requested rip, and routes to the target socket. It forwards the SDP without interpreting its connection details.

### Reading order by responsibility

The source links open the corresponding files on GitHub. Method names are useful anchors if the files move later.

| Follow this question | Read these classes and methods |
| --- | --- |
| Which branch does Alice or Bob run | Client `Main`, seed and download paths |
| How does a file get a new rip ID | `RipCreator.create`, `FileSplitter`, `TrackerClient.create`, `RipStore.publish` |
| Where does Bob open signaling and look up seeders | `DownloadSession.connect`, `Downloader.transfer`, `TrackerClient.seeders` |
| What does the tracker retain | Server `RipController`, `RipStore`, `SeedStore` |
| Where do signaling messages go | Client and server `TrackerSocket` |
| How does Bob establish a peer session | `PeerConnector.connect`, `onAnswer` |
| How does Alice respond | `PeerAcceptor` constructor and `onOffer` |
| How are SDP and ICE coordinated | `Rtc.create`, `config`, `Connection.localSdp`, `applyRemote` |
| What represents a usable peer in application code | `PeerChannel` |
| How are chunks requested and sent | `Downloader.pull/request`, `Seeder.serve`, `RipDataSource.read` |
| How are bytes represented on the channel | `RipDataCodec` and its `Assembler` |
| How are integrity and disk placement handled | `RipDataWriter.write`, `FileChunkHash` |
| How does resume and completion work | `DesktopDownload.prepare/transfer/seed`, `DownloadingRipStore`, `RipDataWriter.verifySaved`, `Downloader.fresh/finish` |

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
