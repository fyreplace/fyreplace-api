package app.fyreplace.services.push;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.fyreplace.protos.Profile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import jakarta.annotation.Nonnull;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

final class PushCodecTests {
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    @Test
    void testMakeApnsJwtHeaderAndClaims() throws Exception {
        final var keyPair = ecKeyPair();
        final var keyId = randomId();
        final var teamId = randomId();
        final var objectMapper = new ObjectMapper();
        final var jwt = PushCodec.makeApnsJwt(keyPair.getPrivate(), keyId, teamId, 1_700_000_000L);
        final var parts = jwt.split("\\.");

        assertEquals(3, parts.length);

        final var header = objectMapper.readTree(B64_URL_DECODER.decode(parts[0]));
        assertEquals("ES256", header.get("alg").asText());
        assertEquals(keyId, header.get("kid").asText());

        final var payload = objectMapper.readTree(B64_URL_DECODER.decode(parts[1]));
        assertEquals(teamId, payload.get("iss").asText());
        assertEquals(1_700_000_000L, payload.get("iat").asLong());
    }

    @Test
    void testMakeApnsJwtSignatureVerifies() throws Exception {
        final var keyPair = ecKeyPair();
        final var jwt = PushCodec.makeApnsJwt(keyPair.getPrivate(), randomId(), randomId(), 1_700_000_000L);
        final var parts = jwt.split("\\.");
        final var signature = B64_URL_DECODER.decode(parts[2]);

        assertEquals(64, signature.length, "JWS carries the raw R || S signature");
        assertTrue(verify(keyPair, parts[0] + "." + parts[1], signature));
        assertFalse(verify(keyPair, parts[0] + "." + parts[1] + "x", signature));
    }

    @Test
    void testCutText() {
        final var text250 = "a".repeat(250);
        final var text251 = "b".repeat(251);

        assertEquals(text250, PushCodec.cutText(text250));
        assertEquals("b".repeat(249) + "…", PushCodec.cutText(text251));
        assertEquals("short", PushCodec.cutText("short"));
    }

    @Test
    void testB64Url() {
        assertEquals(
                "AAAAAAAAAAAAAAAAAAAAAA", PushCodec.b64Url(UUID.fromString("00000000-0000-0000-0000-000000000000")));

        final var encoded = PushCodec.b64Url(UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"));
        assertFalse(encoded.contains("="), "no padding");
        assertFalse(encoded.contains("+"), "url-safe alphabet");
        assertFalse(encoded.contains("/"), "url-safe alphabet");
        assertEquals(22, encoded.length());
    }

    @Test
    void testIsFid() {
        assertTrue(PushCodec.isFid("abcdefghijklmnopqrstuv"));
        assertTrue(PushCodec.isFid("Ab-_0123456789abcdefgh"));
        assertFalse(PushCodec.isFid("abcdefghijklmnopqrstu"));
        assertFalse(PushCodec.isFid("abcdefghijklmnopqrstuvw"));
        assertFalse(PushCodec.isFid("abcdefghijklmnopqrstu!"));
        assertFalse(PushCodec.isFid(""));
    }

    @Test
    void testFcmPayload() throws Exception {
        final var comment = protoComment();
        final var postId = UUID.fromString("123e4567-e89b-72d3-a456-426614174000");
        final var payload = PushCodec.fcmPayload(PushCodec.COMMAND_COMMENT_CREATION, comment, postId);

        assertEquals(PushCodec.COMMAND_COMMENT_CREATION, payload.get("_command"));
        assertEquals(PushCodec.b64Url(postId), payload.get("postId"));
        assertEquals(
                comment,
                app.fyreplace.protos.Comment.parseFrom(Base64.getUrlDecoder().decode(payload.get("comment"))));
    }

    @Test
    void testFcmPayloadWithoutComment() {
        final var payload = PushCodec.fcmPayload(PushCodec.COMMAND_NOTIFICATIONS_CLEAR, null, null);

        assertEquals(Map.of("_command", PushCodec.COMMAND_NOTIFICATIONS_CLEAR), payload);
    }

    @Test
    void testApnsPayload() throws Exception {
        final var objectMapper = new ObjectMapper();
        final var comment = protoComment();
        final var postId = UUID.fromString("123e4567-e89b-72d3-a456-426614174000");
        final var payload = PushCodec.apnsPayload(objectMapper, PushCodec.COMMAND_COMMENT_DELETION, comment, postId);

        assertEquals(PushCodec.COMMAND_COMMENT_DELETION, payload.get("_command").asText());
        assertEquals(PushCodec.b64Url(postId), payload.get("postId").asText());

        final var commentNode = payload.get("comment");
        assertEquals("hello push", commentNode.get("text").asText());
        assertEquals("user_0", commentNode.get("author").get("username").asText());
        assertEquals(
                "2025-01-09T00:00:00Z",
                commentNode.get("dateCreated").asText(),
                "timestamps print as RFC 3339 strings like MessageToDict");
        assertTrue(commentNode.has("id"), "bytes print as base64 like MessageToDict");
    }

    @Test
    void testApnsPayloadWithoutComment() {
        final var payload =
                PushCodec.apnsPayload(new ObjectMapper(), PushCodec.COMMAND_NOTIFICATIONS_CLEAR, null, null);

        assertEquals(
                PushCodec.COMMAND_NOTIFICATIONS_CLEAR, payload.get("_command").asText());
        assertFalse(payload.has("comment"));
        assertFalse(payload.has("postId"));
    }

    private static app.fyreplace.protos.Comment protoComment() {
        return app.fyreplace.protos.Comment.newBuilder()
                .setId(ByteString.copyFromUtf8("comment-id"))
                .setAuthor(Profile.newBuilder().setUsername("user_0"))
                .setDateCreated(Timestamp.newBuilder().setSeconds(1_736_380_800L))
                .setText("hello push")
                .build();
    }

    private static KeyPair ecKeyPair() throws Exception {
        final var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static @Nonnull String randomId() {
        final var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        final var random = new SecureRandom();
        return IntStream.range(0, 10)
                .mapToObj(_ -> String.valueOf(alphabet.charAt(random.nextInt(alphabet.length()))))
                .collect(Collectors.joining());
    }

    private static boolean verify(KeyPair keyPair, String content, byte[] rawSignature) throws Exception {
        final var verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(keyPair.getPublic());
        verifier.update(content.getBytes(StandardCharsets.US_ASCII));
        return verifier.verify(rawToDer(rawSignature));
    }

    private static byte[] rawToDer(byte[] raw) {
        final var r = derInteger(Arrays.copyOfRange(raw, 0, 32));
        final var s = derInteger(Arrays.copyOfRange(raw, 32, 64));
        final var buffer = ByteBuffer.allocate(2 + r.length + s.length);
        buffer.put((byte) 0x30).put((byte) (r.length + s.length)).put(r).put(s);
        return buffer.array();
    }

    private static byte[] derInteger(byte[] value) {
        var offset = 0;

        while (offset < value.length - 1 && value[offset] == 0 && (value[offset + 1] & 0x80) == 0) {
            offset++;
        }

        var stripped = Arrays.copyOfRange(value, offset, value.length);

        if ((stripped[0] & 0x80) != 0) {
            final var padded = new byte[stripped.length + 1];
            System.arraycopy(stripped, 0, padded, 1, stripped.length);
            stripped = padded;
        }

        final var buffer = ByteBuffer.allocate(2 + stripped.length);
        buffer.put((byte) 0x02).put((byte) stripped.length).put(stripped);
        return buffer.array();
    }
}
