package ru.tripmind.integration.openmeteo;

import ru.tripmind.integration.http.ProviderAttempt;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/** Фиксированный публичный HTTPS-адрес прогноза, без ключей/редиректов. */
public final class OpenMeteoHttp implements OpenMeteoForecast.Query {
    private static final URI FORECAST = URI.create("https://api.open-meteo.com/v1/forecast");
    private static final int MAX_BYTES = 262_144;
    private static final Set<String> PARAMETERS = Set.of(
            "latitude", "longitude", "timezone", "daily", "temperature_unit", "forecast_days");
    private final URI endpoint;
    private final ObjectReader reader;
    private final int connectMillis;
    private final int readMillis;

    public OpenMeteoHttp(JsonMapper mapper, Duration connect, Duration read) {
        this(FORECAST, mapper, connect, read, false);
    }

    /** Только локальный тест может заменить host; приложение использует фиксированный HTTPS origin. */
    OpenMeteoHttp(URI endpoint, JsonMapper mapper, Duration connect, Duration read, boolean allowLoopback) {
        this.endpoint = Objects.requireNonNull(endpoint);
        boolean loopback = allowLoopback && "http".equals(endpoint.getScheme())
                && "127.0.0.1".equals(endpoint.getHost()) && "/v1/forecast".equals(endpoint.getPath())
                && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null
                && endpoint.getRawUserInfo() == null;
        if (!FORECAST.equals(endpoint) && !loopback) throw new IllegalArgumentException("Недопустимый адрес прогноза.");
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        connectMillis = millis(connect);
        readMillis = millis(read);
    }

    @Override
    public JsonNode forecast(Map<String, String> params) {
        if (!PARAMETERS.equals(params.keySet()) || params.values().stream().anyMatch(v ->
                v == null || v.length() > 160 || v.codePoints().anyMatch(Character::isISOControl))) {
            throw new OpenMeteoForecast.Unavailable();
        }
        String query = params.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(endpoint + "?" + query).toURL().openConnection();
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(connectMillis);
            connection.setReadTimeout(readMillis);
            connection.setRequestProperty("Accept", "application/json");
            ProviderAttempt.OPEN_METEO_FORECAST.record();
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_BYTES) {
                throw new OpenMeteoForecast.Unavailable();
            }
            try (var stream = connection.getInputStream()) {
                byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new OpenMeteoForecast.Unavailable();
                return reader.readTree(bytes);
            }
        } catch (IOException | tools.jackson.core.JacksonException error) {
            throw new OpenMeteoForecast.Unavailable();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static int millis(Duration value) {
        if (value == null || value.compareTo(Duration.ofMillis(1)) < 0 || value.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("Недопустимый тайм-аут прогноза.");
        return Math.toIntExact(value.toMillis());
    }
}
