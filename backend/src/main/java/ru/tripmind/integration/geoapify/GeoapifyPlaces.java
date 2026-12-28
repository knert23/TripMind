package ru.tripmind.integration.geoapify;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;

/** Читает только Places/Place Details. Не строит маршрут и не пишет в БД. */
public final class GeoapifyPlaces {
    private static final int MAX_STOPS = 7;
    private static final String BASE_TYPES =
            "tourism.sights,tourism.attraction,entertainment.museum,religion.place_of_worship,leisure.park";
    private static final List<String> PLACES = List.of("v2", "places");
    private static final List<String> DETAILS = List.of("v2", "place-details");
    private static final String ISTANBUL = "TR:IST";
    private static final List<Circle> ISTANBUL_OLD_TOWN = List.of(
            new Circle(28.9766, 41.0066, 700), new Circle(28.9811, 41.0108, 760));
    private static final List<Landmark> LANDMARKS = List.of(
            landmark("Обелиск Константина", "^orme dikilitas$|^walled obelisk$"),
            landmark("Голубая мечеть", "sultan ?ahme[td] (camii?|mosque)|blue mosque"),
            landmark("Немецкий фонтан", "alman cesmesi|german fountain"),
            landmark("Цистерна Базилика", "yerebatan sarnici|basilica cistern|yerebatan sarayi"),
            landmark("Айя-София", "^ayasofya([ -]i kebir| cami|$)|^hagia sophia( grand mosque| mosque|$)"),
            landmark("Императорские ворота дворца Топкапы", "bab ?i humayun|imperial gate"),
            landmark("Парк Гюльхане", "^gulhane park"));
    private static final Pattern CATEGORY = Pattern.compile("[a-z0-9_.]{1,128}");

    private final PlaceDirectory directory;
    private final Query query;

    public GeoapifyPlaces(PlaceDirectory directory, Query query) {
        this.directory = Objects.requireNonNull(directory);
        this.query = Objects.requireNonNull(query);
    }

    /** Граница транспорта обеспечивает фиксированный origin, тайм-ауты и, если требуется, свой ключ. */
    @FunctionalInterface
    public interface Query {
        JsonNode get(List<String> path, Map<String, String> parameters) throws Unavailable;
    }

    /** Без URL или необработанного исключения/ответа. Ошибка Places не маскируется пустой выдачей. */
    public static final class Unavailable extends RuntimeException {
        private final boolean timedOut;
        public Unavailable() { this(false); }
        public Unavailable(boolean timedOut) { super("Данные Geoapify сейчас недоступны."); this.timedOut = timedOut; }
        public boolean timedOut() { return timedOut; }
    }

    public record Place(String placeId, String name, String label, double longitude, double latitude,
                        List<String> categories, String formatted, String openingHours) {
        public Place {
            categories = List.copyOf(categories);
        }

        /** GeoJSON и Places: сначала долгота, затем широта. */
        public List<Double> position() { return List.of(longitude, latitude); }

        Place label(String value) {
            return new Place(placeId, name, value, longitude, latitude, categories, formatted, openingHours);
        }

        Place enrich(Place alternative) {
            var all = new LinkedHashSet<>(categories);
            all.addAll(alternative.categories);
            return new Place(placeId, name, label, longitude, latitude, List.copyOf(all),
                    formatted == null ? alternative.formatted : formatted,
                    openingHours == null ? alternative.openingHours : openingHours);
        }

        Place hours(String value) {
            return new Place(placeId, name, label, longitude, latitude, categories, formatted, value);
        }
    }

