package ru.tripmind.integration.location;

import java.text.Normalizer;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.http.ProviderAttempt;
import ru.tripmind.integration.http.ProviderFailure;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.integration.http.ProviderCallBudget;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.place.CityStateMetadata;
import tools.jackson.databind.JsonNode;

/** Verified, opt-in geographic lookup. One geocode, then at most one airport lookup. */
public final class DynamicLocationResolver {
    @FunctionalInterface public interface Query { JsonNode get(List<String> path, Map<String,String> params); }
    public record Resolution(String countryCode, String countryName, List<PlaceDirectory.City> cities) {
        public Resolution { cities = List.copyOf(cities); }
    }
    public enum FailureReason {
        INVALID_HINT(false), GEO_NO_MATCH(false), GEO_AMBIGUOUS(false), GEO_INVALID(false),
        GEO_COUNTRY_MISMATCH(false), GEO_TIMEOUT(true), GEO_UNAVAILABLE(true), SEARCH_MISMATCH(false),
        SEARCH_TIMEOUT(true), SEARCH_UNAVAILABLE(true), SEARCH_RATE_LIMIT(false), REGISTRY_REJECTED(false);
        private final boolean retryable;
        FailureReason(boolean retryable) { this.retryable=retryable; }
        public boolean retryable() { return retryable; }
    }
    /** Exactly one of resolution/failure is non-null. Never includes provider payloads or raw hints. */
    public record AttemptResult(Resolution resolution, FailureReason failure) {
        public AttemptResult {
            if ((resolution == null) == (failure == null)) throw new IllegalArgumentException("Нужен один результат проверки.");
        }
        public boolean retryable() { return failure != null && failure.retryable(); }
    }
    private record GeoResult(JsonNode value, FailureReason failure) {}

    private static final Set<String> ISO = Set.of(Locale.getISOCountries());
    private static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(12);
    private static final Duration PATIENT_DEADLINE = Duration.ofSeconds(20);
    private final PlaceDirectory directory;
    private final Query geo, flights;
    private final Duration deadline;

    public DynamicLocationResolver(PlaceDirectory directory, Query geo, Query flights) {
        this(directory,geo,flights,false);
    }

    public DynamicLocationResolver(PlaceDirectory directory, Query geo, Query flights, boolean patient) {
        this.deadline = patient ? PATIENT_DEADLINE : DEFAULT_DEADLINE;
        this.directory = directory;
        this.geo = geo;
        this.flights = flights;
    }

    /** Does not imply a city or airport exists. Exact names may also name a city: clarify rather than choose. */
    public static Optional<String> countryCodeForHint(String hint) { return IsoCountryHints.code(hint); }
    public static Optional<String> canonicalCountry(String hint) { return countryCodeForHint(hint).map(IsoCountryHints::russian); }
    public static boolean isCityStateHint(String hint) { return countryCodeForHint(hint).filter(CityStateMetadata::isCityState).isPresent(); }
    private static boolean sameCityStateName(String value, String code) {
        return CityStateMetadata.isCityState(code) && countryCodeForHint(value).filter(code::equals).isPresent();
    }

    /** Input must be a geographic hint, never full chat. No I/O in an active transaction. */
    public Resolution resolve(String hint, boolean departure) {
        return verify(hint, departure, null).resolution();
    }

    /** A previously established country may constrain a city lookup, never broaden it. */
    public Resolution resolve(String hint, boolean departure, String expectedCountryCode) {
        return verify(hint,departure,expectedCountryCode).resolution();
    }

    public AttemptResult verify(String hint, boolean departure) { return verify(hint,departure,null); }

