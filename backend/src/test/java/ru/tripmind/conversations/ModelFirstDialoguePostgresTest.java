package ru.tripmind.conversations;

import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import ru.tripmind.agent.*;
import ru.tripmind.integration.location.DynamicLocationResolver;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** Full HTTP/DB regression with deterministic model, clocks, providers. Never calls live APIs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_MODEL_FIRST_DB_TEST", matches = "1")
class ModelFirstDialoguePostgresTest {
    static final LocalDate TODAY = LocalDate.of(2026,12,22);
    static final LocalDate OUT = TODAY.plusDays(7);
    static final LocalDate BACK = OUT.plusDays(14);
    static final String FIRST = "Хочу в Швецию на 2 недели один";
    static final String SECOND = "Город в швеции выбери сам. Вылетаю из Москвы. хочу вылететь 29 декабря";
    static final String THIRD = "на жильё согласен и на то, и на другое, потолок полтораста тысяч рублей";
    static final String CORRECTION = "обратно не 12-го, а 14 января; вылет прежний";
    static final String RANGE = "Изменим обе даты: с 3 по 17 февраля 2027";
    static final LocalDate RANGE_OUT = LocalDate.of(2027,2,3);
    static final LocalDate RANGE_BACK = LocalDate.of(2027,2,17);
    static final String COMPARE = "сравни Стокгольм и Гётеборг";
    static final String PARTIAL_CORRECTION = "обратно 19 февраля, бюджет пока неправильный";
    static final String UNRELATED = "люблю музеи";
    static final String FIX_BUDGET = "общий бюджет 160000 рублей";
    static final String WRONG_COUNTRY = "Выбери город сам, всё остальное оставь";
    static final String WHY = "А почему именно Стокгольм?";
    static final String ADVICE = "Стоит ли вместо Стокгольма съездить в Гётеборг? Просто расскажи, пока не меняй город.";
    static final String FAILURE = "подскажите, какие районы будут интересны для прогулок";

    static final class Counters {
        final AtomicInteger model = new AtomicInteger();
        final AtomicInteger geo = new AtomicInteger();
        final AtomicInteger airports = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean partialSecond = new java.util.concurrent.atomic.AtomicBoolean();
    }

