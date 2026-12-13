package app.fyreplace.data.entities;

import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Getter;
import org.hibernate.annotations.Immutable;
import org.hibernate.reactive.mutiny.Mutiny;

@Getter
@Entity
@Table(name = "notifications")
@Immutable
public final class Notification extends SubscriptionBase {
    public OffsetDateTime dateUpdated;

    public long unreadCommentCount;

    @ApplicationScoped
    public static final class Repository implements SubscriptionRepositoryBase<Notification> {
        @Override
        public @Nonnull String getDateSortField() {
            return "dateUpdated";
        }

        public @Nonnull Uni<Long> sumUnreadCommentCountByUserId(@Nonnull UUID userId) {
            return nativeQuery(
                            "SELECT coalesce(sum(unread_comment_count), 0) FROM notifications WHERE user_id = :userId",
                            Map.of("userId", userId))
                    .flatMap(Mutiny.SelectionQuery::getSingleResult)
                    .map(result -> ((Number) result).longValue());
        }

        public @Nonnull Uni<Map<UUID, Long>> sumUnreadCommentCountByUserIds(@Nonnull Collection<UUID> userIds) {
            if (userIds.isEmpty()) {
                return Uni.createFrom().item(Map.of());
            }

            return nativeQuery(
                            "SELECT * FROM notifications__sum_unread_comment_counts(:userIds)",
                            Map.of("userIds", userIds.toArray(new UUID[0])))
                    .flatMap(Mutiny.SelectionQuery::getResultList)
                    .map(rows -> rows.stream()
                            .collect(Collectors.toMap(
                                    row -> (UUID) ((Object[]) row)[0],
                                    row -> ((Number) ((Object[]) row)[1]).longValue(),
                                    (a, b) -> a,
                                    LinkedHashMap::new)));
        }
    }
}
