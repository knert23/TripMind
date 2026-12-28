package ru.tripmind.integration.searchapi;

/** HTTP сработал, но контекст выдачи отелей не подтверждён. Никаких полей ответа наружу. */
public final class HotelResponseException extends RuntimeException {
    public enum Kind { INVALID_PAYLOAD, SEARCH_MISMATCH }

    private final Kind kind;

    HotelResponseException(Kind kind) {
        super(kind == Kind.SEARCH_MISMATCH
                ? "Поставщик отелей вернул выдачу для других условий."
                : "Поставщик отелей вернул неполный ответ.");
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
