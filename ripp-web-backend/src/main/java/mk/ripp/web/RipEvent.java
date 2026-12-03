package mk.ripp.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

record RipEvent(UUID ripId, String fileName, long fileSize, int chunkSize, int chunkCount, byte[] chunkHashes) {
    private static final int HASH_BYTES = 32;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static RipEvent parse(byte[] body) {
        JsonNode root;
        try (var reader = new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8.newDecoder())) {
            root = JSON.readTree(reader);
        } catch (IOException e) {
            throw new IllegalArgumentException("Expected one UTF-8 JSON object");
        }
        if (root == null || !root.isObject() || !"rip.registered".equals(root.path("type").asText())) {
            throw new IllegalArgumentException("type must be rip.registered");
        }

        String id = root.path("ripId").asText("");
        UUID ripId;
        try {
            ripId = UUID.fromString(id);
            if (!ripId.toString().equalsIgnoreCase(id)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("ripId must be a UUID in 8-4-4-4-12 form");
        }

        String name = root.path("fileName").textValue();
        if (name == null || name.isBlank() || name.length() > 255
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
            throw new IllegalArgumentException("fileName must be a nonblank Unicode string of at most 255 UTF-16 code units");
        }
        long fileSize = integer(root.path("fileSize"), "fileSize", 0, Long.MAX_VALUE);
        int chunkSize = (int) integer(root.path("chunkSize"), "chunkSize", 1, Integer.MAX_VALUE);
        int chunkCount = (int) integer(root.path("chunkCount"), "chunkCount", 0, Integer.MAX_VALUE);
        JsonNode hashes = root.path("chunkHashes");
        if (chunkCount != Math.ceilDiv(fileSize, chunkSize) || !hashes.isArray() || hashes.size() != chunkCount) {
            throw new IllegalArgumentException("chunkCount and chunkHashes must match the file and chunk sizes");
        }
        return new RipEvent(ripId, name, fileSize, chunkSize, chunkCount, packHashes(hashes));
    }

    private static long integer(JsonNode value, String field, long minimum, long maximum) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < minimum || value.longValue() > maximum) {
            throw new IllegalArgumentException(field + " must be an integer between " + minimum + " and " + maximum);
        }
        return value.longValue();
    }

    private static byte[] packHashes(JsonNode hashes) {
        byte[] packed = new byte[hashes.size() * HASH_BYTES];
        for (int index = 0; index < hashes.size(); index++) {
            byte[] hash = decodeHash(hashes.get(index).textValue(), index);
            System.arraycopy(hash, 0, packed, index * HASH_BYTES, HASH_BYTES);
        }
        return packed;
    }

    private static byte[] decodeHash(String encoded, int index) {
        if (encoded != null && encoded.length() == 44) {
            try {
                byte[] hash = Base64.getDecoder().decode(encoded);
                if (hash.length == HASH_BYTES && Base64.getEncoder().encodeToString(hash).equals(encoded)) {
                    return hash;
                }
            } catch (IllegalArgumentException ignored) {
                // Report the invalid hash by its index.
            }
        }
        throw new IllegalArgumentException("chunkHashes[" + index + "] must be a Base64-encoded SHA-256 digest");
    }
}
