package ru.tripmind.planning;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** Все суммы относятся к одной группе путешественников и всей поездке. */
public record PriceBreakdown(BigDecimal roundTrip, BigDecimal stay, String currency) {
    public PriceBreakdown {
        // В демонстрации обе цены уже в USD. Смешанные валюты сначала
        // приводим к одной в адаптерах, сохраняя дату и источник курса.
        if (!"USD".equals(currency)) {
            throw new IllegalArgumentException("Демонстрационный расчёт принимает только USD");
        }
        roundTrip = checkAmount(roundTrip);
        stay = checkAmount(stay);
    }

    private static BigDecimal checkAmount(BigDecimal amount) {
        Objects.requireNonNull(amount, "Без цены нельзя подтвердить стоимость варианта");
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Цена не может быть отрицательной");
        }
        return amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    // Google Flights возвращает итог за оба плеча сразу после выбора обратного
    // рейса. У жилья цена уже за весь срок. Повторных множителей здесь нет.
    public BigDecimal getTotal() {
        return roundTrip.add(stay);
    }
}