    public List<Place> find(String cityId, List<String> interests, boolean enrichHours) {
        var city = directory.find(cityId);
        if (city.isEmpty()) return List.of(); // неподтверждённый город никогда не уходит в Places
        boolean istanbul = ISTANBUL.equals(city.get().id());
        List<Circle> circles = istanbul ? ISTANBUL_OLD_TOWN : List.of(
                new Circle(city.get().center().get(0), city.get().center().get(1), 1000));
        var unique = new LinkedHashMap<String, Place>();
        var preferences = preferences(interests);
        // Ищем один пляж, затем соседние точки вокруг него. Смешивание удалённых
        // пляжей с центром города дало бы непроходимый пешком маршрут.
        if (preferences.contains("beach")) {
            String center = city.get().center().get(0) + "," + city.get().center().get(1);
            JsonNode found = query.get(PLACES, Map.of("categories", "beach", "filter", "circle:" + center + ",20000",
                    "bias", "proximity:" + center, "limit", "20", "lang", "ru"));
            if (found != null) for (JsonNode feature : found.path("features")) {
                var candidate = parse(feature);
                if (candidate.isEmpty() || score(candidate.get(), Set.of("beach")) == 0) continue;
                var beach = candidate.get();
                unique.put(beach.placeId(), beach);
                circles = List.of(new Circle(beach.longitude(), beach.latitude(), 900));
                break;
            }
        }
        var categories = new LinkedHashSet<>(List.of(BASE_TYPES.split(",")));
        categories.addAll(preferences);
        for (var circle : circles) {
            String center = circle.lon + "," + circle.lat;
            var params = Map.of("categories", String.join(",", categories),
                    "filter", "circle:" + center + "," + circle.radius,
                    "bias", "proximity:" + center, "limit", "100", "lang", istanbul ? "tr" : "ru");
            JsonNode result = query.get(PLACES, params);
            if (result == null || !result.path("features").isArray()) continue;
            for (JsonNode feature : result.path("features")) {
                parse(feature).ifPresent(place -> unique.merge(place.placeId(), place, Place::enrich));
            }
        }
        var selected = preferences.contains("beach") && unique.values().stream().anyMatch(GeoapifyPlaces::isBeach)
                ? coastalStops(unique) : select(unique, istanbul, preferences);
        if (!enrichHours) return selected;
        return selected.stream().map(place -> place.openingHours == null ? enrichHours(place) : place).toList();
    }

    private static boolean isBeach(Place place) {
        return score(place, Set.of("beach")) > 0;
    }

    private static List<Place> coastalStops(Map<String, Place> places) {
        // В ответах встречаются контур пляжа и несколько точек с тем же названием.
        // Начинаем с одного пляжа, затем ищем разные соседние места в порядке близости.
        var stops = new ArrayList<Place>();
        stops.add(places.values().stream().filter(GeoapifyPlaces::isBeach).findFirst().orElseThrow());
        while (stops.size() < MAX_STOPS) {
            var last = stops.getLast();
            var next = places.values().stream().filter(p -> !isBeach(p))
                    .filter(p -> stops.stream().noneMatch(s -> normalize(p.name).equals(normalize(s.name))
                            || distance(p, s) < 90))
                    .min(Comparator.comparingDouble(p -> distance(p, last)));
            if (next.isEmpty()) break;
            stops.add(next.get());
        }
        return List.copyOf(stops);
    }

    // Приближение в пределах одного квартала нужно только для отбора, длину маршрута даёт Routing.
    private static double distance(Place a, Place b) {
        return 111_320 * Math.hypot(a.latitude - b.latitude,
                (a.longitude - b.longitude) * Math.cos(Math.toRadians(a.latitude)));
    }

    private Place enrichHours(Place place) {
        try {
            JsonNode result = query.get(DETAILS, Map.of("id", place.placeId, "features", "details"));
            if (result == null || !result.path("features").isArray()) return place;
            for (JsonNode feature : result.path("features")) {
                JsonNode props = feature.path("properties");
                if (!place.placeId.equals(text(props, "place_id", 512))) continue;
                String hours = hours(props);
                if (hours != null) return place.hours(hours);
            }
        } catch (Unavailable ignored) {
            // Часы необязательны; сохраняем уже проверенную точку, без подставного расписания.
        }
        return place;
    }

