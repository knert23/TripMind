package ru.tripmind.integration.searchapi;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import ru.tripmind.integration.http.ProviderHttp;
import ru.tripmind.integration.http.ProviderFailure;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.ProviderPrice;
import tools.jackson.databind.JsonNode;

/** SearchAPI Google Flights: первый шаг только выбирает вылет; второй возвращает цену пары. */
public final class GoogleFlights implements FlightPort {
    private static final List<String> SEARCH = List.of("search");
    private static final String SOURCE = "Google Flights";

    private final ProviderHttp http;
    private final PlaceDirectory places;
    private final int maxOutboundCalls;

    public GoogleFlights(ProviderHttp http, PlaceDirectory places) {
        this(http, places, 2);
    }

    public GoogleFlights(ProviderHttp http, PlaceDirectory places, int maxOutboundCalls) {
        this.http = Objects.requireNonNull(http);
        this.places = Objects.requireNonNull(places);
        if (maxOutboundCalls < 1 || maxOutboundCalls > 8) {
            throw new IllegalArgumentException("Недопустимый лимит проверки перелётов.");
        }
        this.maxOutboundCalls = maxOutboundCalls;
    }

    @Override
    public List<Offer> find(Query query) {
        return findWithCoverage(query).offers();
    }

    @Override
    public Coverage findWithCoverage(Query query) {
        return findPairs(query, null);
    }

    @Override
    public Coverage findWithPinnedOutbound(Query query, List<SegmentKey> outbound) {
        if (outbound == null || outbound.isEmpty()) {
            return new Coverage(List.of(), true);
        }
        return findPairs(query, List.copyOf(outbound));
    }

    private Coverage findPairs(Query query, List<SegmentKey> pinned) {
        checkQuery(query);
        var params = params(query);
        var outboundResponse = http.get(SEARCH, params);
        if (!matchingContext(outboundResponse, query)) {
            return new Coverage(List.of(), true);
        }
        boolean strict = pinned != null;
        var departures = new LinkedHashMap<String, List<Segment>>();
        var ambiguous = new HashSet<String>();
        boolean incomplete = false;
        for (JsonNode candidate : rows(outboundResponse)) {
            var parsed = leg(candidate, query.originAirports(), query.destinationAirports(), query.outboundDate())
                    .filter(segments -> last(segments).arrivalLocal().toLocalDate().isBefore(query.returnDate()))
                    .filter(segments -> !strict || SegmentKey.keys(segments).equals(pinned));
            if (parsed.isEmpty()) continue;
            var rawToken = candidate.path("departure_token");
            String token = rawToken.isString() ? rawToken.stringValue() : null;
            if (token == null || token.isBlank() || token.length() > 8192 ||
                    token.codePoints().anyMatch(Character::isISOControl)) {
                incomplete |= strict;
                continue;
            }
            var segments = parsed.get();
            var earlier = departures.putIfAbsent(token, segments);
            if (earlier != null && !(strict ? earlier.equals(segments) : sameLeg(earlier, segments))) {
                ambiguous.add(token);
                incomplete |= strict;
            }
        }
        // При строгом подборе один token не может означать разные рейсы, включая отфильтрованные.
        if (strict && !departures.isEmpty()) {
            for (JsonNode row : rows(outboundResponse)) {
                JsonNode token = row.path("departure_token");
                if (!token.isString() || !departures.containsKey(token.stringValue())) continue;
                var first = departures.get(token.stringValue());
                if (segments(row).filter(first::equals).isEmpty()) {
                    ambiguous.add(token.stringValue());
                    incomplete = true;
                }
            }
        }

        var results = new LinkedHashMap<String, Offer>();
        for (var departure : departures.entrySet().stream()
                .filter(row -> !ambiguous.contains(row.getKey())).limit(maxOutboundCalls).toList()) {
            var selected = new LinkedHashMap<>(params);
            selected.put("departure_token", departure.getKey());
            JsonNode returns;
            try {
                // Повтор (если включён) относится только к этому departure_token, не к уже проверенным парам.
                returns = http.get(SEARCH, selected);
            } catch (ProviderFailure unavailable) {
                incomplete = true;
                continue;
            }
            if (!matchingContext(returns, query) || !matchesSelectedDeparture(returns, departure.getValue(), strict)
                    || strict && !hasGroupEvidence(returns)) {
                incomplete = true;
                continue;
            }
            var association = returns.path("selected_flights").isMissingNode()
                    ? ReturnAssociation.TOKEN_SENT_ECHO_MISSING : ReturnAssociation.TOKEN_SENT_ECHO_MATCHED;
            Currency offerCurrency = currency(returns, strict ? null : query.currency());
            for (JsonNode candidate : rows(returns)) {
                leg(candidate, query.destinationAirports(), query.originAirports(), query.returnDate())
                        .filter(inbound -> first(inbound).departureLocal()
                                .atZone(first(inbound).departureZone()).toInstant().isAfter(
                                        last(departure.getValue()).arrivalLocal()
                                                .atZone(last(departure.getValue()).arrivalZone()).toInstant()))
                        .ifPresent(inbound -> {
                            String id = pairId(departure.getValue(), inbound);
                            var price = groupPrice(candidate, offerCurrency);
                            var offer = new Offer(SOURCE, id, departure.getValue(), inbound, price, association);
                            results.merge(id, offer, GoogleFlights::preferPriced);
                        });
            }
        }
        return new Coverage(List.copyOf(results.values()), incomplete);
    }

