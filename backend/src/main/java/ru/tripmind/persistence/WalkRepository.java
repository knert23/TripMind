package ru.tripmind.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface WalkRepository extends JpaRepository<Walk, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from SearchOption o where o.id = :optionId")
    Optional<SearchOption> lockOption(@Param("optionId") UUID optionId);

    Optional<Walk> findByOption_Id(UUID optionId);
    Optional<Walk> findByOption_IdAndOption_Search_IdAndOption_Search_Conversation_User_Id(
            UUID optionId, UUID searchId, UUID userId);
    Optional<Walk> findByOption_IdAndOption_Search_IdAndOption_Search_Conversation_GuestSessionId(
            UUID optionId, UUID searchId, UUID guestSessionId);
}
