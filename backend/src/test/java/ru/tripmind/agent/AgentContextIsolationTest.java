package ru.tripmind.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Проверяет сам вход AiClient; HTTP-права для текущего диалога контролируются отдельно. */
class AgentContextIsolationTest {
    @Test
    void sendingAQuestionToAnotherSnapshotReplacesInsteadOfAppendingCardContext() {
        UUID first = UUID.fromString("f5638dfc-f237-4aae-be37-5f0fb99d12e1");
        UUID second = UUID.fromString("2aabc419-e0db-4d20-b287-52940338ac9c");
        List<AgentInput> observed = new ArrayList<>();
        var agent = new TravelAgent(input -> {
            observed.add(input);
            return new AgentDecision.Compare(input.visibleOptions().stream().map(AgentInput.VisibleOption::id).toList(),
                    AgentDecision.Focus.PRICE);
        });
        var scope = new TravelScope();
        assertEquals(TravelAgent.Action.COMPARE, agent.readSnapshot(
                scope.screen("Сравни варианты нашей поездки A", false, true), List.of(card(first, 1000)), null).action());
        assertEquals(TravelAgent.Action.COMPARE, agent.readSnapshot(
                scope.screen("Сравни варианты нашей поездки B", false, true), List.of(card(second, 900)), null).action());
        assertEquals(2, observed.size());
        assertEquals(first, observed.get(0).visibleOptions().getFirst().id());
        AgentInput active = observed.get(1);
        assertEquals(List.of(second), active.visibleOptions().stream().map(AgentInput.VisibleOption::id).toList());
        assertEquals("Сравни варианты нашей поездки B", active.text());
        assertTrue(active.recentMessages().isEmpty());
        assertTrue(active.cityCandidates().isEmpty());
        assertNull(active.confirmedCriteria());
        assertNull(active.selectedOptionId());
        assertNull(active.form());
    }

    private static AgentCardView.Card card(UUID id, int value) {
        var option = new AgentInput.VisibleOption(id, List.of(), List.of(), null,
                new CriteriaPatch.Money(BigDecimal.valueOf(value), "USD"));
        return new AgentCardView.Card(1, option, true, null, null, null);
    }
}