    private static Map<String, String> params(Query query) {
        return Map.of("engine", "google_flights", "flight_type", "round_trip",
                "departure_id", String.join(",", new LinkedHashSet<>(query.originAirports())),
                "arrival_id", String.join(",", new LinkedHashSet<>(query.destinationAirports())),
                "outbound_date", query.outboundDate().toString(), "return_date", query.returnDate().toString(),
                "adults", Integer.toString(query.adults()), "currency", query.currency().getCurrencyCode());
    }

    private static void checkQuery(Query query) {
        Objects.requireNonNull(query, "Запрос перелёта обязателен.");
        if (!validAirports(query.originAirports()) || !validAirports(query.destinationAirports())
                || query.originAirports().stream().anyMatch(query.destinationAirports()::contains)
                || query.outboundDate() == null || query.returnDate() == null
                || !query.returnDate().isAfter(query.outboundDate())
                || query.adults() < 1 || query.adults() > 9 || query.currency() == null) {
            throw new IllegalArgumentException("Некорректные условия поиска перелёта.");
        }
    }

    private static boolean validAirports(List<String> airports) {
        return !airports.isEmpty() && airports.stream().distinct().count() <= 10
                && airports.stream().allMatch(s -> s.matches("[A-Z]{3}"));
    }

    private static List<JsonNode> rows(JsonNode response) {
        var rows = new ArrayList<JsonNode>();
        for (String name : List.of("best_flights", "other_flights")) {
            var group = response.path(name);
            if (group.isArray()) {
                group.forEach(rows::add);
            }
        }
        return rows;
    }

    private static boolean matchingContext(JsonNode response, Query query) {
        if (!response.isObject() || response.hasNonNull("error")) {
            return false;
        }
        var echo = response.path("search_parameters");
        return matchesIfPresent(echo, "outbound_date", query.outboundDate().toString())
                && matchesIfPresent(echo, "return_date", query.returnDate().toString())
                && matchesIfPresent(echo, "adults", Integer.toString(query.adults()));
    }

    private static boolean matchesIfPresent(JsonNode node, String key, String expected) {
        var value = node.path(key);
        return value.isMissingNode() || (value.isString() && expected.equals(value.stringValue()))
                || (value.isIntegralNumber() && expected.equals(value.bigIntegerValue().toString()));
    }

    private boolean matchesSelectedDeparture(JsonNode response, List<Segment> outbound, boolean strict) {
        var selected = response.path("selected_flights");
        if (selected.isMissingNode()) {
            // Некоторые ответы не отдают echo, но всегда обработаны только внутри запроса этого departure_token.
            return !strict;
        }
        return selected.isArray() && selected.size() == 1
                && segments(selected.get(0)).filter(legs -> strict ? outbound.equals(legs) : sameLeg(outbound, legs)).isPresent();
    }

    private static boolean hasGroupEvidence(JsonNode response) {
        JsonNode scope = response.path("search_parameters");
        return scope.hasNonNull("adults") && scope.hasNonNull("outbound_date") && scope.hasNonNull("return_date")
                && currency(response, null) != null;
    }

    private static boolean sameLeg(List<Segment> a, List<Segment> b) {
        return signature(a).equals(signature(b));
    }

    private static List<String> signature(List<Segment> segments) {
        return segments.stream().map(s -> String.join("|", s.number(), s.departureAirport(),
                s.departureLocal().toString(), s.arrivalAirport(), s.arrivalLocal().toString())).toList();
    }

