package ru.tripmind.planning.search;

import org.junit.jupiter.api.Test;
import ru.tripmind.planning.live.LivePlanningService.Candidate;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.FlightPort.ReturnAssociation;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class LivePriceEvidenceTest {
    @Test
    void exactAllowlistForCompleteCardIncludingMissingEcho() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(LivePriceEvidence.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var usd = Currency.getInstance("USD");
            var start = LocalDate.of(2027, 6, 10);
            var end = start.plusDays(7);
            var a = new ProviderPrice(new BigDecimal("486"), usd);
            var b = new ProviderPrice(new BigDecimal("731.65"), usd);
            var quote = new BudgetPricing((from, to, date) -> { throw new AssertionError("same currency"); })
                    .quote(Optional.of(a), Optional.of(b), usd, start);
            var stay = new StayPort.Offer("Airbnb", "private-id", "private-title",
                    StayPort.Type.APARTMENT, start, end, null, b);
            var outbound = segment(start);
            var inbound = segment(end);
            for (var association : ReturnAssociation.values()) {
                var flight = new FlightPort.Offer("Google Flights", "private-token",
                        List.of(outbound), List.of(inbound), a, association);
                LivePriceEvidence.record(1, 2, new Candidate(flight, stay, quote));
            }
            assertEquals("true".equals(System.getenv("TRIPMIND_LIVE_PRICE_EVIDENCE")) ? List.of(
                    "T29_PRICE_EVIDENCE card=1 adults=2 out=2027-06-10 back=2027-06-17 stayIn=2027-06-10 stayOut=2027-06-17 nights=7 association=TOKEN_SENT_ECHO_MATCHED GOOGLE_FLIGHTS:/price=486 USD AIRBNB:/price/extracted_total_with_taxes=731.65 USD serverTotal=1217.65 USD",
                    "T29_PRICE_EVIDENCE card=1 adults=2 out=2027-06-10 back=2027-06-17 stayIn=2027-06-10 stayOut=2027-06-17 nights=7 association=TOKEN_SENT_ECHO_MISSING GOOGLE_FLIGHTS:/price=486 USD AIRBNB:/price/extracted_total_with_taxes=731.65 USD serverTotal=1217.65 USD") : List.of(),
                    events.list.stream().map(e -> e.getFormattedMessage()).toList());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    private static FlightPort.Segment segment(LocalDate date) {
        return new FlightPort.Segment("private-number", "private-carrier", "AAA", "BBB",
                date.atTime(15, 0), ZoneOffset.UTC, date.atTime(18, 0), ZoneOffset.UTC);
    }
}
