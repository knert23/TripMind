package ru.tripmind.integration.searchapi;

/** Статус HTTP был успешным, но выдача Airbnb не соответствует ожиданиям адаптера. */
public final class AirbnbResponseException extends RuntimeException {
    public enum Kind { INVALID_PAYLOAD, SEARCH_MISMATCH }

    private final Kind kind;

    AirbnbResponseException(Kind kind) {
        super(kind == Kind.SEARCH_MISMATCH
                ? "Airbnb вернул предложения для других условий."
                : "Airbnb вернул неполный ответ.");
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
