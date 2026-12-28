package ru.tripmind.conversations;

import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Currency;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record MessageInput(String text, ObjectNode form, OptionRef option, CitySelection city, JsonNode body) {
    static final Pattern CITY_ID = Pattern.compile("[A-Z]{2}:[A-Z][A-Z0-9_-]*");
    private static final Set<String> FORM_FIELDS = Set.of("originCityId", "destinationCityId", "originText",
            "destinationText", "outboundDate", "returnDate", "durationNights", "adults", "budget",
            "stayTypes", "interests");

    static MessageInput parse(JsonNode body) {
        object(body, "body", Set.of("text", "form", "selectedOption", "cityChoice"));
        String text = string(body.get("text"), "text");
        if (text.codePointCount(0, text.length()) > 4000) {
            throw invalid("text", "INVALID_LENGTH", "Допустимо не более 4000 символов.");
        }

        ObjectNode form = null;
        if (body.has("form")) {
            form = (ObjectNode) object(body.get("form"), "form", FORM_FIELDS);
            for (String field : form.propertyNames()) {
                JsonNode value = form.get(field);
                String path = "form." + field;
                switch (field) {
                    case "originCityId", "destinationCityId" -> cityId(value, path);
                    case "originText", "destinationText" -> string(value, path);
                    case "outboundDate", "returnDate" -> date(value, path);
                    case "adults", "durationNights" -> positiveInteger(value, path);
                    case "budget" -> budget(value);
                    case "stayTypes" -> stringSet(value, path, Set.of("HOTEL", "APARTMENT"));
                    case "interests" -> stringSet(value, path, null);
                    default -> throw new IllegalStateException("Unvalidated form field");
                }
            }
            dateOrder(form);
        }

        OptionRef option = null;
        if (body.has("selectedOption")) {
            JsonNode selected = object(body.get("selectedOption"), "selectedOption", Set.of("searchId", "optionId"));
            option = new OptionRef(uuid(string(selected.get("searchId"), "selectedOption.searchId"),
                    "selectedOption.searchId"), uuid(string(selected.get("optionId"), "selectedOption.optionId"),
                    "selectedOption.optionId"));
        }

        CitySelection city = null;
        if (body.has("cityChoice")) {
            JsonNode selection = object(body.get("cityChoice"), "cityChoice", Set.of("role", "cityId", "assistantMessageId"));
            String role = string(selection.get("role"), "cityChoice.role");
            if (!role.equals("ORIGIN") && !role.equals("DESTINATION")) {
                throw invalid("cityChoice.role", "INVALID_ENUM", "Укажите роль города в поездке.");
            }
            city = new CitySelection(role, cityId(selection.get("cityId"), "cityChoice.cityId"),
                    uuid(string(selection.get("assistantMessageId"), "cityChoice.assistantMessageId"),
                            "cityChoice.assistantMessageId"));
        }
        return new MessageInput(text, form, option, city, body);
    }

    static void dateOrder(JsonNode draft) {
        if (draft.has("outboundDate") && draft.has("returnDate")
                && !LocalDate.parse(draft.get("returnDate").stringValue()).isAfter(
                        LocalDate.parse(draft.get("outboundDate").stringValue()))) {
            throw invalid("form.returnDate", "DATE_ORDER", "Дата обратного вылета должна быть позже даты вылета.");
        }
    }

    static UUID uuid(String value, String path) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Ответ одинаков для отсутствующего и некорректного значения.
        }
        throw invalid(path, "INVALID_UUID", "Укажите UUID.");
    }

    private static JsonNode object(JsonNode node, String path, Set<String> allowed) {
        if (node == null || !node.isObject()) {
            throw invalid(path, "INVALID_TYPE", "Ожидается объект.");
        }
        if (!allowed.containsAll(node.propertyNames())) {
            throw invalid(path, "UNKNOWN_FIELD", "В объекте есть неизвестное поле.");
        }
        return node;
    }

    private static String string(JsonNode node, String path) {
        if (node == null || !node.isString() || node.stringValue().isBlank() || node.stringValue().indexOf(0) >= 0) {
            throw invalid(path, "INVALID_TEXT", "Ожидается непустая строка.");
        }
        return node.stringValue();
    }

    private static String cityId(JsonNode node, String path) {
        String value = string(node, path);
        if (!CITY_ID.matcher(value).matches()) {
            throw invalid(path, "INVALID_CITY_ID", "Укажите идентификатор города TripMind.");
        }
        return value;
    }

    private static void date(JsonNode node, String path) {
        String value = string(node, path);
        try {
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                LocalDate.parse(value);
                return;
            }
        } catch (DateTimeParseException ignored) {
            // Снаружи всегда одна ошибка формата даты.
        }
        throw invalid(path, "INVALID_DATE", "Укажите календарную дату YYYY-MM-DD.");
    }

    private static void positiveInteger(JsonNode node, String path) {
        if (!node.isNumber() || !node.canConvertToExactIntegral() || !node.canConvertToInt() || node.intValue() <= 0) {
            throw invalid(path, "INVALID_NUMBER", "Ожидается положительное целое число.");
        }
    }

    private static void budget(JsonNode node) {
        object(node, "form.budget", Set.of("amount", "currency"));
        JsonNode value = node.get("amount");
        if (value == null || !value.isNumber()) {
            throw invalid("form.budget.amount", "INVALID_NUMBER", "Укажите положительный бюджет.");
        }
        BigDecimal amount = value.decimalValue();
        if (amount.signum() <= 0 || amount.precision() > 30 || Math.abs((long) amount.scale()) > 20) {
            throw invalid("form.budget.amount", "INVALID_NUMBER", "Укажите положительный бюджет.");
        }
        String currency = string(node.get("currency"), "form.budget.currency");
        try {
            Currency.getInstance(currency);
        } catch (IllegalArgumentException ignored) {
            throw invalid("form.budget.currency", "INVALID_CURRENCY", "Укажите валюту ISO 4217.");
        }
    }

    private static void stringSet(JsonNode node, String path, Set<String> choices) {
        if (!node.isArray() || choices != null && (node.isEmpty() || node.size() > choices.size())) {
            throw invalid(path, "INVALID_ARRAY", "Укажите допустимый список.");
        }
        var seen = new HashSet<String>();
        for (JsonNode item : node) {
            String value = string(item, path);
            if (!seen.add(value) || choices != null && !choices.contains(value)) {
                throw invalid(path, "INVALID_ARRAY", "Список содержит повтор или недопустимое значение.");
            }
        }
    }

    private static ApiProblemException invalid(String path, String code, String message) {
        return ApiProblemException.validation(path, code, message);
    }

    record OptionRef(UUID searchId, UUID optionId) {
    }

    record CitySelection(String role, String cityId, UUID assistantMessageId) {
    }
}
