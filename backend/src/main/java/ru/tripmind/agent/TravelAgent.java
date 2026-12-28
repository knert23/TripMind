package ru.tripmind.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static ru.tripmind.agent.AgentDecision.*;
import static ru.tripmind.agent.TravelScope.Intent;

/** Проверяет границу AiClient; сравнение не умеет запускать задания, читать БД или обращаться к провайдерам. */
public final class TravelAgent {
    private static final String SAFE_CLARIFY = "Уточните, что хотите узнать о доступных вариантах поездки.";
    private static final String WHICH = "Уточните, какую из доступных карточек имеете в виду: укажите её номер или выберите карточку.";
    private static final String NO_OPTIONS = "В этом диалоге пока нет проверенных вариантов для ответа.";
    private final AiClient ai;
    public enum Action { REFUSE, CLARIFY, COMPARE }
    public record Reply(Action action, String text, List<String> missingFields) {
        public Reply { missingFields = List.copyOf(missingFields); }
    }

    public TravelAgent(AiClient ai) { this.ai = java.util.Objects.requireNonNull(ai); }

    /** Подключаем только локальный имитатор; модель получает уже разрешённый сервером набор ID. */
    public static TravelAgent withFixture() {
        return new TravelAgent(input -> {
            Focus focus = input.text().matches("(?isU).*\\b(?:код\\p{L}*\\s+аэропорт\\p{L}*|arrival\\s+airport\\s+code)\\b.*")
                    ? Focus.ARRIVAL_AIRPORT : Focus.SUMMARY;
            return new Compare(input.visibleOptions().stream().map(AgentInput.VisibleOption::id).toList(), focus);
        });
    }

    public static boolean refersToSelection(TravelScope.Screen screen) {
        return OptionReferences.refersToSelection(screen.travelText());
    }

    public Reply withoutModel(Intent intent) {
        return switch (intent) {
            case REFUSE -> new Reply(Action.REFUSE, TravelScope.REFUSAL, List.of());
            case ASK_PURPOSE -> new Reply(Action.CLARIFY, TravelScope.ASK_PURPOSE, List.of());
            case ASK_BUDGET -> new Reply(Action.CLARIFY, TravelScope.ASK_BUDGET, List.of("budget"));
            default -> throw new IllegalArgumentException("Ожидалось решение без модели.");
        };
    }

    public Reply readOnly(TravelScope.Screen screen, List<AgentInput.VisibleOption> options, UUID selected) {
        var facts = new ArrayList<AgentCardView.Card>();
        for (int i = 0; i < options.size(); i++) {
            AgentInput.VisibleOption option = options.get(i);
            facts.add(new AgentCardView.Card(i + 1, option, option.total() != null, null, null, null));
        }
        return readSnapshot(screen, facts, selected);
    }

    public Reply readSnapshot(TravelScope.Screen screen, List<AgentCardView.Card> options, UUID selected) {
        if (screen.intent() != Intent.ARRIVAL_AIRPORT && screen.intent() != Intent.COMPARE) {
            throw new IllegalArgumentException("Ожидался вопрос о проверенной выдаче.");
        }
        if (options.isEmpty()) return new Reply(Action.CLARIFY, NO_OPTIONS, List.of());
        if (options.size() > 3 || new HashSet<>(options.stream().map(o -> o.visible().id()).toList()).size() != options.size()) {
            return fallback();
        }
        var query = OptionReferences.resolve(screen, options, selected);
        if (query == null) return new Reply(Action.CLARIFY, WHICH, List.of());
        var requested = query.cards().stream().map(AgentCardView.Card::visible).toList();
        var expectedIds = requested.stream().map(AgentInput.VisibleOption::id).toList();
        AgentDecision decision;
        try {
            UUID visibleSelection = selected != null && expectedIds.contains(selected) ? selected : null;
            // Ровно одна попытка, и только после определения ссылок по видимому снимку.
            decision = ai.decide(new AgentInput(screen.travelText(), null, null, visibleSelection, List.of(), requested, List.of()));
        } catch (RuntimeException unsafe) {
            return fallback();
        }
        if (!(decision instanceof Compare comparison) || !expectedIds.equals(comparison.optionIds())
                || !compatible(query.detail(), comparison.focus())) return fallback();
        String reply = SnapshotExplanation.describe(query);
        return reply == null ? fallback() : new Reply(Action.COMPARE, reply, List.of());
    }

    private static boolean compatible(OptionReferences.Detail detail, Focus focus) {
        return switch (detail) {
            case AIRPORT -> focus == Focus.ARRIVAL_AIRPORT;
            case TIMING -> focus == Focus.RETURN_TIME || focus == Focus.SUMMARY;
            case PRICE, SUMMARY -> focus == Focus.PRICE || focus == Focus.SUMMARY;
            case RATING -> focus == Focus.SUMMARY;
        };
    }

    private static Reply fallback() { return new Reply(Action.CLARIFY, SAFE_CLARIFY, List.of()); }
}
