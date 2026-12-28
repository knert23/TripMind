package ru.tripmind.planning.live;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.integration.http.ProviderCallBudget;
import ru.tripmind.integration.http.ProviderFailure;
import ru.tripmind.integration.searchapi.AirbnbDiagnostics;
import ru.tripmind.integration.searchapi.AirbnbResponseException;
import ru.tripmind.integration.searchapi.HotelResponseException;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;

/** Композиция вариантов и диагностики. К поставщикам обращается только вне транзакций БД. */
public final class LivePlanningService {
    private final PlaceDirectory places;
    private final FlightPort flights;
    private final Map<StayPort.Type, StayPort> stays;
    private final BudgetPricing pricing;
    private final Clock clock;
    private final ExecutorService executor;
    private final Duration timeout;
    private final int retries;

    public LivePlanningService(PlaceDirectory places, FlightPort flights, StayPort hotels,
                               BudgetPricing pricing, Clock clock) {
        this(places, flights, Map.of(StayPort.Type.HOTEL, hotels), pricing, clock);
    }

    public LivePlanningService(PlaceDirectory places, FlightPort flights, Map<StayPort.Type, StayPort> stays,
                               BudgetPricing pricing, Clock clock) {
        this(places, flights, stays, pricing, clock, ForkJoinPool.commonPool(), Duration.ofSeconds(15), 1);
    }

    public LivePlanningService(PlaceDirectory places, FlightPort flights, Map<StayPort.Type, StayPort> stays,
                               BudgetPricing pricing, Clock clock, ExecutorService executor,
                               Duration timeout, int retries) {
        this.places = Objects.requireNonNull(places);
        this.flights = Objects.requireNonNull(flights);
        this.stays = Map.copyOf(stays);
        this.pricing = Objects.requireNonNull(pricing);
        this.clock = Objects.requireNonNull(clock);
        this.executor = Objects.requireNonNull(executor);
        this.timeout = Objects.requireNonNull(timeout);
        this.retries = retries;
        // Проверяем настройки и при старте, не только при первом поиске.
        new ProviderCallBudget(timeout, retries);
    }

    public List<Candidate> plan(Request request) {
        return assemble(request).candidates();
    }

    // Раздельные запросы агента используют те же проверки маршрута и таймауты, что и общий подбор.
    public List<FlightPort.Offer> agentFlights(Request request) {
        var route = places.route(request.originId(), request.destinationId()).orElseThrow();
        var query = new FlightPort.Query(route.origin().airportCodes(), route.destination().airportCodes(),
                request.outbound(),request.inbound(),request.adults(),request.budget().currency());
        return new ProviderCallBudget(timeout,0).inScope(() -> flights.find(query)).stream()
                .filter(f -> OptionRanker.validFlight(request,route,f)).toList();
    }

    public List<StayPort.Offer> agentStays(StayPort.Query query) {
        var provider = Objects.requireNonNull(stays.get(query.type()));
        return new ProviderCallBudget(timeout,0).inScope(() -> provider.find(query)).stream()
                .filter(s -> s.type()==query.type() && s.checkIn().equals(query.checkIn())
                        && s.checkOut().equals(query.checkOut())).toList();
    }

    public boolean supports(StayPort.Type type) { return stays.containsKey(type); }

    public OptionRanker.Ranking ranked(Request request) {
        return outcome(request).ranking();
    }

    public Outcome outcome(Request request) {
        var assembly = assemble(request);
        var ranking = new OptionRanker().rank(request, assembly.route(), assembly.candidates());
        if (AirbnbDiagnostics.enabled() && request.stayTypes().contains(StayPort.Type.APARTMENT)) {
            long apartmentCandidates = assembly.candidates().stream()
                    .filter(candidate -> candidate.stay().type() == StayPort.Type.APARTMENT).count();
            long apartmentTop = ranking.options().stream()
                    .filter(card -> card.candidate().stay().type() == StayPort.Type.APARTMENT).count();
            AirbnbDiagnostics.ranking(apartmentCandidates, apartmentTop);
            AirbnbCandidateEvidence.record(request, assembly.candidates());
        }
        Optional<FlightOnly> flightOnly = Optional.empty();
        if (ranking.options().isEmpty() && assembly.candidates().isEmpty() && assembly.stayFailed()) {
            flightOnly = assembly.flights().stream()
                    .sorted(Comparator.comparing((FlightPort.Offer offer) -> offer.groupTotal() == null)
                            .thenComparing(offer -> offer.outbound().getFirst().departureLocal())
                            .thenComparing(offer -> offer.inbound().getFirst().departureLocal()))
                    .findFirst().map(flight -> new FlightOnly(flight, assembly.budget().inScope(() ->
                            assembly.pricing().quote(Optional.ofNullable(flight.groupTotal()), Optional.empty(),
                                    request.budget().currency(), assembly.checkedOn()))));
        }
        State state = assembly.warnings().isEmpty() ? State.COMPLETED
                : assembly.flights().isEmpty() ? State.FAILED : State.PARTIAL;
        return new Outcome(state, ranking, flightOnly, assembly.warnings());
    }

