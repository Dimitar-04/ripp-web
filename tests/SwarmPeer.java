package mk.ripp.desktop;

import mk.ripp.file.FileSplitter;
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
                var metadata = new FileSplitter().createMetadata(file, 32768);
                try (var api = new TrackerClient(tracker); var socket = new TrackerSocket(tracker)) {
                    UUID id = api.create(metadata, "swarm");
                    var rip = new SeedingRipStore.StoredRip(new SeedingRipStore.SeededRip(id, file, 32768), metadata);
                    var source = new RipDataSource(request -> {
                        LockSupport.parkNanos(10_000_000);
                        return request.equals(id) ? Optional.of(rip) : Optional.empty();
                    });
                    try (var seeder = new Seeder(source);
                         var incoming = new PeerAcceptor(socket, rtc, seeder::serve)) {
                        socket.connect();
                        socket.announceWithoutResult(List.of(id));
                        System.out.println("READY " + id);
                        System.in.read();
                    }
                }
            } else {
                UUID id = UUID.fromString(args[1]);
                try (var session = new TrackerSession(tracker, rtc)) {
                    var metadata = session.client().metadata(id);
                    var download = new DesktopDownload(id, tracker, tracker.toASCIIString(), metadata);
                    download.transfer(file.getParent(), file.getFileName().toString(), count -> {
                        if (count == metadata.getTotalChunks()) System.out.println("COMPLETE");
                    }, () -> false, session);
                }
            }
        }
    }
}
