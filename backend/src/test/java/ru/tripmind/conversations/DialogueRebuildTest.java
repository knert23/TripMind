package ru.tripmind.conversations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.agent.*;
import ru.tripmind.integration.location.DynamicLocationResolver;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;

class DialogueRebuildTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final TravelScope scope = new TravelScope();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-22T18:00:00Z"), ZoneOffset.UTC);
    private final String second = "любой город на твой вкус, вылетаю из москвы, через неделю на 10 дней, сумма 200000 рублей";
    private MessageInput input(String text) {
        return MessageInput.parse(mapper.createObjectNode().put("text", text));
    }
    private DynamicLocationResolver resolver(PlaceDirectory places, AtomicInteger geo, AtomicInteger air) {
        return new DynamicLocationResolver(places, (path, query) -> {
            assertEquals("countrycode:mx", query.get("filter"));
            assertEquals("Мехико", query.get("text"));
            geo.incrementAndGet();
            return mapper.readTree("""
                    {"results":[{"country_code":"mx","country":"Мексика","city":"Мехико",
                      "result_type":"city","lon":-99.13,"lat":19.43,"timezone":{"name":"America/Mexico_City"},
                      "rank":{"confidence":1}}]}
                    """);
        }, (path, query) -> {
            air.incrementAndGet();
            return mapper.readTree("""
                    {"locations":[{"type":"city","short_name":"Мехико","full_name":"Мехико, Мексика",
                      "airports":[{"type":"airport","airport_code":"MEX"}]}]}
                    """);
        });
    }
    private ConversationAgentPreflight.LiveCheck check(ConversationAgentPreflight preflight, DynamicLocationResolver resolver,
                                                       MessageInput request, JsonNode previous, LiveTripExtractor model) {
        var screened = scope.screen(request.text(),false,!previous.isEmpty());
        return preflight.resolveLocations(resolver, screened, request, previous,
                model == null ? ConversationAgentPreflight.LiveCheck.LOCAL : preflight.extract(model,screened,request,previous));
    }

    @Test
    void durationAloneCannotJustifyModelInventedDepartureDate() throws Exception {
        var places = new PlaceDirectory(mapper);
        var local = new LocalReply(mapper, places, clock);
        var preflight = new ConversationAgentPreflight(null, null, local, places, mapper);
        var request = input("Из Москвы в Стамбул на неделю, хочу чиллить на пляже");
        LiveTripExtractor model = context -> new AgentDecision.ChangeCriteria(
                new CriteriaPatch(null, null, LocalDate.of(2026, 12, 23), LocalDate.of(2026, 12, 30), null, null,
                        null, null, null, null, 7), List.of(), null, List.of(),
                Map.of("outboundDate", "на неделю", "returnDate", "на неделю", "durationNights", "на неделю"));
        var answer = local.answer(request, mapper.createObjectNode(),
                check(preflight, resolver(places, new AtomicInteger(), new AtomicInteger()),
                        request, mapper.createObjectNode(), model));
        assertFalse(answer.draft().has("outboundDate"));
        assertEquals("CLARIFY", answer.action());
        assertTrue(answer.missing().contains("outboundDate"), answer.text());
        assertFalse(answer.missing().contains("returnDate"));
        assertFalse(answer.draft().has("returnDate"));
        assertEquals(7, answer.draft().path("durationNights").asInt());
    }

    @Test
    void mexicoConversationUsesDelegationClockAndBothStays() throws Exception {
        var places = new PlaceDirectory(mapper);
        var local = new LocalReply(mapper,places,clock);
        var preflight = new ConversationAgentPreflight(null,null,local,places,mapper);
        var geo = new AtomicInteger(); var air = new AtomicInteger();
        var resolver = resolver(places,geo,air);
        var firstInput = input("хочу в мексику один");
        var first = local.answer(firstInput,mapper.createObjectNode(),check(preflight,resolver,firstInput,mapper.createObjectNode(),null));
        assertEquals("MX", places.countryCode(first.draft().path("destinationText").asString()).orElseThrow());
        assertEquals(1,first.draft().path("adults").asInt());
        var secondInput = input(second);
        LiveTripExtractor model = c -> {
            assertEquals(1,c.confirmedCriteria().adults());
            assertEquals("MX", places.countryCode(c.confirmedCriteria().destinationText()).orElseThrow());
            assertTrue(c.recentMessages().getFirst().text().contains("Страна назначения указана"));
            String delegated = c.recentMessages().getLast().text();
            assertTrue(delegated.contains("Мексика") && delegated.contains("destinationRecommendation")
                    && delegated.contains("не запрос уточнения города"));
            assertFalse(delegated.contains("200000"), "server delegation hint contains no raw utterance");
            return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,LocalDate.of(2026,12,29),null,null,new CriteriaPatch.Money(new java.math.BigDecimal("200000"),"RUB"),null,null,"Москва",null,10),
                    List.of(),new AgentDecision.DestinationRecommendation("Мехико","исторический центр и музеи"),
                    List.of(new AgentDecision.DialogueQuestion("stayTypes","Какое жильё предпочтёте?"),
                            new AgentDecision.DialogueQuestion("adults","Сколько взрослых поедет?")),
                    Map.of("destinationRecommendation","любой город на твой вкус","originText","из москвы","outboundDate","через неделю","durationNights","на 10 дней","budget","сумма 200000 рублей"));
        };
        var chosen = local.answer(secondInput,first.draft(),check(preflight,resolver,secondInput,first.draft(),model));
        assertEquals("MX:MEX",chosen.draft().path("destinationCityId").asString(),chosen.text());
        assertEquals("RU:MOW",chosen.draft().path("originCityId").asString(),chosen.text());
        assertEquals("2026-12-29",chosen.draft().path("outboundDate").asString());
        assertEquals("2027-01-08",chosen.draft().path("returnDate").asString());
        assertEquals(10,chosen.draft().path("durationNights").asInt());
        assertEquals(200000,chosen.draft().path("budget").path("amount").asInt());
        assertEquals(1,chosen.draft().path("adults").asInt());
        assertEquals(List.of("stayTypes"),chosen.missing());
        assertTrue(chosen.text().contains("исторический центр и музеи"),chosen.text());
        assertTrue(chosen.text().contains("Какое жильё предпочтёте?"),chosen.text());
        assertFalse(chosen.text().contains("Сколько взрослых"));
        assertNull(chosen.proposedCriteria());
        var thirdInput = input("планирую вылет 29 декабря, искать любой вариант");
        var third = local.answer(thirdInput, chosen.draft(), check(preflight,resolver,thirdInput,chosen.draft(),null));
        assertEquals("PROPOSE_SEARCH",third.action(),third.text());
        assertEquals(2,third.proposedCriteria().path("stayTypes").size());
        assertEquals("MX:MEX",third.proposedCriteria().path("destinationCityId").asString());
        assertEquals(1,third.proposedCriteria().path("adults").asInt());
        assertEquals("2027-01-08",third.proposedCriteria().path("returnDate").asString());
        assertEquals(1,geo.get());assertEquals(1,air.get());

        var repeated = input("мехико");
        var fourth = local.answer(repeated,third.draft(),check(preflight,resolver,repeated,third.draft(),null));
        assertEquals("PROPOSE_SEARCH",fourth.action());
        assertEquals(2,fourth.proposedCriteria().path("stayTypes").size());
        assertEquals(1,geo.get());assertEquals(1,air.get());
    }

    @Test
    void verifiedCountryAndCurrentDelegationGetExplicitServerHintEvenWhenModelReturnsNoRecommendation() throws Exception {
        var places = new PlaceDirectory(mapper);
        var local = new LocalReply(mapper,places,clock);
        var preflight = new ConversationAgentPreflight(null,null,local,places,mapper);
        var geo = new AtomicInteger(); var air = new AtomicInteger();
        var resolver = resolver(places,geo,air);
        var firstInput = input("хочу в мексику один");
        var first = local.answer(firstInput,mapper.createObjectNode(),check(preflight,resolver,firstInput,mapper.createObjectNode(),null));
        var delegate = input(second);
        LiveTripExtractor missing = context -> {
            assertTrue(context.recentMessages().getLast().text().contains("Мексика"));
            assertTrue(context.recentMessages().getLast().text().contains("destinationRecommendation"));
            assertEquals(1,context.confirmedCriteria().adults());
            return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,LocalDate.of(2026,12,29),null,null,new CriteriaPatch.Money(new java.math.BigDecimal("200000"),"RUB"),null,null,"Москва",null,10),List.of(),null,List.of(),Map.of("outboundDate","через неделю","durationNights","на 10 дней","budget","сумма 200000 рублей"));
        };
        var answer = local.answer(delegate,first.draft(),check(preflight,resolver,delegate,first.draft(),missing));
        assertEquals("MX",places.countryCode(answer.draft().path("destinationText").asString()).orElseThrow());
        assertFalse(answer.draft().has("destinationCityId"));
        assertEquals(1,answer.draft().path("adults").asInt());
        assertEquals("2026-12-29",answer.draft().path("outboundDate").asString());
        assertEquals("2027-01-08",answer.draft().path("returnDate").asString());
        assertNull(answer.proposedCriteria());
        assertEquals(0,geo.get()); assertEquals(0,air.get());
        assertTrue(preflight.recommendationContext(List.of(),"через неделю",first.draft()).isEmpty());
        assertTrue(preflight.recommendationContext(List.of(),second,mapper.createObjectNode()).isEmpty());
        var knownCity = first.draft().deepCopy();
        knownCity.put("destinationCityId","MX:MEX");
        assertTrue(preflight.recommendationContext(List.of(),second,knownCity).isEmpty());
    }

    @Test
    void singaporeHistoricalEchoesAreNoOpsAndDoNotEraseDurationOrClearRealCorrection() throws Exception {
        var places = new PlaceDirectory(mapper);
        places.registerVerified("SG",List.of("Сингапур","Singapore"),"SG:SIN","Сингапур",List.of("Singapore"),
                List.of("SIN"),"Asia/Singapore",List.of(103.82,1.35));
        var local = new LocalReply(mapper,places,clock);
        var preflight = new ConversationAgentPreflight(null,null,local,places,mapper);
        var resolver = new DynamicLocationResolver(places,(p,q)->{fail("known city no geo lookup");return null;},
                (p,q)->{fail("known city no airport lookup");return null;});
        var prior = mapper.createObjectNode().put("originCityId","RU:MOW").put("destinationCityId","SG:SIN")
                .put("adults",1).put("durationNights",14);
        prior.putObject("budget").put("amount",150000).put("currency","RUB");
        prior.putArray("stayTypes").add("HOTEL");
        var typed = new CriteriaPatch(null,null,LocalDate.of(2027,1,5),null,1,null,null,null,"Москва","Singapore",14);
        LiveTripExtractor echo = c -> new AgentDecision.ChangeCriteria(typed,List.of(),null,
                List.of(new AgentDecision.DialogueQuestion("adults","Сколько взрослых поедет?")),
                Map.of("originText","из Москвы","destinationText","Сингапур","durationNights","2 недели","adults","буду 1","outboundDate","5 января"),
                "Укажите количество взрослых и город вылета.",AgentDecision.DestinationIntent.KEEP,AgentDecision.DialogueMode.PLANNING,
                java.util.Set.of("originText","destinationText","durationNights","adults"));
        var request=input("хочу полететь 5 января");
        var first=local.answer(request,prior,check(preflight,resolver,request,prior,echo));
        assertEquals("PROPOSE_SEARCH",first.action(),first.text());
        assertEquals("2027-01-19",first.draft().path("returnDate").asString());
        assertEquals(14,first.draft().path("durationNights").asInt());
        assertEquals(1,first.draft().path("adults").asInt());
        assertFalse(first.text().contains("количество взрослых"));
        assertFalse(first.draft().has("unresolvedFields"));
        var repeat=local.answer(request,first.draft(),check(preflight,resolver,request,first.draft(),echo));
        assertEquals(first.draft(),repeat.draft(),"repeated date is a true no-op");
        var unresolved=first.draft().deepCopy();
        unresolved.putArray("unresolvedFields").add("budget");
        var oldBudget = new CriteriaPatch(null,null,null,null,null,new CriteriaPatch.Money(new java.math.BigDecimal("150000"),"RUB"),null,null,null,null,null);
        LiveTripExtractor historicalBudget = c -> new AgentDecision.ChangeCriteria(oldBudget,List.of(),null,List.of(),
                Map.of("budget","150000 рублей"),null,AgentDecision.DestinationIntent.KEEP,AgentDecision.DialogueMode.PLANNING);
        var historical=local.answer(request,unresolved,check(preflight,resolver,request,unresolved,historicalBudget));
        assertEquals("CLARIFY",historical.action());
        assertEquals(List.of("budget"),historical.conflicts());
        var explicit=input("бюджет 150000 рублей");
        var kept=local.answer(explicit,historical.draft(),check(preflight,resolver,explicit,historical.draft(),historicalBudget));
        assertFalse(kept.draft().has("unresolvedFields"));
        assertEquals("PROPOSE_SEARCH",kept.action());
    }

    @Test
    void typedAdultEvidenceIsAcceptedWithoutReparsingAndAbsentEvidenceDoesNotInventCount() throws Exception {
        var local = new LocalReply(mapper,new PlaceDirectory(mapper),clock);
        var model = new CriteriaPatch(null,null,null,null,1,null,null,null,null,"Швеция",14);
        var req = input("Хочу в Швецию на 2 недели один");
        var accepted = local.answer(req,mapper.createObjectNode(),new ConversationAgentPreflight.LiveCheck(model,
                Map.of("adults"," ОДИН ","destinationText","Швецию","durationNights","на 2 недели")));
        assertEquals(1,accepted.draft().path("adults").asInt());
        assertEquals(14,accepted.draft().path("durationNights").asInt());
        assertFalse(accepted.missing().contains("adults"));
        var ungrounded = local.answer(req,mapper.createObjectNode(),new ConversationAgentPreflight.LiveCheck(model,
                Map.of("adults","двое","durationNights","на 2 недели")));
        assertFalse(ungrounded.draft().has("adults"));
        assertEquals(14,ungrounded.draft().path("durationNights").asInt());
        assertTrue(ungrounded.missing().contains("adults"));
    }

    @Test
    void modelDateRangeMayShareEvidenceAndCorrectionKeepsOtherEndpoint() throws Exception {
        var places = new PlaceDirectory(mapper);
        var local = new LocalReply(mapper,places,clock);
        var prior = mapper.createObjectNode().put("originCityId","RU:MOW").put("adults",1);
        var range = new CriteriaPatch(null,null,LocalDate.of(2027,6,10),LocalDate.of(2027,6,17),null,null,null,null,null,null,null);
        var answer = local.answer(input("с 10 по 17 июня"),prior,new ConversationAgentPreflight.LiveCheck(range,
                Map.of("outboundDate","с 10 по 17 июня","returnDate","с 10 по 17 июня")));
        assertEquals("2027-06-10",answer.draft().path("outboundDate").asString());
        assertEquals("2027-06-17",answer.draft().path("returnDate").asString());
        var bad = new CriteriaPatch(null,null,null,LocalDate.of(2026,6,1),2,null,null,null,null,null,null);
        var correction = local.answer(input("назад 1 июня 2026, нас двое"),answer.draft(),
                new ConversationAgentPreflight.LiveCheck(bad, Map.of("returnDate","1 июня 2026","adults","нас двое")));
        assertTrue(correction.conflicts().contains("returnDate"));
        assertEquals(2,correction.draft().path("adults").asInt());
        assertEquals("2027-06-10",correction.draft().path("outboundDate").asString());
        assertNull(correction.proposedCriteria());
    }

    @Test
    void inconsistentDateGroupPreservesKnownTripAndSavesIndependentBudget() throws Exception {
        var local = new LocalReply(mapper,new PlaceDirectory(mapper),clock);
        var prior = mapper.createObjectNode().put("originCityId","RU:MOW").put("destinationCityId","TR:IST")
                .put("outboundDate","2027-06-10").put("returnDate","2027-06-24").put("durationNights",14).put("adults",1);
        prior.putObject("budget").put("amount",1200).put("currency","USD");
        prior.putArray("stayTypes").add("HOTEL");
        var req = input("с 20 по 10 июня, бюджет 1500 USD");
        var typed = new CriteriaPatch(null,null,LocalDate.of(2027,6,20),LocalDate.of(2027,6,10),3,
                new CriteriaPatch.Money(new java.math.BigDecimal("1500"),"USD"),null,null,null,null,null);
        var result = local.answer(req,prior,new ConversationAgentPreflight.LiveCheck(typed,
                Map.of("outboundDate","с 20 по 10 июня","returnDate","с 20 по 10 июня","budget","1500 USD")));
        assertEquals("2027-06-10",result.draft().path("outboundDate").asString());
        assertEquals("2027-06-24",result.draft().path("returnDate").asString());
        assertEquals(14,result.draft().path("durationNights").asInt());
        assertEquals(1500,result.draft().path("budget").path("amount").asInt());
        assertEquals(1,result.draft().path("adults").asInt(),"ungrounded adult echo cannot overwrite known count");
        assertTrue(result.conflicts().contains("returnDate"));
        assertNull(result.proposedCriteria());
    }

    @Test
    void noDelegationOrWrongCountryAndModelFailureNeverInventCityOrResetKnownValues() throws Exception {
        var places = new PlaceDirectory(mapper);
        var local = new LocalReply(mapper,places,clock);
        var preflight = new ConversationAgentPreflight(null,null,local,places,mapper);
        var geo = new AtomicInteger(); var air = new AtomicInteger();
        var resolver = new DynamicLocationResolver(places,(p,q) -> {
            geo.incrementAndGet();
            assertEquals("countrycode:mx",q.get("filter"));
            return mapper.readTree("""
                    {"results":[{"country_code":"fr","country":"Франция","city":"Париж",
                      "result_type":"city","lon":2.35,"lat":48.85,"timezone":{"name":"Europe/Paris"},
                      "rank":{"confidence":1}}]}
                    """);
        },(p,q) -> {air.incrementAndGet();fail("wrong country cannot query airports");return null;});
        var firstInput = input("хочу в мексику один");
        var first = local.answer(firstInput,mapper.createObjectNode(),check(preflight,resolver,firstInput,mapper.createObjectNode(),null));
        LiveTripExtractor malicious = c -> new AgentDecision.ChangeCriteria(
                new CriteriaPatch(null,null,LocalDate.of(2027,6,1),LocalDate.of(2027,6,9),9,null,List.of(CriteriaPatch.StayType.HOTEL),null,null,null,null),
                List.of(),new AgentDecision.DestinationRecommendation("Париж","гарантируем дешёвые цены"),
                List.of(new AgentDecision.DialogueQuestion("stayTypes","Укажите бюджет и сколько взрослых?")),
                Map.of("outboundDate","в июне","returnDate","на неделю","adults","девять взрослых","budget","не существует"));
        var ordinary = input("через неделю на 10 дней");
        var a = local.answer(ordinary,first.draft(),check(preflight,resolver,ordinary,first.draft(),malicious));
        assertEquals(0,geo.get());
        assertEquals(1,a.draft().path("adults").asInt());
        assertFalse(a.draft().has("outboundDate"));
        assertFalse(a.draft().has("returnDate"));
        assertFalse(a.draft().has("stayTypes"));
        assertFalse(a.draft().has("destinationCityId"));
        var bad = local.answer(input(second),first.draft(),check(preflight,resolver,input(second),first.draft(),malicious));
        assertEquals(1,geo.get());assertEquals(0,air.get());
        assertFalse(bad.draft().has("destinationCityId"));
        assertEquals("MX",places.countryCode(bad.draft().path("destinationText").asString()).orElseThrow());
        assertNull(bad.proposedCriteria());
        assertFalse(bad.text().contains("гарантируем"));
        LiveTripExtractor failed = c -> { throw new AgentFailure(AgentFailure.Kind.TIMEOUT); };
        var recovered = local.answer(input(second),first.draft(),check(preflight,resolver,input(second),first.draft(),failed));
        assertEquals(1,recovered.draft().path("adults").asInt());
        assertEquals("MANUAL_MODE",recovered.action());
        assertEquals(first.draft(),recovered.draft());
        assertNull(recovered.proposedCriteria());
        assertEquals(1,geo.get());assertEquals(0,air.get());
    }
}
