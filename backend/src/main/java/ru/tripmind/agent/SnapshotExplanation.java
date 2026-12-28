package ru.tripmind.agent;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static ru.tripmind.agent.OptionReferences.Detail;

/** Только серверные шаблоны. В них не попадает ни свободный ответ модели, ни сырая строка поставщика. */
final class SnapshotExplanation {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm", Locale.ROOT);
    private static final BigDecimal MAX = new BigDecimal("99999999999999999");

    static String describe(OptionReferences.Query query) {
        return switch (query.detail()) {
            case AIRPORT -> airport(query.cards().getFirst());
            case SUMMARY -> totals(query.cards(), false);
            case PRICE -> totals(query.cards(), true);
            case TIMING -> times(query.cards());
            case RATING -> ratings(query.cards());
        };
    }

    private static String airport(AgentCardView.Card card) {
        var segments = card.visible().outbound();
        String airport = segments.isEmpty() ? null : segments.getLast().to();
        if (airport == null || !airport.matches("[A-Z]{3}")) return null;
        return "Код аэропорта прилёта по сохранённому рейсу: " + airport + ".";
    }

    private static String totals(List<AgentCardView.Card> cards, boolean explain) {
        var lines = new ArrayList<String>();
        for (var card : cards) {
            var price = fullTotal(card);
            lines.add(card.position() + " — " + (price == null ? "полная сумма не подтверждена" : display(price)));
        }
        String base = "Проверенные суммы за группу: " + String.join("; ", lines) + ".";
        if (!explain) return base;
        if (cards.size() < 2) return base;
        if (cards.size() > 2) return base + " Чтобы объяснить разницу, укажите два номера.";
        var first = cards.get(0);
        var second = cards.get(1);
        var a = fullTotal(first);
        var b = fullTotal(second);
        if (a == null || b == null) return base + " Без обеих полных сумм разницу не считаю.";
        if (!a.currency().equals(b.currency())) return base + " Суммы в разных валютах; без согласованного курса разницу не считаю.";
        BigDecimal delta = b.amount().subtract(a.amount());
        String amount = value(delta.abs()) + " " + a.currency();
        base += delta.signum() == 0 ? " Итоги одинаковы."
                : " Вариант " + second.position() + (delta.signum() > 0 ? " дороже" : " дешевле")
                    + " варианта " + first.position() + " на " + amount + ".";
        if (!matchingParts(first, a) || !matchingParts(second, b)) {
            return base + " Разбивка перелёта и жилья в снимке неполная или не сходится; причины не подставляю.";
        }
        BigDecimal flight = second.flight().amount().subtract(first.flight().amount());
        BigDecimal stay = second.lodging().amount().subtract(first.lodging().amount());
        return base + " Перелёт: " + display(first.flight()) + " → " + display(second.flight()) + " ("
                + signed(flight, a.currency()) + "); жильё: " + display(first.lodging()) + " → "
                + display(second.lodging()) + " (" + signed(stay, a.currency()) + ").";
    }

    private static CriteriaPatch.Money fullTotal(AgentCardView.Card card) {
        var total = card.visible().total();
        return card.confirmedTotal() && validMoney(total) ? total : null;
    }

    private static boolean matchingParts(AgentCardView.Card card, CriteriaPatch.Money total) {
        var flight = card.flight();
        var stay = card.lodging();
        return validMoney(flight) && validMoney(stay) && total.currency().equals(flight.currency())
                && total.currency().equals(stay.currency())
                && flight.amount().add(stay.amount()).compareTo(total.amount()) == 0;
    }

    private static boolean validMoney(CriteriaPatch.Money money) {
        if (money == null || money.amount() == null || money.currency() == null) return false;
        BigDecimal amount = money.amount();
        return money.currency().matches("[A-Z]{3}") && amount.signum() >= 0
                && amount.stripTrailingZeros().scale() <= 2 && amount.compareTo(MAX) <= 0;
    }

    private static String signed(BigDecimal amount, String unit) {
        return (amount.signum() > 0 ? "+" : amount.signum() < 0 ? "−" : "") + value(amount.abs()) + " " + unit;
    }
    private static String display(CriteriaPatch.Money money) { return value(money.amount()) + " " + money.currency(); }
    private static String value(BigDecimal amount) { return amount.stripTrailingZeros().toPlainString(); }

    private static String times(List<AgentCardView.Card> cards) {
        var lines = new ArrayList<String>();
        for (var card : cards) {
            lines.add("Вариант " + card.position() + ": туда — " + flight(card.visible().outbound())
                    + "; обратно — " + flight(card.visible().inbound()) + ".");
        }
        return "Местные даты и время аэропортов. " + String.join(" ", lines);
    }

    private static String flight(List<AgentInput.Segment> legs) {
        if (legs.isEmpty()) return "нет подтверждённых дат и времени";
        var first = legs.getFirst();
        var last = legs.getLast();
        LocalDateTime out = first.departure();
        LocalDateTime in = last.arrival();
        if (out == null || in == null || !iata(first.from()) || !iata(last.to())) {
            return "нет подтверждённых дат и времени";
        }
        long days = ChronoUnit.DAYS.between(out.toLocalDate(), in.toLocalDate());
        return first.from() + " " + out.format(LOCAL) + " → " + last.to() + " " + in.format(LOCAL)
                + (days == 1 ? " (прилёт на следующий день)"
                   : days > 1 ? " (прилёт через " + days + " календарных дн.)" : "");
    }

    private static boolean iata(String code) { return code != null && code.matches("[A-Z]{3}"); }

    private static String ratings(List<AgentCardView.Card> cards) {
        var lines = new ArrayList<String>();
        for (var card : cards) {
            String rating = card.rating();
            lines.add(card.position() + " — " + (rating == null ? "нет подтверждённой оценки" : rating));
        }
        return "Оценки жилья в снимках: " + String.join("; ", lines)
                + ". Не подставляю недостающие оценки и не сравниваю показатели с неизвестной или разной шкалой.";
    }
}
