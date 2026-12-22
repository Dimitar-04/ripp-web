package mk.ripp.desktop;

import mk.ripp.tracker.TrackerClient;

// Run against a selected catalogue link. No queue changes or file transfers.
public class DownloadHandoffSmoke {
    public static void main(String[] args) throws Exception {
        var request = Handoff.parse(args[0]);
        var rip = request.rip();
        var windows = Handoff.parse(args[0].replace("download?", "download/?"));
        if (!rip.equals(windows.rip())) throw new AssertionError("Windows normalized the link incorrectly");
        if (!rip.value().equals(args[1])) throw new AssertionError("Wrong tracker or rip");
        try (var tracker = new TrackerClient(rip.tracker())) {
            var metadata = tracker.metadata(rip.ripId());
            System.out.println(metadata.getFileSize());
        }
    }
}
