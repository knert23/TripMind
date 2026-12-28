package ru.tripmind.integration.geoapify;

import ru.tripmind.integration.http.ProviderAttempt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/** Единственный origin Geoapify; ошибок с URI, заголовками или ключом наружу не возвращает. */
public final class GeoapifyHttp implements GeoapifyPlaces.Query {
    private static final String ORIGIN = "https://api.geoapify.com";
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Map<List<String>, Set<String>> REQUESTS = Map.of(
            List.of("v1", "geocode", "search"), Set.of("text", "lang", "limit", "format"),
            List.of("v1", "routing"), Set.of("waypoints", "mode", "units", "format"),
            List.of("v2", "places"), Set.of("categories", "filter", "bias", "limit", "lang"),
            List.of("v2", "place-details"), Set.of("id", "features"));

    private final String key;
    private final ObjectReader decoder;
    private final OpenConnection connectionFactory;
    private final boolean patientGeocode;

    public GeoapifyHttp(String key, JsonMapper mapper) {
        this(key, mapper, false);
    }

    public GeoapifyHttp(String key, JsonMapper mapper, boolean patientGeocode) {
        this(key, mapper, address -> (HttpURLConnection) address.toURL().openConnection(Proxy.NO_PROXY), patientGeocode);
    }

    GeoapifyHttp(String key, JsonMapper mapper, OpenConnection connectionFactory) {
        this(key,mapper,connectionFactory,false);
    }

    GeoapifyHttp(String key, JsonMapper mapper, OpenConnection connectionFactory, boolean patientGeocode) {
        if (key == null || !key.matches("[a-zA-Z0-9_-]{16,128}")) {
            throw new IllegalArgumentException("Некорректная конфигурация ключа Geoapify.");
        }
        this.key = key;
        this.patientGeocode = patientGeocode;
        this.connectionFactory = Objects.requireNonNull(connectionFactory);
        this.decoder = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @Override
    public JsonNode get(List<String> path, Map<String, String> query) {
        Set<String> params = REQUESTS.get(path);
        boolean countryFilteredGeocode = List.of("v1", "geocode", "search").equals(path)
                && query.keySet().equals(Set.of("text", "lang", "limit", "format", "filter"))
                && query.get("filter") != null && query.get("filter").matches("countrycode:[a-z]{2}")
                && Set.of(java.util.Locale.getISOCountries()).contains(query.get("filter").substring(12).toUpperCase(java.util.Locale.ROOT));
        if (params == null || !(params.equals(query.keySet()) || countryFilteredGeocode) || query.values().stream().anyMatch(value ->
                value == null || value.isBlank() || value.contains(key) || value.length() > 2048
                        || value.codePoints().anyMatch(Character::isISOControl))) {
            throw new GeoapifyPlaces.Unavailable();
        }
        String encoded = query.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + escape(entry.getValue()))
                .collect(Collectors.joining("&"));
        // Согласно интерфейсу Geoapify, ключ добавляет только шлюз в query своего фиксированного origin.
        // URI никогда не логируется и не включается в ошибку, редиректы отключены.
        URI address = URI.create(ORIGIN + "/" + String.join("/", path) + "?" + encoded + "&apiKey=" + escape(key));
        HttpURLConnection connection = null;
        boolean patient = patientGeocode && List.of("v1","geocode","search").equals(path);
        long deadline = System.nanoTime() + (patient ? 14_000_000_000L : 8_000_000_000L);
        try {
            connection = connectionFactory.open(address);
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(patient ? 3_000 : 2_000);
            connection.setReadTimeout(patient ? 10_000 : 5_000);
            connection.setRequestProperty("Accept", "application/json");
            (switch (path.getLast()) {
                case "search" -> ProviderAttempt.GEOAPIFY_GEOCODE;
                case "routing" -> ProviderAttempt.GEOAPIFY_ROUTING;
                case "places" -> ProviderAttempt.GEOAPIFY_PLACES;
                case "place-details" -> ProviderAttempt.GEOAPIFY_PLACE_DETAILS;
                default -> throw new IllegalStateException();
            }).record();
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_BYTES) {
                throw new GeoapifyPlaces.Unavailable();
            }
            try (var stream = connection.getInputStream()) {
                var bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8_192];
                while (true) {
                    if (System.nanoTime() - deadline >= 0) {
                        throw new GeoapifyPlaces.Unavailable(true);
                    }
                    int count = stream.read(buffer, 0, Math.min(buffer.length, MAX_BYTES + 1 - bytes.size()));
                    if (count < 0) {
                        break;
                    }
                    if (bytes.size() + count > MAX_BYTES) {
                        throw new GeoapifyPlaces.Unavailable();
                    }
                    bytes.write(buffer, 0, count);
                }
                JsonNode result = decoder.readTree(bytes.toByteArray());
                if (result == null || !result.isObject() || reflectedCredential(result)) {
                    throw new GeoapifyPlaces.Unavailable();
                }
                return result;
            }
        } catch (java.net.SocketTimeoutException expired) {
            throw new GeoapifyPlaces.Unavailable(true);
        } catch (GeoapifyPlaces.Unavailable unavailable) {
            throw unavailable;
        } catch (IOException | RuntimeException ignored) {
            throw new GeoapifyPlaces.Unavailable();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private boolean reflectedCredential(JsonNode result) {
        var remaining = new ArrayDeque<JsonNode>();
        remaining.add(result);
        while (!remaining.isEmpty()) {
            var node = remaining.removeLast();
            if (node.isString() && node.stringValue().contains(key)) {
                return true;
            }
            if (node.isObject()) {
                for (var entry : node.properties()) {
                    if (entry.getKey().contains(key)) {
                        return true;
                    }
                    remaining.add(entry.getValue());
                }
            } else if (node.isArray()) {
                node.forEach(remaining::add);
            }
        }
        return false;
    }

    private static String escape(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    interface OpenConnection {
        HttpURLConnection open(URI address) throws IOException;
    }
}