    public AttemptResult verify(String hint, boolean departure, String expectedCountryCode) {
        if (expectedCountryCode != null && !ISO.contains(expectedCountryCode))
            return failure(FailureReason.INVALID_HINT);
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || !safeName(hint) || Thread.currentThread().isInterrupted()) return failure(FailureReason.INVALID_HINT);
        String name = hint.strip();
        long started = System.nanoTime();
        try {
            var iso = countryCodeForHint(name);
            if (iso.isPresent() && expectedCountryCode != null && !expectedCountryCode.equals(iso.orElseThrow()))
                return failure(FailureReason.GEO_COUNTRY_MISMATCH);
            final String state = iso.filter(CityStateMetadata::isCityState).orElse(null);
            final String countryConstraint = state != null ? state : expectedCountryCode;
            if (state != null) {
                // Same-name verified city-state cache is usable, but country-only cache never is.
                var cached = directory.resolve(IsoCountryHints.russian(state)).directCity()
                        .filter(c -> state.equals(c.countryCode()) && sameCityStateName(c.name(),state));
                if (cached.isPresent()) return success(new Resolution(state,IsoCountryHints.russian(state),List.of(cached.orElseThrow())));
            }
            if (iso.isPresent() && state == null) {
                String code = iso.orElseThrow();
                if (expectedCountryCode != null && !expectedCountryCode.equals(code))
                    return failure(FailureReason.GEO_COUNTRY_MISMATCH);
                String label = IsoCountryHints.russian(code);
                var countryAliases = new LinkedHashSet<String>();
                for (String alias : List.of(label,IsoCountryHints.name(code,Locale.ENGLISH),name))
                    if (safeName(alias)) countryAliases.add(alias);
                // Country names never select a city, even if a city has the same name.
                directory.registerCountry(code,List.copyOf(countryAliases));
                ProviderAttempt.LOCATION_RESULT_ISO_COUNTRY.record();
                return success(new Resolution(code,label,List.of()));
            }
            if (expectedCountryCode != null && directory.countryCode(name).isEmpty()) {
                var sameCountry = directory.resolve(name).candidates().stream()
                        .filter(c -> expectedCountryCode.equals(c.countryCode())).toList();
                if (sameCountry.size() == 1)
                    return success(new Resolution(expectedCountryCode, IsoCountryHints.russian(expectedCountryCode), sameCountry));
                if (sameCountry.size() > 1) return failure(FailureReason.GEO_AMBIGUOUS);
            }
            var params = new java.util.HashMap<>(Map.of("text", state != null ? IsoCountryHints.russian(state) : name, "lang", "ru", "limit", "3", "format", "json"));
            if (countryConstraint != null) params.put("filter", "countrycode:"+countryConstraint.toLowerCase(Locale.ROOT));
            var geoResult = bounded(() -> geo.get(List.of("v1", "geocode", "search"), Map.copyOf(params)), deadline);
            if (geoResult.failure() != null) return failure(geoResult.failure());
            var geocoded = geoResult.value();
            if (geocoded == null) return failure(FailureReason.GEO_INVALID);
            if (!geocoded.path("results").isArray()) return failure(FailureReason.GEO_INVALID);
            var candidates = new ArrayList<JsonNode>();
            for (JsonNode row : geocoded.path("results")) {
                var type = row.path("result_type").asString("");
                var country = countryCode(row);
                var confidence = row.path("rank").path("confidence");
                if (country != null && safeName(row.path("country").asString(""))
                        && confidence.isNumber() && confidence.asDouble() >= .90 && confidence.asDouble() <= 1
                        && ("country".equals(type) || "city".equals(type) && safeName(row.path("city").asString("")))) {
                    if (countryConstraint != null && !countryConstraint.equals(country))
                        return failure(FailureReason.GEO_COUNTRY_MISMATCH);
                    if (state != null && (!sameCityStateName(row.path("country").asString(""),state)
                            || "city".equals(type) && !sameCityStateName(row.path("city").asString(""),state))) continue;
                    candidates.add(row);
                }
            }
            if (candidates.isEmpty()) return failure(FailureReason.GEO_NO_MATCH);
            // Preferred actual city row; the official same-name city-state classification
            // allows an equivalent country row to verify coordinates/timezone, not an airport.
            JsonNode pick = state == null ? candidates.getFirst() : candidates.stream()
                    .filter(row -> "city".equals(row.path("result_type").asString(""))).findFirst().orElse(candidates.getFirst());
            if (state == null) {
                for (JsonNode other : candidates.subList(1, candidates.size()))
                    if (!identity(pick).equals(identity(other))) return failure(FailureReason.GEO_AMBIGUOUS);
            } else if (candidates.stream().filter(row -> "city".equals(row.path("result_type").asString("")))
                    .map(row -> norm(row.path("city").asString(""))).distinct().count() > 1) {
                // Multiple distinct same-state city labels may be localized variants, but avoid guessing.
                return failure(FailureReason.GEO_AMBIGUOUS);
            }
            String code = countryCode(pick);
            String country = pick.path("country").asString("").strip();
            var aliases = new LinkedHashSet<String>();
            aliases.add(country);
            for (Locale l : List.of(Locale.ENGLISH, Locale.forLanguageTag("ru"))) {
                var label = new Locale.Builder().setRegion(code).build().getDisplayCountry(l);
                if (safeName(label)) aliases.add(label);
            }
            if (state == null && "country".equals(pick.path("result_type").asString(""))) {
                directory.registerCountry(code, List.copyOf(aliases));
                return success(new Resolution(code, country, List.of()));
            }
            String city = state != null ? IsoCountryHints.russian(state) : pick.path("city").asString("").strip();
            var lon = pick.path("lon"); var lat = pick.path("lat");
            var zone = pick.path("timezone").path("name").asString("");
            if (!lon.isNumber() || !lat.isNumber() || !coordinate(lon.asDouble(), 180)
                    || !coordinate(lat.asDouble(), 90) || !ZoneId.getAvailableZoneIds().contains(zone)) return failure(FailureReason.GEO_INVALID);
            // A full, high-confidence geocoder match can verify a user's short spelling
            // (e.g. Tel Aviv vs Tel Aviv-Yafo), but not an arbitrary substring.
            boolean verifiedAlias = "full_match".equals(pick.path("rank").path("match_type").asString(""))
                    && pick.path("rank").path("confidence").asDouble() >= .97;
            String lookupName = state != null ? country : verifiedAlias ? name : city;
            var matchedAliases = new LinkedHashSet<String>();
            matchedAliases.add(city);
            if (state != null) {
                for (String alias : List.of(IsoCountryHints.name(state,Locale.ENGLISH),country,name))
                    if (safeName(alias) && sameCityStateName(alias,state)) matchedAliases.add(alias);
            }
            Duration remaining = deadline.minusNanos(System.nanoTime()-started);
            if (remaining.toMillis() < 1) return failure(FailureReason.GEO_TIMEOUT);
            // The transport participates in the existing JVM-wide SearchAPI cap.
            var budget = new ProviderCallBudget(remaining, 0);
            JsonNode result;
            try { result = budget.inScope(() -> flights.get(List.of("search"), Map.of(
                    "engine", "google_flights_location_search", "q", lookupName+", "+country,
                    "hl", "ru", "search_type", departure ? "departure" : "arrival")));
            } catch (ProviderFailure failed) {
                return failure(switch (failed.kind()) {
                    case TIMEOUT -> FailureReason.SEARCH_TIMEOUT;
                    case RATE_LIMIT -> FailureReason.SEARCH_RATE_LIMIT;
                    case INVALID_JSON, RESPONSE_TOO_LARGE, HTTP_STATUS -> FailureReason.SEARCH_MISMATCH;
                    case UPSTREAM, TRANSPORT -> FailureReason.SEARCH_UNAVAILABLE;
                });
            } catch (RuntimeException failed) {
                return failure(FailureReason.SEARCH_UNAVAILABLE);
            }
            if (result == null || !result.path("locations").isArray()) return failure(FailureReason.SEARCH_MISMATCH);
            var airportMatches = new ArrayList<List<String>>();
            for (JsonNode row : result.path("locations")) {
                if (!"city".equals(row.path("type").asString(""))) continue;
                String shortName = row.path("short_name").asString("");
                String full = row.path("full_name").asString("");
                String titleCity = full.split(",", 2)[0];
                boolean canonical = same(city, shortName) || same(city, titleCity)
                        || state != null && (sameCityStateName(shortName,state) || sameCityStateName(titleCity,state));
                boolean exactVerifiedAlias = verifiedAlias && (same(name,shortName) || same(name,titleCity));
                if (!canonical && !exactVerifiedAlias) continue;
                // SearchAPI city title must include verified country, not just the ambiguous short name.
                var description = row.path("description").asString("");
                // Explicit recognized foreign country must not pass because a city-state's
                // name also occurs in the city title. The same-name city-state may
                // otherwise be the entire provider title (e.g. "Singapore").
                var suffix = full.contains(",") ? countryCodeForHint(full.substring(full.lastIndexOf(',')+1)) : Optional.<String>empty();
                if (suffix.isPresent() && !code.equals(suffix.orElseThrow())) continue;
                var describedCountry = countryCodeForHint(description.replaceFirst("(?iu)^\\s*(?:city in|город (?:в|во))\\s+", ""));
                if (describedCountry.isPresent() && !code.equals(describedCountry.orElseThrow())) continue;
                boolean stateEvidence = state != null && (sameCityStateName(full,state)
                        || suffix.filter(state::equals).isPresent());
                if (!stateEvidence && !suffix.filter(code::equals).isPresent()
                        && !describedCountry.filter(code::equals).isPresent()
                        && !aliases.stream().anyMatch(a -> containsName(full,a)||containsName(description,a))) continue;
                if (!row.path("airports").isArray()) continue;
                var codes = new LinkedHashSet<String>();
                for (var airport : row.path("airports")) {
                    String iata = airport.path("airport_code").asString("");
                    if ("airport".equals(airport.path("type").asString("")) && iata.matches("[A-Z]{3}")
                            // Nearby foreign airports are not silently assigned to a city-state.
                            && (state == null || sameCityStateName(airport.path("city").asString(""),state))) codes.add(iata);
                }
                if (!codes.isEmpty() && codes.size() <= 8) {
                    airportMatches.add(codes.stream().sorted().toList());
                    if (safeName(shortName)) matchedAliases.add(shortName);
                    if (exactVerifiedAlias) matchedAliases.add(name);
                }
            }
            if (airportMatches.isEmpty() || airportMatches.stream().anyMatch(a -> !a.equals(airportMatches.getFirst()))) return failure(FailureReason.SEARCH_MISMATCH);
            List<String> airports = airportMatches.getFirst();
            var existing = airports.stream().map(directory::findByAirport).flatMap(java.util.Optional::stream).distinct().toList();
            if (!existing.isEmpty()) {
                if (existing.size()!=1 || !existing.getFirst().countryCode().equals(code)
                        || matchedAliases.stream().noneMatch(alias -> same(existing.getFirst().name(),alias))) return failure(FailureReason.REGISTRY_REJECTED);
                return success(new Resolution(code, country, existing));
            }
            var saved = directory.registerVerified(code, List.copyOf(aliases), code+":"+airports.getFirst(),
                    city, List.copyOf(matchedAliases), airports, zone, List.of(lon.asDouble(), lat.asDouble()));
            return success(new Resolution(code, country, List.of(saved)));
        } catch (RuntimeException ignored) { return failure(FailureReason.REGISTRY_REJECTED); }
    }

    private static GeoResult bounded(Supplier<JsonNode> action, Duration timeout) {
        var f = new FutureTask<>(action::get);
        Thread.startVirtualThread(f);
        try { return new GeoResult(f.get(timeout.toNanos(), TimeUnit.NANOSECONDS), null); }
        catch (InterruptedException stop) { Thread.currentThread().interrupt(); f.cancel(true); return new GeoResult(null,FailureReason.GEO_TIMEOUT); }
        catch (TimeoutException expired) { f.cancel(true); return new GeoResult(null,FailureReason.GEO_TIMEOUT); }
        catch (ExecutionException unavailable) {
            return new GeoResult(null,unavailable.getCause() instanceof GeoapifyPlaces.Unavailable u && u.timedOut()
                    ? FailureReason.GEO_TIMEOUT : FailureReason.GEO_UNAVAILABLE);
        }
    }
    private static AttemptResult success(Resolution resolution) { return new AttemptResult(resolution,null); }
    private static AttemptResult failure(FailureReason reason) {
        ProviderAttempt.valueOf(reason == FailureReason.INVALID_HINT ? "LOCATION_HINT_INVALID" : "LOCATION_"+reason.name()).record();
        return new AttemptResult(null,reason);
    }
    private static boolean coordinate(double n, int bound) { return Double.isFinite(n) && Math.abs(n)<=bound; }
    private static String countryCode(JsonNode row) {
        String code = row.path("country_code").asString("").toUpperCase(Locale.ROOT);
        return ISO.contains(code) ? code : null;
    }
    private static String identity(JsonNode row) {
        return countryCode(row)+":"+row.path("result_type").asString("")+":"+norm(row.path("city").asString(""));
    }
    private static String norm(String v) {
        return Normalizer.normalize(v.strip(),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace('ё','е').replaceAll("[^\\p{L}]+"," ").strip();
    }
    private static boolean safeName(String v) {
        return v != null && v.length() <= 80 && v.strip().matches("[\\p{L}][\\p{L}\\p{M} .’'-]{0,79}")
                && v.strip().split("\\s+").length <= 6
                && !norm(v).matches(".*\\b(?:пароль|токен|секрет|ключ|password|token|secret|credential|apikey|api key)\\b.*");
    }
    private static boolean same(String a,String b) { return norm(a).equals(norm(b)); }
    private static boolean containsName(String text,String name) {
        return (" "+norm(text)+" ").contains(" "+norm(name)+" ");
    }
}
