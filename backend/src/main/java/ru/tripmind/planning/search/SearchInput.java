package ru.tripmind.planning.search;

import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Currency;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record SearchInput(UUID conversationId, Criteria criteria, UUID proposal, BaseOption replan,
                   UUID refreshTrip, JsonNode body) {
    private static final Pattern CITY_ID = Pattern.compile("[A-Z]{2}:[A-Z][A-Z0-9_-]*");

    static SearchInput parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw bad("body", "INVALID_TYPE", "Ожидается JSON-объект.");
        }
        String mode = string(body.get("mode"), "mode");
        if (mode.equals("REFRESH_PRICES")) {
            fields(body, "body", Set.of("mode", "savedTripId"));
            return new SearchInput(null, null, null, null,
                    uuid(string(body.get("savedTripId"), "savedTripId"), "savedTripId"), body);
        }
        if (!mode.equals("SEARCH")) {
            throw bad("mode", "INVALID_ENUM", "Укажите SEARCH или REFRESH_PRICES.");
        }
        fields(body, "body", Set.of("mode", "conversationId", "criteria", "proposalMessageId", "replan"));
        UUID conversation = uuid(string(body.get("conversationId"), "conversationId"), "conversationId");
        Criteria criteria = Criteria.parse(body.get("criteria"));
        UUID proposal = body.has("proposalMessageId")
                ? uuid(string(body.get("proposalMessageId"), "proposalMessageId"), "proposalMessageId") : null;

        BaseOption selected = null;
        if (body.has("replan")) {
            var replan = fields(body.get("replan"), "replan",
                    Set.of("baseOption", "keepStay", "replace", "inboundDepartureWindow"));
            if (!replan.path("keepStay").isBoolean()
                    || !string(replan.get("replace"), "replan.replace").equals("INBOUND_FLIGHT")
                    || !Set.of("MORNING", "AFTERNOON", "EVENING", "NIGHT")
                        .contains(string(replan.get("inboundDepartureWindow"), "replan.inboundDepartureWindow"))) {
                throw bad("replan", "INVALID_OPTION", "Некорректные параметры изменения обратного рейса.");
            }
            var base = fields(replan.get("baseOption"), "replan.baseOption", Set.of("searchId", "optionId"));
            selected = new BaseOption(uuid(string(base.get("searchId"), "replan.baseOption.searchId"),
                    "replan.baseOption.searchId"), uuid(string(base.get("optionId"), "replan.baseOption.optionId"),
                    "replan.baseOption.optionId"), replan.path("keepStay").booleanValue(),
                    Window.valueOf(replan.path("inboundDepartureWindow").stringValue()));
        }
        return new SearchInput(conversation, criteria, proposal, selected, null, body);
    }

    static boolean sameJson(JsonNode original, JsonNode retry) {
        return original.equals((left, right) -> left.isNumber() && right.isNumber()
                ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1, retry);
    }

    static UUID uuid(String value, String path) {
        if (value != null) {
            try {
                UUID result = UUID.fromString(value);
                if (result.toString().equalsIgnoreCase(value)) {
                    return result;
                }
            } catch (IllegalArgumentException ignored) {
                // Унифицированная ошибка ввода ниже.
            }
        }
        throw bad(path, "INVALID_UUID", "Укажите UUID.");
    }

    static ApiProblemException bad(String path, String code, String message) {
        return ApiProblemException.validation(path, code, message);
    }

    private static JsonNode fields(JsonNode node, String path, Set<String> allowed) {
        if (node == null || !node.isObject()) {
            throw bad(path, "INVALID_TYPE", "Ожидается объект.");
        }
        if (!allowed.containsAll(node.propertyNames())) {
            throw bad(path, "UNKNOWN_FIELD", "В объекте есть неизвестное поле.");
        }
        return node;
    }

    private static String string(JsonNode node, String path) {
        if (node == null || !node.isString() || node.stringValue().isBlank() || node.stringValue().indexOf(0) >= 0) {
            throw bad(path, "INVALID_TEXT", "Ожидается непустая строка.");
        }
        return node.stringValue();
    }

    private static LocalDate date(JsonNode node, String path) {
        String value = string(node, path);
        try {
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return LocalDate.parse(value);
            }
        } catch (DateTimeParseException ignored) {
            // Унифицированная ошибка ввода ниже.
        }
        throw bad(path, "INVALID_DATE", "Укажите календарную дату YYYY-MM-DD.");
    }

    private static Set<String> names(JsonNode node, String path, Set<String> choices) {
        if (node == null || !node.isArray() || choices != null && (node.isEmpty() || node.size() > choices.size())) {
            throw bad(path, "INVALID_ARRAY", "Укажите допустимый список.");
        }
        Set<String> values = new HashSet<>();
        for (JsonNode item : node) {
            String value = string(item, path);
            if (choices != null && !choices.contains(value) || !values.add(value)) {
                throw bad(path, "INVALID_ARRAY", "Список содержит повтор или недопустимое значение.");
            }
        }
        return Set.copyOf(values);
    }

    record Criteria(String origin, String destination, LocalDate outbound, LocalDate inbound, int adults,
                    BigDecimal budget, String currency, Set<String> stays, JsonNode data, ReplanWork replan) {
        Criteria withReplan(ReplanWork work) {
            return new Criteria(origin, destination, outbound, inbound, adults, budget, currency, stays, data, work);
        }
        static Criteria parse(JsonNode raw) {
            fields(raw, "criteria", Set.of("originCityId", "destinationCityId", "outboundDate", "returnDate",
                    "adults", "budget", "stayTypes", "interests"));
            String origin = string(raw.get("originCityId"), "criteria.originCityId");
            String dest = string(raw.get("destinationCityId"), "criteria.destinationCityId");
            if (!CITY_ID.matcher(origin).matches()) {
                throw bad("criteria.originCityId", "INVALID_CITY_ID", "Укажите город отправления.");
            }
            if (!CITY_ID.matcher(dest).matches() || dest.equals(origin)) {
                throw bad("criteria.destinationCityId", "INVALID_CITY_ID", "Укажите другой город назначения.");
            }
            LocalDate outbound = date(raw.get("outboundDate"), "criteria.outboundDate");
            LocalDate inbound = date(raw.get("returnDate"), "criteria.returnDate");
            if (!inbound.isAfter(outbound)) {
                throw bad("criteria.returnDate", "DATE_ORDER", "Дата обратного вылета должна быть позже даты вылета.");
            }
            JsonNode adults = raw.path("adults");
            if (!adults.isNumber() || !adults.canConvertToExactIntegral() || !adults.canConvertToInt()
                    || adults.intValue() < 1) {
                throw bad("criteria.adults", "INVALID_NUMBER", "Укажите не менее одного взрослого.");
            }
            var budget = fields(raw.get("budget"), "criteria.budget", Set.of("amount", "currency"));
            JsonNode amountNode = budget.path("amount");
            if (!amountNode.isNumber()) {
                throw bad("criteria.budget.amount", "INVALID_NUMBER", "Укажите положительный бюджет.");
            }
            BigDecimal amount = amountNode.decimalValue().stripTrailingZeros();
            if (amount.signum() <= 0 || amount.scale() > 2 || (long) amount.precision() - amount.scale() > 17) {
                throw bad("criteria.budget.amount", "INVALID_NUMBER", "Укажите положительный бюджет с точностью до сотых.");
            }
            String currency = string(budget.get("currency"), "criteria.budget.currency");
            try {
                Currency.getInstance(currency);
            } catch (IllegalArgumentException invalid) {
                throw bad("criteria.budget.currency", "INVALID_CURRENCY", "Укажите валюту ISO 4217.");
            }
            Set<String> stays = names(raw.get("stayTypes"), "criteria.stayTypes", Set.of("HOTEL", "APARTMENT"));
            if (raw.has("interests")) {
                names(raw.get("interests"), "criteria.interests", null);
            }
            return new Criteria(origin, dest, outbound, inbound, adults.intValue(), amount, currency, stays, raw, null);
        }
    }

    enum Window {
        MORNING(6, 12), AFTERNOON(12, 18), EVENING(18, 24), NIGHT(0, 6);
        private final int from;
        private final int until;
        Window(int from, int until) {
            this.from = from;
            this.until = until;
        }
        boolean contains(int hour) { return hour >= from && hour < until; }
    }

    record BaseOption(UUID search, UUID option, boolean keepStay, Window window) {}
    record ReplanWork(Window window, JsonNode option) {}

    static JsonNode originalRequest(JsonNode stored) {
        return stored != null && stored.has("wireRequest") ? stored.get("wireRequest") : stored;
    }
}
