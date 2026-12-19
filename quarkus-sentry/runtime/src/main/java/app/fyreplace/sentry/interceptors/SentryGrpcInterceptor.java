package app.fyreplace.sentry.interceptors;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.quarkus.grpc.GlobalInterceptor;
import io.sentry.Sentry;
import jakarta.annotation.Nonnull;
import jakarta.inject.Singleton;
import java.util.HashMap;
import java.util.Map;

@Singleton
@GlobalInterceptor
public final class SentryGrpcInterceptor implements ServerInterceptor {
    @Override
    public @Nonnull <Request, Response> ServerCall.Listener<Request> interceptCall(
            @Nonnull ServerCall<Request, Response> call,
            @Nonnull Metadata headers,
            @Nonnull ServerCallHandler<Request, Response> next) {
        var method = call.getMethodDescriptor().getFullMethodName();
        var sentryRequest = new io.sentry.protocol.Request();

        sentryRequest.setApiTarget("grpc");
        sentryRequest.setMethod(call.getMethodDescriptor().getType().name());
        sentryRequest.setUrl(method);
        sentryRequest.setHeaders(asciiHeaders(headers));

        Sentry.configureScope(scope -> {
            scope.setTransaction(method);
            scope.setRequest(sentryRequest);
        });

        return next.startCall(call, headers);
    }

    private static @Nonnull Map<String, String> asciiHeaders(@Nonnull Metadata headers) {
        var result = new HashMap<String, String>();

        for (var key : headers.keys()) {
            if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                continue;
            }

            var value = headers.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
            if (value != null) {
                result.put(key, value);
            }
        }

        return result;
    }
}
