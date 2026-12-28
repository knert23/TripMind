package ru.tripmind.identity;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.SavedTrip;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.UserAccount;
import ru.tripmind.persistence.Walk;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_OWNER_DB_TESTS", matches = "1")
class OwnedResourcesPostgresTest {
    private static final Instant CREATED = Instant.parse("2026-12-21T00:00:00Z");
    private static final LocalDate OUT = LocalDate.parse("2027-06-10");
    private static final LocalDate BACK = LocalDate.parse("2027-06-17");
    private static final BigDecimal TOTAL = new BigDecimal("950.00");
    private static final String PRICE = "{\"status\":\"COMPLETE\",\"total\":{\"amount\":950,\"currency\":\"USD\"}}";

    @Autowired
    private OwnedResources access;

    @Autowired
    private EntityManager db;

    @Test
    void onlyMatchingAccountOrGuestCanReadEntireResourceChain() {
        Fixture a = fixture("owner-a", true);
        Fixture b = fixture("owner-b", true);
        Fixture guestA = fixture("guest-a", false);
        Fixture guestB = fixture("guest-b", false);
        db.flush();
        db.clear();

        List<Fixture> scenarios = List.of(a, b, guestA, guestB);
        for (Fixture owner : scenarios) {
            assertEquals(owner.conversationId, access.requireConversation(owner.actor, owner.conversationId).getId());
            assertEquals(owner.searchId, access.requireSearch(owner.actor, owner.searchId).getId());
            assertEquals(owner.optionId, access.requireOption(owner.actor, owner.searchId, owner.optionId).getId());
            assertEquals(owner.walkId, access.requireWalk(owner.actor, owner.searchId, owner.optionId).getId());
            String json = access.requireOption(owner.actor, owner.searchId, owner.optionId).getPriceSnapshot();
            assertTrue(json.startsWith("{"), "JSONB хранит объект, а не строку");
            for (Fixture stranger : scenarios) {
                if (owner == stranger) {
                    continue;
                }
                notFound(() -> access.requireConversation(stranger.actor, owner.conversationId));
                notFound(() -> access.requireSearch(stranger.actor, owner.searchId));
                notFound(() -> access.requireOption(stranger.actor, owner.searchId, owner.optionId));
                notFound(() -> access.requireWalk(stranger.actor, owner.searchId, owner.optionId));
                notFound(() -> access.requireOption(owner.actor, stranger.searchId, owner.optionId));
                notFound(() -> access.requireWalk(owner.actor, stranger.searchId, owner.optionId));
            }
        }
        notFound(() -> access.requireConversation(a.actor, UUID.randomUUID()));

        for (Fixture owner : List.of(a, b)) {
            assertEquals(List.of(owner.conversationId),
                    access.listConversations(owner.actor).stream().map(Conversation::getId).toList());
            assertEquals(List.of(owner.savedTripId),
                    access.listSavedTrips(owner.actor).stream().map(SavedTrip::getId).toList());
            assertEquals(owner.savedTripId, access.requireSavedTrip(owner.actor, owner.savedTripId).getId());
        }
        notFound(() -> access.requireSavedTrip(a.actor, b.savedTripId));
        notFound(() -> access.requireSavedTrip(b.actor, a.savedTripId));
        for (Fixture guest : List.of(guestA, guestB)) {
            unauthorized(() -> access.listConversations(guest.actor));
            unauthorized(() -> access.listSavedTrips(guest.actor));
            unauthorized(() -> access.requireSavedTrip(guest.actor, a.savedTripId));
        }
    }

    private Fixture fixture(String name, boolean named) {
        UserAccount user = null;
        TripActor actor;
        Conversation conversation;
        if (named) {
            user = new UserAccount(name + "@example.test", "test-value-not-used-for-login", CREATED);
            db.persist(user);
            actor = new TripActor.Account(user.getId());
            conversation = Conversation.forUser(user, name, CREATED);
        } else {
            UUID guest = UUID.randomUUID();
            actor = new TripActor.Guest(guest);
            conversation = Conversation.forGuest(guest, name, CREATED);
        }
        db.persist(conversation);
        SearchJob search = new SearchJob(conversation, "RU:MOS", "TR:IST", OUT, BACK, 2,
                new BigDecimal("1200.00"), "USD", "{}", SearchJob.Status.COMPLETED, "[]", CREATED, CREATED);
        db.persist(search);
        SearchOption option = new SearchOption(search, 1, "Test option", "[]", "[]", "{}",
                PRICE, TOTAL, "USD", "[]", null, CREATED);
        db.persist(option);
        Walk walk = new Walk(option, "[]", null, null, null, "[]", "[]");
        db.persist(walk);
        UUID savedId = null;
        if (user != null) {
            SavedTrip trip = new SavedTrip(user, conversation, search.getId(), option.getId(), "{}", PRICE,
                    "{}", OUT, BACK, TOTAL, "USD", CREATED, CREATED);
            db.persist(trip);
            savedId = trip.getId();
        }
        return new Fixture(actor, conversation.getId(), search.getId(), option.getId(), walk.getId(), savedId);
    }

    private static void notFound(Runnable lookup) {
        var failure = assertThrows(ApiProblemException.class, lookup::run);
        assertEquals(HttpStatus.NOT_FOUND, failure.getStatus());
        assertEquals(new ApiProblem(ApiProblem.Code.NOT_FOUND, "Объект не найден."), failure.getProblem());
    }

    private static void unauthorized(Runnable lookup) {
        var failure = assertThrows(ApiProblemException.class, lookup::run);
        assertEquals(HttpStatus.UNAUTHORIZED, failure.getStatus());
        assertEquals(ApiProblem.Code.AUTH_REQUIRED, failure.getProblem().code());
    }

    private record Fixture(TripActor actor, UUID conversationId, UUID searchId, UUID optionId, UUID walkId,
                           UUID savedTripId) {
    }
}
