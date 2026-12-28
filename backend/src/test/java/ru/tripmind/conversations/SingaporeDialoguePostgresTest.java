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

/** Exact reported city-state and repeated-field issue, through HTTP and a disposable test database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_SINGAPORE_DB_TEST", matches = "1")
class SingaporeDialoguePostgresTest {
    static final LocalDate TODAY = LocalDate.of(2026,12,22);
    static final LocalDate OUT = LocalDate.of(2027,1,5);
    static final LocalDate BACK = OUT.plusWeeks(2);
    static final String FIRST = "Хочу полететь из Москвы в Сингапур";
    static final String SECOND = "Планирую полететь уже 5 января на 2 недели, буду 1. сингапур и так город.";
    static final String THIRD = "хочу полететь 5 января";
    static final String BUDGET = "бюджет 150000 рублей, оба варианта жилья";
    static final String BAD = "нет, бюджет 0 рублей";
    static final String CORRECT = "бюджет 160000 рублей";

    static final class Counters {
        final AtomicInteger model = new AtomicInteger();
        final AtomicInteger geo = new AtomicInteger();
        final AtomicInteger airports = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean pastSecond = new java.util.concurrent.atomic.AtomicBoolean();
    }

    @TestConfiguration
    static class Offline {
        @Bean Counters counters() { return new Counters(); }
        @Bean @Primary LocalReply fixedReply(JsonMapper mapper, PlaceDirectory places) {
            return new LocalReply(mapper,places,Clock.fixed(Instant.parse("2026-12-22T18:00:00Z"), ZoneOffset.UTC));
        }
        @Bean LiveTripExtractor fakeModel(Counters c) {
            return new LiveTripExtractor() {
                @Override public boolean conversational() { return true; }
                @Override public AgentDecision decide(AgentInput in) {
                    c.model.incrementAndGet();
                    assertEquals(TODAY,in.referenceDate());
                    if (in.text().equals(FIRST)) return patch(
                            new CriteriaPatch(null,null,null,null,null,null,null,null,"Москва","Сингапур",null),
                            Map.of("originText","из Москвы","destinationText","в Сингапур","destinationIntent","в Сингапур"),
                            AgentDecision.DestinationIntent.SELECT,java.util.Set.of());
                    if (in.text().equals(SECOND)) {
                        assertTrue(in.recentMessages().stream().anyMatch(m -> m.role()==AgentInput.Role.USER && m.text().equals(FIRST)));
                        assertNotNull(in.confirmedCriteria());
                        assertEquals("RU:MOW",in.confirmedCriteria().originCityId());
                        // Deliberately echo prior origin with old evidence, as provider sometimes does.
                        return patch(new CriteriaPatch(null,null,c.pastSecond.getAndSet(false)?OUT.minusYears(1):OUT,null,1,null,null,null,"Москва","Сингапур",14),
                                Map.of("originText","из Москвы","destinationText","сингапур",
                                        "outboundDate","5 января","durationNights","2 недели","adults","буду 1",
                                        "destinationIntent","сингапур и так город"),
                                AgentDecision.DestinationIntent.KEEP,java.util.Set.of());
                    }
                    if (in.text().equals(THIRD)) {
                        if (in.confirmedCriteria().outboundDate()!=null) {
                            assertEquals(OUT,in.confirmedCriteria().outboundDate());
                            assertEquals(BACK,in.confirmedCriteria().returnDate());
                        } else assertEquals(14,in.confirmedCriteria().durationNights());
                        assertEquals(1,in.confirmedCriteria().adults());
                        // Bogus old/nonliteral evidence and hallucinated values are not accepted changes.
                        return patch(new CriteriaPatch(null,null,OUT,BACK.plusDays(5),2,null,null,null,"Москва","Сингапур",19),
                                Map.of("originText","из Москвы","destinationText","Сингапур","outboundDate","5 января",
                                        "returnDate","на 2 недели","adults","буду 1","durationNights","2 недели"),
                                AgentDecision.DestinationIntent.KEEP,java.util.Set.of());
                    }
                    if (in.text().equals(BUDGET)) return patch(new CriteriaPatch(null,null,null,null,null,
                                    new CriteriaPatch.Money(new BigDecimal("150000"),"RUB"),
                                    List.of(CriteriaPatch.StayType.HOTEL,CriteriaPatch.StayType.APARTMENT),null,null,null,null),
                            Map.of("budget","150000 рублей","stayTypes","оба варианта жилья"),
                            AgentDecision.DestinationIntent.KEEP,java.util.Set.of());
                    if (in.text().equals(BAD)) return patch(new CriteriaPatch(null,null,null,null,null,null,null,null,null,null,null),
                            Map.of("budget","0 рублей"),AgentDecision.DestinationIntent.KEEP,java.util.Set.of("budget"));
                    if (in.text().equals(CORRECT)) return patch(new CriteriaPatch(null,null,null,null,null,
                                    new CriteriaPatch.Money(new BigDecimal("160000"),"RUB"),null,null,null,null,null),
                            Map.of("budget","160000 рублей"),AgentDecision.DestinationIntent.KEEP,java.util.Set.of());
                    throw new AssertionError("Unexpected fake model turn");
                }
            };
        }
        private AgentDecision.ChangeCriteria patch(CriteriaPatch criteria,Map<String,String> evidence,
                                                    AgentDecision.DestinationIntent intent,java.util.Set<String> rejected) {
            // Stale/spurious slots and duplicate budget questions from the model must not
            // dominate server-known fields, nor duplicate questions.
            return new AgentDecision.ChangeCriteria(criteria,List.of(),null,List.of(
                    new AgentDecision.DialogueQuestion("originCityId","Из какого города вылетаете?"),
                    new AgentDecision.DialogueQuestion("destinationCityId","В какой город хотите поехать?"),
                    new AgentDecision.DialogueQuestion("outboundDate","Когда хотите вылететь?"),
                    new AgentDecision.DialogueQuestion("returnDate","Когда вернётесь?"),
                    new AgentDecision.DialogueQuestion("adults","Сколько взрослых поедет?"),
                    new AgentDecision.DialogueQuestion("budget","Какой бюджет выделите?"),
                    new AgentDecision.DialogueQuestion("budget","Какой бюджет выделите?"),
                    new AgentDecision.DialogueQuestion("stayTypes","Отели или квартиры предпочитаете?")),
                    evidence,"Давайте спланируем поездку.",intent,AgentDecision.DialogueMode.PLANNING,rejected);
        }
        @Bean DynamicLocationResolver locationResolver(PlaceDirectory places, JsonMapper mapper, Counters c) {
            return new DynamicLocationResolver(places,(path,query) -> {
                c.geo.incrementAndGet();
                assertEquals("Сингапур",query.get("text"));
                return mapper.readTree("""
                        {"results":[{"country_code":"sg","country":"Сингапур","city":"Сингапур","result_type":"country",
                        "lon":103.82,"lat":1.35,"timezone":{"name":"Asia/Singapore"},"rank":{"confidence":1}}]}
                        """);
            }, (path,query) -> {
                c.airports.incrementAndGet();
                assertTrue(query.get("q").contains("Сингапур"));
                return mapper.readTree("""
                        {"locations":[{"type":"city","short_name":"Сингапур","full_name":"Сингапур, Сингапур",
                        "airports":[{"type":"airport","airport_code":"SIN","city":"Сингапур"}]}]}
                        """);
            });
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired Counters calls;
    @Autowired JsonMapper json;

    @Test
    void singaporeCityStateOldEchoesAndRepeatedDates() throws Exception {
        try (var browser=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(2)).build()) {
            var csrf=browser.send(request("GET","/me",null,null,null),HttpResponse.BodyHandlers.ofString())
                    .headers().firstValue("X-CSRF-Token").orElseThrow();
            var created=browser.send(request("POST","/conversations",null,csrf,null),HttpResponse.BodyHandlers.ofString());
            assertEquals(201,created.statusCode(),created::body);
            var path="/conversations/"+json.readTree(created.body()).path("id").asString();
            var first=post(browser,path,FIRST,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",first.path("action").asString(),first::toString);
            assertEquals("RU:MOW",first.path("criteriaDraft").path("originCityId").asString());
            assertFalse(first.path("assistantMessage").path("text").asString().contains("Из какого города вылетаете?"));
            assertEquals("SG:SIN",first.path("criteriaDraft").path("destinationCityId").asString(),first::toString);
            assertFalse(first.path("assistantMessage").path("text").asString().contains("В какой город хотите поехать?"));
            assertEquals(1,calls.geo.get()); assertEquals(1,calls.airports.get());
            assertTrue(get(browser,path).path("searches").isEmpty());
            String key=UUID.randomUUID().toString();
            var second=post(browser,path,SECOND,csrf,key);
            assertEquals("CLARIFY",second.path("action").asString(),second::toString);
            assertSettled(second);
            var draft=second.path("criteriaDraft");
            var replay=post(browser,path,SECOND,csrf,key);
            assertEquals(draft,replay.path("criteriaDraft"));
            assertEquals(2,calls.model.get());
            assertEquals(draft,get(browser,path).path("criteriaDraft"));
            var third=post(browser,path,THIRD,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",third.path("action").asString(),third::toString);
            assertSettled(third);
            assertEquals(draft,third.path("criteriaDraft"),"Echoed old slots cannot modify an already accepted trip");
            assertTrue(get(browser,path).path("searches").isEmpty());
            assertEquals(1,calls.geo.get(),"Do not query same city-state again after verified");
            assertEquals(1,calls.airports.get());

            var budget=post(browser,path,BUDGET,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",budget.path("action").asString(),budget::toString);
            var bad=post(browser,path,BAD,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",bad.path("action").asString(),bad::toString);
            assertEquals(150000,bad.path("criteriaDraft").path("budget").path("amount").asInt());
            assertTrue(bad.path("criteriaDraft").path(LocalReply.UNRESOLVED_FIELD).toString().contains("budget"));
            assertFalse(bad.has("proposal")&&!bad.path("proposal").isNull());
            var corrected=post(browser,path,CORRECT,csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",corrected.path("action").asString(),corrected::toString);
            assertEquals(160000,corrected.path("proposal").path("criteria").path("budget").path("amount").asInt());
            assertFalse(corrected.path("criteriaDraft").has(LocalReply.UNRESOLVED_FIELD));
            assertEquals(BACK.toString(),corrected.path("criteriaDraft").path("returnDate").asString());
            assertEquals(corrected.path("criteriaDraft"),get(browser,path).path("criteriaDraft"));
            assertTrue(get(browser,path).path("searches").isEmpty());
            assertEquals(6,calls.model.get());
            assertEquals(1,calls.geo.get()); assertEquals(1,calls.airports.get());

            var pastCreated=browser.send(request("POST","/conversations",null,csrf,null),HttpResponse.BodyHandlers.ofString());
            assertEquals(201,pastCreated.statusCode(),pastCreated::body);
            var pastPath="/conversations/"+json.readTree(pastCreated.body()).path("id").asString();
            post(browser,pastPath,FIRST,csrf,UUID.randomUUID().toString());
            calls.pastSecond.set(true);
            var past=post(browser,pastPath,SECOND,csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",past.path("action").asString(),past::toString);
            var pastDraft=past.path("criteriaDraft");
            assertEquals("SG:SIN",pastDraft.path("destinationCityId").asString());
            assertEquals("RU:MOW",pastDraft.path("originCityId").asString());
            assertEquals(1,pastDraft.path("adults").asInt());
            assertEquals(14,pastDraft.path("durationNights").asInt());
            assertFalse(pastDraft.has("outboundDate"));
            assertFalse(pastDraft.has("returnDate"));
            assertTrue(pastDraft.path(LocalReply.UNRESOLVED_FIELD).toString().contains("outboundDate"));
            assertFalse(past.path("assistantMessage").path("text").asString().contains("Сколько взрослых"));
            assertFalse(past.path("assistantMessage").path("text").asString().contains("В какой город"));
            var fromPast=post(browser,pastPath,THIRD,csrf,UUID.randomUUID().toString());
            assertSettled(fromPast);
            assertEquals(fromPast.path("criteriaDraft"),get(browser,pastPath).path("criteriaDraft"));
            assertTrue(get(browser,pastPath).path("searches").isEmpty());
            assertEquals(9,calls.model.get());
            assertEquals(1,calls.geo.get()); assertEquals(1,calls.airports.get());
        }
    }
    private void assertSettled(JsonNode reply) {
        var draft=reply.path("criteriaDraft");
        assertEquals("RU:MOW",draft.path("originCityId").asString(),reply::toString);
        assertEquals("SG:SIN",draft.path("destinationCityId").asString(),reply::toString);
        assertEquals(OUT.toString(),draft.path("outboundDate").asString(),reply::toString);
        assertEquals(BACK.toString(),draft.path("returnDate").asString(),reply::toString);
        assertEquals(1,draft.path("adults").asInt());
        assertFalse(draft.has(LocalReply.UNRESOLVED_FIELD),reply::toString);
        assertEquals(2,reply.path("missingFields").size(),reply::toString);
        assertTrue(reply.path("missingFields").toString().contains("budget"));
        assertTrue(reply.path("missingFields").toString().contains("stayTypes"));
        var text=reply.path("assistantMessage").path("text").asString();
        for(String unwanted:List.of("Из какого города вылетаете?","В какой город хотите поехать?",
                "Укажите конкретный город","Когда хотите вылететь?","Когда вернётесь?","Сколько взрослых"))
            assertFalse(text.contains(unwanted),text);
        assertTrue(text.indexOf("Какой бюджет выделите?")>=0,text);
        assertEquals(text.indexOf("Какой бюджет выделите?"),text.lastIndexOf("Какой бюджет выделите?"),text);
    }
    private JsonNode get(HttpClient client,String path) throws Exception {
        var response=client.send(request("GET",path,null,null,null),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),response::body);return json.readTree(response.body());
    }
    private JsonNode post(HttpClient client,String path,String message,String csrf,String key) throws Exception {
        var response=client.send(request("POST",path+"/messages",json.writeValueAsString(json.createObjectNode().put("text",message)),csrf,key),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201,response.statusCode(),response::body);return json.readTree(response.body());
    }
    private HttpRequest request(String method,String path,String body,String csrf,String key) {
        var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1"+path)).timeout(Duration.ofSeconds(15))
                .method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
        if(body!=null)req.header("Content-Type","application/json");if(csrf!=null)req.header("X-CSRF-Token",csrf);
        if(key!=null)req.header("Idempotency-Key",key);return req.build();
    }
}
