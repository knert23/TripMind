package ru.tripmind.integration.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import static ru.tripmind.integration.http.ProviderFailure.Kind.*;

public final class ProviderHttp {
    public enum Source { SEARCH_API, FRANKFURTER }
    enum TimeoutPhase { POOL_ACQUIRE, CONNECTION_SETUP, PRE_HEADERS_UNKNOWN, RESPONSE_BODY, SEARCH_DEADLINE, REQUEST_DEADLINE }

    private static final Logger LOG = LoggerFactory.getLogger(ProviderHttp.class);
    private final Source source;
    private final SearchApiProcessCap searchApiCap;
    private final URI base;
    private final String bearer;
    private final RestClient client;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Duration travelTimeout;
    private final ObjectReader json;
    private final int maxBytes;
    private final Clock clock;

    public ProviderHttp(Source source, URI base, String bearer, Duration connect, Duration read,
                        int maxBytes, JsonMapper mapper) {
        this(source, base, bearer, connect, read, maxBytes, mapper, Clock.systemUTC(), false);
    }

    public ProviderHttp(Source source, URI base, String bearer, Duration connect, Duration read,
                        Duration travelTimeout, int maxBytes, JsonMapper mapper) {
        this(source, base, bearer, connect, read, maxBytes, mapper, Clock.systemUTC(), false,
                source == Source.SEARCH_API ? SearchApiProcessCap.process() : null, travelTimeout);
    }

    ProviderHttp(Source source, URI base, String bearer, Duration connect, Duration read,
                 int maxBytes, JsonMapper mapper, Clock clock, boolean allowLoopback) {
        this(source, base, bearer, connect, read, maxBytes, mapper, clock, allowLoopback,
                source == Source.SEARCH_API ? SearchApiProcessCap.process() : null);
    }

    ProviderHttp(Source source, URI base, String bearer, Duration connect, Duration read,
                 int maxBytes, JsonMapper mapper, Clock clock, boolean allowLoopback, SearchApiProcessCap searchApiCap) {
        this(source, base, bearer, connect, read, maxBytes, mapper, clock, allowLoopback, searchApiCap, read);
    }

    ProviderHttp(Source source, URI base, String bearer, Duration connect, Duration read,
                 int maxBytes, JsonMapper mapper, Clock clock, boolean allowLoopback, SearchApiProcessCap searchApiCap,
                 Duration travelTimeout) {
        this.source = Objects.requireNonNull(source);
        this.searchApiCap = source == Source.SEARCH_API ? searchApiCap : null;
        this.base = Objects.requireNonNull(base);
        this.clock = Objects.requireNonNull(clock);
        this.maxBytes = maxBytes;
        String host = base.getHost();
        boolean loopback = allowLoopback && "http".equalsIgnoreCase(base.getScheme())
                && ("127.0.0.1".equals(host) || "[::1]".equals(host));
        if (host == null || (!"https".equalsIgnoreCase(base.getScheme()) && !loopback)
                || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
                || !base.getPath().equals(base.normalize().getPath())) {
            throw new IllegalArgumentException("Ожидается фиксированный HTTPS-адрес поставщика.");
        }
        if (bearer != null && (!bearer.matches("[A-Za-z0-9._~+/-]+={0,2}") || base.toASCIIString().contains(bearer))) {
            throw new IllegalArgumentException("Некорректный формат ключа поставщика.");
        }
        if (maxBytes < 1 || maxBytes > 16 * 1024 * 1024) {
            throw new IllegalArgumentException("Недопустимый предел размера ответа поставщика.");
        }
        this.bearer = bearer;
        this.json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.connectTimeout = checkedTimeout(connect);
        this.readTimeout = checkedTimeout(read);
        this.travelTimeout = checkedTimeout(travelTimeout);
        this.client = restClient(connectTimeout, readTimeout);
    }

