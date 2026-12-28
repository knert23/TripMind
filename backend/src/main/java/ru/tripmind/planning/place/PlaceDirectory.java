package ru.tripmind.planning.place;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import javax.sql.DataSource;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.ArrayNode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Базовые направления + проверенный динамический реестр, сохраняемый в PostgreSQL. */
@Component
@DependsOnDatabaseInitialization
public final class PlaceDirectory {
    private static final Pattern CITY_ID = Pattern.compile("[A-Z]{2}:[A-Z][A-Z0-9_-]*");
    private static final Pattern AIRPORT = Pattern.compile("[A-Z]{3}");
    private static final Pattern VERIFIED_NAME = Pattern.compile("[\\p{L}\\p{M}\\p{N} .'’–-]{1,120}");
    private static final Set<String> ISO_COUNTRIES = Set.of(Locale.getISOCountries());
    private final JsonMapper mapper;
    private final ObjectNode baseline;
    private final PlaceRegistryStore store;
    private ObjectNode dynamic;
    private volatile Index index;

    private record Index(Map<String, City> cities, Map<String, City> airports,
                         Map<String, Resolution> names, List<String> leadingNames,
                         Map<String, String> countryCodes) {}

    @Autowired
    public PlaceDirectory(JsonMapper mapper, ObjectProvider<DataSource> dataSources) throws IOException {
        this(mapper, readCatalog(mapper), dataSources.getIfAvailable());
    }

    public PlaceDirectory(JsonMapper mapper) throws IOException {
        this(mapper, readCatalog(mapper), null);
    }

    PlaceDirectory(JsonMapper mapper, JsonNode base, DataSource source) {
        this.mapper = mapper;
        this.baseline = (ObjectNode) base.deepCopy();
        this.store = source == null ? null : new PlaceRegistryStore(source, mapper);
        this.dynamic = store == null ? empty(mapper) : store.load();
        this.index = build(combined(dynamic));
    }

    private static ObjectNode empty(JsonMapper mapper) {
        var root = mapper.createObjectNode().put("version", 1);
        root.putArray("countries"); root.putArray("cities");
        return root;
    }

    private static JsonNode readCatalog(JsonMapper mapper) throws IOException {
        try (InputStream file = new ClassPathResource("places/v1.json").getInputStream()) {
            return mapper.readTree(file);
        }
    }

    static PlaceDirectory from(JsonNode source) {
        return new PlaceDirectory(JsonMapper.builder().build(), source, null);
    }

    private static Index build(JsonNode root) {
        if (root == null || !root.isObject() || root.path("version").asInt(-1) != 1
                || !root.path("countries").isArray() || !root.path("cities").isArray()) {
            throw invalid("формат или версия");
        }
        Map<String, Set<String>> countryAliases = new LinkedHashMap<>();
        for (JsonNode n : root.path("countries")) {
            String code = text(n, "code");
            if (!ISO_COUNTRIES.contains(code) || countryAliases.putIfAbsent(code, names(n, code)) != null) {
                throw invalid("код страны");
            }
        }

        Map<String, City> byId = new LinkedHashMap<>();
        Map<String, City> byAirport = new HashMap<>();
        Map<String, List<City>> byCountry = new LinkedHashMap<>();
        Map<String, LinkedHashSet<City>> cityNames = new HashMap<>();
        for (JsonNode n : root.path("cities")) {
            String id = text(n, "id");
            String code = text(n, "countryCode");
            String name = text(n, "name");
            String zone = text(n, "timeZone");
            if (!CITY_ID.matcher(id).matches() || !id.startsWith(code + ":") || !countryAliases.containsKey(code)
                    || !ZoneId.getAvailableZoneIds().contains(zone)) {
                throw invalid("город или часовой пояс");
            }
            var rawCenter = n.path("center");
            if (!rawCenter.isArray() || rawCenter.size() != 2) throw invalid("координаты");
            double lon = coordinate(rawCenter.get(0), 180);
            double lat = coordinate(rawCenter.get(1), 90);
            var rawAirports = n.path("airportCodes");
            if (!rawAirports.isArray() || rawAirports.isEmpty()) throw invalid("аэропорты");
            List<String> codes = new ArrayList<>();
            for (JsonNode v : rawAirports) {
                if (!v.isString() || !AIRPORT.matcher(v.stringValue()).matches() || codes.contains(v.stringValue())) {
                    throw invalid("код аэропорта");
                }
                codes.add(v.stringValue());
            }
            City city = new City(id, name, code, List.copyOf(codes), zone, List.of(lon, lat));
            if (byId.putIfAbsent(id, city) != null) throw invalid("повтор ID города");
            for (String airport : codes) {
                if (byAirport.putIfAbsent(airport, city) != null) throw invalid("повтор кода аэропорта");
            }
            byCountry.computeIfAbsent(code, value -> new ArrayList<>()).add(city);
            for (String alias : names(n, name)) {
                cityNames.computeIfAbsent(alias, value -> new LinkedHashSet<>()).add(city);
            }
        }
        if (byId.isEmpty()) throw invalid("города");
        Map<String, LinkedHashSet<City>> rawChoices = new HashMap<>();
        countryAliases.forEach((country, aliases) -> aliases.forEach(alias ->
                rawChoices.computeIfAbsent(alias, value -> new LinkedHashSet<>()).addAll(byCountry.getOrDefault(country, List.of()))));
        Map<String, Resolution> lookup = new HashMap<>();
        cityNames.forEach((name, candidates) -> lookup.put(name, new Resolution(
                candidates.size() == 1 ? Match.CITY : Match.SELECT_CITY, List.copyOf(candidates))));
        rawChoices.forEach((name, candidates) -> {
            var direct = cityNames.get(name);
            if (direct != null) candidates.addAll(direct);
            // Only a verified single city of the same-name city-state may be direct.
            // A city/country-name collision elsewhere still requires the user to choose.
            boolean cityState = candidates.size() == 1 && CityStateMetadata.isCityState(candidates.iterator().next().countryCode())
                    && direct != null && direct.size() == 1 && direct.equals(candidates)
                    && countryAliases.get(candidates.iterator().next().countryCode()).contains(name);
            lookup.put(name, new Resolution(cityState ? Match.CITY : Match.SELECT_CITY, List.copyOf(candidates)));
        });
        var leadingNames = lookup.keySet().stream().sorted((a, b) -> {
            int length = Integer.compare(b.length(), a.length());
            return length != 0 ? length : a.compareTo(b);
        }).toList();
        Map<String,String> countryCodes = new HashMap<>();
        Set<String> ambiguous = new java.util.HashSet<>();
        countryAliases.forEach((code, aliases) -> aliases.forEach(alias -> {
            var old = countryCodes.putIfAbsent(alias, code);
            if (old != null && !old.equals(code)) ambiguous.add(alias);
        }));
        ambiguous.forEach(countryCodes::remove);
        return new Index(Map.copyOf(byId), Map.copyOf(byAirport), Map.copyOf(lookup), leadingNames, Map.copyOf(countryCodes));
    }

