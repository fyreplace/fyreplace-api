package app.fyreplace.sentry.config;

import io.quarkus.runtime.annotations.ConfigPhase;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import jakarta.annotation.Nonnull;
import java.util.Optional;

@ConfigMapping(prefix = "quarkus.sentry")
@ConfigRoot(phase = ConfigPhase.RUN_TIME)
public interface SentryConfig {
    @Nonnull
    Optional<String> dsn();

    @Nonnull
    Optional<String> environment();

    @WithDefault("0.0")
    @Nonnull
    Optional<Double> tracesSampleRate();
}
