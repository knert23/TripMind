package ru.tripmind.agent.tools;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** Модель выбирает операцию. Идентификаторы, цены и параметры поездки берёт только сервер. */
public final class ToolRegistry {
    public static final List<String> PRICES=List.of("search_flights","search_hotels","search_apartments");
    static final Map<String,String> TOOLS=Map.ofEntries(
        Map.entry("search_flights","Найти только авиабилеты туда и обратно"),
        Map.entry("search_hotels","Найти только отели"),
        Map.entry("search_apartments","Найти только квартиры Airbnb"),
        Map.entry("search_trip","Подобрать поездку целиком: билеты и все разрешённые типы жилья параллельно, посчитать стоимость"),
        Map.entry("search_places","Найти интересные места в городе назначения"),
        Map.entry("build_route","Построить пешеходный маршрут через интересные места в городе назначения"),
        Map.entry("get_weather","Проверить прогноз на даты поездки"),
        Map.entry("get_trip_options","Показать сохранённые результаты предыдущих запросов в этом чате"),
        Map.entry("calculate_budget","Посчитать полную стоимость найденных сочетаний"),
        Map.entry("compare_options","Сравнить найденные варианты по стоимости и бюджету"));

    public static List<String> prices(JsonNode draft) {
        var keys=new ArrayList<String>();
        if (draft.has("originCityId")) keys.add("search_flights");
        var stays=draft.path("stayTypes");
        if (stays.isEmpty() || stays.values().stream().anyMatch(v->v.asString().equals("HOTEL"))) keys.add("search_hotels");
        if (stays.isEmpty() || stays.values().stream().anyMatch(v->v.asString().equals("APARTMENT"))) keys.add("search_apartments");
        return keys;
    }

    public static Set<String> available(JsonNode draft,boolean history) {
        var allowed=new LinkedHashSet<String>();
        if(history) allowed.add("get_trip_options");
        if (!draft.has("destinationCityId") || draft.has("pendingRecommendation") || draft.has("unresolvedFields")) return allowed;
        allowed.add("search_places");
        allowed.add("build_route");
        if (draft.has("outboundDate") && draft.has("returnDate")) {
            allowed.add("get_weather");
            if (draft.has("adults")) {
                allowed.addAll(prices(draft));
                if (draft.has("originCityId")) {
                    allowed.add("search_trip");
                    allowed.add("compare_options");
                    allowed.add("calculate_budget");
                }
            }
        }
        return allowed;
    }

    // Отдельные просьбы о прогулке и погоде не требуют ни билетов, ни бюджета.
    public static boolean excursion(String text) {
        return text.toLowerCase(Locale.ROOT).matches("(?s).*(?:маршрут|прогулк|пешком|пешеход|достопримеч|что посмотреть|погод|прогноз).*");
    }

    static void restrict(Set<String> allowed,String text,JsonNode draft) {
        String t=text.toLowerCase(Locale.ROOT).replace('ё','е');
        boolean flight=t.matches("(?s).*(?:билет|перелет|рейс).*");
        boolean hotel=t.matches("(?s).*(?:отел|гостиниц).*");
        boolean apt=t.matches("(?s).*(?:квартир|апартамент|airbnb).*");
        boolean stay=hotel || apt || t.contains("жиль");
        boolean route=t.matches("(?s).*(?:маршрут|прогулк|пешком|пешеход).*");
        boolean places=t.matches("(?s).*(?:достопримеч|что посмотреть|интересн.{0,5} мест|найди пляж|куда сходить|что посетить).*");
        boolean weather=t.matches("(?s).*(?:погод|прогноз).*");
        if (!route) allowed.remove("build_route");
        if (!places || route) allowed.remove("search_places");
        if (!weather) allowed.remove("get_weather");
        if (!t.matches("(?s).*(?:прошл|старые|обратно|раньше|предыдущ|сравни|верни|первый|второй|третий|вариант).*"))
            allowed.remove("get_trip_options");
        if (hotel && !apt) allowed.remove("search_apartments");
        if (apt && !hotel) allowed.remove("search_hotels");
        if (t.matches("(?s).*(?:билеты уже|без перелета|только жиль|только размещен).*"))
            allowed.remove("search_flights");
        if (flight && !stay && !t.contains("поездк")) {
            allowed.remove("search_hotels");
            allowed.remove("search_apartments");
        }
        if (stay && !flight && (!draft.has("budget") || t.matches("(?s).*(?:найди|подбери|покажи|ищи|поищи|нужны|нужно|ищу).*"))
                && !t.contains("поездк")) allowed.remove("search_flights");
        if (!allowed.contains("search_flights") || !allowed.contains("search_hotels") && !allowed.contains("search_apartments"))
            allowed.removeAll(List.of("search_trip","calculate_budget","compare_options"));
        if ((route || places || weather) && !flight && !stay) {
            allowed.removeAll(PRICES);
            allowed.removeAll(List.of("search_trip","calculate_budget","compare_options"));
        }
    }

    public static ArrayNode schema(JsonMapper mapper, Set<String> allowed) {
        var definitions=mapper.createArrayNode();
        for (var name:allowed) {
            var props=definitions.addObject().put("name",name).put("description",TOOLS.get(name))
                    .putObject("parameters").put("type","object").put("additionalProperties",false).putObject("properties");
            if (name.equals("build_route") || name.equals("search_places"))
                props.putObject("count").put("type","integer").put("description","Число мест от 2 до 5");
        }
        return definitions;
    }

    public static int validate(String name,JsonNode args,Set<String> allowed) {
        if(!allowed.contains(name) || !args.isObject()) throw new IllegalArgumentException();
        if(args.isEmpty()) return 3;
        var count=args.path("count");
        if (!(name.equals("build_route") || name.equals("search_places")) || args.size()!=1
                || !count.isIntegralNumber() || !count.canConvertToInt() || count.asInt()<2 || count.asInt()>5)
            throw new IllegalArgumentException();
        return count.asInt();
    }
}
