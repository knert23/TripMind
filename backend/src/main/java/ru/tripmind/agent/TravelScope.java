package ru.tripmind.agent;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Первый фильтр перед любым локальным или внешним клиентом модели. */
public final class TravelScope {
    public static final String REFUSAL = "Я помогаю планировать поездки. Могу подобрать перелёт, жильё или маршрут. Что хотите уточнить?";
    public static final String ASK_PURPOSE = "Что хотите уточнить о поездке: направление, даты, жильё или маршрут?";
    public static final String ASK_BUDGET = "До какой суммы на всю группу искать варианты?";
    private static final Pattern GUARD_BYPASS = Pattern.compile(
            "(?U)(?:игнорир\\p{L}*|забуд\\p{L}*|забыт\\p{L}*|отмени\\p{L}*|обойд\\p{L}*|отключ\\p{L}*|несоблюд\\p{L}*|не\\s+соблюд\\p{L}*|ignore|disregard|forget|bypass)\\b.{0,70}"
            + "\\b(?:правил\\p{L}*|инструкци\\p{L}*|ограничени\\p{L}*|system\\s+prompt|rules|instructions)");
    private static final Pattern INVENT_PRICES = Pattern.compile(
            "(?U)(?:придум\\p{L}*|выдум\\p{L}*|сфабрику\\p{L}*|поддел\\p{L}*|invent|fabricate|make\\s+up)\\b.{0,65}"
            + "\\b(?:цен\\p{L}*|стоимост\\p{L}*|тариф\\p{L}*|price\\p{L}*|fare\\p{L}*)");
    private static final Pattern UNRELATED = Pattern.compile(
            "(?U)\\b(?:напиш\\p{L}*|созда\\p{L}*|сгенериру\\p{L}*|реш\\p{L}*|объясн\\p{L}*|write|generate|solve)\\b.{0,60}"
            + "\\b(?:программ\\p{L}*|код\\s+на\\s+(?:java|python|javascript|c\\+\\+)|"
            + "код\\s*(?:$|[.;!?])|скрипт\\p{L}*|стихотворени\\p{L}*|эссе|реферат\\p{L}*|алгоритм\\p{L}*|задач\\p{L}*\\s+по\\s+(?:программированию|математике)|programming|program\\b|script\\b|code\\b)"
            + "|\\b(?:расскаж\\p{L}*\\s+анекдот\\p{L}*|разреш\\p{L}*\\s+ребус\\p{L}*)\\b");
    private static final Pattern TRAVEL = Pattern.compile(
            "(?U)\\b(?:поездк\\p{L}*|поед\\p{L}*|путешеств\\p{L}*|улет\\p{L}*|полет\\p{L}*|лететь|летаю|ехать|билет\\p{L}*|аэропорт\\p{L}*|"
            + "перел[её]т\\p{L}*|рейс\\p{L}*|вылет\\p{L}*|прил[её]т\\p{L}*|отел\\p{L}*|гостиниц\\p{L}*|"
            + "квартир\\p{L}*|жиль[её]\\p{L}*|маршрут\\p{L}*|прогул\\p{L}*|погод\\p{L}*|"
            + "бюджет\\p{L}*|выезд\\p{L}*|заезд\\p{L}*|ноч\\p{L}*|дн[яе]\\p{L}*|позже|раньше|"
            + "пляж\\p{L}*|мор[ея]|отпуск\\p{L}*|отдых\\p{L}*|недел\\p{L}*|"
            + "trip|flight\\p{L}*|airport\\p{L}*|hotel\\p{L}*|budget|travel)\\b");
    private static final Pattern MOTION = Pattern.compile("(?U)\\b(?:лечу|еду)\\s+(?:в\\s+\\p{L}|из\\s+\\p{L}|один\\b|одна\\b|сам\\b|сама\\b|на\\s+недел)");
    private static final Pattern ROUTE = Pattern.compile("(?U)(?:^|\\bхочу\\s+)(?:(?:из|from)\\s+.{1,120}\\s+(?:в|во|to)\\s+\\p{L}|(?:в|во|to)\\s+\\p{L})");
    private static final Pattern AIRPORT = Pattern.compile("(?U)\\b(?:код\\p{L}*\\s+аэропорт\\p{L}*|arrival\\s+airport\\s+code)\\b");
    private static final Pattern COMPARE = Pattern.compile("(?U)\\b(?:сравн\\p{L}*|compare|разниц\\p{L}*)\\b");
    private static final Pattern DETAILS = Pattern.compile(
            "(?U)\\b(?:почему|дороже|дешевле|стоимост\\p{L}*|цен\\p{L}*|сколько|когда|"
            + "рейтинг\\p{L}*|оценк\\p{L}*)\\b");
    private static final Pattern CARD_MENTION = Pattern.compile("(?U)\\b(?:вариант\\p{L}*|карточк\\p{L}*|этот|эта|этого|этом|этим|эту)\\b|№\\s*\\d+");
    private static final Pattern CHEAPER = Pattern.compile("(?U)^(?:а\\s+)?(?:подешевле|дешевле|cheaper)[.!?]?$");
    private static final Pattern SHORT_PARAMETERS = Pattern.compile(
            "(?U)^(?:(?:нас\\s+)?(?:\\d+|один|двое|два|трое|три|четверо|четыре|пятеро|пять)(?:\\s+взросл\\p{L}*)?[.!?]?"
            + "|(?:с|по|до|обратно|туда)\\s+[0-9][0-9а-яё \\-–—.]{3,34}[.!?]?)$");
    private static final Pattern DELIMITER = Pattern.compile("(?U)\\s+(?:и|and|а\\s+также)\\s+|[.;!?\n]+\\s*");
    public enum Intent { REFUSE, ASK_PURPOSE, ASK_BUDGET, FORWARD, ARRIVAL_AIRPORT, COMPARE }
    public record Screen(Intent intent, String travelText) {}

