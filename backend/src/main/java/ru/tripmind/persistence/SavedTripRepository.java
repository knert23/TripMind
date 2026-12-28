package ru.tripmind.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SavedTripRepository extends JpaRepository<SavedTrip, UUID> {
    @Modifying
    @Query("delete from SavedTrip t where t.id = :id and t.user.id = :userId")
    int deleteOwned(@Param("id") UUID id, @Param("userId") UUID userId);

    Optional<SavedTrip> findByIdAndUser_Id(UUID id, UUID userId);
    Optional<SavedTrip> findByUser_IdAndSourceOptionId(UUID userId, UUID sourceOptionId);
    List<SavedTrip> findAllByUser_IdOrderBySavedAtDescIdDesc(UUID userId);
}
