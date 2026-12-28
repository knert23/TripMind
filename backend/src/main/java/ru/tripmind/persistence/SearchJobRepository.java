package ru.tripmind.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SearchJobRepository extends JpaRepository<SearchJob, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from SearchJob s where s.id = :id")
    Optional<SearchJob> lockById(@Param("id") UUID id);

    Optional<SearchJob> findByRequestOwnerKindAndRequestOwnerIdAndRequestResourceIdAndRequestKey(
            String requestOwnerKind, UUID requestOwnerId, UUID requestResourceId, UUID requestKey);

    @Modifying
    @Query(value = """
            UPDATE search_jobs SET status = 'FAILED', finished_at = CURRENT_TIMESTAMP,
                warnings = CAST(:warnings AS jsonb)
            WHERE status IN ('PENDING', 'RUNNING')
            """, nativeQuery = true)
    int failInterrupted(@Param("warnings") String warnings);

    @Modifying
    @Query("""
            update SearchJob s set s.requestOwnerKind = 'ACCOUNT', s.requestOwnerId = :accountId
            where s.conversation.id = :conversationId and s.requestOwnerKind = 'GUEST'
                and s.requestOwnerId = :guest
            """)
    int transferRequestOwner(@Param("conversationId") UUID conversationId, @Param("guest") UUID guest,
                             @Param("accountId") UUID accountId);

    Optional<SearchJob> findByIdAndConversation_User_Id(UUID id, UUID userId);
    Optional<SearchJob> findByIdAndConversation_GuestSessionId(UUID id, UUID guestSessionId);
    List<SearchJob> findAllByConversation_IdOrderByCreatedAtDescIdDesc(UUID conversationId);
}