    @TestConfiguration
    static class Offline {
        @Bean Counters counters() { return new Counters(); }
        @Bean @Primary LocalReply fixedReply(JsonMapper mapper, PlaceDirectory places) {
            return new LocalReply(mapper,places,Clock.fixed(Instant.parse("2026-12-22T18:00:00Z"), ZoneOffset.UTC));
        }
        @Bean LiveTripExtractor fakeModel(Counters calls) {
            return new LiveTripExtractor() {
                @Override public boolean conversational() { return true; }
                @Override public AgentDecision decide(AgentInput in) {
                    calls.model.incrementAndGet();
                    assertEquals(TODAY,in.referenceDate(),"Model needs the same server clock as the validator");
                    if (in.text().equals(FIRST)) {
                        return change(new CriteriaPatch(null,null,null,null,1,null,null,null,null,"Швеция",14),
                                null,Map.of("destinationText","Швецию","adults","один","durationNights","2 недели",
                                        "destinationIntent","в Швецию"),AgentDecision.DestinationIntent.SELECT);
                    }
                    if (in.text().equals(SECOND)) {
                        assertNotNull(in.confirmedCriteria());
                        assertTrue(in.recentMessages().stream().anyMatch(m -> m.role()==AgentInput.Role.USER && m.text().equals(FIRST)),
                                "Actual first user text must be in model context");
                        assertTrue(in.recentMessages().stream().anyMatch(m -> m.role()==AgentInput.Role.ASSISTANT
                                && m.text().contains("Давайте спланируем поездку.")), "Actual assistant reply must be available");
                        assertEquals(1,in.confirmedCriteria().adults());
                        assertEquals(14,in.confirmedCriteria().durationNights());
                        assertNotNull(in.confirmedCriteria().destinationText());
                        if (calls.partialSecond.getAndSet(false)) {
                            // Sanitized partial model result: independent slots are valid, while malformed
                            // recommendation and ungrounded adult echo were discarded by the wire decoder.
                            return new AgentDecision.ChangeCriteria(
                                    new CriteriaPatch(null,null,OUT,null,3,null,null,null,"Москва",null,null),
                                    List.of(),null,List.of(),Map.of("originText","из Москвы","outboundDate","29 декабря",
                                            "destinationIntent","Город в швеции выбери сам"),
                                    "Давайте спланируем поездку.",AgentDecision.DestinationIntent.DELEGATE,
                                    AgentDecision.DialogueMode.PLANNING,java.util.Set.of("destinationRecommendation"));
                        }
                        return change(new CriteriaPatch(null,null,OUT,null,null,null,null,null,"Москва",null,null),
                                new AgentDecision.DestinationRecommendation("Стокгольм","архитектура и прогулки по островам"),
                                Map.of("destinationIntent","Город в швеции выбери сам","destinationRecommendation","Город в швеции выбери сам",
                                        "originText","из Москвы","outboundDate","29 декабря"),AgentDecision.DestinationIntent.DELEGATE);
                    }
                    if (in.text().equals(THIRD)) {
                        assertEquals(BACK,in.confirmedCriteria().returnDate());
                        assertTrue(in.recentMessages().stream().anyMatch(m -> m.role()==AgentInput.Role.USER && m.text().equals(SECOND)));
                        assertTrue(in.recentMessages().stream().anyMatch(m -> m.role()==AgentInput.Role.ASSISTANT
                                && m.text().contains("архитектура и прогулки по островам")), "The actual recommendation text reaches the next turn");
                        return change(new CriteriaPatch(null,null,null,null,null,
                                new CriteriaPatch.Money(new BigDecimal("150000"),"RUB"),
                                List.of(CriteriaPatch.StayType.HOTEL,CriteriaPatch.StayType.APARTMENT),null,null,null,null),
                                null,Map.of("stayTypes","и на то, и на другое","budget","полтораста тысяч рублей"),
                                AgentDecision.DestinationIntent.KEEP);
                    }
                    if (in.text().equals(CORRECTION)) {
                        assertEquals(OUT,in.confirmedCriteria().outboundDate());
                        return change(new CriteriaPatch(null,null, null, BACK.plusDays(2),null,null,null,null,null,null,null),
                                null,Map.of("returnDate","14 января"),AgentDecision.DestinationIntent.KEEP);
                    }
                    if (in.text().equals(RANGE)) {
                        return change(new CriteriaPatch(null,null,RANGE_OUT,RANGE_BACK,null,null,null,null,null,null,null),
                                null,Map.of("outboundDate","с 3 по 17 февраля 2027","returnDate","с 3 по 17 февраля 2027"),
                                AgentDecision.DestinationIntent.KEEP);
                    }
                    if (in.text().equals(PARTIAL_CORRECTION)) {
                        return new AgentDecision.ChangeCriteria(
                                new CriteriaPatch(null,null,null,RANGE_BACK.plusDays(2),null,null,null,null,null,null,null),
                                List.of(),null,List.of(),Map.of("returnDate","19 февраля"),
                                "Давайте уточним бюджет.",AgentDecision.DestinationIntent.KEEP,
                                AgentDecision.DialogueMode.PLANNING,java.util.Set.of("budget"));
                    }
                    if (in.text().equals(UNRELATED)) {
                        return change(new CriteriaPatch(null,null,null,null,null,null,null,List.of("музеи"),null,null,null),
                                null,Map.of("interests","музеи"),AgentDecision.DestinationIntent.KEEP);
                    }
                    if (in.text().equals(FIX_BUDGET)) {
                        return change(new CriteriaPatch(null,null,null,null,null,
                                        new CriteriaPatch.Money(new BigDecimal("160000"),"RUB"),null,null,null,null,null),
                                null,Map.of("budget","160000 рублей"),AgentDecision.DestinationIntent.KEEP);
                    }
                    if (in.text().equals(WRONG_COUNTRY)) {
                        return new AgentDecision.ChangeCriteria(
                                new CriteriaPatch(null,null,null,null,3,null,null,null,null,null,null),
                                List.of(),new AgentDecision.DestinationRecommendation("Париж","архитектура"),
                                List.of(),Map.of("destinationRecommendation","Выбери город сам",
                                        "destinationIntent","Выбери город сам"),
                                "Давайте спланируем поездку.",AgentDecision.DestinationIntent.DELEGATE,
                                AgentDecision.DialogueMode.PLANNING);
                    }
                    if (in.text().equals(COMPARE)) {
                        return new AgentDecision.ChangeCriteria(
                                new CriteriaPatch(null,null,null,null,null,null,null,null,null,null,null),
                                List.of(),null,List.of(),Map.of(),
                                "Стокгольм интереснее для музеев, Гётеборг для морских прогулок.",
                                AgentDecision.DestinationIntent.KEEP,AgentDecision.DialogueMode.ADVICE);
                    }
                    if (in.text().equals(WHY)) {
                        return new AgentDecision.ChangeCriteria(
                                new CriteriaPatch(null,null,null,null,null,null,null,null,null,null,null),
                                List.of(),null,List.of(),Map.of(),
                                "Стокгольм хорош сочетанием архитектуры и прогулок по островам.",
                                AgentDecision.DestinationIntent.KEEP,AgentDecision.DialogueMode.ADVICE);
                    }
                    if (in.text().equals(ADVICE)) {
                        // Even a malformed model patch attached to an advice turn must not change route.
                        return new AgentDecision.ChangeCriteria(
                                new CriteriaPatch(null,null,null,null,null,null,null,null,null,"Гётеборг",null),
                                List.of(),null,List.of(),Map.of("destinationText","Гётеборг"),
                                "Гётеборг подойдёт любителям моря и спокойных прогулок.",
                                AgentDecision.DestinationIntent.CHANGE,AgentDecision.DialogueMode.ADVICE);
                    }
                    if (in.text().equals(FAILURE)) throw new AgentFailure(AgentFailure.Kind.INVALID_FORMAT);
                    throw new AssertionError("Unexpected model turn: "+in.text());
                }
            };
        }
        private AgentDecision.ChangeCriteria change(CriteriaPatch patch, AgentDecision.DestinationRecommendation reco,
                                                      Map<String,String> evidence, AgentDecision.DestinationIntent intent) {
            return new AgentDecision.ChangeCriteria(patch,List.of(),reco,
                    List.of(new AgentDecision.DialogueQuestion("budget","Какую сумму выделим на поездку?"),
                            new AgentDecision.DialogueQuestion("stayTypes","Какое жильё предпочтительнее?"),
                            new AgentDecision.DialogueQuestion("adults","Сколько взрослых поедет?")),
                    evidence,"Давайте спланируем поездку.",intent);
        }
        @Bean DynamicLocationResolver locationResolver(PlaceDirectory places, JsonMapper mapper, Counters calls) {
            return new DynamicLocationResolver(places,(path,query) -> {
                calls.geo.incrementAndGet();
                assertEquals("countrycode:se",query.get("filter"));
                if ("Париж".equals(query.get("text"))) {
                    return mapper.readTree("""
                            {"results":[{"country_code":"fr","country":"Франция","city":"Париж",
                            "result_type":"city","lon":2.35,"lat":48.86,
                            "timezone":{"name":"Europe/Paris"},"rank":{"confidence":1}}]}
                            """);
                }
                assertEquals("Стокгольм",query.get("text"));
                return mapper.readTree("""
                        {"results":[{"country_code":"se","country":"Швеция","city":"Стокгольм","result_type":"city",
                        "lon":18.07,"lat":59.33,"timezone":{"name":"Europe/Stockholm"},"rank":{"confidence":1}}]}
                        """);
            }, (path,query) -> {
                calls.airports.incrementAndGet();
                assertTrue(query.get("q").contains("Стокгольм"));
                return mapper.readTree("""
                        {"locations":[{"type":"city","short_name":"Стокгольм","full_name":"Стокгольм, Швеция",
                        "airports":[{"type":"airport","airport_code":"ARN"}]}]}
                        """);
            });
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired Counters calls;
    @Autowired JsonMapper json;

    @Test
    void swedenRecommendationIsModelLedAndPersistedWithDatesAndSemanticAnswers() throws Exception {
        try (var client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(2)).build()) {
            var csrf = client.send(request("GET","/me",null,null,null),HttpResponse.BodyHandlers.ofString())
                    .headers().firstValue("X-CSRF-Token").orElseThrow();
            var created = client.send(request("POST","/conversations",null,csrf,null),HttpResponse.BodyHandlers.ofString());
            assertEquals(201,created.statusCode(),created::body);
            var path = "/conversations/"+json.readTree(created.body()).path("id").asString();
            var first = post(client,path,FIRST,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",first.path("action").asString(),first::toString);
            assertEquals(1,first.path("criteriaDraft").path("adults").asInt());
            assertEquals(14,first.path("criteriaDraft").path("durationNights").asInt());
            assertFalse(first.path("criteriaDraft").has("destinationCityId"));
            assertEquals(0,calls.geo.get());

            String secondKey = UUID.randomUUID().toString();
            var second = post(client,path,SECOND,csrf,secondKey);
            assertEquals("CLARIFY",second.path("action").asString(),second::toString);
            var draft = second.path("criteriaDraft");
            assertEquals("SE:ARN",draft.path("destinationCityId").asString(),second::toString);
            assertEquals("RU:MOW",draft.path("originCityId").asString(),second::toString);
            assertEquals(OUT.toString(),draft.path("outboundDate").asString());
            assertEquals(BACK.toString(),draft.path("returnDate").asString());
            assertEquals(1,draft.path("adults").asInt());
            var text = second.path("assistantMessage").path("text").asString();
            assertTrue(text.contains("Стокгольм") && text.contains("архитектура и прогулки"),text);
            assertFalse(text.contains("Сколько взрослых"),text);
            assertFalse(text.contains("Укажите конкретный город"),text);
            assertEquals(1,calls.geo.get());
            assertEquals(1,calls.airports.get());
            var replay = post(client,path,SECOND,csrf,secondKey);
            assertEquals(second.path("criteriaDraft"),replay.path("criteriaDraft"));
            assertEquals(2,calls.model.get());
            assertEquals(1,calls.geo.get());
            var restored = get(client,path);
            assertEquals(draft,restored.path("criteriaDraft"));
            assertTrue(restored.path("searches").isEmpty());

            var ready = post(client,path,THIRD,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",ready.path("action").asString(),ready::toString);
            assertEquals(150000,ready.path("proposal").path("criteria").path("budget").path("amount").asInt());
            assertEquals(2,ready.path("proposal").path("criteria").path("stayTypes").size());
            assertEquals(1,ready.path("proposal").path("criteria").path("adults").asInt());
            assertTrue(get(client,path).path("searches").isEmpty(),"A model proposal must never start travel search");

            var corrected = post(client,path,CORRECTION,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",corrected.path("action").asString(),corrected::toString);
            assertEquals(OUT.toString(),corrected.path("criteriaDraft").path("outboundDate").asString(),
                    "Changing the return date must not shift the departure to preserve a stale duration");
            assertEquals(BACK.plusDays(2).toString(),corrected.path("criteriaDraft").path("returnDate").asString());
            assertEquals(1,calls.geo.get());
            assertEquals(1,calls.airports.get());

            var ranged = post(client,path,RANGE,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",ranged.path("action").asString(),ranged::toString);
            assertEquals(RANGE_OUT.toString(),ranged.path("criteriaDraft").path("outboundDate").asString());
            assertEquals(RANGE_BACK.toString(),ranged.path("criteriaDraft").path("returnDate").asString());

            var compared = post(client,path,COMPARE,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",compared.path("action").asString(),compared::toString);
            assertEquals("Стокгольм интереснее для музеев, Гётеборг для морских прогулок.",
                    compared.path("assistantMessage").path("text").asString());
            assertEquals(ranged.path("criteriaDraft"),get(client,path).path("criteriaDraft"));
            assertFalse(compared.has("proposal") && !compared.path("proposal").isNull());

            var why = post(client,path,WHY,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",why.path("action").asString(),why::toString);
            assertEquals("Стокгольм хорош сочетанием архитектуры и прогулок по островам.",
                    why.path("assistantMessage").path("text").asString());
            assertEquals(ranged.path("criteriaDraft"),get(client,path).path("criteriaDraft"));
            assertFalse(why.has("proposal") && !why.path("proposal").isNull());

            var advice = post(client,path,ADVICE,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",advice.path("action").asString(),advice::toString);
            assertTrue(advice.path("assistantMessage").path("text").asString().contains("любителям моря"));
            assertEquals(ranged.path("criteriaDraft"),get(client,path).path("criteriaDraft"));
            assertFalse(advice.has("proposal") && !advice.path("proposal").isNull());
            assertEquals(1,calls.geo.get(),"Advice does not perform geographic operations");

            var partial = post(client,path,PARTIAL_CORRECTION,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",partial.path("action").asString(),partial::toString);
            assertEquals(RANGE_OUT.toString(),partial.path("criteriaDraft").path("outboundDate").asString());
            assertEquals(RANGE_BACK.plusDays(2).toString(),partial.path("criteriaDraft").path("returnDate").asString());
            assertEquals(150000,partial.path("criteriaDraft").path("budget").path("amount").asInt());
            assertFalse(partial.has("proposal") && !partial.path("proposal").isNull(),
                    "Rejected budget update must not yield a stale search proposal");
            assertEquals(partial.path("criteriaDraft"),get(client,path).path("criteriaDraft"));
            assertTrue(partial.path("criteriaDraft").path(LocalReply.UNRESOLVED_FIELD).toString().contains("budget"));

            var staleSearch = json.createObjectNode().put("mode","SEARCH")
                    .put("conversationId",path.substring("/conversations/".length()))
                    .put("proposalMessageId",ranged.path("assistantMessage").path("id").asString());
            staleSearch.set("criteria",ranged.path("proposal").path("criteria"));
            var staleResponse = client.send(request("POST","/searches",json.writeValueAsString(staleSearch),csrf,
                    UUID.randomUUID().toString()),HttpResponse.BodyHandlers.ofString());
            assertEquals(400,staleResponse.statusCode(),staleResponse::body);
            assertTrue(staleResponse.body().contains("UNRESOLVED_CRITERIA"),staleResponse::body);
            assertTrue(get(client,path).path("searches").isEmpty(),"Old proposal cannot bypass unresolved correction guard");

            var unrelated = post(client,path,UNRELATED,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",unrelated.path("action").asString(),unrelated::toString);
            assertTrue(unrelated.path("criteriaDraft").path("interests").toString().contains("музеи"));
            assertEquals(150000,unrelated.path("criteriaDraft").path("budget").path("amount").asInt());
            assertFalse(unrelated.has("proposal") && !unrelated.path("proposal").isNull(),
                    "Unrelated successful update cannot silently authorize stale budget");
            assertEquals(unrelated.path("criteriaDraft"),get(client,path).path("criteriaDraft"));
            assertTrue(unrelated.path("criteriaDraft").path(LocalReply.UNRESOLVED_FIELD).toString().contains("budget"));

            var failed = post(client,path,FAILURE,csrf,UUID.randomUUID().toString());
            assertEquals(unrelated.path("criteriaDraft"),get(client,path).path("criteriaDraft"),
                    "Malformed model output must preserve existing conditions");
            assertFalse(failed.has("proposal") && !failed.path("proposal").isNull(),
                    "Failed model must not re-propose search as if interpretation succeeded");
            assertTrue(get(client,path).path("searches").isEmpty());
            var fixedBudget = post(client,path,FIX_BUDGET,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",fixedBudget.path("action").asString(),fixedBudget::toString);
            assertEquals(160000,fixedBudget.path("proposal").path("criteria").path("budget").path("amount").asInt());
            assertFalse(fixedBudget.path("criteriaDraft").has(LocalReply.UNRESOLVED_FIELD));
            assertFalse(get(client,path).path("criteriaDraft").has(LocalReply.UNRESOLVED_FIELD));
            assertEquals(RANGE_BACK.plusDays(2).toString(),fixedBudget.path("proposal").path("criteria").path("returnDate").asString());
            assertTrue(get(client,path).path("searches").isEmpty(),"Corrected proposal still requires user confirmation");
            assertEquals(12,calls.model.get());
            assertEquals(1,calls.geo.get());
            assertEquals(1,calls.airports.get());

            var createdPartial = client.send(request("POST","/conversations",null,csrf,null),HttpResponse.BodyHandlers.ofString());
            assertEquals(201,createdPartial.statusCode(),createdPartial::body);
            var partialPath = "/conversations/"+json.readTree(createdPartial.body()).path("id").asString();
            post(client,partialPath,FIRST,csrf,UUID.randomUUID().toString());
            calls.partialSecond.set(true);
            var mixed = post(client,partialPath,SECOND,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",mixed.path("action").asString(),mixed::toString);
            var mixedDraft = mixed.path("criteriaDraft");
            assertEquals("RU:MOW",mixedDraft.path("originCityId").asString(),mixed::toString);
            assertEquals(OUT.toString(),mixedDraft.path("outboundDate").asString());
            assertEquals(BACK.toString(),mixedDraft.path("returnDate").asString());
            assertEquals(14,mixedDraft.path("durationNights").asInt());
            assertEquals(1,mixedDraft.path("adults").asInt(), "Prior adult value must not change without evidence");
            assertFalse(mixed.path("assistantMessage").path("text").asString().contains("Сколько взрослых"),
                    "Ungrounded echo does not make a known party size unclear");
            assertFalse(mixedDraft.has("destinationCityId"));
            assertFalse(mixedDraft.has("pendingRecommendation"));
            assertFalse(mixed.has("proposal") && !mixed.path("proposal").isNull());
            assertEquals(1,calls.geo.get(),"Malformed city recommendation must not go to providers");
            assertEquals(1,calls.airports.get());
            assertEquals(mixedDraft,get(client,partialPath).path("criteriaDraft"));

            var wrong = post(client,partialPath,WRONG_COUNTRY,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",wrong.path("action").asString(),wrong::toString);
            var wrongDraft = wrong.path("criteriaDraft");
            assertEquals(mixedDraft,wrongDraft,"Wrong-country recommendation must not disturb accepted criteria");
            assertFalse(wrong.has("proposal") && !wrong.path("proposal").isNull());
            assertEquals(2,calls.geo.get(),"Country mismatch stops after geocoder");
            assertEquals(1,calls.airports.get(),"Wrong-country suggestion cannot query airports");
            assertTrue(get(client,partialPath).path("searches").isEmpty());
            assertEquals(15,calls.model.get());
        }
    }

    private JsonNode get(HttpClient client,String path) throws Exception {
        var response = client.send(request("GET",path,null,null,null),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),response::body);
        return json.readTree(response.body());
    }
    private JsonNode post(HttpClient client,String path,String message,String csrf,String key) throws Exception {
        String body = json.writeValueAsString(json.createObjectNode().put("text",message));
        var response = client.send(request("POST",path+"/messages",body,csrf,key),HttpResponse.BodyHandlers.ofString());
        assertEquals(201,response.statusCode(),response::body);
        return json.readTree(response.body());
    }
    private HttpRequest request(String method,String path,String body,String csrf,String key) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1"+path))
                .timeout(Duration.ofSeconds(15)).method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
        if (body != null) request.header("Content-Type","application/json");
        if (csrf != null) request.header("X-CSRF-Token",csrf);
        if (key != null) request.header("Idempotency-Key",key);
        return request.build();
    }
}
