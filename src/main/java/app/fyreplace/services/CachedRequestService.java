package app.fyreplace.services;

import com.google.protobuf.Message;
import io.quarkus.redis.datasource.ReactiveRedisDataSource;
import io.quarkus.redis.datasource.value.ReactiveValueCommands;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Base64;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public final class CachedRequestService {
    static final String KEY_PREFIX = "cached-request:";

    @ConfigProperty(name = "app.cache.response-expiry")
    Duration responseExpiry;

    @Inject
    ReactiveRedisDataSource redisDataSource;

    public @Nonnull Uni<byte[]> findResponseOrNull(@Nonnull String requestId) {
        return values().get(key(requestId)).onItem().ifNotNull().transform(Base64.getDecoder()::decode);
    }

    public @Nonnull Uni<Void> store(@Nonnull String requestId, @Nonnull Message response) {
        return values().setex(
                        key(requestId),
                        responseExpiry.toSeconds(),
                        Base64.getEncoder().encodeToString(response.toByteArray()));
    }

    private @Nonnull ReactiveValueCommands<String, String> values() {
        return redisDataSource.value(String.class);
    }

    static @Nonnull String key(@Nonnull String requestId) {
        return KEY_PREFIX + requestId;
    }
}
