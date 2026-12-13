package app.fyreplace.services.push;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import io.smallrye.jwt.build.Jwt;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class PushCodec {
    static final String COMMAND_COMMENT_CREATION = "comment:creation";
    static final String COMMAND_COMMENT_DELETION = "comment:deletion";
    static final String COMMAND_COMMENT_ACKNOWLEDGEMENT = "comment:acknowledgement";
    static final String COMMAND_NOTIFICATIONS_CLEAR = "notifications:clear";
    static final Pattern FID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{22}");
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private PushCodec() {}

    static @Nonnull String b64Url(@Nonnull byte[] data) {
        return B64_URL.encodeToString(data);
    }

    static @Nonnull String b64Url(@Nonnull UUID uuid) {
        final var buffer = ByteBuffer.wrap(new byte[16])
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits());
        return b64Url(buffer.array());
    }

    static @Nonnull String cutText(@Nonnull String text) {
        return text.length() > 250 ? text.substring(0, 249) + "…" : text;
    }

    static boolean isFid(@Nonnull String token) {
        return FID_PATTERN.matcher(token).matches();
    }

    static @Nonnull Map<String, String> fcmPayload(
            @Nonnull String command, @Nullable app.fyreplace.protos.Comment comment, @Nullable UUID postId) {
        final var payload = new HashMap<String, String>();
        payload.put("_command", command);

        if (comment != null && postId != null) {
            payload.put("comment", b64Url(comment.toByteArray()));
            payload.put("postId", b64Url(postId));
        }

        return payload;
    }

    static @Nonnull ObjectNode apnsPayload(
            @Nonnull ObjectMapper objectMapper,
            @Nonnull String command,
            @Nullable app.fyreplace.protos.Comment comment,
            @Nullable UUID postId) {
        final var payload = objectMapper.createObjectNode();
        payload.put("_command", command);

        if (comment != null && postId != null) {
            payload.set("comment", commentNode(objectMapper, comment));
            payload.put("postId", b64Url(postId));
        }

        return payload;
    }

    static @Nonnull JsonNode commentNode(
            @Nonnull ObjectMapper objectMapper, @Nonnull app.fyreplace.protos.Comment comment) {
        try {
            return objectMapper.readTree(JsonFormat.printer().print(comment));
        } catch (InvalidProtocolBufferException | JsonProcessingException e) {
            throw new IllegalStateException("Could not print the comment message", e);
        }
    }

    static @Nonnull PrivateKey parseEcPrivateKey(@Nonnull String pem) {
        try {
            final var base64 = pem.replaceAll("-----BEGIN [A-Z ]*PRIVATE KEY-----", "")
                    .replaceAll("-----END [A-Z ]*PRIVATE KEY-----", "")
                    .replaceAll("\\s", "");
            return KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Could not parse the APNs private key", e);
        }
    }

    static @Nonnull String makeApnsJwt(
            @Nonnull PrivateKey privateKey, @Nonnull String keyId, @Nonnull String teamId, long issuedAtEpochSeconds) {
        return Jwt.claims()
                .issuer(teamId)
                .issuedAt(issuedAtEpochSeconds)
                .jws()
                .keyId(keyId)
                .sign(privateKey);
    }
}
