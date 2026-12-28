package ru.tripmind.integration.http;

import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SearchApiProcessCapTest {
    @Test
    void concurrentCalculationsCannotExceedCeiling() throws Exception {
        var cap = SearchApiProcessCap.from("6");
        var ready = new CountDownLatch(16);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(16)) {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 16; i++) {
                attempts.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    try {
                        cap.acquire();
                        return true;
                    } catch (ProviderFailure limit) {
                        assertEquals(ProviderFailure.Kind.RATE_LIMIT, limit.kind());
                        assertEquals(0, limit.status());
                        assertTrue(limit.retryAfter().isEmpty());
                        return false;
                    }
                }));
            }
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            int admitted = 0;
            for (var count : attempts) if (count.get(5, TimeUnit.SECONDS)) admitted++;
            assertEquals(6, admitted);
            assertThrows(ProviderFailure.class, cap::acquire);
        }
    }

    @Test
    void cappedTransportNeverReplaysDroppedGetAndSharesPermitsAcrossClients() throws Exception {
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/drop", exchange -> {
            hits.incrementAndGet();
            exchange.close(); // no headers: a default HttpURLConnection may replay this GET
        });
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var cap = SearchApiProcessCap.from("2");
            var first = client(base, cap);
            var second = client(base, cap);
            for (var client : List.of(first, second)) {
                assertEquals(ProviderFailure.Kind.TRANSPORT,
                        assertThrows(ProviderFailure.class, () -> client.get(List.of("drop"), Map.of())).kind());
            }
            var blocked = assertThrows(ProviderFailure.class, () -> first.get(List.of("drop"), Map.of()));
            assertEquals(ProviderFailure.Kind.RATE_LIMIT, blocked.kind());
            assertEquals(2, hits.get());
        } finally {
            server.stop(0);
        }
    }

    private static ProviderHttp client(URI base, SearchApiProcessCap cap) {
        return new ProviderHttp(ProviderHttp.Source.SEARCH_API, base, null, Duration.ofSeconds(1),
                Duration.ofSeconds(2), 4096, JsonMapper.builder().build(), Clock.systemUTC(), true, cap);
    }

    @Test
    void absentIsUncappedAndInvalidCannotSilentlyDisableGuard() {
        assertNull(SearchApiProcessCap.from(null));
        assertThrows(IllegalArgumentException.class, () -> SearchApiProcessCap.from(""));
        assertThrows(IllegalArgumentException.class, () -> SearchApiProcessCap.from("-1"));
        assertThrows(ProviderFailure.class, SearchApiProcessCap.from("0")::acquire);
    }
}
