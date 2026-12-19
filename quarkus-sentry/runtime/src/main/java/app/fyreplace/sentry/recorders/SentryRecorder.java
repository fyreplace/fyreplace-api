package app.fyreplace.sentry.recorders;

import app.fyreplace.sentry.config.SentryConfig;
import io.quarkus.runtime.RuntimeValue;
import io.quarkus.runtime.annotations.Recorder;
import io.sentry.Sentry;
import io.sentry.SentryOptions;
import io.sentry.jul.SentryHandler;
import jakarta.annotation.Nonnull;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import org.eclipse.microprofile.config.ConfigProvider;

@Recorder
public class SentryRecorder {
    private final RuntimeValue<SentryConfig> pendingSentryConfig;

    public SentryRecorder(@Nonnull RuntimeValue<SentryConfig> sentryConfig) {
        pendingSentryConfig = sentryConfig;
    }

    public @Nonnull RuntimeValue<Optional<Handler>> create() {
        var sentryConfig = pendingSentryConfig.getValue();

        if (sentryConfig.dsn().isEmpty()) {
            return new RuntimeValue<>(Optional.empty());
        }

        var config = ConfigProvider.getConfig();
        var appName = config.getValue("quarkus.application.name", String.class);
        var appVersion = config.getValue("quarkus.application.version", String.class);
        var options = new AtomicReference<SentryOptions>();

        Sentry.init(it -> {
            sentryConfig.dsn().ifPresent(it::setDsn);
            sentryConfig.environment().ifPresent(it::setEnvironment);
            sentryConfig.tracesSampleRate().ifPresent(it::setTracesSampleRate);
            it.setRelease(appName + '@' + appVersion);
            it.addInAppInclude("app.fyreplace");
            options.set(it);
        });

        var handler = new SentryHandler(options.get());
        handler.setPrintfStyle(true);
        handler.setLevel(Level.WARNING);
        handler.setMinimumEventLevel(Level.WARNING);
        handler.setMinimumBreadcrumbLevel(Level.INFO);
        return new RuntimeValue<>(Optional.of(handler));
    }
}
