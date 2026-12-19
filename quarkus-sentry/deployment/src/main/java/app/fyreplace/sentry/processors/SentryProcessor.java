package app.fyreplace.sentry.processors;

import app.fyreplace.sentry.recorders.SentryRecorder;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.annotations.ExecutionTime;
import io.quarkus.deployment.annotations.Record;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.LogHandlerBuildItem;
import io.quarkus.deployment.builditem.SystemPropertyBuildItem;
import io.sentry.opentelemetry.SentryContextStorageProvider;
import jakarta.annotation.Nonnull;

@SuppressWarnings("unused")
public final class SentryProcessor {
    private static final String FEATURE = "sentry";

    @BuildStep
    @Nonnull
    FeatureBuildItem feature() {
        return new FeatureBuildItem(FEATURE);
    }

    @BuildStep
    @Nonnull
    SystemPropertyBuildItem setOtelAutoConfigure() {
        return new SystemPropertyBuildItem("otel.java.global-autoconfigure.enabled", "true");
    }

    @BuildStep
    @Nonnull
    SystemPropertyBuildItem setContextStorageProvider() {
        return new SystemPropertyBuildItem(
                "io.opentelemetry.context.contextStorageProvider",
                SentryContextStorageProvider.class.getCanonicalName());
    }

    @BuildStep
    @Record(ExecutionTime.RUNTIME_INIT)
    @Nonnull
    LogHandlerBuildItem addSentryHandler(SentryRecorder recorder) {
        return new LogHandlerBuildItem(recorder.create());
    }
}
