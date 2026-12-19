package app.fyreplace.sentry;

import io.sentry.Sentry;
import jakarta.annotation.Nonnull;

public final class SentryScopes {
    private SentryScopes() {}

    public static void tag(@Nonnull String component, @Nonnull String transaction) {
        Sentry.configureScope(scope -> {
            scope.setTransaction(transaction);
            scope.setTag("component", component);
        });
    }
}
