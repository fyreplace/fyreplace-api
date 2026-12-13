package app.fyreplace.services.push;

import app.fyreplace.TestsBase;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.vertx.RunOnVertxContext;
import io.quarkus.test.vertx.UniAsserter;
import jakarta.annotation.Nonnull;
import jakarta.inject.Inject;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
public final class PushServiceTests extends TestsBase {
    @Inject
    PushService pushService;

    @Test
    @RunOnVertxContext
    public void testDisabledPushIsNoOp(@Nonnull UniAsserter asserter) {
        asserter.execute(() -> pushService.sendCommentChange(UUID.randomUUID(), false));
        asserter.execute(() -> pushService.sendCommentChange(UUID.randomUUID(), true));
        asserter.execute(() -> pushService.sendCommentAcknowledgement(UUID.randomUUID(), UUID.randomUUID()));
        asserter.execute(() -> pushService.sendClear(UUID.randomUUID()));
    }
}
