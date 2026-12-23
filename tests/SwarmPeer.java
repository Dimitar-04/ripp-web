package mk.ripp.desktop;

import mk.ripp.file.FileSplitter;
import mk.ripp.config.ClientPaths;
import mk.ripp.store.DownloadingRipStore;
import java.security.MessageDigest;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import mk.ripp.peer.Rtc;
import mk.ripp.peer.seeder.*;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.*;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.LockSupport;

/** One isolated desktop transfer or an intentionally rate-limited legacy origin. */
public class SwarmPeer {
    public static void main(String[] args) throws Exception {
        URI tracker = URI.create(args[0]);
        Path file = Path.of("payload.bin").toAbsolutePath();
        try (var rtc = new Rtc()) {
            if (args[1].equals("origin")) {
                byte[] bytes = new byte[256 * 32768 + 157];
                new Random(42).nextBytes(bytes);
                Files.write(file, bytes);
                boolean upgraded = Boolean.getBoolean("test.upgraded");
                int size = upgraded ? FileSplitter.DEFAULT_CHUNK_SIZE : 32768;
                var metadata = new FileSplitter().createMetadata(file, size);
                try (var api = new TrackerClient(tracker); var socket = new TrackerSocket(tracker)) {
                    UUID id = api.create(metadata, "swarm");
                    var rip = new SeedingRipStore.StoredRip(new SeedingRipStore.SeededRip(id, file, size), metadata);
                    Object throttle = new Object();
                    var source = new RipDataSource(request -> {
                        synchronized (throttle) {
                            LockSupport.parkNanos(10_000_000);
                        }
                        return request.equals(id) ? Optional.of(rip) : Optional.empty();
                    });
                    try (var seeder = new Seeder(source);
                         var incoming = new PeerAcceptor(socket, rtc, seeder::serve)) {
                        socket.connect();
                        if (upgraded) {
                            // Keep this fixture compilable against the sequential client as well.
                            TrackerSocket.class.getMethod("swarm", List.class, List.class)
                                    .invoke(socket, List.of(id), List.of());
                        } else socket.announceWithoutResult(List.of(id));
                        System.out.println("READY " + id);
                        for (int command; (command = System.in.read()) != -1;) {
                            if (command == 's') socket.announceWithoutResult(List.of());
                            if (command == 'r') socket.announceWithoutResult(List.of(id));
                            if (command == 'q') break;
                        }
                    }
                }
            } else {
                UUID id = UUID.fromString(args[1]);
                try (var session = new TrackerSession(tracker, rtc)) {
                    var metadata = session.client().metadata(id);
                    var download = new DesktopDownload(id, tracker, tracker.toASCIIString(), metadata);
                    boolean recovery = args.length > 2;
                    if (recovery) {
                        // Reconstruct disjoint saved ranges, then let desktop resume rehash them.
                        int index = Integer.parseInt(args[2]);
                        String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                .digest(tracker.toASCIIString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        Path db = ClientPaths.stateRoot().resolve("trackers").resolve(key).resolve("downloads.db");
                        var partial = file.resolveSibling("resume.part");
                        byte[] data = new byte[(int) metadata.getFileSize()];
                        new Random(42).nextBytes(data);
                        var saved = new BitSet();
                        for (int i = 0; i < metadata.getTotalChunks(); i++) {
                            if (i % 3 == index && !(args[3].equals("missing") && i == 256)) saved.set(i);
                            else Arrays.fill(data, i * 32768, Math.min(data.length, (i + 1) * 32768), (byte) 0);
                        }
                        Files.write(partial, data);
                        try (var store = new DownloadingRipStore(db)) {
                            store.restart(id, partial, metadata);
                            store.saveCompleted(id, saved, metadata.getTotalChunks());
                        }
                        System.out.println("PREPARED");
                        System.in.read();
                    }
                    var pause = new AtomicBoolean();
                    boolean resumed = false;
                    while (true) {
                        boolean mayPause = recovery && args[2].equals("0") && !resumed;
                        try {
                            download.transfer(file.getParent(), file.getFileName().toString(), count -> {
                                if (mayPause && count >= 104) pause.set(true);
                                if (count == 256) System.out.println("ONE_LEFT");
                                if (count == metadata.getTotalChunks()) System.out.println("COMPLETE");
                            }, pause::get, session);
                            break;
                        } catch (CancellationException e) {
                            if (!pause.get()) throw e;
                            System.out.println("PAUSED");
                            System.in.read();
                            resumed = true;
                            pause.set(false);
                        }
                    }
                    if (recovery) {
                        session.refresh();
                        System.out.println("PROMOTED");
                        System.in.read();
                    }
                }
            }
        }
    }
}
