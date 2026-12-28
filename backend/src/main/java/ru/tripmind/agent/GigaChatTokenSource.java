package ru.tripmind.agent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/** Один кэш на процесс. Ключ Studio отправляется только на фиксированный адрес OAuth. */
final class GigaChatTokenSource implements Supplier<String> {
    private static final URI OAUTH = URI.create("https://ngw.devices.sberbank.ru:9443/api/v2/oauth");
    private final Clock clock;
    private final Supplier<byte[]> exchange;
    private final JsonMapper mapper;
    private String token;
    private long refreshAt;

    static GigaChatTokenSource create(String key, String scope, JsonMapper mapper) {
        if (!Set.of("GIGACHAT_API_PERS", "GIGACHAT_API_B2B", "GIGACHAT_API_CORP").contains(scope)) {
            throw new IllegalArgumentException("Проверьте GIGACHAT_SCOPE");
        }
        String basic = key.strip().replaceFirst("^Basic ", "");
        if (!basic.matches("[A-Za-z0-9+/]{16,4096}={0,2}")) {
            throw new IllegalArgumentException("Проверьте GIGACHAT_AUTHORIZATION_KEY");
        }
        // Studio иногда выдаёт Base64 без завершающих знаков равенства.
        String canonical = Base64.getEncoder().encodeToString(Base64.getDecoder().decode(basic.replace("=", "")));
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        return new GigaChatTokenSource(Clock.systemUTC(), () -> {
            var request = HttpRequest.newBuilder(OAUTH).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Basic " + canonical)
                    .header("RqUID", UUID.randomUUID().toString())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("scope=" + scope)).build();
            try {
                var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200 && response.body().length <= 16384) return response.body();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException unavailable) {
                // Не передаём детали HTTP и содержимое ответа в журналы.
            }
            throw new IllegalStateException("GigaChat OAuth недоступен");
        }, mapper);
    }

    GigaChatTokenSource(Clock clock, Supplier<byte[]> exchange, JsonMapper mapper) {
        this.clock = clock;
        this.exchange = exchange;
        this.mapper = mapper;
    }

    @Override
    public synchronized String get() {
        // Параллельные диалоги используют один токен. Минутный запас оставляет время на ответ модели.
        if (token != null && clock.millis() < refreshAt) return token;
        var body = mapper.readTree(exchange.get());
        String next = body.path("access_token").asString("");
        long expiry = body.path("expires_at").asLong(0);
        if (!next.matches("[A-Za-z0-9._~+/-]{16,4096}={0,2}") || expiry <= clock.millis() + 60_000) {
            throw new IllegalStateException("Некорректный ответ GigaChat OAuth");
        }
        refreshAt = expiry - 60_000;
        token = next;
        return token;
    }
}