    /** Код страны только по подтверждённому алиасу, не по догадке. */
    public Optional<String> countryCode(String alias) {
        return Optional.ofNullable(index.countryCodes().get(normalize(alias)));
    }

    /** Поставщик передает исключительно проверенные географические названия, не текст диалога. */
    public synchronized void registerCountry(String countryCode, List<String> aliases) {
        var next = dynamic.deepCopy();
        addCountry(next, countryCode, aliases);
        publish(next);
    }

    public synchronized City registerVerified(String countryCode, List<String> countryAliases,
                                              String cityId, String canonicalName, List<String> cityAliases,
                                              List<String> airportCodes, String tz, List<Double> center) {
        if (cityId == null || cityId.length() > 40 || !CITY_ID.matcher(cityId).matches()
                || !cityId.startsWith(countryCode + ":") || airportCodes == null || airportCodes.isEmpty()
                || airportCodes.size() > 24 || center == null || center.size() != 2 || tz == null
                || !ZoneId.getAvailableZoneIds().contains(tz)) throw invalid("город");
        for (var airport : airportCodes) if (airport == null || !AIRPORT.matcher(airport).matches()) throw invalid("код аэропорта");
        if (center.stream().anyMatch(v -> v == null || !Double.isFinite(v))) throw invalid("координаты");
        String name = verifiedName(canonicalName);
        var candidate = new City(cityId, name, countryCode, List.copyOf(airportCodes), tz, List.copyOf(center));
        var existing = find(cityId);
        if (existing.isPresent()) {
            if (!existing.get().equals(candidate)) throw invalid("конфликт ID города");
            return existing.get();
        }
        var next = dynamic.deepCopy();
        addCountry(next, countryCode, countryAliases);
        var city = next.withArray("cities").addObject().put("id",cityId).put("name",name)
                .put("countryCode",countryCode).put("timeZone",tz);
        city.set("airportCodes", mapper.valueToTree(airportCodes));
        city.set("center", mapper.valueToTree(center));
        city.set("aliases", mapper.valueToTree(verifiedAliases(cityAliases)));
        publish(next);
        return find(cityId).orElseThrow();
    }

    private void addCountry(ObjectNode target, String code, List<String> aliases) {
        if (code == null || !ISO_COUNTRIES.contains(code)) throw invalid("код страны");
        var countries = target.withArray("countries");
        ObjectNode country = null;
        for (var n : countries) if (n.path("code").asString().equals(code)) { country = (ObjectNode)n; break; }
        if (country == null) country = countries.addObject().put("code",code);
        var a = country.withArray("aliases");
        var current = new LinkedHashSet<String>();
        a.forEach(n -> current.add(n.asString()));
        current.addAll(verifiedAliases(aliases));
        if (current.size() > 100) throw invalid("псевдонимы страны");
        country.set("aliases",mapper.valueToTree(current));
    }

