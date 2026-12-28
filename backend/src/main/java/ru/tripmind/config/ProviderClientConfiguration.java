package ru.tripmind.config;

import java.net.URI;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import ru.tripmind.integration.http.ProviderHttp;
import tools.jackson.databind.json.JsonMapper;

/**
 * В fixture/demo/test не создаём транспорт и не читаем ключи.
 * TRIPMIND_PROVIDERS_MODE=live включает для других профилей.
 * Для каждого провайдера: TRIPMIND_PROVIDERS_{SEARCHAPI,FRANKFURTER}_URL,
 * _CONNECT_TIMEOUT_MS и _READ_TIMEOUT_MS; SEARCHAPI_API_KEY нужен только в live.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!demo & !test")
@ConditionalOnProperty(prefix = "tripmind.providers", name = "mode", havingValue = "live")
public class ProviderClientConfiguration {
    @Bean
    ProviderClients tripMindProviderClients(Environment environment, JsonMapper json) {
        String apiKey = environment.getProperty("SEARCHAPI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("В live-режиме задайте SEARCHAPI_API_KEY.");
        }
        return new ProviderClients(
                client(environment, json, "searchapi", ProviderHttp.Source.SEARCH_API, apiKey,
                        "https://www.searchapi.io/api/v1", Set.of("www.searchapi.io", "searchapi.io")),
                client(environment, json, "frankfurter", ProviderHttp.Source.FRANKFURTER, null,
                        "https://api.frankfurter.dev/v2", Set.of("api.frankfurter.dev")));
    }

    private ProviderHttp client(Environment e, JsonMapper json, String name, ProviderHttp.Source source,
                                String secret, String fallbackUrl, Set<String> hosts) {
        String prefix = "tripmind.providers." + name + ".";
        URI endpoint;
        try {
            endpoint = URI.create(e.getProperty(prefix + "url", fallbackUrl));
        } catch (IllegalArgumentException ignored) {
            // У ошибки URI не сохраняем исходный адрес, чтобы не вынести случайно вставленный ключ.
            throw new IllegalArgumentException("Некорректный адрес провайдера.");
        }
        if (endpoint.getHost() == null || !hosts.contains(endpoint.getHost().toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("Недопустимый адрес провайдера.");
        }
        Duration connect = timeout(e, prefix + "connect-timeout-ms", 2000);
        Duration read = timeout(e, prefix + "read-timeout-ms", 5000);
        Duration travel = source == ProviderHttp.Source.SEARCH_API
                ? timeout(e, prefix + "travel-timeout-ms", 60000) : read;
        return new ProviderHttp(source, endpoint, secret, connect, read, travel, 2 * 1024 * 1024, json);
    }

    private Duration timeout(Environment e, String property, int fallback) {
        try {
            String text = e.getProperty(property);
            return Duration.ofMillis(text == null ? fallback : Integer.parseInt(text));
        } catch (NumberFormatException ignored) {
            throw new IllegalArgumentException("Тайм-аут провайдера должен быть в миллисекундах.");
        }
    }
}
