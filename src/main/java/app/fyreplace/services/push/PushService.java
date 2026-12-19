package app.fyreplace.services.push;

import app.fyreplace.data.entities.Comment;
import app.fyreplace.data.entities.MessagingToken;
import app.fyreplace.data.entities.Notification;
import app.fyreplace.data.entities.Subscription;
import app.fyreplace.data.entities.User;
import app.fyreplace.errors.NotFoundException;
import app.fyreplace.sentry.SentryScopes;
import app.fyreplace.services.ExecutorService;
import app.fyreplace.services.StorageService;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.quarkus.hibernate.reactive.panache.Panache;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.tuples.Tuple2;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public final class PushService {
    private static final Logger LOG = Logger.getLogger(PushService.class);

    @ConfigProperty(name = "app.push.enabled")
    boolean enabled;

    @Inject
    ExecutorService executorService;

    @Inject
    ApnsService apnsService;

    @Inject
    FcmService fcmService;

    @Inject
    Comment.Repository commentRepository;

    @Inject
    MessagingToken.Repository messagingTokenRepository;

    @Inject
    Notification.Repository notificationRepository;

    @Inject
    Subscription.Repository subscriptionRepository;

    @Inject
    StorageService storageService;

    public void sendCommentChangeDetached(@Nonnull UUID commentId, boolean deleted) {
        dispatch(sendCommentChange(commentId, deleted), "comment change " + commentId);
    }

    public void sendCommentAcknowledgementDetached(@Nonnull UUID commentId, @Nonnull UUID userId) {
        dispatch(sendCommentAcknowledgement(commentId, userId), "comment acknowledgement " + commentId);
    }

    public void sendClearDetached(@Nonnull UUID userId) {
        dispatch(sendClear(userId), "notifications clear " + userId);
    }

    public @Nonnull Uni<Void> sendCommentChange(@Nonnull UUID commentId, boolean deleted) {
        if (!enabled) {
            return Uni.createFrom().voidItem();
        }

        final var command = deleted ? PushCodec.COMMAND_COMMENT_DELETION : PushCodec.COMMAND_COMMENT_CREATION;
        return Uni.createFrom()
                .voidItem()
                .emitOn(executorService.safeExecutor())
                .chain(() -> loadWithSessionRetry(() -> loadCommentChange(commentId, command)))
                .call(this::push)
                .replaceWithVoid();
    }

    public @Nonnull Uni<Void> sendCommentAcknowledgement(@Nonnull UUID commentId, @Nonnull UUID userId) {
        if (!enabled) {
            return Uni.createFrom().voidItem();
        }

        return Uni.createFrom()
                .voidItem()
                .emitOn(executorService.safeExecutor())
                .chain(() -> loadWithSessionRetry(() -> loadAcknowledgementOrNull(commentId, userId)))
                .onItem()
                .ifNotNull()
                .call(this::push)
                .replaceWithVoid();
    }

    public @Nonnull Uni<Void> sendClear(@Nonnull UUID userId) {
        if (!enabled) {
            return Uni.createFrom().voidItem();
        }

        return Uni.createFrom()
                .voidItem()
                .emitOn(executorService.safeExecutor())
                .chain(() -> loadWithSessionRetry(() -> loadClear(userId)))
                .call(this::push)
                .replaceWithVoid();
    }

    private void dispatch(@Nonnull Uni<Void> action, @Nonnull String description) {
        action.subscribe().with(_ -> {}, failure -> reportFailure(failure, description));
    }

    private void reportFailure(@Nonnull Throwable failure, @Nonnull String description) {
        SentryScopes.tag("push", "push");
        LOG.errorf(failure, "Failed to send push notifications for %s", description);
    }

    private <T> @Nonnull Uni<T> loadWithSessionRetry(@Nonnull Supplier<Uni<T>> action) {
        return Panache.withSession(action)
                .onFailure(NotFoundException.class)
                .retry()
                .withBackOff(Duration.ofMillis(200), Duration.ofSeconds(2))
                .atMost(20);
    }

    private @Nonnull Uni<PushDispatch> loadCommentChange(@Nonnull UUID commentId, @Nonnull String command) {
        return commentRepository
                .findById(commentId)
                .onItem()
                .ifNull()
                .failWith(NotFoundException::new)
                .flatMap(comment -> protoComment(comment).map(proto -> Tuple2.of(comment, proto)))
                .flatMap(pair -> subscriptionRepository
                        .findSubscriberUserIdsByPostId(
                                pair.getItem1().getPost().getId(),
                                pair.getItem1().getAuthor().getId())
                        .flatMap(subscriberIds ->
                                loadDispatch(command, pushComment(pair.getItem1(), pair.getItem2()), subscriberIds)));
    }

    private @Nonnull Uni<PushDispatch> loadAcknowledgementOrNull(@Nonnull UUID commentId, @Nonnull UUID userId) {
        return commentRepository
                .findById(commentId)
                .onItem()
                .ifNull()
                .failWith(NotFoundException::new)
                .flatMap(comment -> comment.getAuthor().getId().equals(userId)
                        ? Uni.createFrom().nullItem()
                        : protoComment(comment)
                                .flatMap(proto -> loadDispatch(
                                        PushCodec.COMMAND_COMMENT_ACKNOWLEDGEMENT,
                                        pushComment(comment, proto),
                                        List.of(userId))));
    }

    private @Nonnull Uni<PushDispatch> loadClear(@Nonnull UUID userId) {
        return loadDispatch(PushCodec.COMMAND_NOTIFICATIONS_CLEAR, null, List.of(userId));
    }

    private @Nonnull Uni<PushDispatch> loadDispatch(
            @Nonnull String command, @Nullable PushComment comment, @Nonnull Collection<UUID> userIds) {
        if (userIds.isEmpty()) {
            return Uni.createFrom().item(new PushDispatch(comment, command, Map.of(), Map.of()));
        }

        return messagingTokenRepository
                .findByUserIds(userIds)
                .flatMap(tokens -> notificationRepository
                        .sumUnreadCommentCountByUserIds(userIds)
                        .map(badges -> new PushDispatch(comment, command, groupByService(tokens), badges)));
    }

    private static @Nonnull Map<MessagingToken.Service, List<MessagingToken>> groupByService(
            @Nonnull Collection<MessagingToken> tokens) {
        return tokens.stream().collect(Collectors.groupingBy(MessagingToken::getService));
    }

    private @Nonnull Uni<Void> push(@Nonnull PushDispatch dispatch) {
        return Multi.createFrom()
                .iterable(List.of(MessagingToken.Service.values()))
                .onItem()
                .transformToUniAndConcatenate(service -> sendVia(service, dispatch))
                .collect()
                .asList()
                .call(staleLists -> deleteStaleTokens(concatAll(staleLists)))
                .replaceWithVoid();
    }

    private static @Nonnull List<String> concatAll(@Nonnull Collection<? extends Collection<String>> staleLists) {
        return staleLists.stream().flatMap(Collection::stream).toList();
    }

    private @Nonnull Uni<List<String>> sendVia(
            @Nonnull MessagingToken.Service service, @Nonnull PushDispatch dispatch) {
        return switch (service) {
            case APNS -> apnsService.send(dispatch);
            case FCM -> fcmService.send(dispatch);
        };
    }

    private @Nonnull Uni<Void> deleteStaleTokens(@Nonnull Collection<String> tokens) {
        if (tokens.isEmpty()) {
            return Uni.createFrom().voidItem();
        }

        return Uni.createFrom()
                .voidItem()
                .emitOn(executorService.safeExecutor())
                .chain(() -> Panache.withTransaction(
                        () -> messagingTokenRepository.deleteByTokens(tokens).replaceWithVoid()));
    }

    private @Nonnull PushComment pushComment(@Nonnull Comment comment, @Nonnull app.fyreplace.protos.Comment proto) {
        return new PushComment(
                comment.getId(),
                comment.getPost().getId(),
                comment.getPost().getAuthor().getId(),
                Objects.requireNonNullElse(comment.getAuthor().getUsername(), ""),
                comment.getText(),
                comment.getDateCreated(),
                proto);
    }

    private @Nonnull Uni<app.fyreplace.protos.Comment> protoComment(@Nonnull Comment comment) {
        return Uni.createFrom().item(toProtoComment(comment));
    }

    private @Nonnull app.fyreplace.protos.Comment toProtoComment(@Nonnull Comment comment) {
        final var author = comment.getAuthor();
        final var profile = app.fyreplace.protos.Profile.newBuilder()
                .setId(byteString(author.getId()))
                .setRank(rank(author.getRank()))
                .setIsDeleted(author.isDeleted())
                .setIsBanned(author.isBanned())
                .setUsername(Objects.requireNonNullElse(author.getUsername(), ""));

        if (author.getAvatar() != null) {
            profile.setAvatar(app.fyreplace.protos.Image.newBuilder()
                    .setUrl(storageService.getUri(author.getAvatar().getPath()).toString()));
        }

        return app.fyreplace.protos.Comment.newBuilder()
                .setId(byteString(comment.getId()))
                .setAuthor(profile)
                .setDateCreated(Timestamp.newBuilder()
                        .setSeconds(comment.getDateCreated().toEpochSecond())
                        .setNanos(comment.getDateCreated().getNano()))
                .setIsDeleted(comment.isDeleted())
                .setText(comment.getText())
                .build();
    }

    private static @Nonnull app.fyreplace.protos.Rank rank(@Nonnull User.Rank rank) {
        return switch (rank) {
            case CITIZEN -> app.fyreplace.protos.Rank.RANK_CITIZEN;
            case STAFF -> app.fyreplace.protos.Rank.RANK_STAFF;
            case ADMIN -> app.fyreplace.protos.Rank.RANK_SUPERUSER;
        };
    }

    private static @Nonnull ByteString byteString(@Nonnull UUID uuid) {
        final var buffer = ByteBuffer.wrap(new byte[16])
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits());
        return ByteString.copyFrom(buffer.array());
    }

    public record PushComment(
            @Nonnull UUID commentId,
            @Nonnull UUID postId,
            @Nonnull UUID postAuthorId,
            @Nonnull String authorUsername,
            @Nonnull String text,
            @Nonnull OffsetDateTime dateCreated,
            @Nonnull app.fyreplace.protos.Comment protoComment) {}

    public record PushDispatch(
            @Nullable PushComment comment,
            @Nonnull String command,
            @Nonnull Map<MessagingToken.Service, List<MessagingToken>> tokensByService,
            @Nonnull Map<UUID, Long> badgesByUser) {
        public @Nonnull List<MessagingToken> tokens(@Nonnull MessagingToken.Service service) {
            return tokensByService.getOrDefault(service, List.of());
        }
    }
}
