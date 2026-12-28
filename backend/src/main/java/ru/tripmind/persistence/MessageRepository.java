package ru.tripmind.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MessageRepository extends JpaRepository<Message, UUID> {
    @Modifying
    @Query("""
            update Message m set m.requestOwnerKind = 'ACCOUNT', m.requestOwnerId = :accountId
            where m.conversation.id = :conversationId and m.requestOwnerKind = 'GUEST'
                and m.requestOwnerId = :guest
            """)
    int transferRequestOwner(@Param("conversationId") UUID conversationId, @Param("guest") UUID guest,
                             @Param("accountId") UUID accountId);

    Optional<Message> findByIdAndConversation_Id(UUID id, UUID conversationId);
    Optional<Message> findByConversation_IdAndRequestOwnerKindAndRequestOwnerIdAndRequestKey(
            UUID conversationId, String requestOwnerKind, UUID requestOwnerId, UUID requestKey);
    List<Message> findAllByConversation_IdOrderBySequenceAsc(UUID conversationId);
    Optional<Message> findFirstByConversation_IdOrderBySequenceDesc(UUID conversationId);
    List<Message> findTop12ByConversation_IdOrderBySequenceDesc(UUID conversationId);
}
