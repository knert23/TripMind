package ru.tripmind.integration.http;

import java.time.Duration;
import java.util.Optional;

/** Без сырого тела ответа, URL и исходного исключения, пригодно для журналирования и выдачи наружу. */
public final class ProviderFailure extends RuntimeException {
    public enum Kind {
        INVALID_JSON("Сервис вернул некорректные данные."),
        RATE_LIMIT("Превышен лимит запросов к сервису."),
        UPSTREAM("Сервис временно недоступен."),
        HTTP_STATUS("Сервис отклонил запрос."),
        TIMEOUT("Сервис не ответил вовремя."),
        TRANSPORT("Не удалось соединиться с сервисом."),
        RESPONSE_TOO_LARGE("Ответ сервиса превышает допустимый размер.");

        private final String safeMessage;
        Kind(String safeMessage) { this.safeMessage = safeMessage; }
    }

    private final Kind kind;
    private final int status;
    private final Duration retryAfter;

    ProviderFailure(Kind kind, int status, Duration retryAfter) {
        super(kind.safeMessage);
        this.kind = kind;
        this.status = status;
        this.retryAfter = retryAfter;
    }

    public Kind kind() { return kind; }
    /** Значение 0 означает, что HTTP-статус неизвестен. */
    public int status() { return status; }
    public Optional<Duration> retryAfter() { return Optional.ofNullable(retryAfter); }
}
