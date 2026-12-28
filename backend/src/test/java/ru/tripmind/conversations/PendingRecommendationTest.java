package ru.tripmind.conversations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.agent.*;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.location.DynamicLocationResolver;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;

class PendingRecommendationTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final TravelScope scope = new TravelScope();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-22T18:00:00Z"),ZoneOffset.UTC);
    private MessageInput input(String text) {return MessageInput.parse(mapper.createObjectNode().put("text",text));}
    private ConversationAgentPreflight.LiveCheck check(ConversationAgentPreflight preflight, DynamicLocationResolver resolver,
                                                       MessageInput request, JsonNode prior, LiveTripExtractor model) {
        var screened=scope.screen(request.text(),false,!prior.isEmpty());
        return preflight.resolveLocations(resolver,screened,request,prior,model==null
                ? ConversationAgentPreflight.LiveCheck.LOCAL : preflight.extract(model,screened,request,prior));
    }
    private DynamicLocationResolver resolver(PlaceDirectory places,AtomicInteger geo,AtomicInteger air) {
        return new DynamicLocationResolver(places,(p,q)->{
            assertEquals("countrycode:za",q.get("filter"));
            assertEquals("Кейптаун",q.get("text"));
            if (geo.incrementAndGet()==1) throw new GeoapifyPlaces.Unavailable(true);
            return mapper.readTree("""
                    {"results":[{"country_code":"za","country":"ЮАР","city":"Кейптаун",
                    "result_type":"city","lon":18.42,"lat":-33.92,"timezone":{"name":"Africa/Johannesburg"},
                    "rank":{"confidence":1}}]}
                    """);
        },(p,q)->{
            air.incrementAndGet();
            return mapper.readTree("""
                    {"locations":[{"type":"city","short_name":"Кейптаун","full_name":"Кейптаун, ЮАР",
                    "airports":[{"type":"airport","airport_code":"CPT"}]}]}
                    """);
        });
    }
    private LiveTripExtractor choose() {
        return c -> new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,null,null,null,null,null,null,"Москва",null,null),
                List.of(),new AgentDecision.DestinationRecommendation("Кейптаун","горы и океан"),
                List.of(new AgentDecision.DialogueQuestion("budget","Какую сумму выделим на поездку?")),
                Map.of("destinationRecommendation",c.text().contains("выбери") ? "выбери город самостоятельно" : c.text()),
                "Отлично, давайте спланируем путешествие.");
    }

    @Test
    void exactSouthAfricaTimeoutPreservesRecommendationThenExplicitRetryCompletesWithoutSearch() throws Exception {
        var places=new PlaceDirectory(mapper);
        var local=new LocalReply(mapper,places,clock);
        var preflight=new ConversationAgentPreflight(null,null,local,places,mapper);
        var geo=new AtomicInteger();var air=new AtomicInteger();
        var resolver=resolver(places,geo,air);
        var start=input("хочу поехать один в ЮАР");
        var first=local.answer(start,mapper.createObjectNode(),check(preflight,resolver,start,mapper.createObjectNode(),null));
        assertEquals("ZA",places.countryCode(first.draft().path("destinationText").asString()).orElseThrow());
        assertEquals(1,first.draft().path("adults").asInt());
        var second=input("выбери город самостоятельно, я ничего не знаю о ЮАР. вылетаю из москвы");
        var failed=local.answer(second,first.draft(),check(preflight,resolver,second,first.draft(),choose()));
        assertEquals("CLARIFY",failed.action());
        assertTrue(failed.text().contains("Кейптаун"),failed.text());
        assertTrue(failed.text().contains("горы и океан"),failed.text());
        assertTrue(failed.text().contains("не ответил вовремя"),failed.text());
        assertTrue(failed.text().contains("Отлично, давайте спланируем путешествие"),failed.text());
        assertTrue(failed.text().contains("Какую сумму выделим"),failed.text());
        assertFalse(failed.text().contains("Укажите конкретный город"),failed.text());
        assertFalse(failed.missing().contains("destinationCityId"));
        assertEquals("RU:MOW",failed.draft().path("originCityId").asString());
        assertEquals(1,failed.draft().path("adults").asInt());
        assertEquals("GEO_TIMEOUT",failed.draft().path("pendingRecommendation").path("status").asString());
        assertEquals(1,failed.draft().path("pendingRecommendation").path("attempts").asInt());
        assertTrue(failed.draft().path("pendingRecommendation").path("retryable").asBoolean());
        assertFalse(failed.draft().has("destinationCityId"));
        assertNull(failed.proposedCriteria());
        assertEquals(1,geo.get()); assertEquals(0,air.get());

        var dates=input("вылет 2027-06-10, на неделю, бюджет 1200 USD, отель");
        LiveTripExtractor after = ctx -> {
            assertEquals("Кейптаун",ctx.recommendationContext().city());
            assertEquals(AgentInput.RecommendationStatus.UNVERIFIED,ctx.recommendationContext().status());
            return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,java.time.LocalDate.of(2027,6,10),null,null,new CriteriaPatch.Money(new java.math.BigDecimal("1200"),"USD"),List.of(CriteriaPatch.StayType.HOTEL),null,null,null,7), List.of(),null,List.of(),Map.of("outboundDate","2027-06-10","durationNights","на неделю","budget","1200 USD","stayTypes","отель"));
        };
        var updated=local.answer(dates,failed.draft(),check(preflight,resolver,dates,failed.draft(),after));
        assertTrue(updated.draft().has("pendingRecommendation"));
        assertFalse(updated.draft().has("destinationCityId"));
        assertNull(updated.proposedCriteria());
        assertEquals(1,geo.get());assertEquals(0,air.get());

        var retry=input("повтори проверку");
        var ready=local.answer(retry,updated.draft(),check(preflight,resolver,retry,updated.draft(),null));
        assertEquals("PROPOSE_SEARCH",ready.action(),ready.text());
        assertEquals("ZA:CPT",ready.proposedCriteria().path("destinationCityId").asString());
        assertEquals(1,ready.proposedCriteria().path("adults").asInt());
        assertFalse(ready.draft().has("pendingRecommendation"));
        assertEquals(2,geo.get());assertEquals(1,air.get());
    }

    @Test
    void firstTurnSemanticDelegationNegationCountrySwitchAndRetryCap() throws Exception {
        var places=new PlaceDirectory(mapper);
        var local=new LocalReply(mapper,places,clock);
        var preflight=new ConversationAgentPreflight(null,null,local,places,mapper);
        var geo=new AtomicInteger();
        var resolver=new DynamicLocationResolver(places,(p,q)->{geo.incrementAndGet();throw new GeoapifyPlaces.Unavailable(true);},
                (p,q)->{fail("No airport query after timeout");return null;});
        var request=input("С городом определись за меня в ЮАР");
        LiveTripExtractor semantic=ctx->new AgentDecision.ChangeCriteria(
                new CriteriaPatch(null,null,null,null,null,null,null,null,null,"ЮАР",null),List.of(),
                new AgentDecision.DestinationRecommendation("Кейптаун","горы и океан"),List.of(),
                Map.of("destinationRecommendation","С городом определись за меня"));
        var a=local.answer(request,mapper.createObjectNode(),check(preflight,resolver,request,mapper.createObjectNode(),semantic));
        assertTrue(a.draft().has("pendingRecommendation"),a.text());
        assertEquals(1,geo.get());
        var retry=input("да, подходит");
        var b=local.answer(retry,a.draft(),check(preflight,resolver,retry,a.draft(),null));
        assertEquals(2,b.draft().path("pendingRecommendation").path("attempts").asInt());
        assertFalse(b.draft().path("pendingRecommendation").path("retryable").asBoolean());
        var c=local.answer(retry,b.draft(),check(preflight,resolver,retry,b.draft(),null));
        assertEquals(2,geo.get());assertTrue(c.draft().has("pendingRecommendation"));
        var change=input("лучше в Намибию");
        var d=local.answer(change,c.draft(),check(preflight,resolver,change,c.draft(),null));
        assertFalse(d.draft().has("pendingRecommendation"),d.text());
        assertEquals("NA",places.countryCode(d.draft().path("destinationText").asString()).orElseThrow());
        assertEquals(2,geo.get());
        assertFalse(ConversationAgentPreflight.acceptedDelegation("не выбирай город за меня",Map.of("destinationRecommendation","выбирай город за меня")));
        assertTrue(ConversationAgentPreflight.acceptedDelegation("удиви меня, место не принципиально",Map.of("destinationRecommendation","место не принципиально")));
    }
}
