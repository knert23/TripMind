package ru.tripmind.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SearchOptionRepository extends JpaRepository<SearchOption, UUID> {
    Optional<SearchOption> findByIdAndSearch_Id(UUID id, UUID searchId);
    Optional<SearchOption> findByIdAndSearch_IdAndSearch_Conversation_User_Id(
            UUID id, UUID searchId, UUID userId);
    Optional<SearchOption> findByIdAndSearch_IdAndSearch_Conversation_GuestSessionId(
            UUID id, UUID searchId, UUID guestSessionId);
    List<SearchOption> findAllBySearch_IdOrderByPositionAsc(UUID searchId);
}
