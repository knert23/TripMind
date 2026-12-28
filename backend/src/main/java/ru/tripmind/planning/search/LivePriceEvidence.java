package ru.tripmind.planning.search;

import org.slf4j.LoggerFactory;
import ru.tripmind.planning.live.LivePlanningService.Candidate;
import ru.tripmind.planning.port.FlightPort.ReturnAssociation;
import ru.tripmind.planning.port.StayPort;

import java.time.temporal.ChronoUnit;

/** Opt-in for one isolated search. No request/response data other than the allowlisted facts below. */
final class LivePriceEvidence {
    private static final boolean ENABLED = "true".equals(System.getenv("TRIPMIND_LIVE_PRICE_EVIDENCE"));
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(LivePriceEvidence.class);

    private LivePriceEvidence() {}

    static void record(int position, int adults, Candidate candidate) {
        if (!ENABLED) return;
        var flight = candidate.flight();
        var stay = candidate.stay();
        var total = candidate.price().total().orElse(null);
        if (flight.returnAssociation() == ReturnAssociation.NOT_OBSERVED || flight.groupTotal() == null
                || stay.stayTotal() == null || total == null) return;
        String stayField;
        if ("Google Hotels".equals(stay.source()) && stay.type() == StayPort.Type.HOTEL) {
            stayField = "GOOGLE_HOTELS:/total_price/extracted_price";
        } else if ("Airbnb".equals(stay.source()) && stay.type() == StayPort.Type.APARTMENT) {
            stayField = "AIRBNB:/price/extracted_total_with_taxes";
        } else {
            return;
        }
        LOG.info("T29_PRICE_EVIDENCE card={} adults={} out={} back={} stayIn={} stayOut={} nights={} "
                        + "association={} GOOGLE_FLIGHTS:/price={} {} {}={} {} serverTotal={} {}",
                position, adults, flight.outbound().getFirst().departureLocal().toLocalDate(),
                flight.inbound().getFirst().departureLocal().toLocalDate(), stay.checkIn(), stay.checkOut(),
                ChronoUnit.DAYS.between(stay.checkIn(), stay.checkOut()), flight.returnAssociation(),
                flight.groupTotal().amount().toPlainString(), flight.groupTotal().currency().getCurrencyCode(),
                stayField, stay.stayTotal().amount().toPlainString(), stay.stayTotal().currency().getCurrencyCode(),
                total.amount().toPlainString(), total.currency().getCurrencyCode());
    }
}
