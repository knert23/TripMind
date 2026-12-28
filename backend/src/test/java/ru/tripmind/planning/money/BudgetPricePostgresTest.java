package ru.tripmind.planning.money;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.planning.port.ExchangeRatePort.Rate;
import ru.tripmind.planning.port.ProviderPrice;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_FX_DB_TESTS", matches = "1")
class BudgetPricePostgresTest {
    @Autowired
    private EntityManager db;

    @Test
    void postgresJsonbKeepsOriginalAmountsAndExactDatedRateAfterReload() {
        var mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
        var usd = Currency.getInstance("USD");
        var rub = Currency.getInstance("RUB");
        var checkedAt = Instant.parse("2026-12-20T10:00:00Z");
        var out = LocalDate.parse("2027-06-10");
        var rateDate = LocalDate.parse("2026-12-18");
        var rate = new BigDecimal("90.250000000000000000000000000000000123");
        var pricing = new BudgetPricing((from, to, when) -> Optional.of(new Rate(from, to, rateDate, rate)));
        var price = Optional.of(new ProviderPrice(new BigDecimal("1.01"), usd));
        var quote = pricing.quote(price, price, rub, LocalDate.parse("2026-12-20"));
        var conversation = Conversation.forGuest(UUID.randomUUID(), "FX verification", checkedAt);
        db.persist(conversation);
        var job = new SearchJob(conversation, "RU:MOW", "TR:IST", out, out.plusDays(7), 2,
                new BigDecimal("182.30"), "RUB", "{}", SearchJob.Status.COMPLETED, "[]", checkedAt, checkedAt);
        db.persist(job);
        var option = new SearchOption(job, 1, "FX verification", null, null, null,
                mapper.writeValueAsString(quote.snapshot(mapper)), quote.total().orElseThrow().amount(),
                "RUB", "[\"Frankfurter\"]", null, checkedAt);
        db.persist(option);
        db.flush();
        db.clear();

        var reloaded = db.find(SearchOption.class, option.getId());
        assertEquals(new BigDecimal("182.30"), reloaded.getTotalAmount());
        var exact = mapper.readTree(reloaded.getPriceSnapshot());
        assertEquals("USD", exact.path("originalRoundTrip").path("currency").stringValue());
        assertEquals("USD", exact.path("originalStay").path("currency").stringValue());
        assertEquals(new BigDecimal("1.01"), exact.path("originalRoundTrip").path("amount").decimalValue());
        assertEquals(new BigDecimal("1.01"), exact.path("originalStay").path("amount").decimalValue());
        assertEquals(rateDate.toString(), exact.path("exchangeRates").get(0).path("on").stringValue());
        assertEquals("RUB", exact.path("exchangeRates").get(0).path("to").stringValue());
        assertEquals(rate, exact.path("exchangeRates").get(0).path("rate").decimalValue());
    }
}