    private ObjectNode combined(ObjectNode next) {
        var result = baseline.deepCopy();
        var countries = result.withArray("countries");
        for (var c : next.withArray("countries")) {
            var existing = java.util.stream.StreamSupport.stream(countries.spliterator(),false)
                    .filter(x -> x.path("code").asString().equals(c.path("code").asString())).findFirst();
            if (existing.isPresent()) {
                var a = ((ObjectNode)existing.get()).withArray("aliases");
                var values = new LinkedHashSet<String>(); a.forEach(n -> values.add(n.asString()));
                c.path("aliases").forEach(n -> values.add(n.asString()));
                ((ObjectNode)existing.get()).set("aliases",mapper.valueToTree(values));
            } else countries.add(c.deepCopy());
        }
        for (var city : next.withArray("cities")) result.withArray("cities").add(city.deepCopy());
        return result;
    }

    private void publish(ObjectNode next) {
        if (next.equals(dynamic)) return;
        Index checked = build(combined(next));
        if (store != null) store.save(dynamic, next);
        dynamic = next;
        index = checked;
    }

    private static String verifiedName(String text) {
        if (text == null) throw invalid("название");
        var value = Normalizer.normalize(text, Normalizer.Form.NFKC).strip().replaceAll("(?U)\\s+", " ");
        if (!VERIFIED_NAME.matcher(value).matches() || value.codePoints().noneMatch(Character::isLetter))
            throw invalid("название");
        return value;
    }

    private static List<String> verifiedAliases(List<String> aliases) {
        if (aliases == null || aliases.size() > 100) throw invalid("псевдонимы");
        return aliases.stream().map(PlaceDirectory::verifiedName).distinct().toList();
    }

    /** Стабильный порядок для публичного каталога клиентских подписей. */
    public List<City> allCities() {
        return index.cities().values().stream().sorted(java.util.Comparator.comparing(City::id)).toList();
    }

    /** ID из подтверждённых условий. Не угадывает по имени или по трёхбуквенному коду. */
    public Optional<City> find(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(index.cities().get(id));
    }

    public Optional<City> findByAirport(String iata) {
        return iata == null ? Optional.empty() : Optional.ofNullable(index.airports().get(iata));
    }

    public Optional<Route> route(String originId, String destinationId) {
        if (Objects.equals(originId, destinationId)) return Optional.empty();
        return find(originId).flatMap(origin -> find(destinationId).map(destination -> new Route(origin, destination)));
    }

    /** Страна либо общий псевдоним требует выбора. Исключение — подтверждённый одноимённый город-государство. */
    public Resolution resolve(String input) {
        var exact = find(input == null ? null : input.strip());
        return exact.map(city -> new Resolution(Match.CITY, List.of(city)))
                .orElseGet(() -> index.names().getOrDefault(normalize(input), Resolution.UNKNOWN));
    }

    /** Ищет наиболее длинный псевдоним в начале фразы после «в/to», без поиска по подстроке. */
    public Optional<String> leadingAlias(String phrase) {
        String value = normalize(phrase);
        return index.leadingNames().stream().filter(name -> value.startsWith(name) &&
                (value.length() == name.length() || !Character.isLetterOrDigit(value.codePointAt(name.length()))))
                .findFirst();
    }

    /** Модель может нормализовать падеж, но не подставить неназванный город. */
    public boolean mentions(String text, City city) {
        String words = " " + normalize(text).replaceAll("(?U)[^\\p{L}\\p{N}]+", " ") + " ";
        return index.names().entrySet().stream().anyMatch(entry -> entry.getValue().directCity().filter(city::equals).isPresent()
                && words.contains(" " + entry.getKey() + " "));
    }

    public enum Match { CITY, SELECT_CITY, UNKNOWN }

    public record Resolution(Match match, List<City> candidates) {
        private static final Resolution UNKNOWN = new Resolution(Match.UNKNOWN, List.of());
        public Resolution {
            candidates = List.copyOf(candidates);
        }
        public Optional<City> directCity() {
            return match == Match.CITY ? Optional.of(candidates.getFirst()) : Optional.empty();
        }
    }

    /** Координаты центра в порядке GeoJSON [долгота, широта]. */
    public record City(String id, String name, String countryCode, List<String> airportCodes, String timeZone,
                       List<Double> center) {}

    public record Route(City origin, City destination) {}

    private static Set<String> names(JsonNode node, String primary) {
        var aliases = node.path("aliases");
        if (!aliases.isArray()) throw invalid("псевдонимы");
        var out = new LinkedHashSet<String>();
        out.add(normalize(primary));
        for (JsonNode alias : aliases) {
            if (!alias.isString() || alias.stringValue().isBlank()) throw invalid("псевдоним");
            out.add(normalize(alias.stringValue()));
        }
        return out;
    }

    private static String normalize(String input) {
        return input == null ? "" : Normalizer.normalize(input, Normalizer.Form.NFKC).strip()
                .toLowerCase(Locale.ROOT).replace("\u0307", "").replace('ё', 'е').replaceAll("(?U)\\s+", " ");
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isString() || value.stringValue().isBlank()) throw invalid(field);
        return value.stringValue().strip();
    }

    private static double coordinate(JsonNode node, int limit) {
        if (!node.isNumber()) throw invalid("координаты");
        double value = node.doubleValue();
        if (!Double.isFinite(value) || Math.abs(value) > limit) throw invalid("координаты");
        return value;
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Некорректный локальный справочник направлений: " + field + ".");
    }
}
