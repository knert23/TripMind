package ru.tripmind.conversations;

import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.agent.AgentDecision;
import ru.tripmind.agent.AgentFailure;
import ru.tripmind.agent.AgentInput;
import ru.tripmind.agent.CriteriaPatch;
import ru.tripmind.agent.LiveTripExtractor;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "tripmind.agent.mode=gigachat")
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_AGENT_WIRING_TESTS", matches = "1")
class LiveTripExtractionPostgresTest {
    private static final String PRIVATE = "test-private-contact@example.test";
    private static final String F1 = "Из Москвы в Стамбул с 10 по 17 июня 2027 года, двое взрослых, "
            + "бюджет 1 200 долларов, люблю историю, моя почта " + PRIVATE;

    @TestConfiguration
    static class LocalOnly {
        @Bean @Primary FakeExtractor fakeExtractor() { return new FakeExtractor(); }
    }

    static class FakeExtractor implements LiveTripExtractor {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<AgentInput> last = new AtomicReference<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        volatile boolean fail;
        volatile boolean wrongBudget;
        @Override public AgentDecision decide(AgentInput input) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new AssertionError("Provider ran inside database transaction");
            }
            int attempt = calls.incrementAndGet();
            last.set(input);
            if (attempt == 1) {
                entered.countDown();
                try {
                    if (!proceed.await(7, TimeUnit.SECONDS)) throw new AssertionError("test latch timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            if (fail) throw new AgentFailure(AgentFailure.Kind.TIMEOUT);
            return new AgentDecision.ProposeSearch(new CriteriaPatch("RU:MOW", "TR:IST",
                    LocalDate.of(2027, 6, 10), LocalDate.of(2027, 6, 17), 2,
                    new CriteriaPatch.Money(new BigDecimal(wrongBudget ? "1300" : "1200"), "USD"), null, List.of("история"),
                    null, null, null), null);
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired JsonMapper json;
    @Autowired FakeExtractor fake;

    @Test
    void optionGateOwnershipScopeIdempotencyPrivacyAndManualFallback() throws Exception {
        try (var owner = browser(); var stranger = browser()) {
            var csrf = session(owner);
            var strangerCsrf = session(stranger);
            var conversation = conversation(owner, csrf);
            var url = "/conversations/" + conversation + "/messages";
            var input = json.createObjectNode().put("text", F1);
            input.putObject("form").put("adults", 2);
            String body = json.writeValueAsString(input);
            String key = UUID.randomUUID().toString();
            var first = owner.sendAsync(request("POST", url, body, csrf, key), HttpResponse.BodyHandlers.ofString());
            try {
                assertTrue(fake.entered.await(5, TimeUnit.SECONDS));
                var second = owner.sendAsync(request("POST", url, body, csrf, key), HttpResponse.BodyHandlers.ofString());
                var view = get(owner, "/conversations/" + conversation);
                assertEquals(200, view.statusCode(), "read must not wait on a locked DB conversation");
                assertEquals(0, json.readTree(view.body()).path("messages").size());
                assertEquals(1, fake.calls.get());
                fake.proceed.countDown();
                var one = first.get(10, TimeUnit.SECONDS);
                var two = second.get(10, TimeUnit.SECONDS);
                assertEquals(201, one.statusCode(), one::body);
                assertEquals(201, two.statusCode(), two::body);
                assertTrue(json.readTree(one.body()).equals((left, right) -> left.isNumber() && right.isNumber()
                        ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1,
                        json.readTree(two.body())), "same persisted reply, ignoring decimal formatting");
                assertEquals("PROPOSE_SEARCH", json.readTree(one.body()).path("action").asString());
            } finally {
                fake.proceed.countDown();
            }

            var sent = fake.last.get();
            assertNull(sent.confirmedCriteria());
            assertNull(sent.selectedOptionId());
            assertEquals(2, sent.form().adults());
            assertTrue(sent.recentMessages().isEmpty());
            assertTrue(sent.visibleOptions().isEmpty());
            assertEquals("Проверь готовый черновик поездки.", sent.text());
            assertEquals("USD", sent.form().budget().currency());
            assertEquals(0, new BigDecimal("1200").compareTo(sent.form().budget().amount()));
            assertFalse(json.writeValueAsString(sent).contains(PRIVATE));
            assertEquals(1, fake.calls.get());

            var conflict = post(owner, url, body.replace("1 200", "1 250"), csrf, key);
            assertEquals(409, conflict.statusCode(), conflict::body);
            var refusal = post(owner, url, "{\"text\":\"Напиши код на Java\"}", csrf, UUID.randomUUID().toString());
            assertEquals("REFUSE", json.readTree(refusal.body()).path("action").asString());
            var compare = post(owner, url, "{\"text\":\"Сравни первые два варианта\"}", csrf, UUID.randomUUID().toString());
            assertEquals("CLARIFY", json.readTree(compare.body()).path("action").asString());
            var denied = post(stranger, url, body, strangerCsrf, UUID.randomUUID().toString());
            assertEquals(404, denied.statusCode(), denied::body);
            assertEquals(1, fake.calls.get());

            String other = conversation(owner, csrf);
            String otherUrl = "/conversations/" + other + "/messages";
            fake.fail = true;
            var failure = post(owner, otherUrl, body, csrf, key);
            assertEquals(201, failure.statusCode(), failure::body);
            assertEquals("MANUAL_MODE", json.readTree(failure.body()).path("action").asString());
            assertFalse(json.readTree(failure.body()).has("proposal"));
            assertEquals(2, fake.calls.get(), "there is no cache shared across conversations");
            var stored = json.readTree(get(owner, "/conversations/" + other).body());
            assertTrue(stored.path("searches").isEmpty());
            assertTrue(stored.path("criteria").isNull() || stored.path("criteria").isMissingNode());

            var manual = json.createObjectNode().put("text", "Подберите поездку по форме.");
            var form = manual.putObject("form").put("originCityId", "RU:MOW").put("destinationCityId", "TR:IST")
                    .put("outboundDate", "2027-06-10").put("returnDate", "2027-06-17").put("adults", 2);
            form.putObject("budget").put("amount", 1200).put("currency", "USD");
            var resumed = post(owner, otherUrl, json.writeValueAsString(manual), csrf, UUID.randomUUID().toString());
            assertEquals("PROPOSE_SEARCH", json.readTree(resumed.body()).path("action").asString());
            assertEquals(2, fake.calls.get(), "manual form cannot call provider");

            fake.fail = false;
            fake.wrongBudget = true;
            var unsupported = post(owner, url, body, csrf, UUID.randomUUID().toString());
            assertEquals("MANUAL_MODE", json.readTree(unsupported.body()).path("action").asString());
            assertFalse(json.readTree(unsupported.body()).has("proposal"));
            var original = json.readTree(get(owner, "/conversations/" + conversation).body());
            assertEquals(0, new BigDecimal("1200").compareTo(
                    original.path("criteria").path("budget").path("amount").decimalValue()));
            assertTrue(original.path("searches").isEmpty());
            assertEquals(3, fake.calls.get());
        }
    }

    private String session(HttpClient browser) throws Exception {
        var me = get(browser, "/me");
        assertEquals(401, me.statusCode());
        return me.headers().firstValue("X-CSRF-Token").orElseThrow();
    }

    private String conversation(HttpClient browser, String csrf) throws Exception {
        var opened = post(browser, "/conversations", null, csrf, null);
        assertEquals(201, opened.statusCode(), opened::body);
        return json.readTree(opened.body()).path("id").asString();
    }

    private HttpResponse<String> get(HttpClient browser, String path) throws Exception {
        return browser.send(request("GET", path, null, null, null), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(HttpClient browser, String path, String body, String csrf, String key) throws Exception {
        return browser.send(request("POST", path, body, csrf, key), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String body, String csrf, String key) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(12)).method(method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) request.header("Content-Type", "application/json");
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        if (key != null) request.header("Idempotency-Key", key);
        return request.build();
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(2)).build();
    }
}
