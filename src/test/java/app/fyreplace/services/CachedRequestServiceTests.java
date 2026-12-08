package app.fyreplace.services;

import app.fyreplace.protos.Id;
import com.google.protobuf.ByteString;
import io.quarkus.redis.datasource.ReactiveRedisDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.vertx.RunOnVertxContext;
import io.quarkus.test.vertx.UniAsserter;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.tuples.Tuple2;
import jakarta.annotation.Nonnull;
import jakarta.inject.Inject;
import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

@QuarkusTest
public final class CachedRequestServiceTests {
    private static final String REQUEST_ID = "cached-request-service-tests";

    @Inject
    CachedRequestService cachedRequestService;

    @Inject
    ReactiveRedisDataSource redisDataSource;

    @Test
    @RunOnVertxContext
    void testStoreAndFind(@Nonnull UniAsserter asserter) {
        final var id = Id.newBuilder()
                .setId(ByteString.copyFromUtf8("response-payload"))
                .build();

        asserter.assertThat(
                () -> cachedRequestService
                        .store(REQUEST_ID, id)
                        .chain(() -> cachedRequestService.findResponseOrNull(REQUEST_ID))
                        .flatMap(response -> redisDataSource
                                .key()
                                .ttl(CachedRequestService.key(REQUEST_ID))
                                .map(ttl -> Tuple2.of(response, ttl))),
                pair -> {
                    Assertions.assertArrayEquals(id.toByteArray(), pair.getItem1());
                    Assertions.assertTrue(pair.getItem2() > 0, "the cached response must carry a TTL");
                });
    }

    @Test
    @RunOnVertxContext
    void testResponseExpires(@Nonnull UniAsserter asserter) {
        final var id = Id.newBuilder()
                .setId(ByteString.copyFromUtf8("expiring-payload"))
                .build();

        asserter.assertThat(
                () -> cachedRequestService
                        .store(REQUEST_ID, id)
                        .chain(() -> Uni.createFrom()
                                .item(REQUEST_ID)
                                .onItem()
                                .delayIt()
                                .by(Duration.ofSeconds(4))
                                .flatMap(cachedRequestService::findResponseOrNull)),
                Assertions::assertNull);
    }
}
