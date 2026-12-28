package ru.tripmind.conversations;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.integration.location.DynamicLocationResolver;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.agent.AgentInput;
import ru.tripmind.agent.AgentDecision;
import ru.tripmind.agent.CriteriaPatch;
import ru.tripmind.agent.LiveTripExtractor;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_DYNAMIC_DB_TEST", matches = "1")
class DynamicLocationPostgresTest {
    static final class Calls {
        final List<String> geo = new CopyOnWriteArrayList<>();
        final List<String> air = new CopyOnWriteArrayList<>();
        final List<String> model = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger capeCalls = new java.util.concurrent.atomic.AtomicInteger();
    }

    @TestConfiguration
    static class LocalOnly {
        @Bean Calls calls() { return new Calls(); }
        @Bean LiveTripExtractor conversationalExtractor(Calls calls) {
            return new LiveTripExtractor() {
                @Override public boolean conversational() { return true; }
                @Override public AgentDecision decide(AgentInput input) {
                    calls.model.add(input.text());
                    if (input.text().contains("один") && !input.text().contains("выбери") && !input.text().contains("Германию")) {
                        String name = input.text().contains("Израиль") ? "Израиль" : input.text().contains("мексику") ? "Мексика"
                                : input.text().contains("ЮАР") ? "ЮАР" : input.text().contains("U.A.E.") ? "United Arab Emirates"
                                : input.text().contains("UK") ? "United Kingdom" : "United States";
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,null,null,1,null,null,null,null,name,null),
                                List.of(),null,List.of(),Map.of("adults","один"));
                    }
                    if (input.text().equals("Тель-Авив") || input.text().equals("мехико"))
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,null,null,null,null,null,null,null,input.text(),null));
                    if (input.text().startsWith("Из Москвы, с 29 декабря")) return new AgentDecision.ChangeCriteria(
                            new CriteriaPatch(null,null,LocalDate.of(2027,12,29),LocalDate.of(2028,1,5),null,new CriteriaPatch.Money(new java.math.BigDecimal("1200"),"USD"),List.of(CriteriaPatch.StayType.HOTEL),null,"Москва",null,null),
                            List.of(),null,List.of(),Map.of("outboundDate","29 декабря 2027","returnDate","5 января 2028","budget","1200 USD","stayTypes","отель"));
                    if (input.text().contains("искать любой вариант") || input.text().equals("оба варианта"))
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,null,null,null,null,List.of(CriteriaPatch.StayType.HOTEL,CriteriaPatch.StayType.APARTMENT),null,null,null,null),
                                List.of(),null,List.of(),Map.of("stayTypes",input.text().contains("искать")?"искать любой вариант":"оба варианта"));
                    if (input.text().contains("Германию")) return new AgentDecision.ChangeCriteria(
                            new CriteriaPatch(null,null,null,null,1,null,null,null,null,"Germany",null),List.of(),null,List.of(),Map.of("adults","один"));
                    if (input.text().contains("выбери город самостоятельно")) {
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,null,null,null,null,null,null,"Москва",null,null),
                                List.of(),new AgentDecision.DestinationRecommendation("Кейптаун","горы и океан"),
                                List.of(new AgentDecision.DialogueQuestion("budget","Какую сумму выделим на поездку?")),
                                Map.of("destinationRecommendation","выбери город самостоятельно"),"Отлично, давайте спланируем путешествие.");
                    }
                    if (input.text().contains("вылет 2027-06-10, на неделю")) {
                        assertNotNull(input.recommendationContext());
                        assertEquals("Кейптаун",input.recommendationContext().city());
                        assertEquals(AgentInput.RecommendationStatus.UNVERIFIED,input.recommendationContext().status());
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,LocalDate.of(2027,6,10),null,null,new CriteriaPatch.Money(new java.math.BigDecimal("1200"),"USD"),List.of(CriteriaPatch.StayType.HOTEL),null,null,null,7),
                                List.of(),null,List.of(),Map.of("outboundDate","2027-06-10","durationNights","на неделю","budget","1200 USD","stayTypes","отель"));
                    }
                    if (input.text().contains("на твой вкус")) {
                        assertEquals(1,input.confirmedCriteria().adults());
                        assertTrue(input.confirmedCriteria().destinationText().toLowerCase(java.util.Locale.ROOT).contains("мексик"));
                        assertTrue(input.recentMessages().getFirst().text().contains("В сохранённой последней реплике запрашивались"));
                        return new AgentDecision.ChangeCriteria(new CriteriaPatch(null,null,java.time.LocalDate.now().plusDays(7),null,null,new CriteriaPatch.Money(new java.math.BigDecimal("200000"),"RUB"),null,null,"Москва",null,10),
                                List.of(),new AgentDecision.DestinationRecommendation("Мехико","исторический центр и музеи"),
                                List.of(new AgentDecision.DialogueQuestion("stayTypes","Какое жильё предпочтёте?"),
                                        new AgentDecision.DialogueQuestion("adults","Сколько взрослых поедет?")),
                                Map.of("destinationRecommendation","любой город на твой вкус","originText","из москвы","outboundDate","через неделю","durationNights","на 10 дней","budget","сумма 200000 рублей"));
                    }
                    return new AgentDecision.Clarify(List.of("purpose"),List.of(),List.of());
                }
            };
        }
        @Bean DynamicLocationResolver dynamicLocationResolver(PlaceDirectory directory, JsonMapper mapper, Calls calls) {
            return new DynamicLocationResolver(directory, (path, query) -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                var q = query.get("text");
                calls.geo.add(q);
                if (q.equalsIgnoreCase("Израиль")) return mapper.readTree("""
                        {"results":[{"country_code":"il","country":"Израиль","result_type":"country","rank":{"confidence":1}}]}
                        """);
                if (q.equalsIgnoreCase("Тель-Авив")) return mapper.readTree("""
                        {"results":[{"country_code":"il","country":"Израиль","city":"Тель-Авив",
                        "result_type":"city","lon":34.78,"lat":32.08,"timezone":{"name":"Asia/Jerusalem"},"rank":{"confidence":1}}]}
                        """);
                if (q.equalsIgnoreCase("Мехико")) {
                    assertEquals("countrycode:mx",query.get("filter"));
                    return mapper.readTree("""
                            {"results":[{"country_code":"mx","country":"Мексика","city":"Мехико","result_type":"city",
                            "lon":-99.13,"lat":19.43,"timezone":{"name":"America/Mexico_City"},"rank":{"confidence":1}}]}
                            """);
                }
                if (q.equalsIgnoreCase("Кейптаун")) {
                    assertEquals("countrycode:za",query.get("filter"));
                    if(calls.capeCalls.incrementAndGet()==1) throw new GeoapifyPlaces.Unavailable(true);
                    return mapper.readTree("""
                            {"results":[{"country_code":"za","country":"ЮАР","city":"Кейптаун","result_type":"city",
                            "lon":18.42,"lat":-33.92,"timezone":{"name":"Africa/Johannesburg"},"rank":{"confidence":1}}]}
                            """);
                }
                fail("Unnecessary geo lookup");
                return null;
            }, (path, query) -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                calls.air.add(query.get("q"));
                if (query.get("q").contains("Кейптаун")) return mapper.readTree("""
                        {"locations":[{"type":"city","short_name":"Кейптаун","full_name":"Кейптаун, ЮАР",
                        "airports":[{"type":"airport","airport_code":"CPT"}]}]}
                        """);
                if (query.get("q").contains("Мехико")) return mapper.readTree("""
                        {"locations":[{"type":"city","short_name":"Мехико","full_name":"Мехико, Мексика",
                        "airports":[{"type":"airport","airport_code":"MEX"}]}]}
                        """);
                return mapper.readTree("""
                        {"locations":[{"type":"city","short_name":"Тель-Авив","full_name":"Тель-Авив, Израиль",
                        "airports":[{"type":"airport","airport_code":"TLV"}]}]}
                        """);
            });
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired Calls calls;

    @Test
    void realHttpPostgresConversationGeoOnlyThenExplicitProposalWithoutSearch() throws Exception {
        try (var browser = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(2)).build()) {
            var csrf = browser.send(request("GET", "/me", null, null, null), HttpResponse.BodyHandlers.ofString())
                    .headers().firstValue("X-CSRF-Token").orElseThrow();
            for (String alias : List.of("сша","U.S.A.","UK","U.A.E.")) {
                var openedAlias = browser.send(request("POST", "/conversations", null, csrf, null), HttpResponse.BodyHandlers.ofString());
                assertEquals(201,openedAlias.statusCode(),openedAlias::body);
                var aliasPath = "/conversations/" + json.readTree(openedAlias.body()).path("id").asString() + "/messages";
                var reply = post(browser,aliasPath,"привет, хочу полететь в "+alias+" один",csrf,UUID.randomUUID().toString());
                assertEquals("CLARIFY",reply.path("action").asString(),reply::toString);
                assertEquals(1,reply.path("criteriaDraft").path("adults").asInt(),reply::toString);
                String expected = switch(alias) { case "сша","U.S.A." -> "US"; case "UK" -> "GB"; default -> "AE"; };
                assertEquals(expected,DynamicLocationResolver.countryCodeForHint(reply.path("criteriaDraft").path("destinationText").asString()).orElseThrow());
                assertFalse(reply.path("assistantMessage").path("text").asString().contains("Не удалось подтвердить"),reply::toString);
                assertFalse(reply.path("assistantMessage").path("text").asString().contains("Сколько взрослых"));
                assertTrue(calls.geo.isEmpty() && calls.air.isEmpty());
            }
            var germanConversation = browser.send(request("POST", "/conversations", null, csrf, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, germanConversation.statusCode(), germanConversation::body);
            var germanPath = "/conversations/" + json.readTree(germanConversation.body()).path("id").asString() + "/messages";
            var germany = post(browser,germanPath,"Хочу в Германию один",csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",germany.path("action").asString());
            assertEquals(1,germany.path("criteriaDraft").path("adults").asInt());
            assertTrue(germany.path("assistantMessage").path("text").asString().contains("Германия"));
            assertTrue(germany.path("assistantMessage").path("text").asString().contains("Укажите конкретный город"));
            assertFalse(germany.path("assistantMessage").path("text").asString().contains("Не удалось подтвердить"));
            assertTrue(calls.model.contains("Хочу в Германию один"));
            assertTrue(calls.geo.isEmpty() && calls.air.isEmpty());
            var opened = browser.send(request("POST", "/conversations", null, csrf, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, opened.statusCode(), opened::body);
            var id = json.readTree(opened.body()).path("id").asString();
            var path = "/conversations/" + id + "/messages";
            var key = UUID.randomUUID().toString();
            var one = post(browser, path, "Хочу в Израиль на новый год один", csrf, key);
            assertEquals("CLARIFY", one.path("action").asString());
            assertEquals("Израиль", one.path("criteriaDraft").path("destinationText").asString());
            assertEquals(1, one.path("criteriaDraft").path("adults").asInt());
            assertTrue(one.path("assistantMessage").path("text").asString().contains("Укажите конкретный город"));
            assertEquals(0, calls.geo.size());
            assertTrue(calls.air.isEmpty());
            post(browser, path, "Хочу в Израиль на новый год один", csrf, key);
            assertEquals(0, calls.geo.size(), "Idempotent replay never repeats geographic lookup");
            var city = post(browser, path, "Тель-Авив", csrf, UUID.randomUUID().toString());
            assertEquals("IL:TLV", city.path("criteriaDraft").path("destinationCityId").asString());
            assertEquals(1, city.path("criteriaDraft").path("adults").asInt());
            assertEquals(1, calls.geo.size());
            assertEquals(1, calls.air.size());

            var ready = post(browser, path, "Из Москвы, с 29 декабря 2027 по 5 января 2028, бюджет 1200 USD, отель",
                    csrf, UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH", ready.path("action").asString());
            assertEquals("IL:TLV", ready.path("proposal").path("criteria").path("destinationCityId").asString());
            var view = browser.send(request("GET", "/conversations/" + id, null, null, null),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(json.readTree(view.body()).path("searches").isEmpty());
            assertEquals(1, calls.geo.size());
            assertEquals(1, calls.air.size());
            var mexicoConversation = browser.send(request("POST", "/conversations", null, csrf, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(201,mexicoConversation.statusCode(),mexicoConversation::body);
            String mxId = json.readTree(mexicoConversation.body()).path("id").asString();
            String mxPath = "/conversations/" + mxId + "/messages";
            var mexico = post(browser,mxPath,"хочу в мексику один",csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",mexico.path("action").asString());
            assertEquals(1,mexico.path("criteriaDraft").path("adults").asInt());
            var chosen = post(browser,mxPath,"любой город на твой вкус, вылетаю из москвы, через неделю на 10 дней, сумма 200000 рублей",csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",chosen.path("action").asString(),chosen::toString);
            var draft = chosen.path("criteriaDraft");
            assertEquals("MX:MEX",draft.path("destinationCityId").asString(),chosen::toString);
            assertEquals("RU:MOW",draft.path("originCityId").asString(),chosen::toString);
            assertEquals(LocalDate.now().plusWeeks(1).toString(),draft.path("outboundDate").asString());
            assertEquals(LocalDate.now().plusWeeks(1).plusDays(10).toString(),draft.path("returnDate").asString());
            assertEquals(1,draft.path("adults").asInt());
            assertEquals("stayTypes",chosen.path("missingFields").get(0).asString());
            assertEquals(1,chosen.path("missingFields").size());
            assertTrue(chosen.path("assistantMessage").path("text").asString().contains("исторический центр и музеи"));
            var third = post(browser,mxPath,"планирую вылет 29 декабря, искать любой вариант",csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",third.path("action").asString(),third::toString);
            assertEquals(2,third.path("proposal").path("criteria").path("stayTypes").size());
            assertEquals("MX:MEX",third.path("proposal").path("criteria").path("destinationCityId").asString());
            var fourth = post(browser,mxPath,"мехико",csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",fourth.path("action").asString());
            var fifth = post(browser,mxPath,"оба варианта",csrf,UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH",fifth.path("action").asString());
            assertEquals(2,fifth.path("proposal").path("criteria").path("stayTypes").size());
            var mxView = browser.send(request("GET", "/conversations/" + mxId, null, null, null),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(json.readTree(mxView.body()).path("searches").isEmpty());
            assertEquals(2,calls.geo.size());
            assertEquals(2,calls.air.size());
            var zaConversation = browser.send(request("POST", "/conversations", null, csrf, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(201,zaConversation.statusCode(),zaConversation::body);
            String zaId = json.readTree(zaConversation.body()).path("id").asString();
            String zaPath = "/conversations/" + zaId + "/messages";
            var z1=post(browser,zaPath,"хочу поехать один в ЮАР",csrf,UUID.randomUUID().toString());
            assertEquals(1,z1.path("criteriaDraft").path("adults").asInt());
            String zKey=UUID.randomUUID().toString();
            String delegation="выбери город самостоятельно, я ничего не знаю о ЮАР. вылетаю из москвы";
            var z2=post(browser,zaPath,delegation,csrf,zKey);
            assertEquals("CLARIFY",z2.path("action").asString(),z2::toString);
            var zDraft=z2.path("criteriaDraft");
            assertEquals("GEO_TIMEOUT",zDraft.path("pendingRecommendation").path("status").asString());
            assertTrue(zDraft.path("pendingRecommendation").path("retryable").asBoolean());
            assertFalse(zDraft.has("destinationCityId"));
            assertFalse(z2.has("proposal"));
            assertTrue(z2.path("assistantMessage").path("text").asString().contains("Кейптаун"));
            assertTrue(z2.path("assistantMessage").path("text").asString().contains("горы и океан"));
            assertTrue(z2.path("assistantMessage").path("text").asString().contains("не ответил вовремя"));
            assertFalse(z2.path("assistantMessage").path("text").asString().contains("Укажите конкретный город"));
            assertEquals(1,calls.capeCalls.get());
            assertEquals(2,calls.air.size());
            post(browser,zaPath,delegation,csrf,zKey);
            assertEquals(1,calls.capeCalls.get());
            var pendingGet=browser.send(request("GET","/conversations/"+zaId,null,null,null),HttpResponse.BodyHandlers.ofString());
            assertEquals("Кейптаун",json.readTree(pendingGet.body()).path("criteriaDraft").path("pendingRecommendation").path("city").asString());
            var z3=post(browser,zaPath,"вылет 2027-06-10, на неделю, бюджет 1200 USD, отель",csrf,UUID.randomUUID().toString());
            assertEquals("CLARIFY",z3.path("action").asString(),z3::toString);
            assertTrue(z3.path("criteriaDraft").has("pendingRecommendation"));
            assertFalse(z3.has("proposal"));
            assertEquals(1,calls.capeCalls.get());
            assertEquals(2,calls.air.size());
            String retryKey=UUID.randomUUID().toString();
            var z4=post(browser,zaPath,"повтори проверку",csrf,retryKey);
            assertEquals("PROPOSE_SEARCH",z4.path("action").asString(),z4::toString);
            assertEquals("ZA:CPT",z4.path("proposal").path("criteria").path("destinationCityId").asString());
            assertFalse(z4.path("criteriaDraft").has("pendingRecommendation"));
            assertEquals(1,z4.path("proposal").path("criteria").path("adults").asInt());
            assertEquals(2,calls.capeCalls.get());assertEquals(3,calls.air.size());
            post(browser,zaPath,"повтори проверку",csrf,retryKey);
            assertEquals(2,calls.capeCalls.get());
            var zaView=browser.send(request("GET","/conversations/"+zaId,null,null,null),HttpResponse.BodyHandlers.ofString());
            assertTrue(json.readTree(zaView.body()).path("searches").isEmpty());


        }
    }

    private JsonNode post(HttpClient client, String path, String text, String csrf, String key) throws Exception {
        var response = client.send(request("POST", path, json.writeValueAsString(json.createObjectNode().put("text", text)), csrf, key),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode(), response::body);
        return json.readTree(response.body());
    }
    private HttpRequest request(String method, String path, String body, String csrf, String key) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(15)).method(method,
                    body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) request.header("Content-Type", "application/json");
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        if (key != null) request.header("Idempotency-Key", key);
        return request.build();
    }
}
