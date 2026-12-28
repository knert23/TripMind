package ru.tripmind.planning.live;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import ru.tripmind.planning.live.LivePlanningService.Candidate;
import ru.tripmind.planning.live.LivePlanningService.Request;
import ru.tripmind.planning.money.BudgetPricing.BudgetVerdict;
import ru.tripmind.planning.place.PlaceDirectory.Route;
import ru.tripmind.planning.port.FlightPort.Segment;
import ru.tripmind.planning.port.ProviderPrice;

/** Фильтр, устранение повторов и разнообразие независимо от порядка ответа поставщика. */
public final class OptionRanker {
    private static final BigDecimal MAX_STORED_TOTAL = new BigDecimal("99999999999999999.99");
    private static final int LIMIT = 3;

    private static final Comparator<Candidate> CONVENIENCE = Comparator
            .comparingInt(OptionRanker::lateOrNextDay)
            .thenComparingInt(c -> c.flight().inbound().size())
            .thenComparing(c -> Duration.between(departure(c.flight().inbound().getFirst()),
                    arrival(c.flight().inbound().getLast())))
            .thenComparing(c -> c.flight().inbound().getLast().arrivalLocal());

    private static final Comparator<Candidate> STABLE = Comparator
            .comparing(OptionRanker::identity)
            .thenComparing(c -> c.stay().name())
            .thenComparing(c -> c.stay().source())
            .thenComparing(c -> c.flight().source())
            .thenComparing(c -> c.flight().sourceId(), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(c -> c.stay().rating(), Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(c -> c.flight().groupTotal(), Comparator.nullsLast(
                    Comparator.comparing((ProviderPrice p) -> p.currency().getCurrencyCode()).thenComparing(ProviderPrice::amount)))
            .thenComparing(c -> c.stay().stayTotal(), Comparator.nullsLast(
                    Comparator.comparing((ProviderPrice p) -> p.currency().getCurrencyCode()).thenComparing(ProviderPrice::amount)));

    private static final Comparator<Candidate> PRICE_ORDER = Comparator
            .comparing((Candidate c) -> total(c).orElse(null), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(CONVENIENCE).thenComparing(STABLE);

    public Ranking rank(Request request, Route route, List<Candidate> candidates) {
        var unique = new LinkedHashMap<String, Candidate>();
        candidates.stream().filter(candidate -> valid(request, route, candidate))
                .filter(candidate -> total(candidate).filter(t -> t.compareTo(MAX_STORED_TOTAL) > 0).isEmpty())
                .sorted(PRICE_ORDER).forEachOrdered(candidate -> unique.putIfAbsent(identity(candidate), candidate));

        var available = unique.values().stream()
                .filter(candidate -> candidate.price().verdict(request.budget()) == BudgetVerdict.WITHIN).toList();
        Optional<BigDecimal> nearest = available.isEmpty() ? unique.values().stream()
                .filter(candidate -> candidate.price().verdict(request.budget()) == BudgetVerdict.OVER)
                .map(c -> total(c).orElseThrow()).min(BigDecimal::compareTo) : Optional.empty();
        if (available.isEmpty()) {
            // Диагностическая, не сопоставимая карточка. Не занимаем ею слот при наличии
            // подтверждённых вариантов и не показываем её как вариант в бюджете.
            var partial = unique.values().stream()
                    .filter(candidate -> candidate.price().total().isEmpty()).findFirst();
            return new Ranking(partial.map(c -> List.of(new Ranked(c, Reason.UNCONFIRMED))).orElseGet(List::of), nearest);
        }

        var selected = new ArrayList<Ranked>(LIMIT);
        var cheapest = available.getFirst();
        selected.add(new Ranked(cheapest, Reason.CHEAPEST));

        // Название — слабый сигнал. Сохраняем самый дешёвый вариант и не обещаем расстояние до воды.
        if (request.beach() && !mentionsBeach(cheapest)) {
            available.stream().filter(OptionRanker::mentionsBeach).findFirst()
                    .ifPresent(c -> selected.add(new Ranked(c, Reason.BEACH)));
        }
        available.stream().filter(c -> !alreadySelected(selected, c)).filter(c -> CONVENIENCE.compare(c, cheapest) < 0)
                .min(CONVENIENCE.thenComparing(PRICE_ORDER))
                .ifPresent(c -> selected.add(new Ranked(c, Reason.CONVENIENT_RETURN)));

        if (selected.size() < LIMIT) available.stream().filter(c -> selected.stream().noneMatch(r -> r.candidate().stay().type() == c.stay().type()))
                .findFirst().ifPresent(c -> selected.add(new Ranked(c, Reason.OTHER_STAY_TYPE)));

        for (var candidate : available) {
            if (selected.size() >= LIMIT) break;
            if (!alreadySelected(selected, candidate)) selected.add(new Ranked(candidate, Reason.ALTERNATIVE));
        }
        return new Ranking(List.copyOf(selected), nearest);
    }

    private static boolean mentionsBeach(Candidate candidate) {
        String name = candidate.stay().name();
        return name != null && name.matches("(?iu).*(?:beach|пляж|plaj|seafront|на берегу).*");
    }

    private static boolean alreadySelected(List<Ranked> selected, Candidate c) {
        String key = identity(c);
        return selected.stream().anyMatch(r -> identity(r.candidate()).equals(key));
    }

    private static boolean valid(Request request, Route route, Candidate c) {
        if (!request.stayTypes().contains(c.stay().type()) || !validFlight(request, route, c.flight())) return false;
        var lastOut = c.flight().outbound().getLast();
        var firstBack = c.flight().inbound().getFirst();
        return lastOut.arrivalLocal().toLocalDate().equals(c.stay().checkIn())
                && firstBack.departureLocal().toLocalDate().equals(c.stay().checkOut())
                && c.price().total().map(p -> p.currency().equals(request.budget().currency())).orElse(true);
    }

    static boolean validFlight(Request request, Route route, ru.tripmind.planning.port.FlightPort.Offer flight) {
        if (flight == null) return false;
        var out = flight.outbound();
        var back = flight.inbound();
        if (!chain(out) || !chain(back)) return false;
        var firstOut = out.getFirst();
        var lastOut = out.getLast();
        var firstBack = back.getFirst();
        var lastBack = back.getLast();
        var origin = route.origin().airportCodes();
        var destination = route.destination().airportCodes();
        return origin.contains(firstOut.departureAirport()) && destination.contains(lastOut.arrivalAirport())
                && destination.contains(firstBack.departureAirport()) && origin.contains(lastBack.arrivalAirport())
                && firstOut.departureLocal().toLocalDate().equals(request.outbound())
                && firstBack.departureLocal().toLocalDate().equals(request.inbound())
                && firstBack.departureLocal().toLocalDate().isAfter(lastOut.arrivalLocal().toLocalDate())
                && departure(firstBack).isAfter(arrival(lastOut));
    }

    private static boolean chain(List<Segment> legs) {
        if (legs.isEmpty()) return false;
        Segment previous = null;
        for (Segment leg : legs) {
            if (leg == null || leg.departureZone() == null || leg.arrivalZone() == null
                    || leg.departureLocal() == null || leg.arrivalLocal() == null
                    || leg.departureZone().getRules().getValidOffsets(leg.departureLocal()).isEmpty()
                    || leg.arrivalZone().getRules().getValidOffsets(leg.arrivalLocal()).isEmpty()
                    || !arrival(leg).isAfter(departure(leg))) return false;
            if (previous != null && (!previous.arrivalAirport().equals(leg.departureAirport())
                    || departure(leg).isBefore(arrival(previous)))) return false;
            previous = leg;
        }
        return true;
    }

    private static Instant departure(Segment leg) { return leg.departureLocal().atZone(leg.departureZone()).toInstant(); }
    private static Instant arrival(Segment leg) { return leg.arrivalLocal().atZone(leg.arrivalZone()).toInstant(); }

    private static int lateOrNextDay(Candidate candidate) {
        var inbound = candidate.flight().inbound();
        var arrival = inbound.getLast().arrivalLocal();
        var leaving = inbound.getFirst().departureLocal();
        return !arrival.toLocalDate().equals(leaving.toLocalDate())
                || arrival.toLocalTime().isBefore(LocalTime.of(7, 0))
                || !arrival.toLocalTime().isBefore(LocalTime.of(23, 0)) ? 1 : 0;
    }

    private static Optional<BigDecimal> total(Candidate candidate) {
        return candidate.price().total().map(ProviderPrice::amount);
    }

    private static String identity(Candidate candidate) {
        var flight = candidate.flight();
        var stay = candidate.stay();
        return legsKey(flight.outbound()) + ">" + legsKey(flight.inbound()) + ">" + stay.type()
                + ">" + packed(stay.source()) + packed(stay.sourceId()) + stay.checkIn() + "/" + stay.checkOut();
    }

    private static String legsKey(List<Segment> legs) {
        return legs.stream().map(leg -> packed(leg.number()) + packed(leg.departureAirport())
                + packed(leg.departureLocal().toString()) + packed(leg.departureZone().getId())
                + packed(leg.arrivalAirport()) + packed(leg.arrivalLocal().toString())
                + packed(leg.arrivalZone().getId())).collect(Collectors.joining("~"));
    }

    private static String packed(String value) {
        return value == null ? "-1:" : value.length() + ":" + value;
    }

    public enum Reason {
        CHEAPEST("Самая низкая подтверждённая цена среди подходящих вариантов."),
        CONVENIENT_RETURN("Удобнее вернуться: сравнили местное время прилёта, пересадки и длительность."),
        OTHER_STAY_TYPE("Другой допустимый тип жилья."),
        BEACH("В названии жилья упоминается пляж или берег. Расстояние до воды не подтверждено."),
        ALTERNATIVE("Ещё один вариант, который подходит под условия и бюджет."),
        UNCONFIRMED("Проверьте цену: подтверждённой общей суммы в валюте бюджета нет.");

        private final String text;
        Reason(String text) { this.text = text; }
        public String text() { return text; }
    }

    public record Ranked(Candidate candidate, Reason reason) {}
    public record Ranking(List<Ranked> options, Optional<BigDecimal> nearest) {}
}
