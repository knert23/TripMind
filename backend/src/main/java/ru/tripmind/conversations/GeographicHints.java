package ru.tripmind.conversations;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import ru.tripmind.agent.CriteriaPatch;
import ru.tripmind.integration.location.DynamicLocationResolver;
import tools.jackson.databind.JsonNode;

/** Only bounded named geographic fragments from this turn; never pass the full utterance to a geo provider. */
final class GeographicHints {
    private static final Pattern NAME = Pattern.compile("(?U)[\\p{L}][\\p{L} -]{0,59}");
    // Dots are punctuation except in a verified country abbreviation. Only exact provider/ISO
    // aliases may survive this normalization; unknown dotted text remains untouched.
    private static final Pattern DOTTED = Pattern.compile("(?U)(?<!\\p{L})(?:\\p{L}\\.\\s*){1,3}\\p{L}\\.?(?!\\p{L})");
    private static final Pattern STOP = Pattern.compile("(?iuU)\\s+(?:на\\s|с\\s|до\\s|после\\s|обратно\\b|один\\b|одна\\b|сам\\b|сама\\b|бюджет\\b|лечу\\b|еду\\b|хочу\\b|и\\s|вылет\\b|из\\s|в\\s|во\\s|from\\s|to\\s)");
    private static final Pattern NON_PLACE = Pattern.compile("(?iuU)\\b(?:отпуск\\p{L}*|поездк\\p{L}*|путешеств\\p{L}*|отды\\p{L}*|одиноч\\p{L}*|самол[её]т\\p{L}*|недел\\p{L}*|месяц\\p{L}*|январ\\p{L}*|феврал\\p{L}*|март\\p{L}*|апрел\\p{L}*|ма[йея]|июн\\p{L}*|июл\\p{L}*|август\\p{L}*|сентябр\\p{L}*|октябр\\p{L}*|ноябр\\p{L}*|декабр\\p{L}*|город|страна|куда|дата|время|день|летом|зимой|осенью|весной|один|одна|двое|двух|трое|два|три|да|нет|не|знаю|любой|любое|оба|вариант\\p{L}*|без|разницы|отел\\p{L}*|гостиниц\\p{L}*|апартамент\\p{L}*|квартир\\p{L}*|жиль\\p{L}*|музе\\p{L}*|пляж\\p{L}*|мор[ея]|бюджет|доллар\\p{L}*|руб\\p{L}*|евро|тысяч\\p{L}*|дом\\p{L}*|улиц\\p{L}*|адрес\\p{L}*|имя|зовут|парол\\p{L}*|токен\\p{L}*|паспорт\\p{L}*|телефон\\p{L}*|почт\\p{L}*|просто|пожалуйста|хорошо|спасибо|повтори\\p{L}*|провер\\p{L}*|попробу\\p{L}*|подтвержд\\p{L}*|снова|ещ[её]|раз|люблю|предпочита\\p{L}*|интерес\\p{L}*|хочу|лечу|еду)\\b");
    private static final Pattern FROM = Pattern.compile("(?iuU)(?:^|\\s)(?:из|from)\\s+([^,;.!?\\n]+)");
    private static final Pattern TO = Pattern.compile("(?iuU)(?:^|\\s)(?:в|во|to)\\s+([^,;.!?\\n]+)");
    private static final Pattern TRIP_INTENT = Pattern.compile("(?iuU)\\b(?:хочу|лечу|еду|лететь|полет\\p{L}*|улет\\p{L}*|поед\\p{L}*|вылет\\p{L}*|путешеств\\p{L}*|поездк\\p{L}*)\\b");
    private GeographicHints() {}

    static Map<String, String> from(MessageInput input, JsonNode previous, CriteriaPatch model, TravelScopeIntent intent) {
        var result = new LinkedHashMap<String, String>();
        String text = normalizeAbbreviations(input.text());
        if (input.form() != null) {
            for (String role : new String[]{"origin", "destination"}) {
                if (!input.form().has(role + "CityId")) add(result, role, input.form().path(role + "Text").asString(""));
            }
            return result;
        }
        if (intent == TravelScopeIntent.BLOCKED) return result;
        if (model != null) return fromModel(input.text(), model);
        var from = FROM.matcher(text);
        if (from.find()) add(result, "origin", fragment(from.group(1)));
        // A preposition alone in an arbitrary sentence is not evidence of a requested destination.
        if (TRIP_INTENT.matcher(text).find() || !previous.isEmpty()
                && text.matches("(?iuU)^\\s*(?:лучше|теперь|вместо|передумал[а]?)\\b.*")
                || from.reset().find() || text.matches("(?isu)^\\s*(?:в|во|to)\\s+.*")) {
            var to = TO.matcher(text);
            if (to.find()) add(result, "destination", fragment(to.group(1)));
        }
        if (result.isEmpty()) {
            // A reply with just a place name after the draft asked for a city.
            if (previous.has("destinationText") && !previous.has("destinationCityId")) add(result, "destination", text);
            else if (previous.has("destinationCityId") && !previous.has("originCityId")) add(result, "origin", text);
            else if (previous.has("originCityId") && !previous.has("destinationCityId")) add(result, "destination", text);
        }
        return result;
    }

