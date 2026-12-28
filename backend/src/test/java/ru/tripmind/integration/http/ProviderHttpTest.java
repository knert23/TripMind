package ru.tripmind.integration.http;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static ru.tripmind.integration.http.ProviderFailure.Kind.*;

class ProviderHttpTest {
    private static final String TEST_KEY = "fixture-secret-9EUAyeR3F26";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-20T20:00:00Z"), ZoneOffset.UTC);

    @Test
    void localHttpDistinguishesOutcomeAndNeverReturnsOrLogsAuthorization() throws Exception {
        var observedAuthorization = new AtomicReference<String>();
        var observedQuery = new AtomicReference<String>();
        var followUps = new AtomicInteger();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var capture = new ListAppender<ILoggingEvent>();
            var logger = (Logger) LoggerFactory.getLogger(ProviderHttp.class);
            capture.start();
            logger.addAppender(capture);
            server.setExecutor(workers);
            server.createContext("/api/v1/", exchange -> {
                try (exchange) {
                    switch (exchange.getRequestURI().getPath()) {
                        case "/api/v1/search" -> {
                            observedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                            observedQuery.set(exchange.getRequestURI().getRawQuery());
                            try (var fixture = getClass().getResourceAsStream("/providers/hotels.json")) {
                                assertNotNull(fixture);
                                respond(exchange, 200, new String(fixture.readAllBytes(), StandardCharsets.UTF_8));
                            }
                        }
                        case "/api/v1/invalid" -> respond(exchange, 200, "{\"bad\":\"" + TEST_KEY);
                        case "/api/v1/trailing" -> respond(exchange, 200, "{} []");
                        case "/api/v1/echo" -> respond(exchange, 200, "{\"hidden\":[{\"token\":\"" + TEST_KEY + "\"}]}");
                        case "/api/v1/limited" -> {
                            exchange.getResponseHeaders().set("Retry-After", "2");
                            respond(exchange, 429, TEST_KEY);
                        }
                        case "/api/v1/date-limited" -> {
                            exchange.getResponseHeaders().set("Retry-After", "Sun, 20 Dec 2026 20:00:05 GMT");
                            respond(exchange, 429, TEST_KEY);
                        }
                        case "/api/v1/broken" -> respond(exchange, 503, "response-must-not-leak " + TEST_KEY);
                        case "/api/v1/large" -> respond(exchange, 200, "x".repeat(8192));
                        case "/api/v1/delayed" -> {
                            exchange.sendResponseHeaders(200, 0);
                            try { Thread.sleep(650); } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
                        }
                        case "/api/v1/redirect" -> {
                            exchange.getResponseHeaders().set("Location", "/api/v1/capture");
                            respond(exchange, 302, "");
                        }
                        case "/api/v1/capture" -> {
                            followUps.incrementAndGet();
                            respond(exchange, 200, "{}");
                        }
                        default -> respond(exchange, 404, TEST_KEY);
                    }
                } catch (IOException ignored) {
                    // Ожидается, когда клиент закрывает соединение по тайм-ауту.
                }
            });
            server.start();
            try {
                URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
                var client = local(uri, Duration.ofSeconds(2));
                var offers = client.get(List.of("search"), Map.of("q", "a b + & =")).path("properties");
                assertEquals(5, offers.size());
                assertEquals(179, offers.get(0).at("/total_price/extracted_price").asInt());
                assertEquals("Bearer " + TEST_KEY, observedAuthorization.get());
                assertEquals("q=a%20b%20%2B%20%26%20%3D", observedQuery.get());

                var invalid = error(client, "invalid", INVALID_JSON, 200);
                var trailing = error(client, "trailing", INVALID_JSON, 200);
                var echo = error(client, "echo", INVALID_JSON, 200);
                var limited = error(client, "limited", RATE_LIMIT, 429);
                assertEquals(Duration.ofSeconds(2), limited.retryAfter().orElseThrow());
                var dated = error(client, "date-limited", RATE_LIMIT, 429);
                assertEquals(Duration.ofSeconds(5), dated.retryAfter().orElseThrow());
                var broken = error(client, "broken", UPSTREAM, 503);
                var delayed = error(local(uri, Duration.ofMillis(180)), "delayed", TIMEOUT, 0);
                var tooLarge = error(client, "large", RESPONSE_TOO_LARGE, 200);
                var blocked = error(client, "redirect", HTTP_STATUS, 302);
                assertEquals(0, followUps.get(), "Перенаправление не должно выполняться");
                assertThrows(IllegalArgumentException.class,
                        () -> client.get(List.of("search"), Map.of("api_key", TEST_KEY)));
                assertThrows(IllegalArgumentException.class,
                        () -> client.get(List.of("search"), Map.of("q", TEST_KEY)));
                assertThrows(IllegalArgumentException.class, () -> client.get(List.of(".."), Map.of()));
                assertThrows(IllegalArgumentException.class, () -> new ProviderHttp(ProviderHttp.Source.SEARCH_API,
                        uri, TEST_KEY, Duration.ofMillis(100), Duration.ofMillis(100), 1024, JsonMapper.builder().build()));

                var exposed = new StringWriter();
                for (var failure : List.of(invalid, trailing, echo, limited, dated, broken, delayed, tooLarge, blocked)) {
                    assertNull(failure.getCause());
                    failure.printStackTrace(new PrintWriter(exposed));
                }
                for (var event : capture.list) {
                    exposed.append(event.getFormattedMessage());
                    assertNull(event.getThrowableProxy());
                }
                assertFalse(exposed.toString().contains(TEST_KEY));
                assertFalse(exposed.toString().contains("response-must-not-leak"));
                assertFalse(exposed.toString().contains("http://127.0.0.1"));
            } finally {
                server.stop(0);
                logger.detachAppender(capture);
                capture.stop();
            }
        }
    }

    private ProviderHttp local(URI uri, Duration readTimeout) {
        return new ProviderHttp(ProviderHttp.Source.SEARCH_API, uri, TEST_KEY, Duration.ofSeconds(1),
                readTimeout, 4096, JsonMapper.builder().build(), CLOCK, true);
    }

    private static ProviderFailure error(ProviderHttp client, String path, ProviderFailure.Kind kind, int status) {
        var failure = assertThrows(ProviderFailure.class, () -> client.get(List.of(path), Map.of()));
        assertEquals(kind, failure.kind());
        assertEquals(status, failure.status());
        return failure;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
