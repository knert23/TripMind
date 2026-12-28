package ru.tripmind.agent;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GigaChatF1AuditTest {
    private static final String TEST_TOKEN = "synthetic-local-only-t35-token";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String VALID = """
            {"action":"PROPOSE_SEARCH","criteriaPatch":{"originCityId":"RU:MOW","destinationCityId":"TR:IST",
            "outboundDate":"2027-06-10","returnDate":"2027-06-17","adults":2,
            "budget":{"amount":1200,"currency":"USD"},"interests":["история"]}}
            """;

    @Test
    void noConsentOrTracingDoesNotEvenReadTheSecret() {
        for (String[] bad : new String[][]{ {}, {"--help"}, {GigaChatF1Audit.OPT_IN, "https://other.test"},
                {GigaChatF1Audit.OPT_IN, GigaChatF1Audit.OPT_IN} }) {
            var result = GigaChatF1Audit.run(bad, false, () -> fail("read token"), t -> fail("create transport"));
            assertEquals("NOT_AUTHORIZED", result.report().path("status").stringValue());
            assertEquals(0, result.report().path("clientInvocations").intValue());
        }
        var debug = GigaChatF1Audit.run(approved(), true, () -> fail("read token"), t -> fail("create transport"));
        assertEquals("UNSAFE_RUNTIME_LOGGING", debug.report().path("status").stringValue());
    }

    @Test
    void missingOrMalformedTokenDoesNotConstructTransportAndUnexpectedErrorsStayPrivate() {
        for (String token : new String[]{null, "short", "synthetic auth with spaces"}) {
            var result = GigaChatF1Audit.run(approved(), false, () -> token, t -> fail("create transport"));
            assertEquals("ACCESS_TOKEN_MISSING_OR_INVALID", result.report().path("status").stringValue());
            assertEquals(0, result.report().path("clientInvocations").intValue());
        }
        var failure = GigaChatF1Audit.run(approved(), false, () -> TEST_TOKEN, t -> input -> {
            throw new IllegalArgumentException("private response " + t);
        });
        assertEquals("AUDIT_FAILED", failure.report().path("status").stringValue());
        assertFalse(failure.report().toString().contains(TEST_TOKEN));
        assertFalse(failure.report().toString().contains("private response"));
    }

    @Test
    void realAdapterLoopbackSendsExactlyOneSyntheticMessageAndPrintsOnlyMatchedConstants() throws Exception {
        try (var stub = new Stub(VALID)) {
            var expected = GigaChatF1Audit.run(approved(), false, () -> TEST_TOKEN, stub::client);
            assertEquals(0, expected.exitCode());
            assertEquals("F1_VALIDATED", expected.report().path("status").stringValue());
            assertEquals("PROPOSE_SEARCH", expected.report().path("action").stringValue());
            assertEquals(1, stub.count.get());
            assertTrue(stub.synthetic.get());
            assertEquals("TR:IST", expected.report().path("criteria").path("destinationCityId").stringValue());
            assertEquals(2, expected.report().path("criteria").path("adults").intValue());
            assertFalse(expected.report().toString().contains(TEST_TOKEN));
            assertFalse(expected.report().toString().contains("private provider text"));
        }
    }

    @Test
    void malformedProviderOrWrongCriteriaAreNeverReEmitted() throws Exception {
        for (String answer : ListHolder.BAD) {
            try (var stub = new Stub(answer)) {
                var result = GigaChatF1Audit.run(approved(), false, () -> TEST_TOKEN, stub::client);
                assertEquals(1, stub.count.get());
                assertEquals(1, result.exitCode());
                assertFalse(result.report().has("criteria"));
                assertFalse(result.report().toString().contains(TEST_TOKEN));
                assertFalse(result.report().toString().contains("private provider text"));
                String expected = answer.startsWith("{") ? "F1_EXPECTATIONS_NOT_MET" : "INVALID_PROVIDER_FORMAT";
                assertEquals(expected, result.report().path("status").stringValue());
            }
        }
    }

    @Test
    void mismatchReportsOnlyTypedActionAndFixedLabels() {
        var patch = new CriteriaPatch(null, "private city", null, null, 77,
                new CriteriaPatch.Money(new java.math.BigDecimal("9999"), "EUR"), null,
                java.util.List.of("private interests"), null, null, null);
        var replan = new AgentDecision.Replan(java.util.UUID.randomUUID(), true,
                AgentDecision.Replacement.INBOUND_FLIGHT, AgentDecision.DepartureWindow.MORNING);
        var result = GigaChatF1Audit.run(approved(), false, () -> TEST_TOKEN,
                t -> input -> new AgentDecision.ProposeSearch(patch, replan));
        assertEquals("PROPOSE_SEARCH", result.report().path("action").stringValue());
        assertEquals(MAPPER.readTree("""
                ["ORIGIN_MISSING","DESTINATION_MISMATCH","OUTBOUND_MISSING","RETURN_MISSING",
                 "ADULTS_MISMATCH","BUDGET_CURRENCY_MISMATCH","BUDGET_AMOUNT_MISMATCH",
                 "INTERESTS_MISMATCH","REPLAN_UNEXPECTED"]
                """), result.report().path("mismatches"));
        assertEquals(MAPPER.readTree("""
                {"status":"F1_EXPECTATIONS_NOT_MET","requestedModel":"GigaChat-2-Max",
                 "clientInvocations":1,"action":"PROPOSE_SEARCH",
                 "mismatches":["ORIGIN_MISSING","DESTINATION_MISMATCH","OUTBOUND_MISSING","RETURN_MISSING",
                 "ADULTS_MISMATCH","BUDGET_CURRENCY_MISMATCH","BUDGET_AMOUNT_MISMATCH",
                 "INTERESTS_MISMATCH","REPLAN_UNEXPECTED"]}
                """), result.report());
    }

    private static String[] approved() { return new String[]{GigaChatF1Audit.OPT_IN}; }

    private static final class ListHolder {
        static final java.util.List<String> BAD = java.util.List.of(VALID.replace("1200", "9999"),
                """
                {"action":"PROPOSE_SEARCH","criteriaPatch":{"adults":2,"budget":{"amount":1200,"currency":"USD"}}}
                """,
                "private provider text " + TEST_TOKEN);
    }

    private static final class Stub implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger count = new AtomicInteger();
        private final AtomicBoolean synthetic = new AtomicBoolean();

        private Stub(String decision) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    count.incrementAndGet();
                    var body = MAPPER.readTree(exchange.getRequestBody());
                    var messages = body.path("messages");
                    var input = MAPPER.readTree(messages.get(1).path("content").stringValue());
                    var system = messages.get(0);
                    String prompt = system.path("content").stringValue();
                    synthetic.set("system".equals(system.path("role").stringValue())
                            && prompt.contains("все явно заданные")
                            && prompt.contains("cityCandidates") && prompt.contains("originCityId/destinationCityId")
                            && prompt.contains("YYYY-MM-DD") && prompt.contains("outboundDate и returnDate")
                            && prompt.contains("интересы запиши в interests")
                            && prompt.contains("необязательных stayTypes или interests")
                            && "POST".equals(exchange.getRequestMethod())
                            && exchange.getRequestURI().getRawQuery() == null
                            && ("Bearer " + TEST_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                            && messages.size() == 2 && "user".equals(messages.get(1).path("role").stringValue())
                            && input.path("text").stringValue().contains("1 200 долларов")
                            && input.path("recentMessages").isEmpty() && input.path("visibleOptions").isEmpty()
                            && input.path("cityCandidates").size() == 2 && !body.toString().contains(TEST_TOKEN));
                    var reply = MAPPER.createObjectNode().put("ignored", "private provider text");
                    reply.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                            .put("role", "assistant").put("content", decision);
                    byte[] bytes = MAPPER.writeValueAsBytes(reply);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
        }

        private AiClient client(String token) {
            return new GigaChatAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/v1/chat/completions"), GigaChatAiClient.CANDIDATE_MODEL, () -> token, Duration.ofSeconds(2), MAPPER);
        }

        @Override public void close() { server.stop(0); }
    }
}
