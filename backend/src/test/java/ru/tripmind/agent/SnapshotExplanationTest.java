package ru.tripmind.agent;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static ru.tripmind.agent.TravelScope.Intent.*;

class SnapshotExplanationTest {
    private static final UUID A = UUID.fromString("aa35aee9-b9c9-4d1b-bc36-6ca3fa25c649");
    private static final UUID B = UUID.fromString("bb35aee9-b9c9-4d1b-bc36-6ca3fa25c649");
    private final JsonMapper json = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final TravelScope scope = new TravelScope();
    private final TravelAgent agent = TravelAgent.withFixture();
    private static final String SNAPSHOT = """
            {"options":[
            {"id":"aa35aee9-b9c9-4d1b-bc36-6ca3fa25c649","title":"Сырой текст не выдаём",
             "outbound":[{"from":"VKO","to":"SAW","departure":"2027-06-10T05:00:00","arrival":"2027-06-10T09:00:00"}],
             "inbound":[{"from":"SAW","to":"VKO","departure":"2027-06-17T22:10:00","arrival":"2027-06-18T02:55:00"}],
             "stay":{"rating":"8.4/10"},
             "price":{"status":"COMPLETE","roundTrip":{"amount":771.00,"currency":"USD"},
             "stay":{"amount":179.00,"currency":"USD"},"total":{"amount":950.00,"currency":"USD"}}},
            {"id":"bb35aee9-b9c9-4d1b-bc36-6ca3fa25c649","title":"Не выводим другой сырой текст",
             "outbound":[{"from":"VKO","to":"SAW","departure":"2027-06-10T05:00:00","arrival":"2027-06-10T09:00:00"}],
             "inbound":[{"from":"SAW","to":"VKO","departure":"2027-06-17T08:00:00","arrival":"2027-06-17T12:00:00"}],
             "stay":{"rating":"4.5/5"},
             "price":{"status":"COMPLETE","roundTrip":{"amount":807,"currency":"USD"},
             "stay":{"amount":281,"currency":"USD"},"total":{"amount":1088,"currency":"USD"}}}]}
            """;

    @Test void whySecondCostsMoreAndReferenceDirectionAreComputedFromSnapshot() {
        var cards = cards(SNAPSHOT);
        assertEquals(COMPARE, scope.screen("Почему второй вариант дороже?", false, true).intent());
        var answer = ask("Почему второй вариант дороже?", cards, null);
        assertEquals(TravelAgent.Action.COMPARE, answer.action());
        assertAll(() -> assertTrue(answer.text().contains("на 138 USD")),
                () -> assertTrue(answer.text().contains("Перелёт: 771 USD → 807 USD (+36 USD)")),
                () -> assertTrue(answer.text().contains("жильё: 179 USD → 281 USD (+102 USD)")),
                () -> assertFalse(answer.text().contains("Сырой")));
        var first = ask("Почему первый вариант дороже?", cards, null);
        assertTrue(first.text().contains("Вариант 1 дешевле варианта 2 на 138 USD"));
        var explicit = ask("Почему этот вариант дороже?", cards, B);
        assertTrue(explicit.text().contains("Вариант 2 дороже варианта 1 на 138 USD"));
        assertTrue(ask("Сколько стоит вариант 2?", cards, null).text().contains("2 — 1088 USD"));
        assertFalse(ask("Сколько стоит вариант 2?", cards, null).text().contains("950"));
        assertEquals(FORWARD, scope.screen("Оставь этот отель и замени обратный рейс на утренний", true, true).intent());
    }

    @Test void ambiguousOrUnknownReferenceDoesNotReachModelAndItsForeignIdDoesNotLeak() {
        var cards = cards(SNAPSHOT);
        var calls = new AtomicInteger();
        UUID unknown = UUID.fromString("cc35aee9-b9c9-4d1b-bc36-6ca3fa25c649");
        var fake = new TravelAgent(input -> {
            calls.incrementAndGet();
            return new AgentDecision.Compare(List.of(A, unknown), AgentDecision.Focus.PRICE);
        });
        for (String question : List.of("Почему этот вариант дороже?", "Почему четвёртый вариант дороже?",
                "Почему вариант 99 дороже?")) {
            var response = fake.readSnapshot(scope.screen(question, false, true), cards, null);
            assertEquals(TravelAgent.Action.CLARIFY, response.action());
            assertTrue(response.text().contains("укажите её номер"));
        }
        assertEquals(0, calls.get());
        var strict = fake.readSnapshot(scope.screen("Почему второй вариант дороже?", false, true), cards, null);
        assertEquals(1, calls.get());
        assertEquals(TravelAgent.Action.CLARIFY, strict.action());
        assertFalse(strict.text().contains(unknown.toString()));
        assertFalse(strict.text().contains("138"));
    }

    @Test void timingAndRatingStayLocalAndIncompletePriceIsNeverInferred() {
        var cards = cards(SNAPSHOT);
        var dates = ask("Когда обратный рейс у первого и второго вариантов?", cards, null);
        assertEquals(TravelAgent.Action.COMPARE, dates.action());
        assertTrue(dates.text().contains("Местные даты"));
        assertTrue(dates.text().contains("VKO 18.06.2027 02:55 (прилёт на следующий день)"));
        assertTrue(dates.text().contains("VKO 17.06.2027 12:00"));
        var scores = ask("Сравни рейтинг первого и второго вариантов", cards, null);
        assertTrue(scores.text().contains("8.4/10") && scores.text().contains("4.5/5"));
        assertTrue(scores.text().contains("разной шкалой"));
        var partial = ask("Почему второй вариант дороже?", cards(SNAPSHOT.replace(
                "\"status\":\"COMPLETE\",\"roundTrip\":{\"amount\":807", "\"status\":\"PARTIAL\",\"roundTrip\":{\"amount\":807")), null);
        assertTrue(partial.text().contains("полная сумма не подтверждена"));
        assertFalse(partial.text().contains("1088"));
        assertFalse(partial.text().contains("138"));
        var mismatch = ask("Почему второй вариант дороже?", cards(SNAPSHOT.replace(
                "\"amount\":807,\"currency\":\"USD\"", "\"amount\":807,\"currency\":\"EUR\"")), null);
        assertTrue(mismatch.text().contains("Разбивка"));
        assertFalse(mismatch.text().contains("+36"));
        var currency = ask("Почему второй вариант дороже?", cards(SNAPSHOT.replace(
                "\"amount\":1088,\"currency\":\"USD\"", "\"amount\":1088,\"currency\":\"EUR\"")), null);
        assertTrue(currency.text().contains("разных валютах"));
        assertFalse(currency.text().contains("138"));
        var missingRating = ask("Какой рейтинг у второго варианта?", cards(SNAPSHOT.replace("\"4.5/5\"", "\"ОПАСНЫЙ СЫРОЙ ТЕКСТ\"")), null);
        assertTrue(missingRating.text().contains("нет подтверждённой оценки"));
        assertFalse(missingRating.text().contains("ОПАСНЫЙ"));
    }

    private List<AgentCardView.Card> cards(String jsonText) { return AgentCardView.facts(json.readTree(jsonText)); }
    private TravelAgent.Reply ask(String text, List<AgentCardView.Card> cards, UUID selected) {
        return agent.readSnapshot(scope.screen(text, false, true), cards, selected);
    }
}
