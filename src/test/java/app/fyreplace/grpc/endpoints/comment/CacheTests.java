package app.fyreplace.grpc.endpoints.comment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import app.fyreplace.grpc.CacheInterceptor;
import app.fyreplace.grpc.endpoints.JwtTestsResource;
import app.fyreplace.protos.CommentCreation;
import io.grpc.Metadata;
import io.grpc.stub.AbstractStub;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.vertx.RunOnVertxContext;
import io.quarkus.test.vertx.UniAsserter;
import io.smallrye.mutiny.tuples.Tuple2;
import jakarta.annotation.Nonnull;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
@QuarkusTestResource(JwtTestsResource.class)
public final class CacheTests extends CommentTestsBase {
    @Test
    @RunOnVertxContext
    public void testRepeatedRequestIdReplaysResponse(@Nonnull UniAsserter asserter) {
        asserter.assertThat(
                () -> joinAsTuple(user(OTHER_USER), postOf(ACTIVE_USER, true, 1))
                        .flatMap(pair -> {
                            final var requestId = UUID.randomUUID().toString();
                            final var stub =
                                    withRequestId(withToken(commentService(), token(pair.getItem1())), requestId);
                            final var creation = creation(pair.getItem2().getId());
                            return stub.create(creation)
                                    .flatMap(first -> stub.create(creation).map(second -> Tuple2.of(first, second)));
                        })
                        .flatMap(ids -> session(() -> commentRepository.count("id = ?1", uuid(ids.getItem1())))
                                .map(count -> Tuple2.of(ids, count))),
                pair -> {
                    assertEquals(
                            pair.getItem1().getItem1().getId(),
                            pair.getItem1().getItem2().getId(),
                            "a repeated request id must replay the cached response");
                    assertEquals(1L, pair.getItem2(), "a repeated request id must not run the handler twice");
                });
    }

    @Test
    @RunOnVertxContext
    public void testDistinctRequestIdsRunTheHandler(@Nonnull UniAsserter asserter) {
        asserter.assertThat(
                () -> joinAsTuple(user(OTHER_USER), postOf(ACTIVE_USER, true, 1))
                        .flatMap(pair -> {
                            final var creation = creation(pair.getItem2().getId());
                            return withRequestId(
                                            withToken(commentService(), token(pair.getItem1())),
                                            UUID.randomUUID().toString())
                                    .create(creation)
                                    .flatMap(first -> withRequestId(
                                                    withToken(commentService(), token(pair.getItem1())),
                                                    UUID.randomUUID().toString())
                                            .create(creation)
                                            .map(second -> Tuple2.of(first, second)));
                        }),
                ids -> assertNotEquals(
                        ids.getItem1().getId(),
                        ids.getItem2().getId(),
                        "distinct request ids must not share a cached response"));
    }

    @Test
    @RunOnVertxContext
    public void testRequestWithoutIdIsNotCached(@Nonnull UniAsserter asserter) {
        asserter.assertThat(
                () -> joinAsTuple(user(OTHER_USER), postOf(ACTIVE_USER, true, 1))
                        .flatMap(pair -> {
                            final var stub = withToken(commentService(), token(pair.getItem1()));
                            final var creation = creation(pair.getItem2().getId());
                            return stub.create(creation)
                                    .flatMap(first -> stub.create(creation).map(second -> Tuple2.of(first, second)));
                        }),
                ids -> assertNotEquals(
                        ids.getItem1().getId(),
                        ids.getItem2().getId(),
                        "without a request id each call must run the handler"));
    }

    private @Nonnull CommentCreation creation(@Nonnull UUID postId) {
        return CommentCreation.newBuilder()
                .setPostId(toProtoService.byteString(postId))
                .setText("a cacheable comment")
                .build();
    }

    private static <S extends AbstractStub<S>> @Nonnull S withRequestId(@Nonnull S stub, @Nonnull String requestId) {
        final var metadata = new Metadata();
        metadata.put(CacheInterceptor.REQUEST_ID_KEY, requestId);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }
}