    enum TravelScopeIntent { ALLOWED, BLOCKED }
    private static String fragment(String raw) {
        var boundary = STOP.matcher(raw);
        return (boundary.find() ? raw.substring(0, boundary.start()) : raw).strip();
    }
    private static void add(Map<String, String> result, String role, String value) {
        String hint = value == null ? "" : normalizeAbbreviations(value).strip().replaceAll("(?U)\\p{Zs}+", " ");
        if (!NAME.matcher(hint).matches() || hint.codePoints().filter(Character::isLetter).count() < 2 || hint.split(" ").length > 4 || NON_PLACE.matcher(hint).find()) return;
        result.putIfAbsent(role, hint);
    }
    static Map<String,String> fromModel(String utterance, CriteriaPatch model) {
        var result = new LinkedHashMap<String,String>();
        String text = normalizeAbbreviations(utterance);
        addModel(result, "origin", model.originText(), text);
        addModel(result, "destination", model.destinationText(), text);
        return result;
    }

    private static void addModel(Map<String,String> result, String role, String hint, String current) {
        if (hint == null) return;
        var safe = new LinkedHashMap<String,String>();
        add(safe, role, hint);
        if (!safe.containsKey(role)) return;
        String canonical = safe.get(role);
        // Validate geographic mention, not a role inferred by another language parser.
        var words = Pattern.compile("(?U)[\\p{L}]+(?:-[\\p{L}]+)*").matcher(current);
        var tokens = new ArrayList<String>();
        while (words.find()) tokens.add(words.group());
        var iso = DynamicLocationResolver.countryCodeForHint(canonical);
        for (int i=0;i<tokens.size();i++) {
            for (int j=i+1;j<=Math.min(i+4,tokens.size());j++) {
                String literal = String.join(" ",tokens.subList(i,j));
                if (equivalentDeclension(literal,canonical)
                        || iso.filter(code -> DynamicLocationResolver.countryCodeForHint(literal).filter(code::equals).isPresent()).isPresent()) {
                    result.put(role, DynamicLocationResolver.canonicalCountry(canonical).orElse(canonical));
                    return;
                }
            }
        }
    }

    static String normalizeAbbreviations(String text) {
        if (text == null) return "";
        return DOTTED.matcher(text).replaceAll(match -> {
            String compact = match.group().replaceAll("(?U)[.\\s]", "");
            return java.util.regex.Matcher.quoteReplacement(
                    DynamicLocationResolver.canonicalCountry(compact).orElse(match.group()));
        });
    }

    static boolean equivalentDeclension(String literal, String canonical) {
        var a = normalize(literal).split(" ");
        var b = normalize(canonical).split(" ");
        if (a.length != b.length) return false;
        for (int i=0; i<a.length; i++) {
            String from = a[i], to = b[i];
            if (from.equals(to)) continue;
            if (!from.matches("[а-я-]+") || !to.matches("[а-я-]+")) return false;
            // Productive Russian nominal declensions only. Require an identical full stem and a
            // recognized ending (no edit-distance guessing, substrings, or unrelated names).
            var forms = new ArrayList<String>();
            if (to.endsWith("ия")) {
                String stem = to.substring(0, to.length()-2);
                if (stem.length()<3) return false;
                for (String end : ListOf.IA) forms.add(stem+end);
            } else if (to.endsWith("а") || to.endsWith("я") || to.endsWith("ь")) {
                String stem = to.substring(0, to.length()-1);
                if (stem.length()<3) return false;
                for (String end : to.endsWith("а") ? ListOf.A : to.endsWith("я") ? ListOf.YA : ListOf.SOFT) forms.add(stem+end);
            } else if (to.length()>=4 && to.matches(".*[бвгджзклмнпрстфхцчшщ]$")) {
                for (String end : ListOf.MASC) forms.add(to+end);
            }
            if (!forms.contains(from)) return false;
        }
        return true;
    }
    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT).replace('ё','е').replaceAll("(?U)\\p{Zs}+", " ");
    }
    private static final class ListOf {
        static final Set<String> IA = Set.of("ию", "ии", "ией", "иею");
        static final Set<String> A = Set.of("у", "ы", "е", "ой", "ою", "и");
        static final Set<String> YA = Set.of("ю", "и", "е", "ей", "ею");
        static final Set<String> SOFT = Set.of("и", "ью", "я", "ю", "е", "ем");
        static final Set<String> MASC = Set.of("а", "у", "е", "ом", "ы", "и");
    }
}