    private static String pairId(List<Segment> outbound, List<Segment> inbound) {
        // ID определяется только публичными сегментами, не токеном запроса или бронирования.
        String key = String.join("~", signature(outbound)) + ">" + String.join("~", signature(inbound));
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Offer preferPriced(Offer old, Offer next) {
        if (old.groupTotal() == null) {
            return next;
        }
        if (next.groupTotal() != null && old.groupTotal().currency().equals(next.groupTotal().currency())
                && next.groupTotal().amount().compareTo(old.groupTotal().amount()) < 0) {
            return next;
        }
        return old;
    }

    private Optional<List<Segment>> leg(JsonNode row, List<String> starts, List<String> ends, LocalDate date) {
        return segments(row).filter(list -> starts.contains(first(list).departureAirport())
                && ends.contains(last(list).arrivalAirport())
                && date.equals(first(list).departureLocal().toLocalDate()));
    }

    private Optional<List<Segment>> segments(JsonNode row) {
        var data = row.path("flights");
        if (!data.isArray() || data.isEmpty() || data.size() > 8) {
            return Optional.empty();
        }
        var result = new ArrayList<Segment>();
        for (JsonNode raw : data) {
            var parsed = segment(raw);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            var current = parsed.orElseThrow();
            if (!result.isEmpty()) {
                var previous = last(result);
                if (!previous.arrivalAirport().equals(current.departureAirport())
                        || previous.arrivalLocal().isAfter(current.departureLocal())) {
                    return Optional.empty();
                }
            }
            result.add(current);
        }
        return Optional.of(List.copyOf(result));
    }

    private Optional<Segment> segment(JsonNode raw) {
        var from = raw.path("departure_airport");
        var to = raw.path("arrival_airport");
        String departure = text(from, "id");
        String arrival = text(to, "id");
        String number = text(raw, "flight_number");
        String carrier = text(raw, "airline");
        if (departure == null || arrival == null || departure.equals(arrival)
                || number == null || !number.matches("[A-Za-z0-9 -]{1,24}") || carrier == null
                || carrier.length() > 160 || carrier.codePoints().anyMatch(Character::isISOControl)) {
            return Optional.empty();
        }
        var departureZone = zone(departure);
        var arrivalZone = zone(arrival);
        if (departureZone.isEmpty() || arrivalZone.isEmpty()) {
            return Optional.empty();
        }
        var start = local(from);
        var finish = local(to);
        if (start.isEmpty() || finish.isEmpty()) {
            return Optional.empty();
        }
        ZoneId z1 = departureZone.orElseThrow();
        ZoneId z2 = arrivalZone.orElseThrow();
        var t1 = start.orElseThrow();
        var t2 = finish.orElseThrow();
        if (z1.getRules().getValidOffsets(t1).isEmpty() || z2.getRules().getValidOffsets(t2).isEmpty()
                || !t2.atZone(z2).toInstant().isAfter(t1.atZone(z1).toInstant())) {
            return Optional.empty();
        }
        return Optional.of(new Segment(number, carrier, departure, arrival, t1, z1, t2, z2));
    }

    private Optional<ZoneId> zone(String iata) {
        return places.findByAirport(iata).map(city -> ZoneId.of(city.timeZone()));
    }

    private static Optional<LocalDateTime> local(JsonNode node) {
        var date = text(node, "date");
        var time = text(node, "time");
        if (date == null || time == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDateTime.of(LocalDate.parse(date), LocalTime.parse(time)));
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        }
    }

    private static Currency currency(JsonNode response, Currency fallback) {
        var node = response.path("search_parameters").path("currency");
        if (node.isMissingNode()) {
            return fallback;
        }
        try {
            return node.isString() ? Currency.getInstance(node.stringValue()) : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static ProviderPrice groupPrice(JsonNode candidate, Currency currency) {
        var price = candidate.path("price");
        if (currency == null || !price.isNumber()) {
            return null;
        }
        var amount = price.decimalValue();
        // Не превращаем отсутствие/невалидную цену в 0 и не пересчитываем на число взрослых.
        return amount.signum() > 0 && amount.precision() <= 19 && amount.scale() >= -16 && amount.scale() <= 2
                ? new ProviderPrice(amount, currency) : null;
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isString() && !value.stringValue().isBlank() ? value.stringValue().strip() : null;
    }

    private static Segment first(List<Segment> legs) { return legs.getFirst(); }
    private static Segment last(List<Segment> legs) { return legs.getLast(); }
}
