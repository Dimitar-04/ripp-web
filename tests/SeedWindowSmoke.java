package mk.ripp.handoff;

import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.tracker.TrackerClient;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowEvent;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/** Opt-in Swing integration test. Run only in the suite's isolated temporary directory. */
public class SeedWindowSmoke {
    public static void main(String[] args) {
        try {
            run();
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        if (!SeedWindow.accepts("ripp://seed/") || SeedWindow.accepts("ripp://seed?file=secret")
                || SeedWindow.accepts("ripp://seed/path")) throw new AssertionError("Invalid seed link handling");
        Path home = Path.of(System.getProperty("user.home"));
        Path destination = Files.createDirectory(home.resolve("Downloads"));
        byte[] bytes = new byte[1100000];
        new Random(5).nextBytes(bytes);
        Path source = Files.write(home.resolve("Seed sample.bin"), bytes);
        String catalogue = System.clearProperty("ripp.catalogueBaseUrl");
        mk.ripp.Main.main(new String[0]);
        JFrame direct = await(() -> frame("Seed with RIPP"));
        choose(direct, source);
        click(direct, "Start seeding");
        await(() -> button(direct, "Copy rip ID"));
        click(direct, "Stop seeding");
        System.setProperty("ripp.catalogueBaseUrl", catalogue);
        mk.ripp.Main.main(new String[]{"seed"});
        JFrame configured = await(() -> frame("Seed with RIPP"));
        await(() -> button(configured, "Open catalogue"));
        click(configured, "Cancel");
        var target = CatalogueHandoff.seedTarget();
        var previous = DesktopSeed.publish(target, Files.createFile(home.resolve("earlier.txt")), 0, null);
        mk.ripp.Main.main(new String[]{"ripp://seed"});
        JFrame alice = await(() -> frame("Seed with RIPP"));
        choose(alice, source);
        var nameField = await(() -> components(alice).filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> label.getText().equals("Rip name"))
                .map(label -> (JTextField) label.getLabelFor()).findFirst().orElse(null));
        SwingUtilities.invokeAndWait(() -> nameField.setText("Named desktop sample"));
        click(alice, "Start seeding");
        await(() -> button(alice, "Copy link"));
        await(() -> !nameField.isEditable() && nameField.getText().equals("Named desktop sample") ? true : null);
        var connected = new AtomicBoolean();
        var peerLabel = await(() -> components(alice).filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> label.getText().contains("0 peers connected")).findFirst().orElse(null));
        SwingUtilities.invokeAndWait(() -> peerLabel.addPropertyChangeListener("text", event -> {
            if (event.getNewValue().toString().contains("1 peer connected")) connected.set(true);
        }));
        try (var http = HttpClient.newHttpClient(); var tracker = new TrackerClient(target.tracker())) {
            var api = CatalogueHandoff.catalogueBase().resolve("api/catalogue/rips?q=Seed%20sample");
            var body = http.send(HttpRequest.newBuilder(api).build(), HttpResponse.BodyHandlers.ofString()).body();
            var items = new ObjectMapper().readTree(body).path("items");
            if (items.size() != 2 || items.get(0).get("seederCount").asInt() != 1
                    || !items.get(0).path("ripName").asText().equals("Named desktop sample")
                    || items.get(1).get("seederCount").asInt() != 0) throw new AssertionError(body);
            var link = new DownloadLink(items.get(0).get("trackerId").asText(),
                    java.util.UUID.fromString(items.get(0).get("ripId").asText()));
            URI share = CatalogueHandoff.shareLink(link);
            if (!share.equals(CatalogueHandoff.catalogueBase().resolve("rip.html?trackerId=" + target.trackerId()
                    + "&ripId=" + link.ripId()))) throw new AssertionError(share);
            HandoffWindow.open(new String[]{"ripp://download?" + share.getQuery()});
            JFrame bob = await(() -> frame("Download with RIPP"));
            await(() -> button(bob, "Download"));
            var saveAs = await(() -> components(bob).filter(JLabel.class::isInstance).map(JLabel.class::cast)
                    .filter(label -> label.getText().equals("Save as"))
                    .map(label -> (JTextField) label.getLabelFor()).findFirst().orElse(null));
            if (!source.getFileName().toString().equals(saveAs.getText())) {
                throw new AssertionError("Default filename differs from the original");
            }
            Path original = Files.writeString(destination.resolve(source.getFileName()), "Original name in use");
            Path occupied = Files.writeString(destination.resolve("taken.bin"), "Custom name in use");
            SwingUtilities.invokeAndWait(() -> saveAs.setText("../escape.bin"));
            click(bob, "Download");
            await(() -> showsStatus(bob, "Enter a valid filename") ? true : null);
            SwingUtilities.invokeAndWait(() -> saveAs.setText(occupied.getFileName().toString()));
            click(bob, "Retry");
            await(() -> showsStatus(bob, "A file already exists at " + occupied) ? true : null);
            SwingUtilities.invokeAndWait(() -> saveAs.setText("Renamed sample.bin"));
            click(bob, "Retry");
            await(() -> button(bob, "Copy link"));
            if (Files.mismatch(source, destination.resolve("Renamed sample.bin")) != -1) {
                throw new AssertionError("Downloaded bytes differ");
            }
            if (!Files.readString(original).equals("Original name in use")
                    || !Files.readString(occupied).equals("Custom name in use")) {
                throw new AssertionError("An existing destination file was modified");
            }
            await(() -> tracker.seeders(link.ripId()).size() == 2 ? true : null);
            if (!tracker.seeders(previous.ripId()).isEmpty()) throw new AssertionError("Shared a previous rip");
            if (!connected.get()) throw new AssertionError("Peer count never increased");
            await(() -> peerLabel.getText().contains("0 peers connected") ? true : null);
            click(alice, "Stop seeding");
            await(() -> tracker.seeders(link.ripId()).size() == 1 ? true : null);
            SwingUtilities.invokeAndWait(() -> bob.dispatchEvent(new WindowEvent(bob, WindowEvent.WINDOW_CLOSING)));
            await(() -> tracker.seeders(link.ripId()).isEmpty() ? true : null);
        }
    }

    private static boolean showsStatus(JFrame frame, String text) {
        return components(frame).filter(JTextArea.class::isInstance).map(JTextArea.class::cast)
                .anyMatch(area -> area.getText().contains(text));
    }

    private static void choose(JFrame frame, Path source) throws Exception {
        SwingUtilities.invokeLater(() -> button(frame, "Browse…").doClick());
        var chooser = await(() -> Arrays.stream(Window.getWindows()).filter(Window::isShowing)
                .flatMap(SeedWindowSmoke::components).filter(JFileChooser.class::isInstance)
                .map(JFileChooser.class::cast).findFirst().orElse(null));
        SwingUtilities.invokeAndWait(() -> {
            chooser.setSelectedFile(source.toFile());
            chooser.approveSelection();
        });
    }

    private static JFrame frame(String title) {
        return Arrays.stream(Frame.getFrames()).filter(f -> f.isShowing() && title.equals(f.getTitle()))
                .map(JFrame.class::cast).findFirst().orElse(null);
    }

    private static Stream<Component> components(Component c) {
        return c instanceof Container parent ? Stream.concat(Stream.of(c),
                Arrays.stream(parent.getComponents()).flatMap(SeedWindowSmoke::components)) : Stream.of(c);
    }

    private static JButton button(JFrame frame, String text) {
        return components(frame).filter(JButton.class::isInstance).map(JButton.class::cast)
                .filter(b -> b.isShowing() && b.isEnabled() && text.equals(b.getText())).findFirst().orElse(null);
    }

    private static void click(JFrame frame, String text) throws Exception {
        JButton button = await(() -> button(frame, text));
        SwingUtilities.invokeAndWait(button::doClick);
    }

    private static <T> T await(Callable<T> probe) throws Exception {
        for (int i = 0; i < 350; i++) {
            var task = new FutureTask<>(probe);
            SwingUtilities.invokeAndWait(task);
            T result = task.get();
            if (result != null) return result;
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for desktop or tracker state");
    }
}
