package ru.tripmind.agent;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import static ru.tripmind.agent.AgentDecision.*;

final class DecisionCodec {
    private static final Set<String> PATCH = Set.of("originCityId", "destinationCityId", "outboundDate",
            "returnDate", "adults", "budget", "stayTypes", "interests", "originText", "destinationText", "durationNights");
    private static final Set<String> EXTRA_CLARIFICATIONS = Set.of("dateToShift", "selectedOptionId", "purpose");
    private final ObjectReader json;

    DecisionCodec(JsonMapper mapper) {
        this.json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }
    JsonNode read(String text) { return json.readTree(text); }

    AgentDecision decode(String raw, AgentInput input) {
        try {
            JsonNode root = read(raw);
            Action action = enumValue(root.get("action"), Action.class);
            return switch (action) {
                case CLARIFY -> {
                    fields(root, Set.of("action"), Set.of("missingFields", "conflictingFields", "ambiguousCityRoles"));
                    var missing = optionalList(root.get("missingFields"), DecisionCodec::field);
                    var conflicts = optionalList(root.get("conflictingFields"), DecisionCodec::field);
                    var cities = optionalList(root.get("ambiguousCityRoles"), n -> enumValue(n, CityRole.class));
                    check(!missing.isEmpty() || !conflicts.isEmpty() || !cities.isEmpty());
                    yield new Clarify(missing, conflicts, cities);
                }
                case CHANGE_CRITERIA -> {
                    fields(root, Set.of("action", "criteriaPatch"), Set.of());
                    yield new ChangeCriteria(patch(root.get("criteriaPatch"), false));
                }
                case PROPOSE_SEARCH -> {
                    fields(root, Set.of("action", "criteriaPatch"), Set.of("replan"));
                    JsonNode plan = root.get("replan");
                    yield new ProposeSearch(patch(root.get("criteriaPatch"), true),
                            plan == null ? null : replan(plan, input));
                }
                case COMPARE -> {
                    fields(root, Set.of("action", "optionIds", "focus"), Set.of());
                    var ids = array(root.get("optionIds"), 1, 3, n -> visibleId(n, input));
                    yield new Compare(ids, enumValue(root.get("focus"), Focus.class));
                }
                case PROPOSE_WALK -> {
                    fields(root, Set.of("action", "optionId"), Set.of());
                    yield new ProposeWalk(visibleId(root.get("optionId"), input));
                }
                case REFUSE -> {
                    fields(root, Set.of("action", "reason"), Set.of());
                    yield new Refuse(enumValue(root.get("reason"), Reason.class));
                }
            };
        } catch (RuntimeException invalid) {
            throw new AgentFailure(AgentFailure.Kind.INVALID_FORMAT);
        }
    }

    private static Replan replan(JsonNode node, AgentInput input) {
        fields(node, Set.of("baseOptionId", "keepStay", "replace", "inboundDepartureWindow"), Set.of());
        check(node.get("keepStay").isBoolean());
        return new Replan(visibleId(node.get("baseOptionId"), input), node.get("keepStay").booleanValue(),
                enumValue(node.get("replace"), Replacement.class), enumValue(node.get("inboundDepartureWindow"), DepartureWindow.class));
    }
    private static CriteriaPatch patch(JsonNode node, boolean allowEmpty) {
        fields(node, Set.of(), PATCH);
        check(allowEmpty || !node.isEmpty());
        JsonNode budget = node.get("budget");
        CriteriaPatch.Money money = null;
        if (budget != null) {
            fields(budget, Set.of("amount", "currency"), Set.of());
            JsonNode amt = budget.get("amount");
            check(amt.isNumber());
            var amount = amt.decimalValue();
            check(amount.signum() > 0);
            money = new CriteriaPatch.Money(amount, matching(budget.get("currency"), "[A-Z]{3}", 3));
        }
        var depart = optional(node, "outboundDate", DecisionCodec::date);
        var back = optional(node, "returnDate", DecisionCodec::date);
        check(depart == null || back == null || back.isAfter(depart));
        return new CriteriaPatch(optional(node, "originCityId", DecisionCodec::city),
                optional(node, "destinationCityId", DecisionCodec::city), depart, back,
                optional(node, "adults", DecisionCodec::positiveInt), money,
                optional(node, "stayTypes", n -> array(n, 1, 2, a -> enumValue(a, CriteriaPatch.StayType.class))),
                optional(node, "interests", n -> array(n, 0, 24, a -> text(a, 120))),
                optional(node, "originText", n -> text(n, 120)), optional(node, "destinationText", n -> text(n, 120)),
                optional(node, "durationNights", DecisionCodec::positiveInt));
    }
    private static void fields(JsonNode node, Set<String> required, Set<String> optional) {
        check(node != null && node.isObject());
        for (String name : required) check(node.hasNonNull(name));
        for (String name : node.propertyNames()) check((required.contains(name) || optional.contains(name)) && node.hasNonNull(name));
    }
    private static int positiveInt(JsonNode node) {
        check(node.isIntegralNumber() && node.canConvertToInt() && node.intValue() > 0);
        return node.intValue();
    }
    private static LocalDate date(JsonNode node) {
        return LocalDate.parse(matching(node, "[0-9]{4}-[0-9]{2}-[0-9]{2}", 10));
    }
    private static String city(JsonNode node) { return matching(node, "[A-Z]{2}:[A-Z][A-Z0-9_-]*", 64); }
    private static String field(JsonNode node) {
        String value = text(node, 32);
        check(PATCH.contains(value) || EXTRA_CLARIFICATIONS.contains(value));
        return value;
    }
    private static UUID visibleId(JsonNode node, AgentInput input) {
        UUID id = UUID.fromString(matching(node, "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", 36));
        check(input.visibleOptions().stream().anyMatch(o -> id.equals(o.id())));
        return id;
    }
    private static String matching(JsonNode node, String regex, int max) {
        String value = text(node, max);
        check(value.matches(regex));
        return value;
    }
    private static String text(JsonNode node, int max) {
        check(node != null && node.isString());
        String value = node.stringValue();
        check(!value.isBlank() && value.length() <= max);
        return value;
    }
    private static <E extends Enum<E>> E enumValue(JsonNode node, Class<E> type) {
        return Enum.valueOf(type, text(node, 48));
    }
    private static <T> T optional(JsonNode node, String field, Function<JsonNode,T> mapper) {
        JsonNode value = node.get(field);
        return value == null ? null : mapper.apply(value);
    }
    private static <T> List<T> optionalList(JsonNode node, Function<JsonNode,T> mapper) {
        return node == null ? List.of() : array(node, 1, 16, mapper);
    }
    private static <T> List<T> array(JsonNode node, int min, int max, Function<JsonNode,T> mapper) {
        check(node != null && node.isArray() && node.size() >= min && node.size() <= max);
        var result = new ArrayList<T>();
        var seen = new HashSet<T>();
        for (var item : node) {
            T value = mapper.apply(item);
            check(seen.add(value));
            result.add(value);
        }
        return List.copyOf(result);
    }
    private static void check(boolean valid) {
        if (!valid) throw new AgentFailure(AgentFailure.Kind.INVALID_FORMAT);
    }
}
