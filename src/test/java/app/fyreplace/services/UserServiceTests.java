package app.fyreplace.services;

import app.fyreplace.data.DataTestsBase;
import app.fyreplace.data.entities.User;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import jakarta.inject.Inject;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
public final class UserServiceTests extends DataTestsBase {
    private static final String DOOMED_USERNAME = "cleanup_target";

    @Inject
    UserService userService;

    @BeforeEach
    @AfterEach
    void setupAndTeardown() {
        executorService.awaitOnSafeContext(() -> userRepository.delete("username = ?1", DOOMED_USERNAME));
    }

    @Test
    void testExpiredPendingUserIsDeleted() {
        executorService.awaitOnSafeContext(this::persistExpiredPendingUser);
        userService.cleanupUsers();
        executorService.awaitOnSafeContext(() -> assertExists(DOOMED_USERNAME, false));
    }

    @Test
    void testOtherUsersAreKept() {
        executorService.awaitOnSafeContext(this::persistExpiredPendingUser);
        userService.cleanupUsers();
        executorService.awaitOnSafeContext(() -> Uni.createFrom()
                .voidItem()
                .call(() -> assertExists(DOOMED_USERNAME, false))
                .call(() -> assertExists("pending_user", true))
                .call(() -> assertExists("password_user", true))
                .call(() -> assertExists("deleted_user", true))
                .call(() -> assertExists("ban_target", true)));
    }

    private @Nonnull Uni<Void> persistExpiredPendingUser() {
        final var user = new User();
        user.setUsername(DOOMED_USERNAME);
        user.setPassword("");
        user.setEmail("cleanup_target@example.org");
        user.setActive(false);
        user.setRank(User.Rank.CITIZEN);
        user.setBio("I expire while pending");
        user.setBanCount(User.BanCount.NEVER);
        return userRepository
                .persist(user)
                .flatMap(persisted -> userRepository.updateDateCreatedById(
                        persisted.getId(),
                        OffsetDateTime.now().minus(User.LIFETIME).minusDays(1)))
                .replaceWithVoid();
    }

    private @Nonnull Uni<Void> assertExists(@Nonnull String username, boolean expected) {
        return userRepository
                .existsByUsername(username)
                .invoke(exists -> Assertions.assertEquals(expected, exists, username))
                .replaceWithVoid();
    }
}