    private static final class StrictTransport {
        private static final org.apache.hc.client5.http.impl.classic.CloseableHttpClient CLIENT =
                HttpClients.custom().useSystemProperties().disableAutomaticRetries()
                        .disableRedirectHandling().disableCookieManagement()
                        .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false).build())
                        .build();
    }

    private RestClient restClient(Duration connect, Duration read) {
        if (source == Source.SEARCH_API) {
            var factory = new HttpComponentsClientHttpRequestFactory(StrictTransport.CLIENT);
            var config = RequestConfig.custom().setAuthenticationEnabled(false)
                    .setConnectionRequestTimeout(Timeout.ofMilliseconds(connect.toMillis()))
                    .setConnectTimeout(Timeout.ofMilliseconds(connect.toMillis()))
                    .setResponseTimeout(Timeout.ofMilliseconds(read.toMillis())).build();
            factory.setHttpContextFactory((method, uri) -> {
                var context = HttpClientContext.create();
                context.setRequestConfig(config);
                return context;
            });
            return RestClient.builder().requestFactory(factory).build();
        }
        var factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                // Авторизация поставщика не переходит на другой origin при перенаправлении.
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(connect);
        factory.setReadTimeout(read);
        return RestClient.builder().requestFactory(factory).build();
    }

    private static Duration checkedTimeout(Duration value) {
        if (value == null || value.compareTo(Duration.ofMillis(1)) < 0 ||
                value.compareTo(Duration.ofMinutes(2)) > 0) {
            throw new IllegalArgumentException("Недопустимый тайм-аут поставщика.");
        }
        return value;
    }

    /** path — только сегменты, известные адаптеру; query кодируется, ключ всегда в заголовке. */
    public JsonNode get(List<String> path, Map<String, String> query) {
        URI uri = uri(path, query);
        var budget = ProviderCallBudget.active();
        ProviderAttempt attempt = source == Source.FRANKFURTER ? ProviderAttempt.FRANKFURTER_RATE
                : switch (query.getOrDefault("engine", "")) {
                    case "google_flights_location_search" -> ProviderAttempt.SEARCHAPI_LOCATION_LOOKUP;
                    case "google_flights" -> query.containsKey("departure_token")
                            ? ProviderAttempt.SEARCHAPI_FLIGHTS_RETURN : ProviderAttempt.SEARCHAPI_FLIGHTS_OUTBOUND;
                    case "google_hotels" -> ProviderAttempt.SEARCHAPI_HOTELS;
                    case "airbnb" -> ProviderAttempt.SEARCHAPI_AIRBNB;
                    default -> null;
                };
        boolean travel = attempt == ProviderAttempt.SEARCHAPI_FLIGHTS_OUTBOUND
                || attempt == ProviderAttempt.SEARCHAPI_FLIGHTS_RETURN
                || attempt == ProviderAttempt.SEARCHAPI_HOTELS || attempt == ProviderAttempt.SEARCHAPI_AIRBNB;
        return budget == null ? singleGet(uri, travel && !travelTimeout.equals(readTimeout)
                        ? restClient(connectTimeout, travelTimeout) : client, null, attempt)
                : budget.call(remaining -> singleGet(uri, within(remaining, travel), budget, attempt),
                        travel ? travelTimeout : null,
                        () -> recordTimeout(TimeoutPhase.SEARCH_DEADLINE),
                        () -> recordTimeout(TimeoutPhase.REQUEST_DEADLINE));
    }

    private RestClient within(Duration remaining, boolean travel) {
        var limit = Duration.ofMillis(Math.max(1, remaining.toMillis()));
        Duration connect = connectTimeout.compareTo(limit) <= 0 ? connectTimeout : limit;
        Duration configured = travel ? travelTimeout : readTimeout;
        Duration read = configured.compareTo(limit) <= 0 ? configured : limit;
        return connect.equals(connectTimeout) && read.equals(readTimeout) ? client : restClient(connect, read);
    }

    private JsonNode singleGet(URI uri, RestClient boundedClient, ProviderCallBudget budget,
                               ProviderAttempt attempt) {
        var request = boundedClient.get().uri(uri).accept(MediaType.APPLICATION_JSON);
        if (bearer != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        if (searchApiCap != null) searchApiCap.acquire();
        boolean[] headersReceived = {false};
        try {
            if (attempt != null) attempt.record();
            return request.exchangeForRequiredValue((sent, response) -> {
                headersReceived[0] = true;
                int status = response.getStatusCode().value();
                if (status == 429) throw fail(RATE_LIMIT, status,
                        retryAfter(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)));
                if (status >= 500 && status <= 599) throw fail(UPSTREAM, status, null);
                if (status < 200 || status >= 300) throw fail(HTTP_STATUS, status, null);

                if (response.getHeaders().getContentLength() > maxBytes) {
                    throw fail(RESPONSE_TOO_LARGE, status, null);
                }
                byte[] body = boundedBody(response.getBody(), budget);
                if (body.length > maxBytes) throw fail(RESPONSE_TOO_LARGE, status, null);
                try {
                    JsonNode result = json.readTree(body);
                    if (result == null || (!result.isObject() && !result.isArray()) || containsCredential(result)) {
                        throw fail(INVALID_JSON, status, null);
                    }
                    return result;
                } catch (JacksonException ignored) {
                    throw fail(INVALID_JSON, status, null);
                }
            });
        } catch (ResourceAccessException failure) {
            TimeoutPhase phase = timeoutPhase(failure, headersReceived[0]);
            if (phase != null) {
                recordTimeout(phase);
                // Pool acquisition was already classified as TRANSPORT; keep retry policy unchanged.
                if (phase != TimeoutPhase.POOL_ACQUIRE) throw fail(TIMEOUT, 0, null);
            }
            throw fail(TRANSPORT, 0, null);
        } catch (RestClientException ignored) {
            throw fail(TRANSPORT, 0, null);
        }
    }

    static TimeoutPhase timeoutPhase(Throwable failure, boolean headersReceived) {
        TimeoutPhase phase = null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectionRequestTimeoutException) return TimeoutPhase.POOL_ACQUIRE;
            if (cause instanceof ConnectTimeoutException || cause instanceof java.net.http.HttpConnectTimeoutException) {
                return TimeoutPhase.CONNECTION_SETUP;
            }
            if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
                phase = headersReceived ? TimeoutPhase.RESPONSE_BODY : TimeoutPhase.PRE_HEADERS_UNKNOWN;
            }
        }
        return phase;
    }

    private void recordTimeout(TimeoutPhase phase) {
        if (source == Source.SEARCH_API && ProviderAttempt.enabled()) LOG.info("SEARCHAPI_TIMEOUT phase={}", phase);
    }

    private byte[] boundedBody(InputStream body, ProviderCallBudget budget) throws IOException {
        if (budget == null) return body.readNBytes(maxBytes + 1);
        var captured = new ByteArrayOutputStream();
        var chunk = new byte[Math.min(maxBytes + 1, 8192)];
        while (captured.size() <= maxBytes) {
            budget.ensureTime();
            int read = body.read(chunk, 0, Math.min(chunk.length, maxBytes + 1 - captured.size()));
            if (read < 0) break;
            captured.write(chunk, 0, read);
        }
        budget.ensureTime();
        return captured.toByteArray();
    }

    private URI uri(List<String> path, Map<String, String> query) {
        var builder = UriComponentsBuilder.fromUriString(base.toASCIIString());
        for (String segment : path) {
            if (segment == null || !segment.matches("[a-zA-Z0-9._~+-]+") || segment.equals(".")
                    || segment.equals("..") || (bearer != null && segment.contains(bearer))) {
                throw new IllegalArgumentException("Недопустимый сегмент адреса поставщика.");
            }
            builder.pathSegment(segment);
        }
        var values = new java.util.HashMap<String, String>();
        query.forEach((name, value) -> {
            if (name == null || !name.matches("[a-zA-Z0-9_\\-]+") ||
                    name.toLowerCase(Locale.ROOT).matches(".*(?:api[_-]?key|authorization|password|secret).*")
                    || value == null || (bearer != null && value.contains(bearer))) {
                throw new IllegalArgumentException("Недопустимый параметр поставщика.");
            }
            String variable = "value" + values.size();
            values.put(variable, value);
            builder.queryParam(name, "{" + variable + "}");
        });
        return builder.encode(StandardCharsets.UTF_8).buildAndExpand(values).toUri();
    }

    private boolean containsCredential(JsonNode root) {
        if (bearer == null) return false;
        var pending = new ArrayDeque<JsonNode>();
        pending.add(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.removeLast();
            if (node.isString() && node.stringValue().contains(bearer)) return true;
            if (node.isObject()) {
                for (var property : node.properties()) {
                    if (property.getKey().contains(bearer)) return true;
                    pending.add(property.getValue());
                }
            } else if (node.isArray()) {
                node.forEach(pending::add);
            }
        }
        return false;
    }

    private ProviderFailure fail(ProviderFailure.Kind kind, int status, Duration retryAfter) {
        // Не логировать исключения Spring/Jackson: там возможны исходные данные и URL.
        LOG.warn("Поставщик {}: {} (HTTP {}).", source, kind, status);
        return new ProviderFailure(kind, status, retryAfter);
    }

    private Duration retryAfter(String header) {
        if (header == null) return null;
        String value = header.strip();
        try {
            if (value.matches("[0-9]{1,18}")) return Duration.ofSeconds(Long.parseLong(value));
            Duration delay = Duration.between(clock.instant(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (DateTimeParseException | NumberFormatException ignored) {
            return null;
        }
    }
}
