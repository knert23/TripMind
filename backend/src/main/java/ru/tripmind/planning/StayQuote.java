package ru.tripmind.planning;

import java.math.BigDecimal;

/** Цена проживания за весь срок в USD и сведения о жилье для пользователя. */
public record StayQuote(Stay stay, BigDecimal total) {
    public record Stay(String type, String name, String source, String rating) {}
}
