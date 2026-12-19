package app.fyreplace.services.push;

import app.fyreplace.data.entities.MessagingToken;
import app.fyreplace.sentry.SentryScopes;
import io.quarkus.redis.datasource.ReactiveRedisDataSource;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.tuples.Tuple2;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@ApplicationScoped
public final class ApnsService {
    private static final Logger LOG = Logger.getLogger(ApnsService.class);
    private static final String TOKEN_KEY = "apns-token";
    private static final int STATUS_NOT_FOUND = Response.Status.NOT_FOUND.getStatusCode();
    private static final int STATUS_GONE = Response.Status.GONE.getStatusCode();

    @ConfigProperty(name = "app.push.enabled")
    boolean enabled;

    @ConfigProperty(name = "app.push.apns.url")
    String url;

    @ConfigProperty(name = "app.push.apns.topic")
    Optional<String> topic;

    @ConfigProperty(name = "app.push.apns.team-id")
    Optional<String> teamId;

    @ConfigProperty(name = "app.push.apns.key-id")
    Optional<String> keyId;

    @ConfigProperty(name = "app.push.apns.private-key-path")
    Optional<String> privateKeyPath;

    @ConfigProperty(name = "app.push.apns.private-key-b64")
    Optional<String> privateKeyB64;

    @ConfigProperty(name = "app.push.apns.expiration")
    Duration expiration;

    // Apple rejects provider tokens whose iat is more than one hour old; the TTL refreshes well before that
    @ConfigProperty(name = "app.push.apns.token-expiry")
    Duration tokenExpiry;

    @Inject
    Vertx vertx;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    ReactiveRedisDataSource redisDataSource;

    private volatile PrivateKey privateKey;
    private volatile WebClient client;

    boolean isEnabled() {
        return enabled
                && isPresent(topic)
                && isPresent(teamId)
                && isPresent(keyId)
                && (isPresent(privateKeyPath) || isPresent(privateKeyB64));
    }

    private static boolean isPresent(@Nonnull Optional<String> value) {
        return value.isPresent() && !value.get().isBlank();
    }

    public @Nonnull Uni<List<String>> send(@Nonnull PushService.PushDispatch dispatch) {
        final var tokens = dispatch.tokens(MessagingToken.Service.APNS);

        if (!isEnabled() || tokens.isEmpty()) {
            return Uni.createFrom().item(List.of());
        }

        return currentToken()
                .map(token -> headers(token, dispatch.command()))
                .chain(headers -> Multi.createFrom()
                        .iterable(tokens)
                        .onItem()
                        .transformToUniAndConcatenate(
                                token -> post(headers, token.getToken(), jsonBody(dispatch, token))
                                        .map(status -> Tuple2.of(token.getToken(), status)))
                        .collect()
                        .asList()
                        .map(this::staleTokens)
                        .onFailure()
                        .recoverWithItem(failure -> {
                            SentryScopes.tag("push", "push");
                            LOG.errorf(failure, "Failed to send APNs pushes for %s", dispatch.command());
                            return List.of();
                        }));
    }

    private @Nonnull List<String> staleTokens(@Nonnull Collection<Tuple2<String, Integer>> pairs) {
        final var stale = new ArrayList<String>();

        for (final var pair : pairs) {
            final var status = pair.getItem2();

            if (status == STATUS_NOT_FOUND || status == STATUS_GONE) {
                stale.add(pair.getItem1());
            } else if (status < Response.Status.OK.getStatusCode()
                    || status >= Response.Status.MULTIPLE_CHOICES.getStatusCode()) {
                LOG.warnf("APNs rejected a push with status %d", status);
            }
        }

        return stale;
    }

    private @Nonnull Uni<Integer> post(
            @Nonnull Map<String, String> headers, @Nonnull String deviceToken, @Nonnull String body) {
        final var request = client().post("/3/device/" + deviceToken);
        headers.forEach(request::putHeader);
        return Uni.createFrom()
                .<Integer>emitter(emitter -> request.sendBuffer(Buffer.buffer(body))
                        .onComplete(result -> {
                            if (result.succeeded()) {
                                emitter.complete(result.result().statusCode());
                            } else {
                                emitter.fail(result.cause());
                            }
                        }))
                .onFailure()
                .recoverWithItem(failure -> {
                    SentryScopes.tag("push", "push");
                    LOG.warnf(failure, "The APNs request for a device token failed");
                    return -1;
                });
    }

