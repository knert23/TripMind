package ru.tripmind.identity;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.ConversationRepository;
import ru.tripmind.persistence.SavedTrip;
import ru.tripmind.persistence.SavedTripRepository;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.SearchOptionRepository;
import ru.tripmind.persistence.Walk;
import ru.tripmind.persistence.WalkRepository;
import ru.tripmind.web.ApiProblemException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к существующим объектам в T07–T09: внешний ID и область владельца одним запросом.
 * Сервисы изменения оборачивают проверку и действие в одной бизнес-транзакции.
 */
@Service
@Profile({"dev", "test"})
@Transactional(readOnly = true)
public class OwnedResources {
    private final ConversationRepository conversations;
    private final SearchJobRepository searches;
    private final SearchOptionRepository options;
    private final WalkRepository walks;
    private final SavedTripRepository trips;

    public OwnedResources(ConversationRepository conversations, SearchJobRepository searches,
                          SearchOptionRepository options, WalkRepository walks, SavedTripRepository trips) {
        this.conversations = conversations;
        this.searches = searches;
        this.options = options;
        this.walks = walks;
        this.trips = trips;
    }

    public Conversation requireConversation(TripActor actor, UUID id) {
        return (switch (actor) {
            case TripActor.Account owner -> conversations.findByIdAndUser_Id(id, owner.userId());
            case TripActor.Guest guest -> conversations.findByIdAndGuestSessionId(id, guest.guestSessionId());
        }).orElseThrow(ApiProblemException::notFound);
    }

    /** Проверка владельца и блокировка для нумерации реплик или другого изменения диалога. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Conversation lockConversation(TripActor actor, UUID id) {
        return (switch (actor) {
            case TripActor.Account owner -> conversations.lockForAccount(id, owner.userId());
            case TripActor.Guest guest -> conversations.lockForGuest(id, guest.guestSessionId());
        }).orElseThrow(ApiProblemException::notFound);
    }

    public SearchJob requireSearch(TripActor actor, UUID id) {
        return (switch (actor) {
            case TripActor.Account owner -> searches.findByIdAndConversation_User_Id(id, owner.userId());
            case TripActor.Guest guest -> searches.findByIdAndConversation_GuestSessionId(id, guest.guestSessionId());
        }).orElseThrow(ApiProblemException::notFound);
    }

    public SearchOption requireOption(TripActor actor, UUID searchId, UUID optionId) {
        return findOption(actor, searchId, optionId).orElseThrow(ApiProblemException::notFound);
    }

    public Optional<SearchOption> findOption(TripActor actor, UUID searchId, UUID optionId) {
        return switch (actor) {
            case TripActor.Account owner ->
                    options.findByIdAndSearch_IdAndSearch_Conversation_User_Id(optionId, searchId, owner.userId());
            case TripActor.Guest guest ->
                    options.findByIdAndSearch_IdAndSearch_Conversation_GuestSessionId(optionId, searchId,
                            guest.guestSessionId());
        };
    }

    public Walk requireWalk(TripActor actor, UUID searchId, UUID optionId) {
        return (switch (actor) {
            case TripActor.Account owner ->
                    walks.findByOption_IdAndOption_Search_IdAndOption_Search_Conversation_User_Id(
                            optionId, searchId, owner.userId());
            case TripActor.Guest guest ->
                    walks.findByOption_IdAndOption_Search_IdAndOption_Search_Conversation_GuestSessionId(
                            optionId, searchId, guest.guestSessionId());
        }).orElseThrow(ApiProblemException::notFound);
    }

    public SavedTrip requireSavedTrip(TripActor actor, UUID id) {
        return trips.findByIdAndUser_Id(id, requireAccount(actor).userId())
                .orElseThrow(ApiProblemException::notFound);
    }

    public List<Conversation> listConversations(TripActor actor) {
        return conversations.findHistory(requireAccount(actor).userId());
    }

    public List<SavedTrip> listSavedTrips(TripActor actor) {
        return trips.findAllByUser_IdOrderBySavedAtDescIdDesc(requireAccount(actor).userId());
    }

    private static TripActor.Account requireAccount(TripActor actor) {
        if (actor instanceof TripActor.Account owner) {
            return owner;
        }
        throw new ApiProblemException(HttpStatus.UNAUTHORIZED, SecurityConfiguration.AUTH_REQUIRED);
    }
}
