package ru.tripmind.conversations;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** T39: явная команда заменить обратный сегмент создаёт только предложение, не поиск. */
final class ReplanDialogue {
    private static final Pattern INBOUND = Pattern.compile("(?U)\\b(?:обратн\\p{L}*\\s+(?:рейс\\p{L}*|вылет\\p{L}*)|рейс\\s+обратно)\\b");
    private static final Pattern CHANGE = Pattern.compile("(?U)\\b(?:замен\\p{L}*|поменя\\p{L}*|подбер\\p{L}*|найд\\p{L}*)\\b");
    private static final Pattern OTHER_CHANGE = Pattern.compile(
            "(?U)(?:\\b(?:измен\\p{L}*|поменя\\p{L}*|увелич\\p{L}*|уменьш\\p{L}*|перенес\\p{L}*|перенос\\p{L}*)\\b.{0,36}"
            + "\\b(?:дат\\p{L}*|отел\\p{L}*|жиль\\p{L}*|бюджет\\p{L}*|город\\p{L}*|гост\\p{L}*)\\b)"
            + "|\\b(?:другой\\s+отель|другое\\s+жилье)\\b");
    private static final List<Window> WINDOWS = List.of(
            new Window("MORNING", Pattern.compile("(?U)\\b(?:утром|утренн\\p{L}*)\\b")),
            new Window("AFTERNOON", Pattern.compile("(?U)\\b(?:днем|дневн\\p{L}*)\\b")),
            new Window("EVENING", Pattern.compile("(?U)\\b(?:вечером|вечерн\\p{L}*)\\b")),
            new Window("NIGHT", Pattern.compile("(?U)\\b(?:ночью|ночн\\p{L}*)\\b")));
    private record Window(String id, Pattern words) {}

    static boolean requested(String raw) {
        String text = normalize(raw);
        return INBOUND.matcher(text).find() && CHANGE.matcher(text).find();
    }

    record Outcome(LocalReply.Decision decision, ObjectNode plan) {}

    static Outcome propose(String raw, ObjectNode draft, JsonNode explicit, JsonNode snapshot, UUID optionId) {
        if (snapshot == null || optionId == null) {
            return clarify(draft, "Выберите карточку, у которой нужно заменить обратный рейс.");
        }
        String text = normalize(raw);
        if (OTHER_CHANGE.matcher(text).find()) {
            return clarify(draft, "Уточните, меняем только обратный рейс или ещё условия поездки.");
        }
        var window = WINDOWS.stream().filter(w -> w.words().matcher(text).find()).map(Window::id).toList();
        if (window.size() != 1) {
            return clarify(draft, "В какое местное время нужен обратный рейс: утром, днём, вечером или ночью?");
        }
        JsonNode card = null;
        for (var option : snapshot.path("options")) {
            if (optionId.toString().equals(option.path("id").asString(""))) card = option;
        }
        JsonNode criteria = snapshot.path("criteria");
        if (card == null || !card.path("stay").isObject() || !card.path("outbound").isArray()
                || card.path("outbound").isEmpty() || !(criteria instanceof ObjectNode object)) {
            return clarify(draft, "У выбранной карточки нет подтверждённого жилья или перелёта. Выберите другой вариант.");
        }
        if (explicit != null && explicit.properties().stream().anyMatch(field -> {
            var value = criteria.get(field.getKey());
            return value == null || !value.equals((left, right) -> left.isNumber() && right.isNumber()
                    ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1, field.getValue());
        })) {
            return clarify(draft, "Уточните, меняем только обратный рейс или ещё условия поездки.");
        }
        var proposal = draft.objectNode().put("keepStay", true).put("replace", "INBOUND_FLIGHT")
                .put("inboundDepartureWindow", window.getFirst());
        proposal.putObject("baseOption").put("searchId", snapshot.path("id").asString("")).put("optionId", optionId.toString());
        return new Outcome(new LocalReply.Decision("PROPOSE_SEARCH",
                "Сохраним выбранное жильё и условия поездки. Подтвердите поиск, чтобы проверить замену только обратного рейса.",
                draft, false, List.of(), List.of(), List.of(), object.deepCopy()), proposal);
    }

    private static Outcome clarify(ObjectNode draft, String text) {
        return new Outcome(new LocalReply.Decision("CLARIFY", text, draft, false,
                List.of(), List.of(), List.of(), null), null);
    }

    private static String normalize(String text) { return text.toLowerCase(Locale.ROOT).replace('ё', 'е'); }
}
