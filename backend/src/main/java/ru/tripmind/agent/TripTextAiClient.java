package ru.tripmind.agent;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static ru.tripmind.agent.AgentDecision.*;

/** Детерминированный AiClient для локального контура. Неполные даты и разговорные суммы попадают только в черновик. */
public final class TripTextAiClient implements AiClient {
    private static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("января", 1), Map.entry("февраля", 2), Map.entry("марта", 3), Map.entry("апреля", 4),
            Map.entry("мая", 5), Map.entry("июня", 6), Map.entry("июля", 7), Map.entry("августа", 8),
            Map.entry("сентября", 9), Map.entry("октября", 10), Map.entry("ноября", 11), Map.entry("декабря", 12));
    private static final String MONTH = "(января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)";
    private static final String AMOUNT = "(-?\\d(?:[\\d ]*\\d)?(?:[.,]\\d+)?)";
    private static final String NUMBER = "(\\d+|один|одна|двое|два|две|трое|три|четверо|четыре|пятеро|пять|шесть|семь|восемь|девять|десять)";
    private static final Pattern SHARED_DATES = pattern("\\b(?:с\\s+)?(\\d{1,2})\\s*(?:по|до|[-–—])\\s*(\\d{1,2})\\s+" + MONTH + "\\s+(\\d{4})\\b");
    private static final Pattern NATURAL_DATE = pattern("\\b(\\d{1,2})\\s+" + MONTH + "\\s+(\\d{4})\\b");
    private static final Pattern ISO = pattern("(?<![\\d-])(\\d{4}-\\d{2}-\\d{2})(?![\\d-])");
    private static final Pattern RETURN_PREFIX = pattern("(?:обратно|обратн\\p{L}*\\s+(?:рейс|вылет)|выезд|возврат|return|checkout|по|до)\\s*[:=]?\\s*$");
    private static final Pattern FIRST_PREFIX = pattern("(?:с|из|вылет|туда|заезд|начало|checkin|from|outbound)\\s*[:=]?\\s*$");
    private static final Pattern GUESTS = pattern("\\b" + NUMBER + "\\s+(?:взросл\\p{L}*|adult\\p{L}*)\\b");
    private static final Pattern SOLO = pattern("\\b(?:лечу|еду|полечу|улетаю|поеду|путешествую|улететь|полететь|поехать)\\s+(?:только\\s+)?(?:один|одна|сам|сама)(?!\\s+(?:день|раз|ноч\\p{L}*|час|рейс|билет))\\b"
            + "|\\b(?:один|одна|сам|сама)\\s+(?:лечу|еду|поеду|полечу|путешествую)\\b"
            + "|\\b(?:без\\s+попутчиков|в\\s+одиночку|я\\s+один|я\\s+одна)\\b");
    private static final Pattern ROUTE_SOLO = pattern("\\b(?:лечу|еду|полечу|улетаю|поеду|путешествую|улететь|полететь|поехать|хочу)\\s+(?:в|во|из)\\s+[^,;.!?]{1,75}?\\s+(?:один|одна|сам|сама)\\b(?!\\s+(?:день|раз|ноч\\p{L}*|час|рейс|билет))");
    private static final Pattern GROUP_PEOPLE = pattern("\\b" + NUMBER + "\\s+(?:человек\\p{L}*|чел\\.?)(?!\\p{L})");
    private static final Pattern GUESTS_SHORT = pattern("^(?:нас\\s+)?" + NUMBER + "[.!?]?$");
    private static final Pattern NIGHTS = pattern("\\b(?:на\\s+)?" + NUMBER + "\\s+(?:ноч\\p{L}*|nights?)\\b");
    private static final Pattern WEEK = pattern("\\bна\\s+неделю\\b");
    private static final Pattern PRICE = pattern("(?<![\\d-])" + AMOUNT + "\\s*(?:"
            + "([\\$€₽₺]|доллар\\p{L}*|евро|руб\\p{L}*|лир\\p{L}*|usd|eur|rub|try|gbp|cny|chf|aed|jpy|(?-i:[A-Z]{3}))(?!\\p{L}))");
    private static final Pattern BUDGET_WITHOUT_CURRENCY = pattern("\\b(?:бюджет\\p{L}*|budget)\\s*[:=]?\\s*(?:до\\s+)?" + AMOUNT);
    private static final Pattern HOTEL = pattern("\\b(?:отел\\p{L}*|гостиниц\\p{L}*|hotel\\p{L}*)\\b");
    private static final Pattern APARTMENT = pattern("\\b(?:квартир\\p{L}*|апартамент\\p{L}*|apartment\\p{L}*)\\b");
    private static final Pattern NO_HOTEL = pattern("\\b(?:не|без)\\s+(?:отел\\p{L}*|гостиниц\\p{L}*|hotel\\p{L}*)\\b");
    private static final Pattern NO_APARTMENT = pattern("\\b(?:не|без)\\s+(?:квартир\\p{L}*|апартамент\\p{L}*|apartment\\p{L}*)\\b");

    private static final Pattern SHORT_DATE = pattern("\\b(\\d{1,2})\\s+" + MONTH + "\\b(?!\\s+\\d{4})");
    private static final Pattern THOUSANDS = pattern("\\b(?:тысяч\\p{L}*\\s+(\\d{1,6})|(\\d{1,6})\\s*(?:тыс\\.?|тысяч\\p{L}*|[кk]))\\b");
    private static final Pattern GROUP = pattern("\\bнас\\s+" + NUMBER + "\\b");

    // Год и валюта — предложение для подтверждения, а не команда запуска поиска.
    static String conversational(String text, LocalDate today) {
        var dated = SHORT_DATE.matcher(text).replaceAll(m -> {
            int day = Integer.parseInt(m.group(1));
            int month = MONTHS.get(m.group(2).toLowerCase(Locale.ROOT));
            int year = today.getYear() + (month < today.getMonthValue()
                    || month == today.getMonthValue() && day < today.getDayOfMonth() ? 1 : 0);
            return m.group() + " " + year;
        });
        dated = GROUP.matcher(dated).replaceAll("$1 взрослых");
        dated = dated.replaceAll("(?iu)\\bвдво[её]м\\b", "2 взрослых")
                .replaceAll("(?iu)\\bвтро[её]м\\b", "3 взрослых");
        String source = dated;
        return THOUSANDS.matcher(source).replaceAll(m -> {
            String amount = m.group(1) == null ? m.group(2) : m.group(1);
            String tail = source.substring(m.end());
            return amount + "000" + (tail.matches("(?isu)^\\s*(?:[₽$€₺]|руб|доллар|евро|лир|rub|usd|eur|try).*") ? "" : " RUB");
        });
    }

    @Override public AgentDecision decide(AgentInput input) {
        String text = Normalizer.normalize(input.text(), Normalizer.Form.NFKC).replaceAll("(?U)\\p{Zs}", " ").strip();
        var conflicts = new LinkedHashSet<String>();
        text = conversational(text, LocalDate.now());
        var dates = dates(text, conflicts);
        Integer adults = guests(text, conflicts);
        Integer nights = nights(text, conflicts);
        CriteriaPatch.Money money = money(text, conflicts);
        List<CriteriaPatch.StayType> stayTypes = stays(text, conflicts);
        List<String> interests = interests(text);
        if (!conflicts.isEmpty()) return new Clarify(List.of(), List.copyOf(conflicts), List.of());
        if (dates.outbound() == null && dates.inbound() == null && adults == null && nights == null && money == null
                && stayTypes == null && interests == null) {
            return new Clarify(List.of("outboundDate"), List.of(), List.of());
        }
        return new ChangeCriteria(new CriteriaPatch(null, null, dates.outbound(), dates.inbound(), adults, money,
                stayTypes, interests, null, null, nights));
    }

    private static Dates dates(String text, LinkedHashSet<String> conflicts) {
        var shared = SHARED_DATES.matcher(text);
        try {
            if (shared.find()) {
                int year = Integer.parseInt(shared.group(4));
                int month = MONTHS.get(shared.group(3).toLowerCase(Locale.ROOT));
                return ordered(LocalDate.of(year, month, Integer.parseInt(shared.group(1))),
                        LocalDate.of(year, month, Integer.parseInt(shared.group(2))), conflicts);
            }
            var entries = new ArrayList<FoundDate>();
            var iso = ISO.matcher(text);
            while (iso.find()) entries.add(new FoundDate(iso.start(), LocalDate.parse(iso.group(1))));
            var natural = NATURAL_DATE.matcher(text);
            while (natural.find()) entries.add(new FoundDate(natural.start(), LocalDate.of(Integer.parseInt(natural.group(3)),
                    MONTHS.get(natural.group(2).toLowerCase(Locale.ROOT)), Integer.parseInt(natural.group(1)))));
            entries.sort(java.util.Comparator.comparingInt(FoundDate::position));
            if (entries.size() > 2) {
                conflicts.add("outboundDate");
                conflicts.add("returnDate");
            } else if (entries.size() == 2) {
                var a = entries.get(0);
                var b = entries.get(1);
                String prefix = text.substring(0, a.position()).stripTrailing();
                return RETURN_PREFIX.matcher(prefix).find() ? ordered(b.date(), a.date(), conflicts)
                        : ordered(a.date(), b.date(), conflicts);
            } else if (entries.size() == 1) {
                var a = entries.getFirst();
                String prefix = text.substring(0, a.position()).stripTrailing();
                if (RETURN_PREFIX.matcher(prefix).find()) return new Dates(null, a.date());
                if (FIRST_PREFIX.matcher(prefix).find()) return new Dates(a.date(), null);
                // Одиночная дата без роли может относиться и к вылету, и к возврату.
                conflicts.add("outboundDate");
                conflicts.add("returnDate");
            }
        } catch (DateTimeException ex) {
            conflicts.add("outboundDate");
            conflicts.add("returnDate");
        }
        return new Dates(null, null);
    }

    private static Dates ordered(LocalDate outbound, LocalDate inbound, LinkedHashSet<String> conflicts) {
        if (!inbound.isAfter(outbound)) {
            conflicts.add("returnDate");
            return new Dates(null, null);
        }
        return new Dates(outbound, inbound);
    }

    private static Integer guests(String text, LinkedHashSet<String> conflicts) {
        var match = GUESTS.matcher(text);
        var values = new LinkedHashSet<Integer>();
        while (match.find()) values.add(number(match.group(1)));
        var people = GROUP_PEOPLE.matcher(text);
        while (people.find()) values.add(number(people.group(1)));
        if (SOLO.matcher(text).find() || ROUTE_SOLO.matcher(text).find()) values.add(1);
        if (values.isEmpty()) {
            var shortReply = GUESTS_SHORT.matcher(text);
            if (shortReply.matches()) values.add(number(shortReply.group(1)));
        }
        if (values.size() > 1 || values.stream().anyMatch(n -> n < 1 || n > 9)) {
            conflicts.add("adults");
            return null;
        }
        return values.isEmpty() ? null : values.getFirst();
    }

    private static Integer nights(String text, LinkedHashSet<String> conflicts) {
        var values = new LinkedHashSet<Integer>();
        if (WEEK.matcher(text).find()) values.add(7);
        var match = NIGHTS.matcher(text);
        while (match.find()) values.add(number(match.group(1)));
        if (values.size() > 1 || values.contains(0)) {
            conflicts.add("durationNights");
            return null;
        }
        return values.isEmpty() ? null : values.getFirst();
    }

    private static int number(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "один", "одна" -> 1;
            case "двое", "два", "две" -> 2;
            case "трое", "три" -> 3;
            case "четверо", "четыре" -> 4;
            case "пятеро", "пять" -> 5;
            case "шесть" -> 6;
            case "семь" -> 7;
            case "восемь" -> 8;
            case "девять" -> 9;
            case "десять" -> 10;
            default -> {
                try { yield Integer.parseInt(raw); }
                catch (NumberFormatException invalid) { yield 0; }
            }
        };
    }

    private static CriteriaPatch.Money money(String text, LinkedHashSet<String> conflicts) {
        var match = PRICE.matcher(text);
        CriteriaPatch.Money result = null;
        while (match.find()) {
            try {
                var amount = new BigDecimal(match.group(1).replace(" ", "").replace(',', '.')).stripTrailingZeros();
                String currencyName = match.group(2).toLowerCase(Locale.ROOT);
                String currency = currencyName.equals("$") || currencyName.startsWith("доллар") ? "USD"
                        : currencyName.equals("€") || currencyName.equals("евро") ? "EUR"
                        : currencyName.equals("₽") || currencyName.startsWith("руб") ? "RUB"
                        : currencyName.equals("₺") || currencyName.startsWith("лир") ? "TRY"
                        : currencyName.toUpperCase(Locale.ROOT);
                if (!validBudget(amount, currency)) throw new IllegalArgumentException();
                var price = new CriteriaPatch.Money(amount, currency);
                if (result != null && !(result.currency().equals(currency) && result.amount().compareTo(amount) == 0)) {
                    throw new IllegalArgumentException();
                }
                result = price;
            } catch (IllegalArgumentException invalid) {
                conflicts.add("budget");
                return null;
            }
        }
        if (result == null && BUDGET_WITHOUT_CURRENCY.matcher(text).find()) conflicts.add("budget");
        return result;
    }

    public static boolean validBudget(BigDecimal original, String currency) {
        if (original == null || currency == null || !currency.matches("[A-Z]{3}")
                || currency.equals("XTS") || currency.equals("XXX")) return false;
        try { Currency.getInstance(currency); }
        catch (IllegalArgumentException invalid) { return false; }
        var amount = original.stripTrailingZeros();
        return amount.signum() > 0 && amount.scale() <= 2 && (long) amount.precision() - amount.scale() <= 17;
    }

    private static List<CriteriaPatch.StayType> stays(String text, LinkedHashSet<String> conflicts) {
        boolean noHotel = NO_HOTEL.matcher(text).find(), noApartment = NO_APARTMENT.matcher(text).find();
        if (noHotel && noApartment) {
            conflicts.add("stayTypes");
            return null;
        }
        if (!noHotel && !noApartment && pattern("\\b(?:любое\\s+жиль[её]|оба\\s+варианта\\s+жиль[яё])\\b").matcher(text).find())
            return List.of(CriteriaPatch.StayType.HOTEL, CriteriaPatch.StayType.APARTMENT);
        boolean hotel = !noHotel && (HOTEL.matcher(text).find() || noApartment);
        boolean apartment = !noApartment && (APARTMENT.matcher(text).find() || noHotel);
        if (hotel && apartment) return List.of(CriteriaPatch.StayType.HOTEL, CriteriaPatch.StayType.APARTMENT);
        if (hotel) return List.of(CriteriaPatch.StayType.HOTEL);
        if (apartment) return List.of(CriteriaPatch.StayType.APARTMENT);
        return null;
    }

    private static List<String> interests(String text) {
        var result = new ArrayList<String>();
        if (pattern("\\bистори\\p{L}*\\b").matcher(text).find()) result.add("история");
        if (pattern("\\bмузе\\p{L}*\\b").matcher(text).find()) result.add("музеи");
        if (pattern("\\b(?:прогул\\p{L}*|погуля\\p{L}*)\\b").matcher(text).find()) result.add("прогулки");
        if (pattern("\\bгастроном\\p{L}*\\b").matcher(text).find()) result.add("гастрономия");
        if (pattern("\\bархитектур\\p{L}*\\b").matcher(text).find()) result.add("архитектура");
        if (pattern("\\b(?:пляж\\p{L}*|мор[ея]|побережь\\p{L}*)\\b").matcher(text).find()) result.add("пляж");
        if (pattern("\\b(?:чил+\\p{L}*|расслаби\\p{L}*|спокойн\\p{L}*|неспешн\\p{L}*)\\b").matcher(text).find()) result.add("спокойный темп");
        return result.isEmpty() ? null : List.copyOf(result);
    }

    private static Pattern pattern(String regex) { return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS); }
    private record FoundDate(int position, LocalDate date) {}
    private record Dates(LocalDate outbound, LocalDate inbound) {}
}
