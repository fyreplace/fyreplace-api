package app.fyreplace.data.entities;

import io.quarkus.hibernate.reactive.panache.PanacheQuery;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

@Getter
@Setter
@Entity
@Table(name = "messaging_tokens")
public final class MessagingToken extends EntityBase {
    public static final int TOKEN_MAX_LENGTH = 300;

    @ManyToOne(optional = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public User user;

    @Column(nullable = false)
    @Enumerated(value = EnumType.STRING)
    public Service service;

    @Column(length = TOKEN_MAX_LENGTH, nullable = false, unique = true)
    public String token;

    public enum Service {
        APNS,
        FCM
    }

    @ApplicationScoped
    public static final class Repository implements RepositoryBase<MessagingToken> {
        public @Nonnull PanacheQuery<MessagingToken> findByUserId(@Nonnull UUID userId) {
            return find("user.id", userId);
        }

        public @Nonnull Uni<MessagingToken> findByTokenOrNull(@Nonnull String token) {
            return find("token", token).firstResult();
        }

        public @Nonnull Uni<List<MessagingToken>> findByUserIds(@Nonnull Collection<UUID> userIds) {
            return list("user.id IN ?1", userIds);
        }

        public @Nonnull Uni<Long> deleteByUserId(@Nonnull UUID userId) {
            return delete("user.id", userId);
        }

        public @Nonnull Uni<Long> deleteByTokens(@Nonnull Collection<String> tokens) {
            return delete("token IN ?1", tokens);
        }
    }
}
