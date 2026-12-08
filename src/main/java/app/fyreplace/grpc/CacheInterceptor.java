package app.fyreplace.grpc;

import app.fyreplace.services.CachedRequestService;
import com.google.protobuf.Message;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.quarkus.grpc.GlobalInterceptor;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import org.jboss.logging.Logger;

@ApplicationScoped
@GlobalInterceptor
public final class CacheInterceptor implements ServerInterceptor {
    public static final Metadata.Key<String> REQUEST_ID_KEY =
            Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);

    private static final Logger LOG = Logger.getLogger(CacheInterceptor.class);

    @Inject
    CachedRequestService cachedRequestService;

    @Override
    public <Request, Response> @Nonnull ServerCall.Listener<Request> interceptCall(
            @Nonnull ServerCall<Request, Response> call,
            @Nonnull Metadata headers,
            @Nonnull ServerCallHandler<Request, Response> next) {
        final var requestId = headers.get(REQUEST_ID_KEY);

        if (requestId == null
                || requestId.isEmpty()
                || !isCacheable(call.getMethodDescriptor().getType())) {
            return next.startCall(call, headers);
        }

        final var cachingCall = new CachingServerCall<>(call, requestId);
        final var delegate = next.startCall(cachingCall, headers);

        return new ServerCall.Listener<>() {
            private boolean forwarded;

            @Override
            public void onMessage(Request message) {
                delegate.onMessage(message);
            }

            @Override
            public void onReady() {
                delegate.onReady();
            }

            @Override
            public void onHalfClose() {
                cachedRequestService
                        .findResponseOrNull(requestId)
                        .subscribe()
                        .with(
                                response -> {
                                    if (response != null && replay(call, response)) {
                                        return;
                                    }

                                    forwarded = true;
                                    delegate.onHalfClose();
                                },
                                failure -> {
                                    LOG.warnf(failure, "Cache lookup failed for request id %s", requestId);
                                    forwarded = true;
                                    delegate.onHalfClose();
                                });
            }

            @Override
            public void onCancel() {
                if (forwarded) {
                    delegate.onCancel();
                }
            }

            @Override
            public void onComplete() {
                if (forwarded) {
                    delegate.onComplete();
                }
            }
        };
    }

    private static boolean isCacheable(@Nonnull MethodDescriptor.MethodType type) {
        return type == MethodDescriptor.MethodType.UNARY || type == MethodDescriptor.MethodType.CLIENT_STREAMING;
    }

    private <Request, Response> boolean replay(
            @Nonnull ServerCall<Request, Response> call, @Nonnull byte[] responseBytes) {
        try {
            final var response =
                    call.getMethodDescriptor().getResponseMarshaller().parse(new ByteArrayInputStream(responseBytes));
            call.sendHeaders(new Metadata());
            call.sendMessage(response);
            call.close(Status.OK, new Metadata());
            return true;
        } catch (RuntimeException failure) {
            LOG.warnf(failure, "Could not replay a cached response");
            return false;
        }
    }

    private final class CachingServerCall<Request, Response> extends SimpleForwardingServerCall<Request, Response> {
        private final String requestId;
        private Uni<Void> flow;

        CachingServerCall(@Nonnull ServerCall<Request, Response> delegate, @Nonnull String requestId) {
            super(delegate);
            this.requestId = requestId;
        }

        @Override
        public void sendMessage(Response message) {
            if (message instanceof Message proto) {
                flow = cachedRequestService
                        .store(requestId, proto)
                        .onFailure()
                        .invoke(failure ->
                                LOG.warnf(failure, "Failed to cache the response of request id %s", requestId))
                        .onFailure()
                        .recoverWithNull()
                        .replaceWith(message)
                        .invoke(super::sendMessage)
                        .replaceWithVoid();
            } else {
                super.sendMessage(message);
            }
        }

        @Override
        public void close(@Nonnull Status status, @Nonnull Metadata trailers) {
            if (flow == null) {
                super.close(status, trailers);
            } else {
                flow.subscribe().with(_ -> super.close(status, trailers), _ -> super.close(status, trailers));
            }
        }
    }
}
