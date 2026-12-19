package app.fyreplace.services.push;

import app.fyreplace.data.entities.MessagingToken;
import app.fyreplace.sentry.SentryScopes;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.MulticastMessage;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public final class FcmService {
    private static final Logger LOG = Logger.getLogger(FcmService.class);
    private static final long TTL_MILLIS = Duration.ofDays(7).toMillis();
    private static final int BATCH_SIZE = 500;
    private static final String CHANNEL_OWN_POSTS = "comments_own_posts";
    private static final String CHANNEL_OTHER_POSTS = "comments_other_posts";

    @ConfigProperty(name = "app.push.enabled")
    boolean enabled;

    @ConfigProperty(name = "app.push.fcm.account-path")
    Optional<String> accountPath;

    @ConfigProperty(name = "app.push.fcm.account-b64")
    Optional<String> accountB64;

    private volatile FirebaseApp firebaseApp;

    boolean isEnabled() {
        return enabled && (isPresent(accountPath) || isPresent(accountB64));
    }

    private static boolean isPresent(@Nonnull Optional<String> value) {
        return value.isPresent() && !value.get().isBlank();
    }

    public @Nonnull Uni<List<String>> send(@Nonnull PushService.PushDispatch dispatch) {
        final var tokens = dispatch.tokens(MessagingToken.Service.FCM);

        if (!isEnabled() || tokens.isEmpty()) {
            return Uni.createFrom().item(List.of());
        }

        final var comment = dispatch.comment();
        final var payload = PushCodec.fcmPayload(
                dispatch.command(),
                comment != null ? comment.protoComment() : null,
                comment != null ? comment.postId() : null);

        if (comment == null) {
            return sendBatches(tokens, "", payload, null);
        }

        final var own = tokens.stream()
                .filter(token -> token.getUser().getId().equals(comment.postAuthorId()))
                .toList();
        final var other = tokens.stream()
                .filter(token -> !token.getUser().getId().equals(comment.postAuthorId()))
                .toList();
        return sendBatches(own, CHANNEL_OWN_POSTS, payload, comment)
                .flatMap(staleOwn -> sendBatches(other, CHANNEL_OTHER_POSTS, payload, comment)
                        .map(staleOther -> concat(staleOwn, staleOther)))
                .onFailure()
                .recoverWithItem(failure -> {
                    SentryScopes.tag("push", "push");
                    LOG.errorf(failure, "Failed to send FCM pushes for %s", dispatch.command());
                    return List.of();
                });
    }

    private @Nonnull Uni<List<String>> sendBatches(
            @Nonnull List<MessagingToken> tokens,
            @Nonnull String channelId,
            @Nonnull Map<String, String> payload,
            @Nullable PushService.PushComment comment) {
        return Multi.createFrom()
                .iterable(partition(tokens))
                .onItem()
                .transformToUniAndConcatenate(chunk -> sendChunk(chunk, channelId, payload, comment))
                .collect()
                .asList()
                .map(chunks -> chunks.stream().flatMap(List::stream).toList());
    }

    private @Nonnull Uni<List<String>> sendChunk(
            @Nonnull List<MessagingToken> chunk,
            @Nonnull String channelId,
            @Nonnull Map<String, String> payload,
            @Nullable PushService.PushComment comment) {
        final var fids = chunk.stream()
                .filter(token -> PushCodec.isFid(token.getToken()))
                .toList();
        final var registrations = chunk.stream()
                .filter(token -> !PushCodec.isFid(token.getToken()))
                .toList();
        return sendMulticast(registrations, false, channelId, payload, comment)
                .flatMap(stale -> sendMulticast(fids, true, channelId, payload, comment)
                        .map(staleFids -> concat(stale, staleFids)));
    }

    private static @Nonnull List<String> concat(@Nonnull Collection<String> first, @Nonnull Collection<String> second) {
        final var all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    private @Nonnull Uni<List<String>> sendMulticast(
            @Nonnull List<MessagingToken> messagings,
            boolean fids,
            @Nonnull String channelId,
            @Nonnull Map<String, String> payload,
            @Nullable PushService.PushComment comment) {
        if (messagings.isEmpty()) {
            return Uni.createFrom().item(List.of());
        }

        return Uni.createFrom()
                .voidItem()
                .emitOn(Infrastructure.getDefaultWorkerPool())
                .replaceWith(
                        () -> sendEachForMulticast(makeMulticastMessage(messagings, fids, channelId, payload, comment)))
                .map(response -> staleTokens(response, messagings));
    }

    private @Nonnull BatchResponse sendEachForMulticast(@Nonnull MulticastMessage message) {
        try {
            return FirebaseMessaging.getInstance(firebaseApp()).sendEachForMulticast(message);
        } catch (FirebaseMessagingException e) {
            throw new IllegalStateException("The FCM multicast request failed", e);
        }
    }

    @SuppressWarnings(
            "deprecation") // legacy registration tokens are deprecated but still sent, like the Django reference
    private @Nonnull MulticastMessage makeMulticastMessage(
            @Nonnull List<MessagingToken> messagings,
            boolean fids,
            @Nonnull String channelId,
            @Nonnull Map<String, String> payload,
            @Nullable PushService.PushComment comment) {
        final var builder = MulticastMessage.builder();

        if (fids) {
            builder.addAllFids(messagings.stream().map(MessagingToken::getToken).toList());
        } else {
            builder.addAllTokens(
                    messagings.stream().map(MessagingToken::getToken).toList());
        }

        final var silent = !PushCodec.COMMAND_COMMENT_CREATION.equals(payload.get("_command"));
        final var data = new HashMap<>(payload);
        final var android = AndroidConfig.builder().setTtl(TTL_MILLIS);

        if (silent) {
            data.put("_fcm.channel", channelId);
        } else {
            android.setNotification(AndroidNotification.builder()
                    .setTitle(Objects.requireNonNull(comment).authorUsername())
                    .setBody(PushCodec.cutText(comment.text()))
                    .setTag(PushCodec.b64Url(comment.postId()) + ":" + PushCodec.b64Url(comment.commentId()))
                    .setChannelId(channelId)
                    .setEventTimeInMillis(comment.dateCreated().toInstant().toEpochMilli())
                    .build());
        }

        android.putAllData(data);
        builder.setAndroidConfig(android.build());
        return builder.build();
    }

    private @Nonnull List<String> staleTokens(
            @Nonnull BatchResponse response, @Nonnull List<MessagingToken> messagings) {
        final var stale = new ArrayList<String>();
        final var responses = response.getResponses();

        for (var i = 0; i < responses.size(); i++) {
            final var sendResponse = responses.get(i);

            if (sendResponse.isSuccessful()) {
                continue;
            }

            final var exception = sendResponse.getException();

            if (exception instanceof FirebaseMessagingException fme
                    && fme.getMessagingErrorCode() == MessagingErrorCode.UNREGISTERED) {
                stale.add(messagings.get(i).getToken());
            } else {
                LOG.warnf(
                        exception,
                        "FCM rejected a push for token %s",
                        messagings.get(i).getToken());
            }
        }

        return stale;
    }

    private static @Nonnull List<List<MessagingToken>> partition(@Nonnull List<MessagingToken> tokens) {
        return IntStream.range(0, (tokens.size() + FcmService.BATCH_SIZE - 1) / FcmService.BATCH_SIZE)
                .mapToObj(i -> tokens.subList(
                        i * FcmService.BATCH_SIZE, Math.min((i + 1) * FcmService.BATCH_SIZE, tokens.size())))
                .toList();
    }

    private @Nonnull FirebaseApp firebaseApp() {
        var current = firebaseApp;

        if (current == null) {
            synchronized (this) {
                current = firebaseApp;

                if (current == null) {
                    current = FirebaseApp.initializeApp(FirebaseOptions.builder()
                            .setCredentials(credentials())
                            .build());
                    firebaseApp = current;
                }
            }
        }

        return current;
    }

    private @Nonnull GoogleCredentials credentials() {
        try {
            if (isPresent(accountPath)) {
                try (var input = Files.newInputStream(Path.of(accountPath.orElseThrow()))) {
                    return GoogleCredentials.fromStream(input);
                }
            }

            return GoogleCredentials.fromStream(
                    new ByteArrayInputStream(Base64.getMimeDecoder().decode(accountB64.orElseThrow())));
        } catch (IOException e) {
            throw new IllegalStateException("Could not load the Firebase service account", e);
        }
    }
}
