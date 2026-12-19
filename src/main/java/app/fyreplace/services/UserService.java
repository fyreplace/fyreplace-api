package app.fyreplace.services;

import app.fyreplace.data.entities.User;
import app.fyreplace.sentry.SentryScopes;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

@ApplicationScoped
public final class UserService {
    @Inject
    ExecutorService executorService;

    @Inject
    User.Repository userRepository;

    @Scheduled(cron = "0 0 * * * ?")
    public void cleanupUsers() {
        SentryScopes.tag("scheduler", "job:cleanupUsers");
        executorService.awaitOnSafeContext(userRepository::deleteExpiredPending);
    }
}
