package ru.tripmind.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static ru.tripmind.agent.TravelScope.Intent.ARRIVAL_AIRPORT;

/** Номер относится к текущему снимку; указание «этот» требует однозначного выбора. */
final class OptionReferences {
    enum Detail { SUMMARY, PRICE, TIMING, RATING, AIRPORT }
    record Query(List<AgentCardView.Card> cards, Detail detail) { Query { cards = List.copyOf(cards); } }
    private static final Pattern NUMBERED = Pattern.compile(
            "(?U)\\b(перв(?:ый|ая|ое|ые|ого|ому|ым|ом|ую|ой)|втор(?:ой|ая|ое|ые|ого|ому|ым|ом|ую)|трет(?:ий|ья|ье|ьи|ьего|ьему|ьим|ьем|ью|ьей)|четверт(?:ый|ая|ое|ые|ого|ому|ым|ом|ую|ой)|пят(?:ый|ая|ое|ые|ого|ому|ым|ом|ую|ой)|шест(?:ой|ая|ое|ые|ого|ому|ым|ом|ую)|седьм(?:ой|ая|ое|ые|ого|ому|ым|ом|ую)|восьм(?:ой|ая|ое|ые|ого|ому|ым|ом|ую)|девят(?:ый|ая|ое|ые|ого|ому|ым|ом|ую|ой)|десят(?:ый|ая|ое|ые|ого|ому|ым|ом|ую|ой)|последн(?:ий|яя|ее|ие|его|ему|им|ем|юю|ей))\\b"
            + "|(?:№\\s*|\\b(?:вариант|карточк)\\p{L}*\\s+)(\\d+)\\b"
            + "|\\b(\\d+)(?:-(?:й|ый|я|ая))?\\s+(?:вариант|карточк)\\p{L}*\\b");
    private static final Pattern DEICTIC = Pattern.compile("(?U)\\b(?:этот|этого|этом|эту|этим|эта|this)\\b");
    private static final Pattern PRICE = Pattern.compile("(?U)\\b(?:почему|разниц\\p{L}*|дороже|дешевле|цен\\p{L}*|стоимост\\p{L}*|price|cost)\\b");
    private static final Pattern TIMING = Pattern.compile("(?U)\\b(?:времен\\p{L}*|время|когда|поздн\\p{L}*|ранн\\p{L}*|позже|раньше|ночн\\p{L}*|дат\\p{L}*|time|arrival)\\b");
    private static final Pattern RATING = Pattern.compile("(?U)\\b(?:рейтинг\\p{L}*|оценк\\p{L}*|rating)\\b");

    static boolean refersToSelection(String text) { return DEICTIC.matcher(normalized(text)).find(); }

    static Query resolve(TravelScope.Screen screen, List<AgentCardView.Card> options, UUID selected) {
        String text = normalized(screen.travelText());
        Detail detail = screen.intent() == ARRIVAL_AIRPORT ? Detail.AIRPORT
                : RATING.matcher(text).find() ? Detail.RATING
                : TIMING.matcher(text).find() ? Detail.TIMING
                : PRICE.matcher(text).find() ? Detail.PRICE : Detail.SUMMARY;
        var positions = new LinkedHashSet<Integer>();
        var numbers = NUMBERED.matcher(text);
        while (numbers.find()) {
            int position = numbers.group(1) != null
                    ? ordinal(numbers.group(1), options.getLast().position())
                    : numeric(numbers.group(2) != null ? numbers.group(2) : numbers.group(3));
            if (position < 1 || position > 3) return null;
            positions.add(position);
        }
        if (text.matches("(?sU).*\\bпервые\\s+(?:два|две|2)\\b.*")) positions.add(2);
        if (text.matches("(?sU).*\\bпервые\\s+(?:три|3)\\b.*")) { positions.add(2); positions.add(3); }
        AgentCardView.Card chosen = options.stream().filter(card -> card.visible().id().equals(selected))
                .findFirst().orElse(null);
        if (refersToSelection(text)) {
            if (chosen == null) return null;
            positions.add(chosen.position());
        }

        var result = new ArrayList<AgentCardView.Card>();
        for (int number : positions) {
            var card = options.stream().filter(option -> option.position() == number).findFirst().orElse(null);
            if (card == null) return null;
            result.add(card);
        }
        if (detail == Detail.AIRPORT) {
            if (result.size() > 1) return null;
            if (result.isEmpty()) result.add(chosen == null ? options.getFirst() : chosen);
        } else if (result.isEmpty()) {
            result.addAll(options.stream().limit(2).toList());
        } else if (result.size() == 1 && (detail == Detail.PRICE && WHY_OR_DIFFERENCE.matcher(text).find()
                || detail == Detail.SUMMARY && text.matches("(?sU).*\\bсравн\\p{L}*\\b.*"))) {
            var target = result.getFirst();
            options.stream().filter(option -> option.position() != target.position()).findFirst().ifPresent(base -> result.addFirst(base));
        }
        return new Query(result, detail);
    }

    private static final Pattern WHY_OR_DIFFERENCE = Pattern.compile("(?U)\\b(?:почему|дороже|дешевле|разниц\\p{L}*|сравн\\p{L}*|difference|why|compare)\\b");

    private static int numeric(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException invalid) { return -1; }
    }

    private static int ordinal(String value, int last) {
        if (value.startsWith("перв")) return 1;
        if (value.startsWith("втор")) return 2;
        if (value.startsWith("трет")) return 3;
        if (value.startsWith("последн")) return last;
        return -1;
    }

    private static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replace('ё', 'е');
    }
}
