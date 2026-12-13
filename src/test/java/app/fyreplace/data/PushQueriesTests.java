package app.fyreplace.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.fyreplace.data.entities.MessagingToken;
import app.fyreplace.data.entities.User;
import io.quarkus.test.hibernate.reactive.panache.TransactionalUniAsserter;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.vertx.RunOnVertxContext;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
public final class PushQueriesTests extends DataTestsBase {
    private static final String TEMP_TOKEN = "temp-token-push-queries";

    @AfterEach
    void cleanupTempToken() {
        executorService.awaitOnSafeContext(() -> messagingTokenRepository.deleteByTokens(List.of(TEMP_TOKEN)));
    }

    @Test
    @RunOnVertxContext
    void testFindByUserIds(@Nonnull TransactionalUniAsserter asserter) {
        asserter.assertThat(
                () -> userIds("user_0", "user_1").flatMap(messagingTokenRepository::findByUserIds), tokens -> {
                    assertEquals(2, tokens.size());
                    assertTrue(tokens.stream()
                            .anyMatch(token -> token.getToken().equals("apns-token-user-0")
                                    && token.getService() == MessagingToken.Service.APNS));
                    assertTrue(tokens.stream()
                            .anyMatch(token -> token.getToken().equals("fcm-token-user-1")
                                    && token.getService() == MessagingToken.Service.FCM));
                });
    }

    @Test
    @RunOnVertxContext
    void testFindSubscriberUserIdsByPostId(@Nonnull TransactionalUniAsserter asserter) {
        asserter.assertThat(
                () -> userId("user_1")
                        .flatMap(subscriberId -> subscriptionRepository
                                .findByUserId(subscriberId, true)
                                .firstResult()
                                .flatMap(subscription -> userId("user_0")
                                        .flatMap(authorId -> subscriptionRepository
                                                .findSubscriberUserIdsByPostId(
                                                        subscription.getPost().getId(), authorId)
                                                .map(ids -> Map.entry(subscriberId, ids))))),
                entry -> {
                    assertTrue(
                            entry.getValue().contains(entry.getKey()),
                            "user_1 subscribes to user_0's post and does not block user_0");
                });
        asserter.assertThat(
                () -> userId("user_1")
                        .flatMap(subscriberId -> subscriptionRepository
                                .findByUserId(subscriberId, true)
                                .firstResult()
                                .flatMap(subscription -> userId("user_2")
                                        .flatMap(authorId -> subscriptionRepository
                                                .findSubscriberUserIdsByPostId(
                                                        subscription.getPost().getId(), authorId)
                                                .map(ids -> Map.entry(subscriberId, ids))))),
                entry -> assertFalse(
                        entry.getValue().contains(entry.getKey()),
                        "user_1 blocks user_2 and must not be pushed for user_2's comments"));
    }

    @Test
    @RunOnVertxContext
    void testSumUnreadCommentCountByUserIds(@Nonnull TransactionalUniAsserter asserter) {
        asserter.assertThat(
                () -> userId("user_1")
                        .flatMap(userId -> joinAsTuple(
                                        notificationRepository.sumUnreadCommentCountByUserIds(List.of(userId)),
                                        notificationRepository.sumUnreadCommentCountByUserId(userId))
                                .map(pair -> Map.entry(userId, pair))),
                entry -> assertEquals(
                        entry.getValue().getItem2(),
                        entry.getValue().getItem1().getOrDefault(entry.getKey(), 0L),
                        "the grouped sum must match the single-user sum"));
        asserter.assertThat(() -> notificationRepository.sumUnreadCommentCountByUserIds(List.of()), Map::isEmpty);
    }

    @Test
    @RunOnVertxContext
    void testDeleteByTokensKeepsDbNetZero(@Nonnull TransactionalUniAsserter asserter) {
        asserter.execute(() -> userRepository.findByUsername("user_2").flatMap(user -> {
            final var token = new MessagingToken();
            token.setUser(user);
            token.setService(MessagingToken.Service.FCM);
            token.setToken(TEMP_TOKEN);
            return messagingTokenRepository.persist(token).replaceWithVoid();
        }));
        asserter.assertThat(
                () -> messagingTokenRepository.findByTokenOrNull(TEMP_TOKEN), token -> assertNotNull(token));
        asserter.execute(() ->
                messagingTokenRepository.deleteByTokens(List.of(TEMP_TOKEN)).replaceWithVoid());
        asserter.assertThat(() -> messagingTokenRepository.findByTokenOrNull(TEMP_TOKEN), token -> assertNull(token));
    }

    private @Nonnull Uni<UUID> userId(@Nonnull String username) {
        return userRepository.findByUsername(username).map(User::getId);
    }

    private @Nonnull Uni<List<UUID>> userIds(@Nonnull String... usernames) {
        return Multi.createFrom()
                .iterable(List.of(usernames))
                .onItem()
                .transformToUniAndConcatenate(this::userId)
                .collect()
                .asList();
    }
}
