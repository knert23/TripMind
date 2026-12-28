package ru.tripmind.agent;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Берёт факты из серверной проекции своего диалога, а не из реплики или ответа модели. */
public final class AgentCardView {
    public record Card(int position, AgentInput.VisibleOption visible, boolean confirmedTotal,
                       CriteriaPatch.Money flight, CriteriaPatch.Money lodging, String rating) {}
    private static final BigDecimal SAFE_FLOATING_BOUND = new BigDecimal("1000000000000");

    private AgentCardView() {}

    public static List<AgentInput.VisibleOption> cards(JsonNode snapshot) {
        return facts(snapshot).stream().map(Card::visible).toList();
    }

    public static List<Card> facts(JsonNode snapshot) {
        if (snapshot == null) return List.of();
        var result = new ArrayList<Card>();
        int position = 0;
        for (JsonNode node : snapshot.path("options")) {
            if (++position > 3) break;
            try {
                String rawId = node.path("id").asString("");
                UUID id = UUID.fromString(rawId);
                if (!id.toString().equalsIgnoreCase(rawId)) continue;
                var price = node.path("price");
                boolean confirmed = "COMPLETE".equals(price.path("status").asString(""));
                var total = confirmed ? money(price.path("total")) : null;
                String rating = node.path("stay").path("rating").asString("");
                if (!rating.matches("[0-9]{1,2}(?:[.,][0-9]{1,2})?(?:/(?:5|10))?")) rating = null;
                var visible = new AgentInput.VisibleOption(id, segments(node.path("outbound")), segments(node.path("inbound")),
                        null, total);
                result.add(new Card(position, visible, confirmed, money(price.path("roundTrip")),
                        money(price.path("stay")), rating));
            } catch (IllegalArgumentException ignored) {
                // Повреждённая строка не становится карточкой и не сдвигает номера остальных.
            }
        }
        return List.copyOf(result);
    }

    private static CriteriaPatch.Money money(JsonNode node) {
        var amount = node.path("amount");
        var currency = node.path("currency");
        if (!amount.isNumber() || !currency.isString()) return null;
        var decimal = amount.decimalValue();
        // Старые сохранённые JSON могли читаться как double. Не объясняем крупную цену,
        // если представление уже не гарантирует точность до цента.
        if ((amount.isDouble() || amount.isFloat()) && decimal.abs().compareTo(SAFE_FLOATING_BOUND) > 0) return null;
        return new CriteriaPatch.Money(decimal, currency.stringValue());
    }

    private static List<AgentInput.Segment> segments(JsonNode values) {
        var result = new ArrayList<AgentInput.Segment>();
        for (JsonNode segment : values) {
            result.add(new AgentInput.Segment(null, segment.path("from").asString(""),
                    segment.path("to").asString(""), dateTime(segment.path("departure")), dateTime(segment.path("arrival"))));
        }
        return List.copyOf(result);
    }

    private static LocalDateTime dateTime(JsonNode node) {
        try { return LocalDateTime.parse(node.asString("")); }
        catch (DateTimeParseException invalid) { return null; }
    }
}