    private @Nonnull Map<String, String> headers(@Nonnull String token, @Nonnull String command) {
        return Map.of(
                "authorization",
                "bearer " + token,
                "apns-push-type",
                PushCodec.COMMAND_COMMENT_CREATION.equals(command) ? "alert" : "background",
                "apns-expiration",
                Long.toString(Instant.now().plus(expiration).getEpochSecond()),
                "apns-topic",
                topic.orElseThrow(),
                "content-type",
                "application/json");
    }

    private @Nonnull String jsonBody(@Nonnull PushService.PushDispatch dispatch, @Nonnull MessagingToken token) {
        final var userId = token.getUser().getId();
        final var comment = dispatch.comment();
        final var silent = !PushCodec.COMMAND_COMMENT_CREATION.equals(dispatch.command());
        final var badge = dispatch.badgesByUser().getOrDefault(userId, 0L);
        final var relevance = comment != null ? (double) (userId.equals(comment.postAuthorId()) ? 1 : 0) : null;
        final var root = objectMapper.createObjectNode();
        final var aps = root.putObject("aps");

        if (silent) {
            aps.put("content-available", 1);
            root.setAll(apnsPayload(dispatch.command(), comment));
            root.put("_aps.badge", badge);

            if (relevance != null) {
                root.put("_aps.relevance-score", relevance);
            } else {
                root.putNull("_aps.relevance-score");
            }
        } else {
            aps.put("badge", badge);
            final var alert = aps.putObject("alert");
            alert.put("title", Objects.requireNonNull(comment).authorUsername());
            alert.put("body", PushCodec.cutText(comment.text()));
            aps.put("thread-id", PushCodec.b64Url(comment.postId()));
            aps.put("relevance-score", relevance);
            root.setAll(apnsPayload(dispatch.command(), comment));
        }

        return root.toString();
    }

    private @Nonnull ObjectNode apnsPayload(@Nonnull String command, @Nullable PushService.PushComment comment) {
        return PushCodec.apnsPayload(
                objectMapper,
                command,
                comment != null ? comment.protoComment() : null,
                comment != null ? comment.postId() : null);
    }

    private @Nonnull Uni<String> currentToken() {
        return redisDataSource
                .value(String.class)
                .get(TOKEN_KEY)
                .onItem()
                .ifNull()
                .switchTo(this::generateAndStoreToken);
    }

    private @Nonnull Uni<String> generateAndStoreToken() {
        final var jwt = PushCodec.makeApnsJwt(
                privateKey(),
                keyId.orElseThrow(),
                teamId.orElseThrow(),
                Instant.now().getEpochSecond());
        return redisDataSource
                .value(String.class)
                .setex(TOKEN_KEY, tokenExpiry.toSeconds(), jwt)
                .replaceWith(jwt);
    }

    private @Nonnull PrivateKey privateKey() {
        var key = privateKey;

        if (key == null) {
            synchronized (this) {
                key = privateKey;

                if (key == null) {
                    key = PushCodec.parseEcPrivateKey(privateKeyPem());
                    privateKey = key;
                }
            }
        }

        return key;
    }

    private @Nonnull String privateKeyPem() {
        try {
            if (isPresent(privateKeyPath)) {
                return Files.readString(Path.of(privateKeyPath.orElseThrow()));
            }

            return new String(Base64.getMimeDecoder().decode(privateKeyB64.orElseThrow()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the APNs private key", e);
        }
    }

    private @Nonnull WebClient client() {
        var current = client;

        if (current == null) {
            synchronized (this) {
                current = client;

                if (current == null) {
                    final var uri = URI.create(url);
                    current = WebClient.create(
                            vertx,
                            new WebClientOptions()
                                    .setProtocolVersion(HttpVersion.HTTP_2)
                                    .setSsl(!"http".equals(uri.getScheme()))
                                    .setDefaultHost(uri.getHost())
                                    .setDefaultPort(uri.getPort() >= 0 ? uri.getPort() : 443));
                    client = current;
                }
            }
        }

        return current;
    }
}
