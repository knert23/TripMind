package ru.tripmind.integration.http;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ProviderRetryBudgetTest {
    @Test
    void retryAfterWaitsTwoSecondsInManagedTimeAndNeverRetriesAuthOrInvalidData() throws Exception {
        var nanos = new AtomicLong();
        var slept = new CopyOnWriteArrayList<Duration>();
        try (var stub = new Stub(nanos)) {
            var scope = new ProviderCallBudget(Duration.ofSeconds(8), 1, Duration.ofMillis(20),
                    nanos::get, delay -> { slept.add(delay); nanos.addAndGet(delay.toNanos()); });
            var success = scope.inScope(() -> stub.get("limited"));
            assertTrue(success.path("ok").asBoolean());
            assertEquals(2, stub.count("limited"));
            assertEquals(Duration.ofSeconds(2).toNanos(), stub.rateTimes.get(1) - stub.rateTimes.get(0));
            assertEquals(List.of(Duration.ofSeconds(2)), slept);
            assertEquals(ProviderFailure.Kind.HTTP_STATUS,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("auth"))).kind());
            assertEquals(ProviderFailure.Kind.HTTP_STATUS,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("bad"))).kind());
            assertEquals(ProviderFailure.Kind.INVALID_JSON,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("json"))).kind());
            assertEquals(1, stub.count("auth"));
            assertEquals(1, stub.count("bad"));
            assertEquals(1, stub.count("json"));
        }
    }

    @Test
    void repeated5xxAndReadTimeoutHaveAtMostTwoAttempts() throws Exception {
        try (var stub = new Stub(new AtomicLong())) {
            var scope = new ProviderCallBudget(Duration.ofSeconds(5), 1);
            assertEquals(ProviderFailure.Kind.UPSTREAM,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("broken"))).kind());
            assertEquals(2, stub.count("broken"));
            assertEquals(ProviderFailure.Kind.TIMEOUT,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("slow"))).kind());
            assertEquals(2, stub.count("slow"));
        }
    }

    @Test
    void sharedDeadlinePreventsRetryWhoseRetryAfterWouldNotFit() throws Exception {
        try (var stub = new Stub(new AtomicLong())) {
            var total = new AtomicLong();
            var scope = new ProviderCallBudget(Duration.ofMillis(900), 1, Duration.ofMillis(100), total::get,
                    delay -> fail("Нельзя ждать после срока поиска"));
            assertEquals(ProviderFailure.Kind.RATE_LIMIT,
                    assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("limited"))).kind());
            assertEquals(1, stub.count("limited"));
        }
    }

    @Test
    void blockedBodyCannotConsumeATotalBudgetTwiceOrStartTheNextStep() throws Exception {
        try (var stub = new Stub(new AtomicLong(), Duration.ofSeconds(3))) {
            var scope = new ProviderCallBudget(Duration.ofMillis(220), 1);
            var expired = assertTimeoutPreemptively(Duration.ofSeconds(1),
                    () -> assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("slow"))));
            assertEquals(ProviderFailure.Kind.TIMEOUT, expired.kind());
            assertEquals(1, stub.count("slow"));
            assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.get("auth")));
            assertEquals(0, stub.count("auth"));
        }
    }

    @Test
    void individualTravelRequestsCanWaitIndependentlyWithinOneWholeSearch() throws Exception {
        try (var stub = new Stub(new AtomicLong(), Duration.ofMillis(160), SearchApiProcessCap.from("5"), Duration.ofMillis(800))) {
            var scope = new ProviderCallBudget(Duration.ofSeconds(3), 0);
            for (String engine : List.of("google_flights", "google_flights", "google_hotels", "airbnb")) {
                assertTrue(scope.inScope(() -> stub.http.get(List.of("slow-headers"), Map.of("engine", engine))).isObject());
            }
            assertEquals(4, stub.count("slow-headers"));
            assertEquals(ProviderFailure.Kind.TIMEOUT, assertThrows(ProviderFailure.class,
                    () -> scope.inScope(() -> stub.http.get(List.of("slow-headers"),
                            Map.of("engine", "google_flights_location_search")))).kind());
            assertEquals(5, stub.count("slow-headers"));
        }
    }

    @Test
    void perAttemptDeadlineDoesNotResetWholeSearchBudgetOrRetrySlowStreamingBody() throws Exception {
        try (var stub = new Stub(new AtomicLong(), Duration.ofMillis(170), SearchApiProcessCap.from("5"))) {
            var scope = new ProviderCallBudget(Duration.ofSeconds(4), 0);
            var failed = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertThrows(ProviderFailure.class,
                    () -> scope.inScope(() -> stub.http.get(List.of("streaming"), Map.of("engine", "google_hotels")))));
            assertEquals(ProviderFailure.Kind.TIMEOUT, failed.kind());
            assertEquals(1, stub.count("streaming"));
            assertTrue(scope.remaining().compareTo(Duration.ofSeconds(2)) > 0);
            assertTrue(scope.inScope(() -> stub.http.get(List.of("ok"), Map.of("engine", "airbnb"))).path("ok").asBoolean());
            assertEquals(1, stub.count("ok"));
        }
        var clock = new AtomicLong();
        var whole = new ProviderCallBudget(Duration.ofSeconds(250), 0, Duration.ZERO,
                clock::get, ignored -> fail("No automatic retry"));
        for (int i = 0; i < 4; i++) {
            assertEquals("ok", whole.call(limit -> {
                assertEquals(Duration.ofSeconds(60), limit);
                clock.addAndGet(Duration.ofSeconds(59).toNanos());
                return "ok";
            }, Duration.ofSeconds(60), () -> fail("Whole search timed out"), () -> fail("Request timed out")));
        }
        assertEquals(Duration.ofSeconds(14), whole.remaining());
    }

    @Test
    void attemptMarkersContainOnlyFixedLabelsAndCountEachRetry() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProviderAttempt.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var stub = new Stub(new AtomicLong())) {
            stub.http.get(List.of("ok"), Map.of("engine", "google_flights"));
            var scope = new ProviderCallBudget(Duration.ofSeconds(5), 1);
            assertThrows(ProviderFailure.class, () -> scope.inScope(() -> stub.http.get(List.of("broken"),
                    Map.of("engine", "google_flights", "departure_token", "synthetic-private-value"))));
            assertEquals(1, stub.count("ok"));
            assertEquals(2, stub.count("broken"));
            assertEquals("true".equals(System.getenv("TRIPMIND_PROVIDER_ATTEMPTS"))
                    ? List.of("PROVIDER_ATTEMPT SEARCHAPI_FLIGHTS_OUTBOUND 1",
                            "PROVIDER_ATTEMPT SEARCHAPI_FLIGHTS_RETURN 1",
                            "PROVIDER_ATTEMPT SEARCHAPI_FLIGHTS_RETURN 1")
                    : List.of(), events.list.stream().map(e -> e.getFormattedMessage()).toList());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void strictSearchTransportDifferentiatesHeaderBodyAndSearchDeadline() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProviderHttp.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var stub = new Stub(new AtomicLong(), Duration.ofMillis(200), SearchApiProcessCap.from("6"))) {
            for (String route : List.of("slow-headers", "slow")) {
                var failure = assertThrows(ProviderFailure.class,
                        () -> stub.http.get(List.of(route), Map.of("q", "synthetic-private-value")));
                assertEquals(ProviderFailure.Kind.TIMEOUT, failure.kind());
                assertEquals(0, failure.status());
                assertEquals(1, stub.count(route));
            }
            var deadline = new ProviderCallBudget(Duration.ofMillis(30), 0);
            var delay = new java.util.concurrent.CountDownLatch(1);
            assertThrows(ProviderFailure.class, () -> deadline.call(remaining -> {
                try { delay.await(); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                return null;
            }, () -> logger.info("TEST_DEADLINE")));
            assertTrue(events.list.stream().anyMatch(e -> "TEST_DEADLINE".equals(e.getFormattedMessage())));
            var marked = events.list.stream().map(e -> e.getFormattedMessage())
                    .filter(message -> message.startsWith("SEARCHAPI_TIMEOUT")).toList();
            assertEquals(ProviderAttempt.enabled()
                    ? List.of("SEARCHAPI_TIMEOUT phase=PRE_HEADERS_UNKNOWN", "SEARCHAPI_TIMEOUT phase=RESPONSE_BODY")
                    : List.of(), marked);
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    private static final class Stub implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        final List<Long> rateTimes = new CopyOnWriteArrayList<>();
        final ProviderHttp http;

        Stub(AtomicLong fakeClock) throws IOException {
            this(fakeClock, Duration.ofMillis(160));
        }

        Stub(AtomicLong fakeClock, Duration readTimeout) throws IOException {
            this(fakeClock, readTimeout, null);
        }

        Stub(AtomicLong fakeClock, Duration readTimeout, SearchApiProcessCap cap) throws IOException {
            this(fakeClock, readTimeout, cap, readTimeout);
        }

        Stub(AtomicLong fakeClock, Duration readTimeout, SearchApiProcessCap cap, Duration travelTimeout) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/", request -> {
                try (request) {
                    String route = request.getRequestURI().getPath().substring(1);
                    int n = calls.computeIfAbsent(route, ignored -> new AtomicInteger()).incrementAndGet();
                    if (route.equals("streaming")) {
                        request.sendResponseHeaders(200, 0);
                        for (int i = 0; i < 20; i++) {
                            request.getResponseBody().write(' ');
                            request.getResponseBody().flush();
                            try { Thread.sleep(35); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
                        }
                        request.getResponseBody().write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return;
                    }
                    if (route.equals("slow") || route.equals("slow-headers")) {
                        if (route.equals("slow")) {
                            request.sendResponseHeaders(200, 0);
                            request.getResponseBody().write(' ');
                            request.getResponseBody().flush();
                        }
                        try { Thread.sleep(430); } catch (InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (route.equals("slow-headers")) request.sendResponseHeaders(200, 0);
                        request.getResponseBody().write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return;
                    }
                    int code = switch (route) {
                        case "limited" -> {
                            rateTimes.add(fakeClock.get());
                            if (n == 1) request.getResponseHeaders().set("Retry-After", "2");
                            yield n == 1 ? 429 : 200;
                        }
                        case "broken" -> 503;
                        case "auth" -> 401;
                        case "bad" -> 400;
                        default -> 200;
                    };
                    byte[] bytes = (route.equals("json") ? "broken-json" : "{\"ok\":true}")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    request.sendResponseHeaders(code, bytes.length);
                    request.getResponseBody().write(bytes);
                } catch (IOException ignored) { /* клиент мог закрыть запрос по тайм-ауту */ }
            });
            server.start();
            http = new ProviderHttp(ProviderHttp.Source.SEARCH_API,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "fixture-retry-test-token", Duration.ofSeconds(1), readTimeout, 8192,
                    JsonMapper.builder().build(), Clock.systemUTC(), true, cap, travelTimeout);
        }

        int count(String path) { return calls.getOrDefault(path, new AtomicInteger()).get(); }

        tools.jackson.databind.JsonNode get(String path) { return http.get(List.of(path), Map.of()); }

        @Override
        public void close() { server.stop(0); workers.close(); }
    }
}
