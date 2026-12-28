package ru.tripmind.agent;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static ru.tripmind.agent.AgentDecision.*;

/** Сервер сопоставляет типизированные предложения только с явными полями текущей реплики. */
public final class TripCriteriaMerge {
    private final AiClient extractor;
    public TripCriteriaMerge(AiClient extractor) { this.extractor = java.util.Objects.requireNonNull(extractor); }

    public void apply(String text, ObjectNode explicit, ObjectNode draft, Set<String> conflicts) {
        AgentDecision next = extractor.decide(new AgentInput(text, null, null, null, List.of(), List.of(), List.of()));
        merge(next, explicit, draft, conflicts);
    }

    public static void merge(AgentDecision next, ObjectNode explicit, ObjectNode draft, Set<String> conflicts) {
        if (next instanceof Clarify clarify) {
            conflicts.addAll(clarify.conflictingFields());
            // Спорное поле повторно запрашивается; даже валидная форма не решает спор молча.
            clarify.conflictingFields().forEach(draft::remove);
        } else if (next instanceof ChangeCriteria change) {
            applyPatch(change.criteriaPatch(), explicit, draft, conflicts);
        }
        if (explicit != null && explicit.has("outboundDate") && explicit.has("returnDate")
                && !explicit.has("durationNights")) draft.remove("durationNights");
        reconcileDates(draft, conflicts);
        JsonNode budget = draft.get("budget");
        if (budget != null && (!budget.path("amount").isNumber() || !TripTextAiClient.validBudget(
                budget.path("amount").decimalValue(), budget.path("currency").asString("")))) {
            conflict("budget", draft, conflicts);
        }
    }

    private static void applyPatch(CriteriaPatch patch, ObjectNode explicit, ObjectNode draft, Set<String> conflicts) {
        if (patch == null) return;
        var offered = draft.objectNode();
        if (patch.outboundDate() != null) offered.put("outboundDate", patch.outboundDate().toString());
        if (patch.returnDate() != null) offered.put("returnDate", patch.returnDate().toString());
        if (patch.adults() != null) offered.put("adults", patch.adults());
        if (patch.budget() != null) offered.putObject("budget").put("amount", patch.budget().amount())
                .put("currency", patch.budget().currency());
        if (patch.durationNights() != null) offered.put("durationNights", patch.durationNights());
        if (patch.stayTypes() != null) {
            var stays = offered.putArray("stayTypes");
            patch.stayTypes().forEach(stay -> stays.add(stay.name()));
        }
        if (patch.interests() != null) {
            var interests = offered.putArray("interests");
            patch.interests().forEach(interests::add);
        }

        boolean currentDuration = offered.has("durationNights") || explicit != null && explicit.has("durationNights");
        boolean currentDates = offered.has("outboundDate") || offered.has("returnDate")
                || explicit != null && (explicit.has("outboundDate") || explicit.has("returnDate"));
        if (!currentDuration && currentDates && draft.has("outboundDate") && draft.has("returnDate")) {
            // Не превращаем старую подсказку «на неделю» в постоянное ограничение после новых точных дат.
            draft.remove("durationNights");
        }
        if (currentDuration && currentDates) {
            boolean currentOut = offered.has("outboundDate") || explicit != null && explicit.has("outboundDate");
            boolean currentBack = offered.has("returnDate") || explicit != null && explicit.has("returnDate");
            // Подтверждённые старые даты сами не переносим; это только черновик новой выдачи.
            if (currentOut && !currentBack) draft.remove("returnDate");
            if (currentBack && !currentOut) draft.remove("outboundDate");
        }

        offered.properties().forEach(entry -> {
            String field = entry.getKey();
            JsonNode fromForm = explicit == null ? null : explicit.get(field);
            if (fromForm != null && !equivalent(field, fromForm, entry.getValue())) {
                conflict(field, draft, conflicts);
            } else if (fromForm == null) {
                draft.set(field, entry.getValue());
            }
        });
    }

    private static void reconcileDates(ObjectNode draft, Set<String> conflicts) {
        if (conflicts.contains("outboundDate") || conflicts.contains("returnDate")
                || conflicts.contains("durationNights")) {
            return; // Не вычисляем заново значение, по которому только что попросили уточнение.
        }
        JsonNode duration = draft.get("durationNights");
        try {
            LocalDate out = day(draft, "outboundDate"), back = day(draft, "returnDate");
            if (out != null && back != null && !back.isAfter(out)) {
                conflict("returnDate", draft, conflicts);
                return;
            }
            if (duration == null) return;
            int nights = duration.intValue();
            if (out != null && back != null && ChronoUnit.DAYS.between(out, back) != nights) {
                conflict("durationNights", draft, conflicts);
            } else if (out != null && back == null) {
                LocalDate date = out.plusDays(nights);
                if (date.getYear() > 9999) throw new DateTimeException("Год вне диапазона");
                draft.put("returnDate", date.toString());
            } else if (back != null && out == null) {
                LocalDate date = back.minusDays(nights);
                if (date.getYear() < 1) throw new DateTimeException("Год вне диапазона");
                draft.put("outboundDate", date.toString());
            }
        } catch (DateTimeException overflow) {
            conflict("durationNights", draft, conflicts);
        }
    }

    private static LocalDate day(ObjectNode draft, String field) {
        JsonNode raw = draft.get(field);
        return raw == null ? null : LocalDate.parse(raw.asString(""));
    }

    private static boolean equivalent(String field, JsonNode left, JsonNode right) {
        if (field.equals("budget")) {
            return left.path("amount").isNumber() && right.path("amount").isNumber()
                    && left.path("amount").decimalValue().compareTo(right.path("amount").decimalValue()) == 0
                    && left.path("currency").equals(right.path("currency"));
        }
        if (field.equals("stayTypes") || field.equals("interests")) {
            return entries(left).equals(entries(right));
        }
        return left.equals(right);
    }

    private static Set<String> entries(JsonNode data) {
        var values = new HashSet<String>();
        data.forEach(item -> values.add(item.asString("")));
        return values;
    }

    private static void conflict(String field, ObjectNode draft, Set<String> conflicts) {
        draft.remove(field);
        conflicts.add(field);
    }
}
