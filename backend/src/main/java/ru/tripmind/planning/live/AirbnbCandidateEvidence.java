package ru.tripmind.planning.live;

import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import ru.tripmind.planning.live.LivePlanningService.Candidate;
import ru.tripmind.planning.live.LivePlanningService.Request;
import ru.tripmind.planning.port.FlightPort.ReturnAssociation;
import ru.tripmind.planning.port.StayPort;

/** Diagnostic projection of one assembled candidate, not a published or ranked card. */
final class AirbnbCandidateEvidence {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(AirbnbCandidateEvidence.class);
    private record Evidence(boolean requiresFx, String line) {}

    private AirbnbCandidateEvidence() {}

    static void record(Request request, List<Candidate> candidates) {
        select(request, candidates).ifPresent(LOG::info);
    }

    static Optional<String> select(Request request, List<Candidate> candidates) {
        return candidates.stream().map(candidate -> evidence(request, candidate))
                .flatMap(Optional::stream)
                .min(Comparator.comparing(Evidence::requiresFx).thenComparing(Evidence::line))
                .map(Evidence::line);
    }

    private static Optional<Evidence> evidence(Request request, Candidate candidate) {
        var stay = candidate.stay();
        var flight = candidate.flight();
        var flightPrice = flight.groupTotal();
        var stayPrice = stay.stayTotal();
        var total = candidate.price().total().orElse(null);
        var currency = request.budget().currency();
        if (stay.type() != StayPort.Type.APARTMENT || !"Airbnb".equals(stay.source())
                || !"Google Flights".equals(flight.source()) || flight.returnAssociation() == null
                || flight.returnAssociation() == ReturnAssociation.NOT_OBSERVED
                || flightPrice == null || stayPrice == null || total == null || !total.currency().equals(currency)) {
            return Optional.empty();
        }
        long nights = ChronoUnit.DAYS.between(stay.checkIn(), stay.checkOut());
        boolean requiresFx = !flightPrice.currency().equals(currency) || !stayPrice.currency().equals(currency);
        return Optional.of(new Evidence(requiresFx,
                "AIRBNB_PRE_RANK_EVIDENCE stage=PRE_RANK_ONLY adults=" + request.adults()
                        + " out=" + request.outbound() + " back=" + request.inbound()
                        + " stayIn=" + stay.checkIn() + " stayOut=" + stay.checkOut() + " nights=" + nights
                        + " association=" + flight.returnAssociation()
                        + " GOOGLE_FLIGHTS:/price=" + flightPrice.amount().toPlainString() + " " + flightPrice.currency()
                        + " AIRBNB:/price/extracted_total_with_taxes=" + stayPrice.amount().toPlainString() + " " + stayPrice.currency()
                        + " candidateTotal=" + total.amount().toPlainString() + " " + total.currency()
                        + " fxRequired=" + requiresFx));
    }
}
