package ru.tripmind.agent;

/** Типизированный сбой для выбора сервером безопасного ответа или ручного режима. */
public final class AgentFailure extends RuntimeException {
    public enum Kind { TIMEOUT, TRANSPORT, PROVIDER_UNAVAILABLE, INVALID_FORMAT, CREDENTIALS_UNAVAILABLE, AUTH_REJECTED }
    private final Kind kind;

    public AgentFailure(Kind kind) {
        // Ни тело ответа, ни исходную ошибку транспорта, ни секреты наружу не передаём.
        super("AiClient: " + kind.name());
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
