package ru.tripmind.conversations;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.tripmind.agent.AgentDecision;
import ru.tripmind.agent.AgentFailure;
import ru.tripmind.agent.CriteriaPatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static ru.tripmind.integration.http.ProviderAttempt.*;

class ConversationAgentDiagnosticsTest {
    @Test
    void mapsTypedFailuresToDistinctFixedMarkers() {
        assertEquals(GIGACHAT_RESULT_CREDENTIALS,
                ConversationAgentPreflight.failureMarker(AgentFailure.Kind.CREDENTIALS_UNAVAILABLE));
        assertEquals(GIGACHAT_RESULT_AUTH_REJECTED,
                ConversationAgentPreflight.failureMarker(AgentFailure.Kind.AUTH_REJECTED));
        assertEquals(GIGACHAT_RESULT_FORMAT,
                ConversationAgentPreflight.failureMarker(AgentFailure.Kind.INVALID_FORMAT));
    }

    @Test
    void returnsFieldMarkersRatherThanPrivatePatchValues() {
        var money = new CriteriaPatch.Money(BigDecimal.TEN, "USD");
        var outbound = LocalDate.of(2027, 6, 10);
        var back = outbound.plusDays(7);
        var expected = new CriteriaPatch("RU:MOW", "TR:IST", outbound, back, 2, money,
                null, List.of("история"), null, null, null);
        var patch = new CriteriaPatch(null, "private city", outbound, null, 2, money,
                null, null, "private origin", null, null);
        var decision = new AgentDecision.ProposeSearch(patch, null);
        assertEquals(List.of(GIGACHAT_RESULT_ORIGIN, GIGACHAT_RESULT_DESTINATION, GIGACHAT_RESULT_RETURN,
                        GIGACHAT_RESULT_ORIGIN_TEXT, GIGACHAT_RESULT_INTERESTS),
                ConversationAgentPreflight.semanticMismatches(expected, decision, patch));
    }
}
