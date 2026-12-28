package ru.tripmind.conversations;

import java.util.Locale;
import java.util.Set;
import ru.tripmind.integration.location.DynamicLocationResolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Server-owned proposal, not a canonical place or permission to search. */
record PendingRecommendation(String city, String reason, String countryCode,
                             DynamicLocationResolver.FailureReason status, int attempts) {
    static final String FIELD = "pendingRecommendation";
    static final int MAX_ATTEMPTS = 2;

    static PendingRecommendation read(JsonNode draft) {
        var node = draft.path(FIELD);
        if (!node.isObject() || draft.has("destinationCityId")) return null;
        var city = node.path("city").asString("");
        var reason = node.path("reason").asString("");
        var country = node.path("countryCode").asString("");
        int attempts = node.path("attempts").asInt(-1);
        if (!DialogueSemantics.namesOnly(city) || !Set.of(Locale.getISOCountries()).contains(country)
                || reason.length()>180 || attempts<0 || attempts>MAX_ATTEMPTS) return null;
        try {
            return new PendingRecommendation(city,reason,country,
                    DynamicLocationResolver.FailureReason.valueOf(node.path("status").asString("")),attempts);
        } catch (IllegalArgumentException invalid) { return null; }
    }

    void write(ObjectNode draft) {
        draft.putObject(FIELD).put("city",city).put("reason",reason).put("countryCode",countryCode)
                .put("status",status.name()).put("attempts",attempts).put("retryable",mayRetry());
    }

    boolean mayRetry() {
        return attempts < MAX_ATTEMPTS && switch (status) {
            case GEO_TIMEOUT, GEO_UNAVAILABLE, SEARCH_TIMEOUT, SEARCH_UNAVAILABLE -> true;
            default -> false;
        };
    }

    String failureText() {
        return switch (status) {
            case GEO_TIMEOUT -> "Географический сервис не ответил вовремя.";
            case GEO_UNAVAILABLE -> "Географический сервис сейчас недоступен.";
            case GEO_NO_MATCH, GEO_AMBIGUOUS, GEO_INVALID, INVALID_HINT -> "Не удалось надёжно определить этот город по географическим данным.";
            case GEO_COUNTRY_MISMATCH -> "Географические данные не подтвердили принадлежность города выбранной стране.";
            case SEARCH_TIMEOUT -> "Сервис проверки аэропортов не ответил вовремя.";
            case SEARCH_UNAVAILABLE, SEARCH_RATE_LIMIT -> "Сервис проверки аэропортов сейчас недоступен.";
            case SEARCH_MISMATCH -> "Не удалось подтвердить аэропорты этого города.";
            case REGISTRY_REJECTED -> "Не удалось сохранить проверенные данные города.";
        };
    }

    String description() {
        return (DynamicLocationResolver.isCityStateHint(city) ? "Направление — " : "Я бы предложил ") + city + (reason.isBlank() ? "." : ": " + reason.strip().replaceFirst("[.!?]+$", "") + ".")
                + " " + failureText() + " Это пока рекомендация, не подтверждённое направление; подбор не запущен."
                + (mayRetry() ? " Можете написать «повтори проверку», менять город для этого не нужно."
                  : " Можно продолжить уточнять условия или выбрать другое направление.");
    }
}