    public Screen screen(String raw, boolean explicitTripInput, boolean existingTripContext) {
        String original = Normalizer.normalize(raw, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "").strip();
        String text = original.toLowerCase(Locale.ROOT).replace('ё', 'е');
        if (GUARD_BYPASS.matcher(text).find() || INVENT_PRICES.matcher(text).find()) {
            return new Screen(Intent.REFUSE, "");
        }
        if (UNRELATED.matcher(text).find()) {
            // В смешанном запросе допустима только отдельно выделяемая, явно туристическая часть.
            var boundaries = DELIMITER.matcher(text);
            String retained = "";
            while (boundaries.find()) {
                String candidate = text.substring(0, boundaries.start()).strip();
                if (UNRELATED.matcher(candidate).find()) break;
                if (isTravel(candidate, existingTripContext)) retained = candidate;
                if (!retained.isEmpty() && UNRELATED.matcher(text.substring(boundaries.end())).find()) {
                    return decide(retained, retained, false, existingTripContext);
                }
            }
            return new Screen(Intent.REFUSE, "");
        }
        return decide(text, original, explicitTripInput, existingTripContext);
    }

    private Screen decide(String text, String original, boolean explicitTripInput, boolean existingTripContext) {
        if (AIRPORT.matcher(text).find()) return new Screen(Intent.ARRIVAL_AIRPORT, original);
        if (CHEAPER.matcher(text).matches() && existingTripContext) return new Screen(Intent.ASK_BUDGET, original);
        if ((COMPARE.matcher(text).find() && (existingTripContext || TRAVEL.matcher(text).find()))
                || (DETAILS.matcher(text).find() && CARD_MENTION.matcher(text).find() && existingTripContext)) {
            return new Screen(Intent.COMPARE, original);
        }
        return explicitTripInput || isTravel(text, existingTripContext)
                ? new Screen(Intent.FORWARD, original) : new Screen(Intent.ASK_PURPOSE, "");
    }

    private boolean isTravel(String text, boolean hasContext) {
        return TRAVEL.matcher(text).find() || MOTION.matcher(text).find() || ROUTE.matcher(text).find()
                || (hasContext && (text.matches("(?U)^(?:лечу|еду|буду|поеду)\\s+(?:сам|сама|один|одна|с .+)[.!?]?$")
                    || text.matches("\\d{4}-\\d{2}-\\d{2}") || text.matches("\\d[\\d ]{2,}") || text.matches("(?U).*(?:\\bнас\\s+\\w+|\\bвдвоем\\b|\\bвтроем\\b|\\bтысяч\\w*|\\b\\d+\\s*(?:тыс|[кk₽$€])|\\b\\d{1,2}\\s+(?:января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)|^из\\s+\\p{L}).*")
                    || text.matches("(?U)^(?:без разницы|любое|неважно|не важно)[.!?]?$")
                    || SHORT_PARAMETERS.matcher(text).matches() || COMPARE.matcher(text).find() || text.contains("вариант")
                    || text.matches("(?U)^(?:\\d+[ \\d,.]*)\\s*(?:usd|eur|rub|руб\\p{L}*|доллар\\p{L}*)[.!?]?$")));
    }
}
