package ru.tripmind.agent;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static ru.tripmind.agent.AgentDecision.*;
import static ru.tripmind.agent.AgentFailure.Kind.*;

class AiClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = "tripmind-synthetic-2026";
    private static final String F1 = "Из Москвы в Стамбул с 10 по 17 июня 2027 года, двое взрослых, бюджет 1 200 долларов, люблю историю";
    private static final String OUT = """
            {"action":"PROPOSE_SEARCH","criteriaPatch":{"originCityId":"RU:MOW","destinationCityId":"TR:IST",
             "outboundDate":"2027-06-10","returnDate":"2027-06-17","adults":2,
             "budget":{"amount":1200.00,"currency":"USD"},"stayTypes":["HOTEL","APARTMENT"],"interests":["история"]}}
            """;

    private static AgentInput input(String text) { return new AgentInput(text, null, null, null, List.of(), List.of(), List.of()); }

    @Test
    void deterministicF1FixtureAndClarificationsWithoutTransport() {
        AiClient client = new FixtureAiClient();
        assertF1(client.decide(input(F1)));
        var conflict = new AgentInput(F1, new CriteriaPatch(null,null,null,null,3,null,null,null,null,null,null),
                null, null, null, null, null);
        assertEquals(List.of("adults"), assertInstanceOf(Clarify.class, client.decide(conflict)).conflictingFields());
        var turkey = assertInstanceOf(Clarify.class, client.decide(input("в Турцию на неделю в июне")));
        assertTrue(turkey.missingFields().contains("outboundDate"));
        assertEquals(List.of(CityRole.DESTINATION), turkey.ambiguousCityRoles());
        assertEquals(List.of("dateToShift"), assertInstanceOf(Clarify.class, client.decide(input("А если на день позже?"))).missingFields());
        assertEquals(new Refuse(Reason.OUT_OF_SCOPE), client.decide(input("Напиши код на Java")));
    }

    @Test
    void strictDecoderRejectsUnknownFieldsActionsDuplicateKeysAndUnseenCardIds() {
        var decoder = new DecisionCodec(JSON);
        for (String invalid : List.of(
                "{\"action\":\"RUN_SEARCH\"}",
                "{\"action\":\"REFUSE\",\"reason\":\"OUT_OF_SCOPE\",\"reply\":\"text\"}",
                "{\"action\":\"REFUSE\",\"action\":\"CLARIFY\",\"missingFields\":[\"adults\"]}",
                "{\"action\":\"CLARIFY\"}",
                "{\"action\":\"PROPOSE_SEARCH\",\"criteriaPatch\":{\"adults\":null}}",
                "{\"action\":\"PROPOSE_SEARCH\",\"criteriaPatch\":{\"outboundDate\":\"2027-02-31\"}}",
                "{\"action\":\"PROPOSE_SEARCH\",\"criteriaPatch\":{\"budget\":{\"amount\":0,\"currency\":\"USD\"}}}",
                "{\"action\":\"REFUSE\",\"reason\":\"OUT_OF_SCOPE\"} {}",
                "{\"action\":\"CLARIFY\",\"missingFields\":[\"произвольный текст\"]}",
                "{\"action\":\"PROPOSE_WALK\",\"optionId\":\"7f35aee9-b9c9-4d1b-bc36-6ca3fa25c649\"}")) {
            assertEquals(INVALID_FORMAT, assertThrows(AgentFailure.class, () -> decoder.decode(invalid, input(F1))).kind());
        }
        UUID id = UUID.fromString("7f35aee9-b9c9-4d1b-bc36-6ca3fa25c649");
        var withVisible = new AgentInput(F1,null,null,id, null,
                List.of(new AgentInput.VisibleOption(id,null,null,null,null)), null);
        assertEquals(new ProposeWalk(id), decoder.decode("{\"action\":\"PROPOSE_WALK\",\"optionId\":\"" + id + "\"}", withVisible));
        assertEquals(new Compare(List.of(id), Focus.PRICE), decoder.decode(
                "{\"action\":\"COMPARE\",\"focus\":\"PRICE\",\"optionIds\":[\"" + id + "\"]}", withVisible));
    }

    @Test
    void loopbackValidEnvelopeF1ThenBadJsonTruncationAndHardBodyTimeout() throws Exception {
        var pool = Executors.newCachedThreadPool();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mode = new AtomicReference<>("valid");
        var observed = new AtomicReference<JsonNode>();
        var authorized = new AtomicReference<Boolean>(false);
        server.setExecutor(pool);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                authorized.set(("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && "POST".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getRawQuery() == null);
                observed.set(JSON.readTree(exchange.getRequestBody()));
                String selected = mode.get();
                byte[] bytes = switch (selected) {
                    case "invalid" -> envelope("текст вместо JSON " + TOKEN, "stop");
                    case "truncated" -> envelope(OUT, "length");
                    case "redirect" -> new byte[0];
                    default -> envelope(OUT, "stop");
                };
                if (selected.equals("redirect")) {
                    exchange.getResponseHeaders().set("Location", "/not-the-api");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                if (selected.equals("slow")) {
                    exchange.getResponseBody().write(bytes, 0, 1);
                    exchange.getResponseBody().flush();
                    try { Thread.sleep(2_000); } catch (InterruptedException ignored) { return; }
                    exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
                } else {
                    exchange.getResponseBody().write(bytes);
                }
            } catch (java.io.IOException expectedOnTimeout) {
                // Клиент намеренно отменяет соединение при задержке тела.
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            GigaChatAiClient client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL,
                    () -> TOKEN, Duration.ofMillis(600), JSON);
            var form = new CriteriaPatch(null,null,LocalDate.of(2027,6,10),null,null,null,null,null,null,null,null);
            assertF1(client.decide(new AgentInput(F1,form,null,null,null,null,null)));
            assertTrue(authorized.get());
            assertEquals(GigaChatAiClient.CANDIDATE_MODEL, observed.get().path("model").stringValue());
            assertEquals("json_schema", observed.get().path("response_format").path("type").stringValue());
            assertTrue(observed.get().path("response_format").path("strict").booleanValue());
            JsonNode context = JSON.readTree(observed.get().path("messages").get(1).path("content").stringValue());
            assertEquals(F1, context.path("text").stringValue());
            assertEquals("2027-06-10", context.path("form").path("outboundDate").stringValue());
            assertFalse(observed.get().toString().contains(TOKEN));
            assertFalse(observed.get().has("tools"));
            assertFalse(observed.get().has("functions"));

            mode.set("invalid");
            AgentFailure bad = assertThrows(AgentFailure.class, () -> client.decide(input(F1)));
            assertEquals(INVALID_FORMAT, bad.kind());
            assertNull(bad.getCause());
            assertFalse(bad.toString().contains(TOKEN));
            mode.set("truncated");
            assertEquals(INVALID_FORMAT, assertThrows(AgentFailure.class, () -> client.decide(input(F1))).kind());
            mode.set("redirect");
            assertEquals(PROVIDER_UNAVAILABLE, assertThrows(AgentFailure.class, () -> client.decide(input(F1))).kind());
            mode.set("slow");
            long began = System.nanoTime();
            assertEquals(TIMEOUT, assertThrows(AgentFailure.class, () -> client.decide(input(F1))).kind());
            assertTrue(Duration.ofNanos(System.nanoTime() - began).compareTo(Duration.ofMillis(1_500)) < 0);
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void conversationalTransportRequiresTypedIntentAndDoesNotAuthorizeAnyAction() throws Exception {
        var response = new AtomicReference<>("""
                {"intent":"TRAVEL","criteriaPatch":{"destinationText":"Вьетнам","adults":1},"questions":[]}
                """);
        var wire = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                wire.set(JSON.readTree(exchange.getRequestBody()));
                byte[] bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL,
                    () -> TOKEN, Duration.ofSeconds(2), JSON);
            var request = input("Хочу во Вьетнам на Новый год один");
            var patch = assertInstanceOf(ChangeCriteria.class, client.extract(request)).criteriaPatch();
            assertEquals("Вьетнам", patch.destinationText());
            assertEquals(1, patch.adults());
            assertNull(patch.outboundDate());
            assertTrue(wire.get().path("response_format").path("schema").path("properties").has("intent"));
            var required = wire.get().path("response_format").path("schema").path("required");
            assertEquals(6, required.size());
            assertTrue(required.toString().contains("slots"));
            assertTrue(wire.get().path("messages").get(0).path("content").asString().contains("Стокгольм"));
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{"stayTypes":["HOTEL","APARTMENT"]},"questions":[],
                     "dialogueQuestions":[{"field":"budget","text":"Какую сумму хотите потратить?"}],
                     "conversationalText":"Понял, рассмотрим оба типа жилья.",
                     "destinationRecommendation":{"city":"Мехико","reason":"Подойдёт для знакомства с культурой страны."},
                     "evidence":{"stayTypes":"оба варианта","destinationRecommendation":"на твой вкус",
                                 "budget":"придуманная сумма"}}
                    """);
            var contextual = new AgentInput("оба варианта, город на твой вкус", null, null, null,
                    List.of(new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT, "Отели или квартиры?")),
                    List.of(), List.of(), new AgentInput.RecommendationContext("Мексика", "Мехико", AgentInput.RecommendationStatus.PENDING));
            var change = assertInstanceOf(ChangeCriteria.class, client.extract(contextual));
            assertEquals(2, change.criteriaPatch().stayTypes().size());
            assertEquals("Мехико", change.destinationRecommendation().city());
            assertEquals("Подойдёт для знакомства с культурой страны.", change.destinationRecommendation().reason());
            assertEquals("Понял, рассмотрим оба типа жилья.", change.conversationalText());
            var typedContext = JSON.readTree(wire.get().path("messages").get(1).path("content").asString());
            assertEquals("PENDING", typedContext.path("recommendationContext").path("status").asString());
            assertEquals("Мехико", typedContext.path("recommendationContext").path("city").asString());
            assertEquals("оба варианта", change.evidence().get("stayTypes"));
            assertEquals("на твой вкус", change.evidence().get("destinationRecommendation"));
            assertFalse(change.evidence().containsKey("budget"));
            assertEquals("budget", change.dialogueQuestions().getFirst().field());
            assertTrue(wire.get().path("messages").get(1).path("content").asString().contains("Отели или квартиры?"));
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{},"questions":[],
                     "dialogueQuestions":[{"field":"outboundDate","text":"Когда удобнее вылететь?"}],
                     "destinationRecommendation":{"city":"","reason":""},"evidence":{},
                     "conversationalText":"Хорошо, продолжим планирование."}
                    """);
            var followUp = new AgentInput("Подходит", null, null, null, List.of(),
                    List.of(), List.of(), new AgentInput.RecommendationContext("Мексика", "Мехико",
                    AgentInput.RecommendationStatus.UNVERIFIED));
            change = assertInstanceOf(ChangeCriteria.class, client.extract(followUp));
            assertNull(change.destinationRecommendation());
            assertEquals("Хорошо, продолжим планирование.", change.conversationalText());
            assertEquals("outboundDate", change.dialogueQuestions().getFirst().field());
            assertEquals("UNVERIFIED", JSON.readTree(wire.get().path("messages").get(1).path("content").asString())
                    .path("recommendationContext").path("status").asString());
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{},"questions":[],
                     "dialogueQuestions":[{"field":"budget","text":"Откройте https://example.com?"}],
                     "conversationalText":"Билеты подтверждены.",
                     "destinationRecommendation":{"city":"Мехико","reason":"Забронировал за 100 рублей"}}
                    """);
            change = assertInstanceOf(ChangeCriteria.class, client.extract(contextual));
            assertTrue(change.dialogueQuestions().isEmpty());
            assertNull(change.conversationalText());
            assertEquals("Мехико", change.destinationRecommendation().city());
            assertEquals("один из вариантов поездки в выбранную страну", change.destinationRecommendation().reason());
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{},"questions":[],"dialogueQuestions":[],
                     "destinationRecommendation":{"city":"","reason":""},"evidence":{}}
                    """);
            change = assertInstanceOf(ChangeCriteria.class, client.extract(contextual));
            assertNull(change.destinationRecommendation());
            assertNull(change.conversationalText());
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{},"questions":[],
                     "destinationRecommendation":{"city":"https://example.com","reason":"Причина"}}
                    """);
            change = assertInstanceOf(ChangeCriteria.class, client.extract(contextual));
            assertNull(change.destinationRecommendation());
            response.set("""
                    {"intent":"OUT_OF_SCOPE","criteriaPatch":{},"questions":[]}
                    """);
            assertInstanceOf(Refuse.class, client.extract(request));
            response.set("""
                    {"intent":"UNSURE","criteriaPatch":{},"questions":[]}
                    """);
            assertInstanceOf(Clarify.class, client.extract(request));
            response.set("""
                    {"intent":"OUT_OF_SCOPE","criteriaPatch":{"adults":9},"questions":[]}
                    """);
            assertEquals(INVALID_FORMAT, assertThrows(AgentFailure.class, () -> client.extract(request)).kind());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modelFirstSemanticIntentDateAndAdviceRoundTrip() throws Exception {
        var response = new AtomicReference<>(pairedResponse("TRAVEL","PLANNING","Отличная идея!", """
                {"destinationText":{"value":"Швеция","evidence":"в Швецию"},
                 "destinationIntent":{"value":"SELECT","evidence":"в Швецию"},
                 "durationNights":{"value":14,"evidence":"на 2 недели"},
                 "adults":{"value":1,"evidence":"один"}}
                """));
        var wire = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                wire.set(JSON.readTree(exchange.getRequestBody()));
                byte[] bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL,
                    () -> TOKEN, Duration.ofSeconds(2), JSON);
            var today = LocalDate.of(2026,12,22);
            String first = "Хочу в Швецию на 2 недели один";
            var request = new AgentInput(first, null, null, null, List.of(), List.of(), List.of(), null, today);
            var result = assertInstanceOf(ChangeCriteria.class, client.extract(request));
            assertEquals(DestinationIntent.SELECT, result.destinationIntent());
            assertEquals(14, result.criteriaPatch().durationNights());
            assertEquals(1, result.criteriaPatch().adults());
            assertEquals("один", result.evidence().get("adults"));
            assertFalse(result.dialogueQuestions().stream().anyMatch(q -> q.field().equals("adults")));
            var slotSchema = wire.get().path("response_format").path("schema").path("properties").path("slots");
            assertEquals(11, slotSchema.path("required").size());
            assertTrue(slotSchema.path("required").toString().contains("adults"));
            assertTrue(slotSchema.path("required").toString().contains("durationNights"));
            assertFalse(wire.get().path("response_format").path("schema").path("properties").has("criteriaPatch"));
            assertFalse(wire.get().path("response_format").path("schema").path("properties").has("evidence"));
            for (var slot : slotSchema.path("properties").properties()) {
                assertEquals(2, slot.getValue().path("required").size());
                assertTrue(slot.getValue().path("required").toString().contains("value"));
                assertTrue(slot.getValue().path("required").toString().contains("evidence"));
            }
            assertTrue(slotSchema.path("properties").path("adults").path("properties").path("value")
                    .path("description").asString().contains("Один путешественник = 1"));
            assertEquals("2026-12-22", JSON.readTree(wire.get().path("messages").get(1).path("content").asString())
                    .path("referenceDate").asString());

            response.set(pairedResponse("TRAVEL","PLANNING","Хорошо, выберем направление.", """
                    {"originText":{"value":"Москва","evidence":"из Москвы"},
                     "outboundDate":{"value":"2026-12-29","evidence":"29 декабря"},
                     "destinationIntent":{"value":"DELEGATE","evidence":"Город в швеции выбери сам"},
                     "destinationRecommendation":{"value":{"city":"Стокгольм","reason":"Подходит для музеев и прогулок."},
                         "evidence":"Город в швеции выбери сам"}}
                    """));
            var draft = result.criteriaPatch();
            String second = "Город в швеции выбери сам. Вылетаю из Москвы. хочу вылететь 29 декабря";
            var follow = new AgentInput(second, null, draft, null, List.of(new AgentInput.PriorMessage(AgentInput.Role.USER,first),
                    new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT,"Какой город и откуда вылетаете?")),
                    List.of(), List.of(), null, today);
            result = assertInstanceOf(ChangeCriteria.class, client.extract(follow));
            assertEquals(DestinationIntent.DELEGATE, result.destinationIntent());
            assertEquals("Стокгольм", result.destinationRecommendation().city());
            assertEquals("Москва", result.criteriaPatch().originText());
            assertEquals(LocalDate.of(2026,12,29), result.criteriaPatch().outboundDate());
            assertNull(result.criteriaPatch().returnDate());
            assertNull(result.criteriaPatch().adults());
            assertFalse(result.evidence().containsKey("adults"));
            assertEquals("Город в швеции выбери сам", result.evidence().get("destinationIntent"));
            var context = JSON.readTree(wire.get().path("messages").get(1).path("content").asString());
            assertEquals(14, context.path("confirmedCriteria").path("durationNights").asInt());
            assertEquals(first, context.path("recentMessages").get(0).path("text").asString());

            response.set(pairedResponse("TRAVEL","ADVICE","В Стокгольме можно провести 3 дня за музеями и прогулками по островам.", "{}"));
            var advice = new AgentInput("Почему Стокгольм?",null,draft,null,List.of(),List.of(),List.of(),
                    new AgentInput.RecommendationContext("Швеция","Стокгольм",AgentInput.RecommendationStatus.UNVERIFIED),today);
            result = assertInstanceOf(ChangeCriteria.class, client.extract(advice));
            assertEquals(DialogueMode.ADVICE,result.dialogueMode());
            assertEquals(DestinationIntent.KEEP,result.destinationIntent());
            assertTrue(result.conversationalText().contains("3 дня"));
            assertNull(result.criteriaPatch().destinationText());
            assertTrue(result.dialogueQuestions().isEmpty());

            response.set("""
                    {"intent":"TRAVEL","dialogueMode":"ADVICE","destinationIntent":"KEEP","criteriaPatch":{"adults":2},
                     "questions":[],"dialogueQuestions":[],"destinationRecommendation":{"city":"","reason":""},
                     "evidence":{},"conversationalText":"Билеты есть."}
                    """);
            assertEquals(INVALID_FORMAT, assertThrows(AgentFailure.class, () -> client.extract(advice)).kind());
            response.set("""
                    {"intent":"TRAVEL","dialogueMode":"PLANNING","destinationIntent":"DECLINE","criteriaPatch":{},
                     "questions":[],"dialogueQuestions":[],"destinationRecommendation":{"city":"","reason":""},
                     "evidence":{"destinationIntent":"не выбирай город за меня"},"conversationalText":"Хорошо, выбор оставим вам."}
                    """);
            result = assertInstanceOf(ChangeCriteria.class, client.extract(input("не выбирай город за меня")));
            assertEquals(DestinationIntent.DECLINE,result.destinationIntent());
            assertNull(result.destinationRecommendation());
        } finally { server.stop(0); }
    }

    private static String pairedResponse(String intent, String mode, String text, String overrides) {
        var slots = (tools.jackson.databind.node.ObjectNode) JSON.readTree("""
                {"originText":{"value":"","evidence":""},"destinationText":{"value":"","evidence":""},
                 "outboundDate":{"value":"","evidence":""},"returnDate":{"value":"","evidence":""},
                 "durationNights":{"value":0,"evidence":""},"adults":{"value":0,"evidence":""},
                 "budget":{"value":{"amount":0,"currency":""},"evidence":""},
                 "stayTypes":{"value":[],"evidence":""},"interests":{"value":[],"evidence":""},
                 "destinationIntent":{"value":"KEEP","evidence":""},
                 "destinationRecommendation":{"value":{"city":"","reason":""},"evidence":""}}
                """);
        for (var field : JSON.readTree(overrides).properties()) slots.set(field.getKey(), field.getValue());
        var result = JSON.createObjectNode().put("intent",intent).put("dialogueMode",mode).put("conversationalText",text);
        result.set("slots",slots);
        result.putArray("questions");
        result.putArray("dialogueQuestions");
        return result.toString();
    }

    @Test
    void functionCallingSendsRecentHistoryAndAcceptsOnlyNamedFunction() throws Exception {
        var request = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                request.set(JSON.readTree(exchange.getRequestBody()));
                var response = JSON.createObjectNode();
                var choice = response.putArray("choices").addObject().put("finish_reason", "function_call");
                var message = choice.putObject("message").put("role", "assistant");
                message.putObject("function_call").put("name", "plan_trip_turn")
                        .set("arguments", JSON.readTree(pairedResponse("TRAVEL", "PLANNING", "Понял.",
                                "{\"durationNights\":{\"value\":7,\"evidence\":\"на неделю\"}}")));
                byte[] bytes = response.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL,
                    () -> TOKEN, Duration.ofSeconds(2), JSON);
            var context = new AgentInput("Из Москвы в Стамбул на неделю", null, null, null,
                    List.of(new AgentInput.PriorMessage(AgentInput.Role.USER, "Хочу отдохнуть"),
                            new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT, "Куда поедем?")),
                    List.of(), List.of());
            var decision = assertInstanceOf(ChangeCriteria.class, client.extractWithFunctions(context));
            assertEquals(7, decision.criteriaPatch().durationNights());
            assertEquals("plan_trip_turn", request.get().path("function_call").path("name").asString());
            assertEquals("plan_trip_turn", request.get().path("functions").get(0).path("name").asString());
            assertEquals("user", request.get().path("messages").get(1).path("role").asString());
            assertEquals("assistant", request.get().path("messages").get(2).path("role").asString());
            assertEquals("user", request.get().path("messages").get(3).path("role").asString());
            assertFalse(request.get().has("response_format"));
        } finally { server.stop(0); }
    }

    @Test
    void pairedSlotsNeverTransferEvidenceBetweenDurationAndReturnDate() throws Exception {
        var response = new AtomicReference<>(pairedResponse("TRAVEL","PLANNING","", """
                {"durationNights":{"value":14,"evidence":"на 2 недели"},
                 "returnDate":{"value":"","evidence":""},
                 "adults":{"value":1,"evidence":"один"}}
                """));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                byte[] bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = new GigaChatAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions"),
                    GigaChatAiClient.CANDIDATE_MODEL, () -> TOKEN, Duration.ofSeconds(2), JSON);
            var request = input("на 2 недели один");
            var good = assertInstanceOf(ChangeCriteria.class, client.extract(request));
            assertEquals(14,good.criteriaPatch().durationNights());
            assertEquals("на 2 недели",good.evidence().get("durationNights"));
            assertNull(good.criteriaPatch().returnDate());
            assertFalse(good.evidence().containsKey("returnDate"));
            assertEquals(1, good.criteriaPatch().adults());

            // If even the paired model puts evidence into an empty return slot, it is discarded;
            // it cannot authorize the duration slot, or appear as evidence for a nonexistent date.
            response.set(pairedResponse("TRAVEL","PLANNING","", """
                    {"durationNights":{"value":14,"evidence":""},
                     "returnDate":{"value":"","evidence":"на 2 недели"}}
                    """));
            var unpaired = assertInstanceOf(ChangeCriteria.class, client.extract(request));
            assertNull(unpaired.criteriaPatch().durationNights());
            assertFalse(unpaired.evidence().containsKey("durationNights"));
            assertFalse(unpaired.evidence().containsKey("returnDate"));
            assertNull(unpaired.criteriaPatch().returnDate());

            response.set(pairedResponse("OUT_OF_SCOPE","PLANNING","","{}"));
            assertInstanceOf(Refuse.class,client.extract(input("Напиши код на Java")));
            response.set(pairedResponse("TRAVEL","ADVICE","Лучше оставить время на музеи.","{}"));
            assertEquals("Лучше оставить время на музеи.",assertInstanceOf(ChangeCriteria.class,client.extract(request)).conversationalText());

            // Parallel legacy maps are forbidden when paired slots are present.
            var mixed = (tools.jackson.databind.node.ObjectNode) JSON.readTree(response.get());
            mixed.putObject("evidence").put("durationNights","на 2 недели");
            response.set(mixed.toString());
            assertEquals(INVALID_FORMAT,assertThrows(AgentFailure.class,() -> client.extract(request)).kind());
            response.set(pairedResponse("TRAVEL","PLANNING","", """
                    {"durationNights":{"value":14,"evidence":"на 2 недели","unexpected":"extra"}}
                    """));
            var malformed = assertInstanceOf(ChangeCriteria.class,client.extract(request));
            assertNull(malformed.criteriaPatch().durationNights());
            assertTrue(malformed.rejectedFields().contains("durationNights"));

            String second = "Город в швеции выбери сам. Вылетаю из Москвы. хочу вылететь 29 декабря";
            var draft = new CriteriaPatch(null,null,null,null,1,null,null,null,null,"Швеция",14);
            var follow = new AgentInput(second,null,draft,null,List.of(),List.of(),List.of(),null,LocalDate.of(2026,12,22));
            var partial = (tools.jackson.databind.node.ObjectNode) JSON.readTree(pairedResponse("TRAVEL","PLANNING","Продолжим планирование.", """
                    {"originText":{"value":"Москва","evidence":"из Москвы"},
                     "outboundDate":{"value":"2026-12-29","evidence":"29 декабря"},
                     "destinationText":{"value":"Швеция","evidence":"в швеции"},
                     "destinationIntent":{"value":"DELEGATE","evidence":"Город в швеции выбери сам"},
                     "destinationRecommendation":{"value":{"city":123,"reason":"invalid shape"},"evidence":"Город в швеции выбери сам"},
                     "adults":{"value":1,"evidence":""},
                     "returnDate":{"value":"2027-02-31","evidence":"29 декабря"},
                     "durationNights":{"value":"14","evidence":"29 декабря"},
                     "budget":{"value":{"amount":-1,"currency":"RUB"},"evidence":"из Москвы"},
                     "stayTypes":{"value":["UNKNOWN"],"evidence":"invented evidence"},
                     "unknown":{"value":"ignored","evidence":"ignored"}}
                    """));
            var qs = partial.putArray("dialogueQuestions");
            qs.addObject().put("field","budget").put("text","Какой бюджет?");
            qs.addObject().put("field","unknown").put("text","Ложный вопрос?");
            qs.add(7);
            qs.addObject().put("field","stayTypes").put("text","Откройте https://example.com?");
            partial.putObject("questions").put("invalid","shape");
            response.set(partial.toString());
            var progress = assertInstanceOf(ChangeCriteria.class,client.extract(follow));
            assertEquals("Москва",progress.criteriaPatch().originText());
            assertEquals(LocalDate.of(2026,12,29),progress.criteriaPatch().outboundDate());
            assertNull(progress.criteriaPatch().returnDate());
            assertNull(progress.criteriaPatch().adults());
            assertNull(progress.criteriaPatch().durationNights());
            assertNull(progress.criteriaPatch().destinationText());
            assertNull(progress.destinationRecommendation());
            assertEquals(DestinationIntent.DELEGATE,progress.destinationIntent());
            assertFalse(progress.rejectedFields().contains("adults"));
            assertFalse(progress.rejectedFields().contains("destinationText"));
            assertTrue(progress.rejectedFields().containsAll(java.util.Set.of("returnDate","durationNights","budget","destinationRecommendation")));
            assertFalse(progress.rejectedFields().contains("stayTypes"), "nonliteral model evidence cannot create a user conflict");
            assertEquals("Продолжим планирование.",progress.conversationalText());
            assertEquals(List.of(new DialogueQuestion("budget","Какой бюджет?")),progress.dialogueQuestions());
            partial.put("dialogueMode","UNKNOWN_MODE");
            response.set(partial.toString());
            var safe = assertInstanceOf(ChangeCriteria.class,client.extract(follow));
            assertNull(safe.criteriaPatch().originText());
            assertEquals(DialogueMode.ADVICE,safe.dialogueMode());
            assertEquals("Продолжим планирование.",safe.conversationalText());
        } finally { server.stop(0); }
    }

    @Test
    void groundedUpdatesAndHistoricalEchoesAreDifferentInSingaporeDialogue() throws Exception {
        var response = new AtomicReference<>(pairedResponse("TRAVEL","PLANNING","Отлично, уточните бюджет и жильё.", """
                {"originText":{"value":"Москва","evidence":"из Москвы"},
                 "destinationText":{"value":"Сингапур","evidence":"в Сингапур"},
                 "destinationIntent":{"value":"SELECT","evidence":"в Сингапур"},
                 "outboundDate":{"value":"2027-01-05","evidence":"5 января"},
                 "durationNights":{"value":14,"evidence":"на 2 недели"},
                 "adults":{"value":1,"evidence":"буду 1"}}
                """));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                byte[] bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = new GigaChatAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions"),
                    GigaChatAiClient.CANDIDATE_MODEL, () -> TOKEN, Duration.ofSeconds(2), JSON);
            var current = new AgentInput("Планирую полететь уже 5 января на 2 недели, буду 1. сингапур и так город.",
                    null,new CriteriaPatch("RU:MOW","SG:SIN",null,null,null,null,null,null,null,null,null),
                    null,List.of(new AgentInput.PriorMessage(AgentInput.Role.USER,"Хочу полететь из Москвы в Сингапур")),
                    List.of(),List.of(),null,LocalDate.of(2026,12,30));
            var result = assertInstanceOf(ChangeCriteria.class,client.extract(current));
            assertEquals(LocalDate.of(2027,1,5),result.criteriaPatch().outboundDate());
            assertEquals(14,result.criteriaPatch().durationNights());
            assertEquals(1,result.criteriaPatch().adults());
            assertNull(result.criteriaPatch().originText());
            assertNull(result.criteriaPatch().destinationText());
            assertTrue(result.rejectedFields().isEmpty());
            assertNull(result.conversationalText(), "planning prose cannot duplicate clarification questions");

            response.set(pairedResponse("TRAVEL","PLANNING","Понял, сохраняем дату.", """
                    {"originText":{"value":"Москва","evidence":"из Москвы"},
                     "destinationText":{"value":"Сингапур","evidence":"в Сингапур"},
                     "destinationIntent":{"value":"SELECT","evidence":"в Сингапур"},
                     "outboundDate":{"value":"2027-01-05","evidence":"5 января"},
                     "durationNights":{"value":14,"evidence":"на 2 недели"},
                     "adults":{"value":1,"evidence":"буду 1"},
                     "budget":{"value":{"amount":1000,"currency":"USD"},"evidence":"тысяча долларов"}}
                    """));
            var known = new CriteriaPatch("RU:MOW","SG:SIN",LocalDate.of(2027,1,5),null,1,null,null,null,null,null,14);
            var repeated = new AgentInput("хочу полететь 5 января",null,known,null,List.of(),List.of(),List.of(),
                    null,LocalDate.of(2026,12,30));
            result = assertInstanceOf(ChangeCriteria.class,client.extract(repeated));
            assertEquals(LocalDate.of(2027,1,5),result.criteriaPatch().outboundDate());
            assertNull(result.criteriaPatch().adults());
            assertNull(result.criteriaPatch().durationNights());
            assertTrue(result.rejectedFields().isEmpty());
            assertEquals("Понял, сохраняем дату.",result.conversationalText());
            response.set(pairedResponse("TRAVEL","PLANNING","Продолжим.", """
                    {"adults":{"value":12,"evidence":"теперь нас 12"},
                     "durationNights":{"value":"bad type","evidence":"на 2 недели"},
                     "originText":{"value":"https://bad","evidence":"из Москвы"}}
                    """));
            var changed = new AgentInput("теперь нас 12",null,known,null,List.of(),List.of(),List.of(),null,LocalDate.of(2026,12,30));
            result = assertInstanceOf(ChangeCriteria.class,client.extract(changed));
            assertEquals(java.util.Set.of("adults"),result.rejectedFields());
            assertEquals("теперь нас 12",result.evidence().get("adults"));
            assertFalse(result.evidence().containsKey("durationNights"));
            assertNull(result.criteriaPatch().adults());
            response.set(pairedResponse("TRAVEL","ADVICE","Для Сингапура советую выделить 3 дня на город.", "{}"));
            assertTrue(assertInstanceOf(ChangeCriteria.class,client.extract(repeated)).conversationalText().contains("3 дня"));
        } finally { server.stop(0); }
    }

    @Test
    void modelMarksAdultPatchAndEvidenceWithoutLoggingValuesOrInferringMissingOnes() throws Exception {
        var response = new AtomicReference<>("""
                {"intent":"TRAVEL","criteriaPatch":{"adults":1},"questions":[],"evidence":{"adults":"ОДИН"}}
                """);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                byte[] bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                ru.tripmind.integration.http.ProviderAttempt.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var client = new GigaChatAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions"),
                    GigaChatAiClient.CANDIDATE_MODEL, () -> TOKEN, Duration.ofSeconds(2), JSON);
            var req = input("Хочу в Швецию на 2 недели один");
            var good = assertInstanceOf(ChangeCriteria.class, client.extract(req));
            assertEquals("ОДИН", good.evidence().get("adults"));
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{"adults":1},"questions":[],"evidence":{"adults":"двое"}}
                    """);
            assertFalse(assertInstanceOf(ChangeCriteria.class, client.extract(req)).evidence().containsKey("adults"));
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{"adults":0},"questions":[],"evidence":{"adults":""}}
                    """);
            assertNull(assertInstanceOf(ChangeCriteria.class, client.extract(req)).criteriaPatch().adults());
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{"adults":2},"questions":[],"evidence":{"adults":"нас  двое"}}
                    """);
            assertEquals("нас  двое", assertInstanceOf(ChangeCriteria.class, client.extract(input("нас двое")))
                    .evidence().get("adults"));
            response.set("""
                    {"intent":"TRAVEL","criteriaPatch":{},"questions":[],"evidence":{}}
                    """);
            assertNull(assertInstanceOf(ChangeCriteria.class, client.extract(req)).criteriaPatch().adults());
            var adultMarkers = events.list.stream().map(e -> e.getFormattedMessage())
                    .filter(value -> value.startsWith("PROVIDER_ATTEMPT GIGACHAT_ADULTS_")).toList();
            assertEquals(ru.tripmind.integration.http.ProviderAttempt.enabled() ? List.of(
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_WIRE_SPECIFIED 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_PATCH_PRESENT 1", "PROVIDER_ATTEMPT GIGACHAT_ADULTS_EVIDENCE_VALID 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_WIRE_SPECIFIED 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_PATCH_PRESENT 1", "PROVIDER_ATTEMPT GIGACHAT_ADULTS_EVIDENCE_REJECTED 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_WIRE_UNKNOWN 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_PATCH_ABSENT 1", "PROVIDER_ATTEMPT GIGACHAT_ADULTS_EVIDENCE_ABSENT 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_WIRE_SPECIFIED 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_PATCH_PRESENT 1", "PROVIDER_ATTEMPT GIGACHAT_ADULTS_EVIDENCE_VALID 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_WIRE_OMITTED 1",
                    "PROVIDER_ATTEMPT GIGACHAT_ADULTS_PATCH_ABSENT 1", "PROVIDER_ATTEMPT GIGACHAT_ADULTS_EVIDENCE_ABSENT 1") : List.of(),
                    adultMarkers);
            assertTrue(events.list.stream().map(e -> e.getFormattedMessage()).allMatch(
                    value -> value.matches("PROVIDER_ATTEMPT [A-Z_]+ 1")));
        } finally {
            logger.detachAppender(events);
            events.stop();
            server.stop(0);
        }
    }

    @Test
    void dialogueUsesSeparateWholeResponseDeadline() throws Exception {
        var pool = Executors.newCachedThreadPool();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                boolean dialogue = request.path("response_format").path("schema").path("properties").has("intent");
                byte[] bytes = envelope(dialogue
                        ? "{\"intent\":\"TRAVEL\",\"criteriaPatch\":{},\"questions\":[]}"
                        : OUT, "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes, 0, 1);
                exchange.getResponseBody().flush();
                try { Thread.sleep(850); } catch (InterruptedException interrupted) { return; }
                exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
            } catch (java.io.IOException expectedOnTimeout) {
                // The ordinary request has a shorter deadline than the delayed response.
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL, () -> TOKEN,
                    Duration.ofMillis(400), Duration.ofSeconds(2), JSON);
            assertEquals(TIMEOUT, assertThrows(AgentFailure.class, () -> client.decide(input(F1))).kind());
            assertInstanceOf(ChangeCriteria.class, client.extract(input("В Мексику один")));
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void preparedVerificationSendsOnlyTypedDraftAndRejectsPartialOrExtraneousOutput() throws Exception {
        var response = new AtomicReference<>(OUT);
        var wire = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                wire.set(JSON.readTree(exchange.getRequestBody()));
                var bytes = envelope(response.get(), "stop");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var client = new GigaChatAiClient(endpoint, GigaChatAiClient.CANDIDATE_MODEL,
                    () -> TOKEN, Duration.ofSeconds(2), JSON);
            var draft = assertInstanceOf(ProposeSearch.class, new DecisionCodec(JSON).decode(OUT, input(F1))).criteriaPatch();
            var prepared = new AgentInput("private raw text", draft, null, null,
                    List.of(new AgentInput.PriorMessage(AgentInput.Role.USER, "private history")), null, null);
            assertF1(client.verifyPrepared(prepared));
            var body = wire.get();
            var context = JSON.readTree(body.path("messages").get(1).path("content").stringValue());
            assertEquals(2, context.path("form").path("adults").intValue());
            assertEquals("2027-06-10", context.path("form").path("outboundDate").stringValue());
            assertFalse(body.toString().contains("private"));
            assertFalse(body.toString().contains(TOKEN));
            var schema = body.path("response_format").path("schema");
            var patch = schema.path("properties").path("criteriaPatch");
            assertFalse(schema.path("additionalProperties").booleanValue());
            assertFalse(patch.path("additionalProperties").booleanValue());
            assertEquals(JSON.readTree("[\"originCityId\",\"destinationCityId\",\"outboundDate\",\"returnDate\",\"adults\",\"budget\",\"interests\"]"),
                    patch.path("required"));
            assertFalse(patch.path("properties").has("destinationText"));
            assertFalse(patch.path("properties").has("durationNights"));
            for (String invalid : List.of(OUT.replace("\"adults\":2,", ""),
                    OUT.replace("\"adults\":2", "\"adults\":2,\"durationNights\":7"),
                    OUT.replace("\"adults\":2", "\"adults\":2,\"destinationText\":\"private\""),
                    OUT.replace("PROPOSE_SEARCH", "CHANGE_CRITERIA"))) {
                response.set(invalid);
                assertEquals(INVALID_FORMAT, assertThrows(AgentFailure.class, () -> client.verifyPrepared(prepared)).kind());
            }
            response.set(OUT.replace("\"adults\":2", "\"adults\":3"));
            assertEquals(3, assertInstanceOf(ProposeSearch.class, client.verifyPrepared(prepared)).criteriaPatch().adults());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void noCredentialsDoesNotStartTransportAndDoesNotExposeSupplierError() {
        var client = new GigaChatAiClient(GigaChatAiClient.CANDIDATE_MODEL,
                () -> { throw new NoSuchElementException(TOKEN); }, GigaChatAiClient.DEFAULT_TIMEOUT, JSON);
        AgentFailure failure = assertThrows(AgentFailure.class, () -> client.decide(input(F1)));
        assertEquals(CREDENTIALS_UNAVAILABLE, failure.kind());
        assertFalse(failure.toString().contains(TOKEN));
        assertNull(failure.getCause());
    }

    private static byte[] envelope(String content, String finishReason) {
        var result = JSON.createObjectNode();
        result.putArray("choices").addObject().put("finish_reason", finishReason)
                .putObject("message").put("role", "assistant").put("content", content);
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void assertF1(AgentDecision decision) {
        CriteriaPatch patch = assertInstanceOf(ProposeSearch.class, decision).criteriaPatch();
        assertEquals("RU:MOW", patch.originCityId());
        assertEquals("TR:IST", patch.destinationCityId());
        assertEquals(LocalDate.of(2027, 6, 10), patch.outboundDate());
        assertEquals(LocalDate.of(2027, 6, 17), patch.returnDate());
        assertEquals(2, patch.adults());
        assertEquals(0, new BigDecimal("1200").compareTo(patch.budget().amount()));
        assertEquals("USD", patch.budget().currency());
        assertEquals(List.of("история"), patch.interests());
    }
}
