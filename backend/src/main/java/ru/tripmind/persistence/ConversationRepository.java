package ru.tripmind.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ConversationRepository extends JpaRepository<Conversation, UUID> {
    @Query("""
            select c from Conversation c where c.user.id = :userId
            order by coalesce(c.lastMessageAt, c.createdAt) desc, c.id desc
            """)
    List<Conversation> findHistory(@Param("userId") UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Conversation c where c.id = :id and c.user.id = :userId")
    Optional<Conversation> lockForAccount(@Param("id") UUID id, @Param("userId") UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Conversation c where c.id = :id and c.guestSessionId = :guestSessionId")
    Optional<Conversation> lockForGuest(@Param("id") UUID id, @Param("guestSessionId") UUID guestSessionId);

    Optional<Conversation> findByIdAndUser_Id(UUID id, UUID userId);
    Optional<Conversation> findByIdAndGuestSessionId(UUID id, UUID guestSessionId);
}