    /** Возвращает только новые проверенные пары. Старое жильё не запрашивается и не переподтверждается. */
    public Replacement replacement(Request request, List<FlightPort.SegmentKey> outbound,
                                   List<FlightPort.SegmentKey> previousInbound, Predicate<LocalTime> window) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Поставщики вызываются только вне транзакций TripMind.");
        }
        var budget = new ProviderCallBudget(timeout, retries);
        var route = places.route(request.originId(), request.destinationId()).orElseThrow();
        var currency = request.budget().currency();
        var warnings = new LinkedHashSet<Warning>();
        FlightPort.Coverage coverage;
        try {
            coverage = budget.inScope(() -> flights.findWithPinnedOutbound(new FlightPort.Query(
                    route.origin().airportCodes(), route.destination().airportCodes(), request.outbound(),
                    request.inbound(), request.adults(), currency), outbound));
        } catch (ProviderFailure failure) {
            return new Replacement(List.of(), true, List.of(warning("FLIGHTS", failure)));
        }
        if (coverage.incomplete()) {
            warnings.add(new Warning("FLIGHT_SOURCE_PARTIAL", "FLIGHTS",
                    "Не все пары для исходного вылета удалось подтвердить."));
        }
        var quotes = new ArrayList<FlightOnly>();
        var perSearch = pricing.forSearch();
        LocalDate checkedOn = LocalDate.now(clock);
        for (var offer : coverage.offers()) {
            if (!OptionRanker.validFlight(request, route, offer)
                    || !FlightPort.SegmentKey.keys(offer.outbound()).equals(outbound)
                    || FlightPort.SegmentKey.keys(offer.inbound()).equals(previousInbound)
                    || offer.inbound().stream().anyMatch(segment ->
                        segment.departureZone().getRules().getValidOffsets(segment.departureLocal()).size() != 1
                        || segment.arrivalZone().getRules().getValidOffsets(segment.arrivalLocal()).size() != 1)
                    || !window.test(offer.inbound().getFirst().departureLocal().toLocalTime())) {
                continue;
            }
            if (offer.groupTotal() == null || offer.groupTotal().amount().signum() <= 0) {
                warnings.add(new Warning("FLIGHT_PRICE_UNAVAILABLE", "FLIGHTS",
                        "Цена новой пары за всех путешественников не подтверждена."));
                continue;
            }
            var quote = budget.inScope(() -> perSearch.quote(Optional.of(offer.groupTotal()), Optional.empty(),
                    currency, checkedOn));
            quotes.add(new FlightOnly(offer, quote));
        }
        return new Replacement(List.copyOf(quotes), !warnings.isEmpty(), List.copyOf(warnings));
    }

    private Assembly assemble(Request request) {
        Objects.requireNonNull(request);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Поставщики вызываются только вне транзакций TripMind.");
        }
        var budget = new ProviderCallBudget(timeout, retries);
        var perSearchPricing = pricing.forSearch();
        var route = places.route(request.originId(), request.destinationId())
                .orElseThrow(() -> new IllegalArgumentException("Подтвердите два города поездки."));
        var currency = request.budget().currency();
        var checkedOn = LocalDate.now(clock);
        var warnings = new LinkedHashSet<Warning>();
        List<FlightPort.Offer> verified;
        try {
            var coverage = budget.inScope(() -> flights.findWithCoverage(new FlightPort.Query(
                    route.origin().airportCodes(), route.destination().airportCodes(), request.outbound(),
                    request.inbound(), request.adults(), currency)));
            verified = coverage.offers().stream().filter(offer -> OptionRanker.validFlight(request, route, offer)).toList();
            if (coverage.incomplete()) {
                warnings.add(new Warning("FLIGHT_SOURCE_PARTIAL", "FLIGHTS", "Не все варианты перелёта удалось проверить."));
            }
        } catch (ProviderFailure failure) {
            warnings.add(warning("FLIGHTS", failure));
            verified = List.of();
        }
        if (verified.isEmpty()) {
            return new Assembly(route, List.of(), List.of(), false, List.copyOf(warnings), budget, perSearchPricing, checkedOn);
        }

        var pending = new LinkedHashMap<StayPort.Query, Future<List<StayPort.Offer>>>();
        boolean stayFailed = false;
        for (var flight : verified) {
            // Заселение после последнего прилёта, выезд в день первого обратного вылета.
            var arrival = flight.outbound().getLast().arrivalLocal().toLocalDate();
            var departure = flight.inbound().getFirst().departureLocal().toLocalDate();
            for (var type : request.stayTypes().stream().sorted().toList()) {
                var provider = stays.get(type);
                if (provider == null) {
                    warnings.add(new Warning("SOURCE_NOT_CONFIGURED", source(type), "Источник проживания не настроен."));
                    stayFailed = true;
                    continue;
                }
                var query = new StayPort.Query(route.destination().id(), route.destination().name(),
                        arrival, departure, request.adults(), type, currency);
                if (!pending.containsKey(query)) {
                    try {
                        if (budget.remaining().isZero()) throw new RejectedExecutionException();
                        pending.put(query, executor.submit(() -> budget.inScope(() -> provider.find(query))));
                    } catch (RejectedExecutionException busy) {
                        // Помечаем запрос, чтобы не пытаться поставить дубль для совпадающего периода.
                        pending.put(query, null);
                    }
                }
            }
        }

        var checkedStays = new LinkedHashMap<StayPort.Query, List<StayPort.Offer>>();
        try {
            for (var entry : pending.entrySet()) {
                var query = entry.getKey();
                try {
                    var future = entry.getValue();
                    if (future == null) {
                        if (budget.remaining().isZero()) throw new TimeoutException();
                        throw new RejectedExecutionException();
                    }
                    var offers = future.get(budget.remaining().toNanos(), TimeUnit.NANOSECONDS);
                    checkedStays.put(query, offers.stream().filter(stay -> stay.type() == query.type()
                            && query.checkIn().equals(stay.checkIn()) && query.checkOut().equals(stay.checkOut())).toList());
                } catch (TimeoutException expired) {
                    if (entry.getValue() != null) entry.getValue().cancel(true);
                    stayFailed = true;
                    warnings.add(timeout(source(query.type())));
                } catch (InterruptedException stopped) {
                    if (entry.getValue() != null) entry.getValue().cancel(true);
                    Thread.currentThread().interrupt();
                    stayFailed = true;
                    warnings.add(timeout(source(query.type())));
                } catch (ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    stayFailed = true;
                    if (cause instanceof ProviderFailure provider) {
                        warnings.add(warning(source(query.type()), provider));
                    } else if (cause instanceof HotelResponseException || cause instanceof AirbnbResponseException) {
                        warnings.add(invalid(source(query.type())));
                    } else if (cause instanceof IllegalArgumentException invalidRequest) {
                        warnings.add(new Warning("SOURCE_REQUEST_REJECTED", source(query.type()),
                                "Источник не поддерживает условия проживания."));
                    } else if (cause instanceof RuntimeException runtime) {
                        throw runtime;
                    } else if (cause instanceof Error fatal) {
                        throw fatal;
                    } else {
                        throw new IllegalStateException("Не удалось проверить источник проживания.");
                    }
                } catch (RejectedExecutionException busy) {
                    stayFailed = true;
                    warnings.add(new Warning("SOURCE_BUSY", source(query.type()), "Не удалось выделить время на источник проживания."));
                }
            }
        } finally {
            pending.values().stream().filter(Objects::nonNull)
                    .filter(future -> !future.isDone()).forEach(future -> future.cancel(true));
        }

        var candidates = new ArrayList<Candidate>();
        for (var flight : verified) {
            var checkIn = flight.outbound().getLast().arrivalLocal().toLocalDate();
            var checkOut = flight.inbound().getFirst().departureLocal().toLocalDate();
            for (var type : request.stayTypes().stream().sorted().toList()) {
                var query = new StayPort.Query(route.destination().id(), route.destination().name(), checkIn, checkOut,
                        request.adults(), type, currency);
                var offers = checkedStays.getOrDefault(query, List.of());
                boolean hasVerifiedStayPrice = offers.stream().anyMatch(stay -> stay.stayTotal() != null);
                for (var stay : offers) {
                    // Непроверенная строка не ухудшает источник с доступной подтверждённой ценой за тот же период.
                    if (stay.stayTotal() == null && hasVerifiedStayPrice) continue;
                    var quote = budget.inScope(() -> perSearchPricing.quote(Optional.ofNullable(flight.groupTotal()),
                            Optional.ofNullable(stay.stayTotal()), currency, checkedOn));
                    if (flight.groupTotal() == null) {
                        warnings.add(new Warning("FLIGHT_PRICE_UNAVAILABLE", "FLIGHTS", "Полная цена перелёта не подтверждена."));
                    }
                    if (stay.stayTotal() == null) {
                        warnings.add(new Warning("STAY_PRICE_UNAVAILABLE", source(type), "Полная цена проживания не подтверждена."));
                    }
                    if (flight.groupTotal() != null && stay.stayTotal() != null && quote.total().isEmpty()) {
                        warnings.add(new Warning("EXCHANGE_RATE_UNAVAILABLE", "EXCHANGE", "Стоимость в валюте бюджета не подтверждена."));
                    }
                    candidates.add(new Candidate(flight, stay, quote));
                }
            }
        }
        return new Assembly(route, verified, List.copyOf(candidates), stayFailed, List.copyOf(warnings),
                budget, perSearchPricing, checkedOn);
    }

    private static String source(StayPort.Type type) { return type == StayPort.Type.HOTEL ? "HOTELS" : "APARTMENTS"; }

    private static Warning timeout(String source) {
        return new Warning("SOURCE_TIMEOUT", source, "Источник не ответил вовремя.");
    }

    private static Warning invalid(String source) {
        return new Warning("SOURCE_RESPONSE_INVALID", source, "Не удалось подтвердить данные источника.");
    }

    private static Warning warning(String source, ProviderFailure failure) {
        return switch (failure.kind()) {
            case TIMEOUT -> timeout(source);
            case RATE_LIMIT -> new Warning("SOURCE_RATE_LIMIT", source, "Источник временно ограничил число запросов.");
            case INVALID_JSON, RESPONSE_TOO_LARGE -> invalid(source);
            default -> new Warning("SOURCE_UNAVAILABLE", source, "Источник временно недоступен.");
        };
    }

    public record Request(String originId, String destinationId, LocalDate outbound, LocalDate inbound,
                          int adults, ProviderPrice budget, Set<StayPort.Type> stayTypes, boolean beach) {
        public Request(String originId, String destinationId, LocalDate outbound, LocalDate inbound,
                       int adults, ProviderPrice budget, Set<StayPort.Type> stayTypes) {
            this(originId, destinationId, outbound, inbound, adults, budget, stayTypes, false);
        }
        public Request {
            Objects.requireNonNull(outbound);
            Objects.requireNonNull(inbound);
            Objects.requireNonNull(budget);
            stayTypes = Set.copyOf(stayTypes);
            if (!inbound.isAfter(outbound) || adults < 1 || adults > 9 || budget.amount().signum() <= 0 || stayTypes.isEmpty()) {
                throw new IllegalArgumentException("Некорректные условия планирования.");
            }
        }
    }

    private record Assembly(PlaceDirectory.Route route, List<FlightPort.Offer> flights, List<Candidate> candidates,
                            boolean stayFailed, List<Warning> warnings, ProviderCallBudget budget,
                            BudgetPricing pricing, LocalDate checkedOn) {}

    public record Candidate(FlightPort.Offer flight, StayPort.Offer stay, BudgetPricing.Quote price) {}
    public record FlightOnly(FlightPort.Offer flight, BudgetPricing.Quote price) {}
    public record Replacement(List<FlightOnly> pairs, boolean incomplete, List<Warning> warnings) {}
    public record Warning(String code, String source, String message) {}
    public enum State { COMPLETED, PARTIAL, FAILED }
    public record Outcome(State state, OptionRanker.Ranking ranking, Optional<FlightOnly> flightOnly,
                          List<Warning> warnings) {}
}
