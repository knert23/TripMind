package ru.tripmind.planning.search;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.tripmind.integration.http.LivePlanningTestServer;
import ru.tripmind.planning.live.LivePlanningService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"tripmind.providers.mode=live", "SEARCHAPI_API_KEY=synthetic-t23-never-sent"})
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_LIVE_DB_TESTS", matches = "1")
class LiveSearchPostgresTest {
    @TestConfiguration
    static class LocalProvider {
        @Bean(destroyMethod = "close")
        LivePlanningTestServer localServer() throws IOException {
            return new LivePlanningTestServer(false);
        }

        @Bean
        @Primary
        LivePlanningService loopbackPlanning(LivePlanningTestServer server) throws IOException {
            return server.service();
        }
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired private JsonMapper mapper;
    @Autowired private LivePlanningTestServer upstream;
    @Autowired private JdbcTemplate sql;

    @Test
    void post202RunsProvidersOutsideTheTransactionAndPersistsConversationSearchSnapshot() throws Exception {
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(2)).build()) {
            var session = send(client, "GET", "/me", null, null, false);
            assertEquals(401, session.statusCode());
            String csrf = session.headers().firstValue("X-CSRF-Token").orElseThrow();
            var created = send(client, "POST", "/conversations", null, csrf, false);
            assertEquals(201, created.statusCode(), created::body);
            String conversation = mapper.readTree(created.body()).path("id").stringValue();
            var body = mapper.createObjectNode().put("mode", "SEARCH").put("conversationId", conversation);
            var criteria = body.putObject("criteria").put("originCityId", "RU:MOW").put("destinationCityId", "TR:IST")
                    .put("outboundDate", "2027-06-10").put("returnDate", "2027-06-17").put("adults", 2);
            criteria.putObject("budget").put("amount", new BigDecimal("1200.00")).put("currency", "USD");
            criteria.putArray("stayTypes").add("HOTEL");
            criteria.putArray("interests");
            var accepted = send(client, "POST", "/searches", mapper.writeValueAsString(body), csrf, true);
            assertEquals(202, accepted.statusCode(), accepted::body);
            var receipt = mapper.readTree(accepted.body());
            String searchPath = "/searches/" + receipt.path("id").stringValue();

            JsonNode result = null;
            for (int attempt = 0; attempt < 100; attempt++) {
                var polling = send(client, "GET", searchPath, null, null, false);
                assertEquals(200, polling.statusCode(), polling::body);
                result = mapper.readTree(polling.body());
                if (List.of("COMPLETED", "PARTIAL", "FAILED").contains(result.path("status").stringValue())) break;
                Thread.sleep(30);
            }
            assertNotNull(result);
            assertEquals("COMPLETED", result.path("status").stringValue(), result::toString);
            assertEquals(conversation, result.path("conversationId").stringValue());
            var option = result.path("options").get(0);
            assertEquals("Fixture Hotel A1", option.path("stay").path("name").stringValue());
            assertEquals(7, option.path("stay").path("nights").intValue());
            assertEquals("2027-06-18T02:55:00", option.path("inbound").get(0).path("arrival").stringValue());
            assertEquals(0, new BigDecimal("950.00").compareTo(option.path("price").path("total").path("amount").decimalValue()));
            assertEquals("Google Flights", option.path("sources").get(0).stringValue());
            assertEquals("Google Hotels", option.path("sources").get(1).stringValue());
            assertEquals(4, upstream.queries().size());
            assertEquals(0, upstream.fxCalls());

            var history = send(client, "GET", "/conversations/" + conversation, null, null, false);
            assertEquals(200, history.statusCode(), history::body);
            var document = mapper.readTree(history.body());
            assertEquals(option, document.path("searches").get(0).path("options").get(0));
            assertEquals(4, upstream.queries().size(), "чтение сохранённой истории не перезапускает поставщиков");

            criteria.putArray("stayTypes").add("HOTEL").add("APARTMENT");
            var mixed = complete(client, csrf, body);
            assertEquals("COMPLETED", mixed.path("status").stringValue(), mixed::toString);
            var cards = mixed.path("options");
            assertEquals(3, cards.size());
            assertEquals("HOTEL", cards.get(0).path("stay").path("type").stringValue());
            assertEquals("PC 388", cards.get(1).path("inbound").get(0).path("number").stringValue());
            assertEquals("APARTMENT", cards.get(2).path("stay").path("type").stringValue());
            assertEquals("Airbnb", cards.get(2).path("sources").get(1).stringValue());
            assertEquals(0, new BigDecimal("1134.90").compareTo(cards.get(2).path("price").path("total").path("amount").decimalValue()));
            assertTrue(cards.get(0).path("reason").stringValue().startsWith("Самая низкая"));
            assertTrue(cards.get(1).path("reason").stringValue().startsWith("Удобнее"));
            assertTrue(cards.get(2).path("reason").stringValue().startsWith("Другой"));
            assertTrue(cards.get(2).path("checkedAt").stringValue().endsWith("Z"));
            assertEquals(1, upstream.queries().stream().filter(q -> "airbnb".equals(q.get("engine"))).count());

            criteria.putArray("stayTypes").add("APARTMENT");
            long priorHotel = upstream.queries().stream().filter(q -> "google_hotels".equals(q.get("engine"))).count();
            long priorApartment = upstream.queries().stream().filter(q -> "airbnb".equals(q.get("engine"))).count();
            upstream.setApartmentsUnavailable(true);
            try {
                var degraded = complete(client, csrf, body);
                assertEquals("PARTIAL", degraded.path("status").stringValue(), degraded::toString);
                var fragment = degraded.path("options").get(0);
                assertTrue(fragment.path("outbound").isArray());
                assertTrue(fragment.path("inbound").isArray());
                assertFalse(fragment.has("stay"));
                assertFalse(fragment.path("price").has("total"));
                assertTrue(fragment.path("price").has("originalRoundTrip"));
                assertEquals("APARTMENTS", degraded.path("warnings").get(0).path("source").stringValue());
                assertEquals(priorHotel, upstream.queries().stream().filter(q -> "google_hotels".equals(q.get("engine"))).count());
                assertEquals(priorApartment + 2, upstream.queries().stream().filter(q -> "airbnb".equals(q.get("engine"))).count());
            } finally {
                upstream.setApartmentsUnavailable(false);
            }

            criteria.putArray("stayTypes").add("HOTEL");
            criteria.putObject("budget").put("amount", new BigDecimal("949.99")).put("currency", "USD");
            var tooLow = complete(client, csrf, body);
            assertEquals("COMPLETED", tooLow.path("status").stringValue());
            assertTrue(tooLow.path("options").isEmpty());
            assertEquals(0, new BigDecimal("950.00").compareTo(tooLow.path("nearestTotal").path("amount").decimalValue()));
            replansFromFreshPairOnly(client, csrf, result);
        }
    }

    private void replansFromFreshPairOnly(HttpClient client, String guestCsrf, JsonNode original) throws Exception {
        JsonNode pinned = original.path("options").get(0);
        var register = mapper.createObjectNode().put("email", "replan-" + UUID.randomUUID() + "@example.test")
                .put("password", "synthetic-test-password")
                .put("guestConversationId", original.path("conversationId").stringValue());
        assertEquals(201, send(client, "POST", "/auth/register", mapper.writeValueAsString(register), guestCsrf, false).statusCode());
        var identity = send(client, "GET", "/me", null, null, false);
        assertEquals(200, identity.statusCode());
        String csrf = identity.headers().firstValue("X-CSRF-Token").orElseThrow();

        var selection = mapper.createObjectNode().put("searchId", original.path("id").stringValue())
                .put("optionId", pinned.path("id").stringValue());
        var saved = send(client, "POST", "/trips", mapper.writeValueAsString(selection), csrf, false);
        assertEquals(201, saved.statusCode(), saved::body);
        var originalTrip = mapper.readTree(saved.body());
        assertEquals(pinned, originalTrip.path("option"));

        ObjectNode body = mapper.createObjectNode().put("mode", "SEARCH")
                .put("conversationId", original.path("conversationId").stringValue())
                .set("criteria", original.path("criteria").deepCopy());
        body.putObject("replan").put("keepStay", true).put("replace", "INBOUND_FLIGHT")
                .put("inboundDepartureWindow", "MORNING").set("baseOption", selection);
        for (var evidence : java.util.List.of(LivePlanningTestServer.ReplanEvidence.ABSENT,
                LivePlanningTestServer.ReplanEvidence.WRONG_OUTBOUND, LivePlanningTestServer.ReplanEvidence.MISSING_GROUP)) {
            upstream.setReplanEvidence(evidence);
            int start = upstream.queries().size();
            JsonNode denied = complete(client, csrf, body);
            assertEquals("FAILED", denied.path("status").stringValue(), denied::toString);
            assertTrue(denied.path("options").isEmpty());
            assertFalse(denied.has("nearestTotal"));
            assertEquals("FLIGHT_SOURCE_PARTIAL", denied.path("warnings").path(0).path("code").stringValue());
            assertOnlyFreshPair(start);
        }

        upstream.setReplanEvidence(LivePlanningTestServer.ReplanEvidence.MATCHING);
        int start = upstream.queries().size();
        JsonNode replacement = complete(client, csrf, body);
        assertOnlyFreshPair(start);
        assertEquals("PARTIAL", replacement.path("status").stringValue(), replacement::toString);
        assertFalse(replacement.has("nearestTotal"));
        var option = replacement.path("options").path(0);
        assertEquals(pinned.path("outbound"), option.path("outbound"));
        assertEquals(pinned.path("stay"), option.path("stay"));
        assertEquals("PC 388", option.path("inbound").path(0).path("number").stringValue());
        assertEquals("2027-06-17T09:45:00", option.path("inbound").path(0).path("departure").stringValue());
        assertEquals(pinned.path("price").path("originalStay"), option.path("price").path("originalStay"));
        assertEquals(0, new BigDecimal("807").compareTo(option.path("price").path("roundTrip").path("amount").decimalValue()));
        assertFalse(option.path("price").has("total"));
        assertFalse(option.path("price").has("stay"));
        assertEquals("STAY_PRICE_UNAVAILABLE", replacement.path("warnings").path(0).path("code").stringValue());
        assertTrue(replacement.path("warnings").path(0).path("message").stringValue()
                .contains(pinned.path("checkedAt").stringValue()));
        assertFalse(replacement.toString().contains("fixture-departure"), "Токен запроса вышел в HTTP");
        assertFalse(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM search_jobs WHERE request_body::text LIKE ?)",
                Boolean.class, "%fixture-departure%"), "Токен запроса сохранён в БД");
        var unchanged = send(client, "GET", "/trips/" + originalTrip.path("id").stringValue(), null, null, false);
        assertEquals(200, unchanged.statusCode());
        assertEquals(originalTrip, mapper.readTree(unchanged.body()));

        upstream.setReplanMorningPrice(1300);
        try {
            int before = upstream.queries().size();
            JsonNode overBudget = complete(client, csrf, body);
            assertOnlyFreshPair(before);
            assertEquals("REPLAN_BUDGET_EXCEEDED", overBudget.path("warnings").path(0).path("code").stringValue());
            assertTrue(overBudget.path("options").isEmpty());
            assertFalse(overBudget.has("nearestTotal"));
        } finally {
            upstream.setReplanMorningPrice(null);
        }

        UUID sourceSearch = UUID.fromString(original.path("id").stringValue());
        assertEquals(1, sql.update("""
                UPDATE search_jobs SET request_body = jsonb_set(request_body, '{providerMode}', to_jsonb(CAST(? AS text)))
                WHERE id = ?
                """, "FIXTURE", sourceSearch));
        int before = upstream.queries().size();
        var blocked = send(client, "POST", "/searches", mapper.writeValueAsString(body), csrf, true);
        assertEquals(400, blocked.statusCode(), blocked::body);
        assertEquals(before, upstream.queries().size(), "Тестовый вариант запустил рабочий поиск");
        assertEquals(0, upstream.fxCalls());
    }

    private void assertOnlyFreshPair(int start) {
        var queries = upstream.queries();
        assertEquals(start + 2, queries.size(), "Нужны ровно новый поиск вылета и возврат по его токену");
        var fresh = queries.subList(start, queries.size());
        assertTrue(fresh.stream().allMatch(query -> "google_flights".equals(query.get("engine"))));
        assertFalse(fresh.get(0).containsKey("departure_token"));
        assertEquals("fixture-departure-pc387", fresh.get(1).get("departure_token"));
    }

    private JsonNode complete(HttpClient client, String csrf, JsonNode body) throws Exception {
        var accepted = send(client, "POST", "/searches", mapper.writeValueAsString(body), csrf, true);
        assertEquals(202, accepted.statusCode(), accepted::body);
        var receipt = mapper.readTree(accepted.body());
        String path = "/searches/" + receipt.path("id").stringValue();
        for (int attempt = 0; attempt < 100; attempt++) {
            var polling = send(client, "GET", path, null, null, false);
            assertEquals(200, polling.statusCode(), polling::body);
            var result = mapper.readTree(polling.body());
            if (List.of("COMPLETED", "PARTIAL", "FAILED").contains(result.path("status").stringValue())) {
                return result;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Поиск не завершился");
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String json,
                                      String csrf, boolean idempotent) throws IOException, InterruptedException {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/v1" + path);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        if (json != null) request.header("Content-Type", "application/json");
        if (idempotent) request.header("Idempotency-Key", UUID.randomUUID().toString());
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
