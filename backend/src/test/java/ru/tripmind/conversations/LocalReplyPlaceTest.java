package ru.tripmind.conversations;

import org.junit.jupiter.api.Test;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class LocalReplyPlaceTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void countryCannotProduceSearchProposalBeforeCanonicalCityChoice() throws Exception {
        var reply = new LocalReply(mapper, new PlaceDirectory(mapper));
        var message = mapper.readTree("""
                {"text":"Из Москвы в Турцию на неделю","form":{"outboundDate":"2027-06-10",
                 "returnDate":"2027-06-17","adults":2,"budget":{"amount":1200,"currency":"USD"},"stayTypes":["HOTEL"]}}
                """);
        var clarify = reply.answer(MessageInput.parse(message), mapper.createObjectNode());
        assertEquals("CLARIFY", clarify.action());
        assertNull(clarify.proposedCriteria());
        assertNull(reply.fullCriteria(clarify.draft()));
        assertEquals("DESTINATION", clarify.choices().getFirst().role());
        var candidate = clarify.choices().getFirst().cities().getLast();
        assertEquals("TR:AYT", candidate.id());
        assertEquals(6, mapper.valueToTree(candidate).propertyNames().size());

        var confirm = reply.answer(MessageInput.parse(mapper.readTree("""
                {"text":"Анталья","cityChoice":{"role":"DESTINATION","cityId":"TR:AYT",
                 "assistantMessageId":"9bbea424-9dae-419f-aed3-92d0d06471d7"}}
                """)), clarify.draft());
        assertEquals("PROPOSE_SEARCH", confirm.action());
        assertEquals("TR:AYT", confirm.proposedCriteria().path("destinationCityId").asString());
    }

    @Test
    void unknownPlacePromptsClarificationAndBareCountryOffersChoices() throws Exception {
        var reply = new LocalReply(mapper, new PlaceDirectory(mapper));
        var unknown = reply.answer(MessageInput.parse(mapper.readTree("""
                {"text":"Из Москвы в Атлантиду"}
                """)), mapper.createObjectNode());
        assertEquals("CLARIFY", unknown.action());
        assertTrue(unknown.text().startsWith("Не нашли"));
        assertTrue(unknown.missing().contains("destinationCityId"));
        assertNull(unknown.proposedCriteria());
        var country = reply.answer(MessageInput.parse(mapper.readTree("""
                {"text":"Турция"}
                """)), mapper.createObjectNode());
        assertEquals(2, country.choices().getFirst().cities().size());
        assertNull(country.proposedCriteria());
    }
}
