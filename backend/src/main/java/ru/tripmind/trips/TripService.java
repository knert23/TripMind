package ru.tripmind.trips;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.identity.OwnedResources;
import ru.tripmind.identity.TripActor;
import ru.tripmind.persistence.SavedTrip;
import ru.tripmind.persistence.SavedTripRepository;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.persistence.WalkRepository;
import ru.tripmind.planning.SearchProjection;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile({"dev", "test"})
class TripService {
    private final OwnedResources access;
    private final SavedTripRepository trips;
    private final SearchJobRepository searches;
    private final WalkRepository walks;
    private final SearchProjection searchProjection;
    private final TripProjection projection;
    private final JsonMapper mapper;

    TripService(OwnedResources access, SavedTripRepository trips, SearchJobRepository searches, WalkRepository walks,
                SearchProjection searchProjection, TripProjection projection, JsonMapper mapper) {
        this.access = access;
        this.trips = trips;
        this.searches = searches;
        this.walks = walks;
        this.searchProjection = searchProjection;
        this.projection = projection;
        this.mapper = mapper;
    }

    @Transactional
    public Saved save(TripActor actor, TripRequest input) {
        TripActor.Account owner = owner(actor);
        var existing = findRepeat(owner, input);
        if (existing.isPresent()) {
            return new Saved(projection.view(existing.get()), false);
        }
        SearchJob source = access.requireSearch(owner, input.searchId());
        var conversation = access.lockConversation(owner, source.getConversation().getId());

        // Сериализуем повтор одной карточки с конкурентной записью в этот диалог.
        existing = findRepeat(owner, input);
        if (existing.isPresent()) {
            return new Saved(projection.view(existing.get()), false);
        }
        SearchJob locked = searches.lockById(input.searchId()).orElseThrow(ApiProblemException::notFound);
        if (locked.getStatus() != SearchJob.Status.COMPLETED && locked.getStatus() != SearchJob.Status.PARTIAL) {
            throw ApiProblemException.notFound();
        }

        var option = access.requireOption(owner, input.searchId(), input.optionId());
        String optionSnapshot = mapper.writeValueAsString(searchProjection.option(option));
        String walkSnapshot = walks.findByOption_Id(option.getId())
                .map(walk -> mapper.writeValueAsString(projection.walk(walk))).orElse(null);

        SavedTrip snapshot = trips.saveAndFlush(new SavedTrip(conversation.getUser(), conversation,
                locked.getId(), option.getId(), locked.getCriteria(), optionSnapshot, walkSnapshot,
                locked.getOutboundDate(), locked.getReturnDate(), option.getTotalAmount(), option.getCurrency(),
                option.getCheckedAt(), Instant.now().truncatedTo(ChronoUnit.MICROS)));
        return new Saved(projection.view(snapshot), true);
    }

    @Transactional(readOnly = true)
    public List<TripProjection.View> list(TripActor actor) {
        return access.listSavedTrips(owner(actor)).stream().map(projection::view).toList();
    }

    @Transactional(readOnly = true)
    public TripProjection.View get(TripActor actor, UUID id) {
        return projection.view(access.requireSavedTrip(owner(actor), id));
    }

    @Transactional
    public void delete(TripActor actor, UUID id) {
        if (trips.deleteOwned(id, owner(actor).userId()) != 1) {
            throw ApiProblemException.notFound();
        }
    }

    private Optional<SavedTrip> findRepeat(TripActor.Account owner, TripRequest input) {
        var existing = trips.findByUser_IdAndSourceOptionId(owner.userId(), input.optionId());
        if (existing.isPresent() && !existing.get().getSourceSearchId().equals(input.searchId())) {
            throw ApiProblemException.notFound();
        }
        return existing;
    }

    private static TripActor.Account owner(TripActor actor) {
        if (actor instanceof TripActor.Account account) {
            return account;
        }
        throw new ApiProblemException(HttpStatus.UNAUTHORIZED,
                new ApiProblem(ApiProblem.Code.AUTH_REQUIRED, "Войдите в аккаунт."));
    }

    record Saved(TripProjection.View view, boolean created) {
    }
}
