package ru.tripmind.agent;

/** Узкий opt-in экстрактор; Spring регистрирует его только для рабочего dev. */
@FunctionalInterface
public interface LiveTripExtractor extends AiClient {
    default boolean conversational() { return false; }
}
