package ru.tripmind.planning.search;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import ru.tripmind.identity.ActorResolver;
import ru.tripmind.identity.TripActor;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SearchPlaceBoundaryTest {
    private static final UUID CONVERSATION = UUID.fromString("9bbea424-9dae-419f-aed3-92d0d06471d7");
    private static final UUID KEY = UUID.fromString("ac78e6a0-9ea5-4b3c-9fe9-aeb75e6a2ce8");
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void incompleteOrUnknownCityNeverGetsToPriceSearchService() throws Exception {
        var service = mock(SearchService.class);
        var controller = new SearchController(mock(ActorResolver.class), service, mapper, new PlaceDirectory(mapper));
        for (String city : new String[]{"Турция", "TR:UNKNOWN"}) {
            assertThrows(ApiProblemException.class, () -> controller.start(body(city),
                    KEY.toString(), new MockHttpServletRequest()));
        }
        verifyNoInteractions(service);
    }

    @Test
    void alternativeConfirmedCityReachesTheSameSearchBoundaryWithoutCodeChanges() throws Exception {
        var service = mock(SearchService.class);
        var actor = new TripActor.Guest(UUID.randomUUID());
        var resolver = mock(ActorResolver.class);
        var request = new MockHttpServletRequest();
        when(resolver.requireActor(request)).thenReturn(actor);
        UUID search = UUID.randomUUID();
        when(service.start(eq(actor), eq(KEY), any(SearchInput.class))).thenReturn(
                new SearchService.Accepted(search, CONVERSATION, SearchJob.Status.PENDING, "/api/v1/searches/" + search));
        var places = new PlaceDirectory(mapper);
        var reply = new SearchController(resolver, service, mapper, places).start(body("TR:AYT"), KEY.toString(), request);
        assertEquals(202, reply.getStatusCode().value());
        var criteria = ArgumentCaptor.forClass(SearchInput.class);
        verify(service).start(eq(actor), eq(KEY), criteria.capture());
        var destination = places.find(criteria.getValue().criteria().destination()).orElseThrow();
        assertEquals("Анталья", destination.name());
        assertEquals(java.util.List.of("AYT"), destination.airportCodes());
    }

    private static String body(String city) {
        return """
                {"mode":"SEARCH","conversationId":"%s",
                 "criteria":{"originCityId":"RU:MOW","destinationCityId":"%s","outboundDate":"2027-06-10",
                 "returnDate":"2027-06-17","adults":2,"budget":{"amount":1200,"currency":"USD"},"stayTypes":["HOTEL"]}}
                """.formatted(CONVERSATION, city);
    }
}
