package ru.tripmind.trips;

import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.UUID;

record TripRequest(UUID searchId, UUID optionId) {
    static TripRequest parse(JsonNode node) {
        if (node == null || !node.isObject() || !Set.of("searchId", "optionId").containsAll(node.propertyNames())) {
            throw ApiProblemException.validation("body", "INVALID_OBJECT",
                    "Передайте только идентификаторы поиска и варианта.");
        }
        return new TripRequest(parseId(node.get("searchId"), "searchId"), parseId(node.get("optionId"), "optionId"));
    }

    static UUID parseId(String value) {
        if (value != null) {
            try {
                UUID id = UUID.fromString(value);
                if (id.toString().equalsIgnoreCase(value)) {
                    return id;
                }
            } catch (IllegalArgumentException ignored) {
                // Неканоническое значение считается недействительным.
            }
        }
        return null;
    }

    private static UUID parseId(JsonNode node, String field) {
        UUID id = node != null && node.isString() ? parseId(node.stringValue()) : null;
        if (id == null) {
            throw ApiProblemException.validation(field, "INVALID_UUID", "Укажите UUID.");
        }
        return id;
    }
}
