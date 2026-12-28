package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.integration.frankfurter.FrankfurterExchangeRates;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.port.ProviderPrice;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class FrankfurterV2IntegrationTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final Currency RUB = Currency.getInstance("RUB");
    private static final Currency EUR = Currency.getInstance("EUR");
    private static final LocalDate WHEN = LocalDate.parse("2026-12-20");

    @Test
    void v2PairIsExactAndBudgetUsesDisplayedPartsWithoutCallingProviders() throws IOException {
        var fxCalls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/rate/", request -> {
            fxCalls.incrementAndGet();
            String path = request.getRequestURI().getPath();
            boolean queryOk = "GET".equals(request.getRequestMethod())
                    && "date=2026-12-20".equals(request.getRequestURI().getQuery())
                    && request.getRequestHeaders().getFirst("Authorization") == null;
            int status;
            String body;
            if (!queryOk) {
                status = 400;
                body = "{}";
            } else if (path.endsWith("/USD/RUB")) {
                status = 200;
                try (var fixture = getClass().getResourceAsStream("/providers/frankfurter-usd-rub.json")) {
                    body = new String(java.util.Objects.requireNonNull(fixture).readAllBytes(), StandardCharsets.UTF_8);
                }
            } else if (path.endsWith("/RUB/USD")) {
                status = 200;
                body = "{\"base\":\"RUB\",\"quote\":\"USD\",\"date\":\"2026-12-18\",\"rate\":0.0111111111111111111111111111111111111111}";
            } else if (path.endsWith("/EUR/RUB")) {
                status = 429;
                body = "{}";
            } else if (path.endsWith("/RUB/EUR")) {
                status = 200;
                body = "{}";
            } else if (path.endsWith("/EUR/USD")) {
                status = 200;
                body = "{\"base\":\"EUR\",\"quote\":\"USD\",\"date\":\"2026-12-21\",\"rate\":1.9}";
            } else {
                status = 404;
                body = "{}";
            }
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            try (request) {
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(status, payload.length);
                request.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            var mapper = JsonMapper.builder().build();
            var http = new ProviderHttp(ProviderHttp.Source.FRANKFURTER,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v2"), null,
                    Duration.ofSeconds(2), Duration.ofSeconds(2), 4096, mapper, Clock.systemUTC(), true);
            var fx = new FrankfurterExchangeRates(http);
            var prices = new BudgetPricing(fx);

            var noFx = prices.quote(price("771", USD), price("179", USD), USD, WHEN);
            assertAmount("950.00", noFx.total().orElseThrow().amount());
            assertEquals(0, noFx.snapshot(mapper).path("exchangeRates").size());
            assertEquals(0, fxCalls.get());

            var a1 = prices.quote(price("771", USD), price("179", USD), RUB, WHEN);
            assertAmount("85500.00", a1.total().orElseThrow().amount());
            assertEquals(1, fxCalls.get(), "rate is reused for both parts within one quote");
            assertEquals(BudgetPricing.BudgetVerdict.WITHIN, a1.verdict(price("85500.00", RUB).orElseThrow()));
            assertEquals(BudgetPricing.BudgetVerdict.OVER, a1.verdict(price("85499.99", RUB).orElseThrow()));
            assertEquals(BudgetPricing.BudgetVerdict.UNKNOWN, a1.verdict(price("950.00", USD).orElseThrow()));
            var snapshot = a1.snapshot(mapper);
            assertAmount("771", snapshot.path("originalRoundTrip").path("amount").decimalValue());
            assertEquals("USD", snapshot.path("originalStay").path("currency").stringValue());
            assertEquals("2026-12-18", snapshot.path("exchangeRates").get(0).path("on").stringValue());

            var a3 = prices.quote(price("771", USD), price("363.90", USD), RUB, WHEN);
            assertAmount("102141.00", a3.total().orElseThrow().amount());
            var inverse = prices.quote(price("45000.00", RUB), price("40500.00", RUB), USD, WHEN);
            assertAmount("950.00", inverse.total().orElseThrow().amount());
            assertAmount("0.0111111111111111111111111111111111111111",
                    inverse.snapshot(mapper).path("exchangeRates").get(0).path("rate").decimalValue());
            assertTrue(fx.find(EUR, USD, WHEN).isEmpty(), "do not accept a future observation");
            assertTrue(fx.find(USD, EUR, WHEN).isEmpty(), "missing rate is absent");
            assertTrue(fx.find(RUB, EUR, WHEN).isEmpty(), "incomplete pair response is absent");

            var partial = prices.quote(price("1000.40", EUR), price("1100.60", RUB), RUB, WHEN);
            var partialJson = partial.snapshot(mapper);
            assertEquals("PARTIAL", partialJson.path("status").stringValue());
            assertFalse(partialJson.has("total"));
            assertFalse(partialJson.has("roundTrip"));
            assertAmount("1000.40", partialJson.path("originalRoundTrip").path("amount").decimalValue());
            assertEquals("EUR", partialJson.path("originalRoundTrip").path("currency").stringValue());
            assertAmount("1100.60", partialJson.path("stay").path("amount").decimalValue());
            assertEquals(BudgetPricing.BudgetVerdict.UNKNOWN,
                    partial.verdict(price("1000000.00", RUB).orElseThrow()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sumsRoundedPartsRatherThanRoundingTheRawSum() {
        var mapper = JsonMapper.builder().build();
        var prices = new BudgetPricing((from, to, date) -> Optional.of(
                new ru.tripmind.planning.port.ExchangeRatePort.Rate(from, to, date, new BigDecimal("90.25"))));
        var quote = prices.quote(price("1.01", USD), price("1.01", USD), RUB, WHEN);
        var json = quote.snapshot(mapper);
        assertAmount("91.15", json.path("roundTrip").path("amount").decimalValue());
        assertAmount("91.15", json.path("stay").path("amount").decimalValue());
        assertAmount("182.30", quote.total().orElseThrow().amount());
    }

    private static Optional<ProviderPrice> price(String amount, Currency currency) {
        return Optional.of(new ProviderPrice(new BigDecimal(amount), currency));
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "actual: " + actual);
    }
}