    private static Optional<Place> parse(JsonNode feature) {
        JsonNode props = feature.path("properties");
        String id = text(props, "place_id", 512);
        String name = text(props, "name", 200);
        if (id == null || name == null) return Optional.empty();
        Double lon = coordinate(props.path("lon"), 180);
        Double lat = coordinate(props.path("lat"), 90);
        if (lon == null || lat == null) {
            JsonNode geometry = feature.path("geometry");
            JsonNode pair = geometry.path("coordinates");
            if (!"Point".equals(text(geometry, "type", 16)) || !pair.isArray() || pair.size() < 2) return Optional.empty();
            lon = coordinate(pair.get(0), 180);
            lat = coordinate(pair.get(1), 90);
            if (lon == null || lat == null) return Optional.empty();
        }
        var categories = new LinkedHashSet<String>();
        if (props.path("categories").isArray()) for (JsonNode raw : props.path("categories")) {
            if (raw.isString() && CATEGORY.matcher(raw.stringValue()).matches()) categories.add(raw.stringValue());
        }
        return Optional.of(new Place(id, name, name, lon, lat, List.copyOf(categories),
                text(props, "formatted", 512), hours(props)));
    }

    private static List<Place> select(Map<String, Place> places, boolean istanbul, Set<String> preferences) {
        Map<String, Place> chosen = new LinkedHashMap<>();
        if (istanbul && !preferences.contains("beach")) for (var landmark : LANDMARKS) {
            places.values().stream()
                    .filter(p -> !chosen.containsKey(p.placeId) && landmark.pattern.matcher(normalize(p.name)).find())
                    .min(Comparator.<Place>comparingInt(p -> p.name.length())
                            .thenComparing(p -> p.openingHours == null)
                            .thenComparing(Place::placeId))
                    .ifPresent(p -> chosen.put(p.placeId, p.label(landmark.label)));
        }
        var rank = Comparator.<Place>comparingInt(p -> score(p, preferences)).reversed()
                .thenComparingDouble(Place::latitude).thenComparing(Place::name).thenComparing(Place::placeId);
        var fallback = places.values().stream().filter(p -> !chosen.containsKey(p.placeId)).sorted(rank).iterator();
        while (chosen.size() < MAX_STOPS && fallback.hasNext()) {
            var place = fallback.next();
            chosen.put(place.placeId, place);
        }
        var result = new ArrayList<>(chosen.values());
        if (!preferences.isEmpty()) {
            // Стабильная сортировка: внутри группы приоритета сохраняем существующий порядок.
            result.sort(Comparator.<Place>comparingInt(p -> score(p, preferences)).reversed());
        }
        return List.copyOf(result);
    }

    private static int score(Place place, Set<String> preferences) {
        return (int) preferences.stream().filter(type -> place.categories.stream()
                .anyMatch(category -> category.equals(type) || category.startsWith(type + "."))).count();
    }

    private static Set<String> preferences(List<String> values) {
        var result = new LinkedHashSet<String>();
        if (values == null) return result;
        for (String value : values) {
            if (value == null) continue;
            String normalized = normalize(value);
            if (normalized.equals("пляж")) result.add("beach");
            if (normalized.matches(".*(парк|природ|сад|park|nature).*")) result.add("leisure.park");
            if (normalized.matches(".*(музе|искусств|museum|art).*")) result.add("entertainment.museum");
            if (normalized.matches(".*(истори|архитект|historic|history|architecture).*")) result.add("building.historic");
            if (normalized.matches(".*(мечет|храм|церк|mosque|church|religion).*")) result.add("religion.place_of_worship");
        }
        return result;
    }

    private static Landmark landmark(String label, String regex) { return new Landmark(label, Pattern.compile(regex)); }
    private record Landmark(String label, Pattern pattern) {}
    private record Circle(double lon, double lat, int radius) {}

    private static String normalize(String value) {
        return Normalizer.normalize(value.toLowerCase(Locale.ROOT).replace('ı', 'i').replace('ё', 'е'), Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    private static String hours(JsonNode props) {
        String hours = text(props, "opening_hours", 256);
        return hours == null ? text(props.path("datasource").path("raw"), "opening_hours", 256) : hours;
    }

    private static String text(JsonNode node, String key, int max) {
        JsonNode value = node.path(key);
        if (!value.isString()) return null;
        String text = value.stringValue().strip();
        return text.isEmpty() || text.length() > max || text.codePoints().anyMatch(Character::isISOControl) ? null : text;
    }

    private static Double coordinate(JsonNode node, int max) {
        if (!node.isNumber()) return null;
        double value = node.doubleValue();
        return Double.isFinite(value) && Math.abs(value) <= max ? value : null;
    }
}
