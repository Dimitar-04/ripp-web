package mk.ripp.web;

import io.javalin.http.Context;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;

final class TrackerController {
    private static final String ID_HEADER = "X-Ripp-Tracker-Id";
    private static final String TIMESTAMP_HEADER = "X-Ripp-Timestamp";
    private static final String SIGNATURE_HEADER = "X-Ripp-Signature";
    private static final String SIGNATURE_ALGORITHM = "HmacSHA256";
    private static final int MAX_EVENT_BYTES = 16 * 1024 * 1024;
    private static final int TIMESTAMP_TOLERANCE_SECONDS = 300;

    private final Settings settings;
    private final CatalogueStore store;
    private final Clock clock;

    TrackerController(Settings settings, CatalogueStore store, Clock clock) {
        this.settings = settings;
        this.store = store;
        this.clock = clock;
    }

    void register(Context ctx) throws SQLException {
        String id = ctx.header(ID_HEADER);
        if (!Settings.validTrackerId(id)) {
            error(ctx, 400, "X-Ripp-Tracker-Id must contain 1 to 64 letters, digits, underscores or hyphens");
            return;
        }

        Settings.Tracker tracker = settings.trackers().get(id);
        if (tracker == null) {
            store.recordUnconfiguredTracker(id);
        } else {
            store.register(tracker.id(), tracker.baseUrl());
        }
        ctx.status(204);
    }

    void event(Context ctx) throws IOException, SQLException, GeneralSecurityException {
        Settings.Tracker tracker = configuredTracker(ctx);
        String timestamp = ctx.header(TIMESTAMP_HEADER);
        String signature = ctx.header(SIGNATURE_HEADER);
        if (tracker == null || timestamp == null || !timestamp.matches("[1-9][0-9]{0,11}")
                || signature == null || !signature.matches("sha256=[0-9a-f]{64}")) {
            rejectSignature(ctx);
            return;
        }

        if (ctx.contentLength() > MAX_EVENT_BYTES) {
            error(ctx, 413, "Event exceeds the 16 MiB request limit");
            return;
        }
        byte[] body = ctx.bodyInputStream().readNBytes(MAX_EVENT_BYTES + 1);
        if (body.length > MAX_EVENT_BYTES) {
            error(ctx, 413, "Event exceeds the 16 MiB request limit");
            return;
        }

        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - Long.parseLong(timestamp)) > TIMESTAMP_TOLERANCE_SECONDS
                || !validSignature(tracker, timestamp, signature, body)) {
            rejectSignature(ctx);
            return;
        }

        RipEvent event = null;
        int invalidStatus = 400;
        String invalidMessage = "";
        String contentType = ctx.contentType();
        if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
            invalidStatus = 415;
            invalidMessage = "Content-Type must be application/json";
        } else {
            try {
                event = RipEvent.parse(body);
            } catch (IllegalArgumentException e) {
                invalidMessage = e.getMessage();
            }
        }

        var result = store.submit(tracker.id(), event, clock.instant().getEpochSecond());
        switch (result.status()) {
            case CREATED -> ctx.status(201).json(Map.of("status", "created"));
            case DUPLICATE -> ctx.status(200).json(Map.of("status", "duplicate"));
            case INVALID -> error(ctx, invalidStatus, invalidMessage);
            case CONFLICT -> ctx.status(409).json(Map.of(
                    "code", "rip_metadata_conflict", "error", "Rip ID already exists with different metadata"));
            case UNREGISTERED -> ctx.status(409).json(Map.of(
                    "code", "tracker_not_registered", "error", "Tracker must register before sending events"));
            case SUSPENDED -> {
                ctx.header("Retry-After", Long.toString(result.retryAfter()));
                error(ctx, 429, "Tracker event submissions are temporarily suspended");
            }
        }
    }

    private Settings.Tracker configuredTracker(Context ctx) {
        String id = ctx.header(ID_HEADER);
        return id == null ? null : settings.trackers().get(id);
    }

    private static boolean validSignature(Settings.Tracker tracker, String timestamp, String signature, byte[] body)
            throws GeneralSecurityException {
        Mac mac = Mac.getInstance(SIGNATURE_ALGORITHM);
        mac.init(new SecretKeySpec(tracker.signingKey().getBytes(StandardCharsets.UTF_8), SIGNATURE_ALGORITHM));
        String prefix = timestamp + "\n" + tracker.id() + "\n";
        mac.update(prefix.getBytes(StandardCharsets.UTF_8));
        byte[] received = HexFormat.of().parseHex(signature.substring("sha256=".length()));
        return MessageDigest.isEqual(mac.doFinal(body), received);
    }

    private static void rejectSignature(Context ctx) {
        ctx.header("WWW-Authenticate", "Ripp-HMAC");
        error(ctx, 401, "Tracker event signature or timestamp is invalid");
    }

    private static void error(Context ctx, int status, String message) {
        ctx.status(status).json(Map.of("error", message));
    }
}
