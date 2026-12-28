package ru.tripmind.agent.tools;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import ru.tripmind.demo.DemoCatalog;
import ru.tripmind.planning.live.LivePlanningService;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

@Service
@Profile({"dev","test"})
public class TravelInventory {
    private final ObjectProvider<LivePlanningService> live;
    private final DemoCatalog catalog;
    private final PlaceDirectory places;
    private final JsonMapper mapper;
    private final boolean demo;

    TravelInventory(ObjectProvider<LivePlanningService> live, DemoCatalog catalog, PlaceDirectory places,
                    JsonMapper mapper, @Value("${tripmind.providers.mode:fixture}") String mode) {
        this.live=live;
        this.catalog=catalog;
        this.places=places;
        this.mapper=mapper;
        demo=!"live".equalsIgnoreCase(mode);
    }

    public JsonNode find(String tool, JsonNode draft) {
        boolean flight=tool.equals("search_flights");
        var type=tool.equals("search_hotels") ? StayPort.Type.HOTEL : StayPort.Type.APARTMENT;
        var from=draft.path("originCityId").asString("");
        var city=places.find(draft.path("destinationCityId").asString()).orElseThrow();
        var start=LocalDate.parse(draft.path("outboundDate").asString());
        var end=LocalDate.parse(draft.path("returnDate").asString());
        int adults=draft.path("adults").asInt();
        var currency=Currency.getInstance(draft.path("budget").path("currency").asString("RUB"));
        if (adults<1 || adults>9 || !end.isAfter(start) || start.isBefore(LocalDate.now()))
            throw new IllegalArgumentException();
        var result=mapper.createObjectNode().put("demo",demo).put("from",start.toString())
                .put("to",end.toString()).put("adults",adults).put("city",city.name());
        var rows=result.putArray("rows");
        if (demo) {
            var example=catalog.options();
            if (!city.id().equals("TR:IST") || flight && !from.equals("RU:MOW") || !start.equals(example.checkIn())
                    || !end.equals(example.checkOut()) || adults!=example.adults())
                return result.put("warning","Пример доступен для Москвы и Стамбула, 10–17 июня 2027, двое взрослых.");
            for (var o:example.options()) {
                if (!flight && !type.name().equalsIgnoreCase(o.stay().type())) continue;
                String name=flight ? o.outbound().number()+" / "+o.inbound().number() : o.stay().name();
                var price=flight ? o.price().roundTrip() : o.price().stay();
                // Для демонстрации в рублях используем фиксированный учебный курс.
                boolean rub=currency.getCurrencyCode().equals("RUB");
                add(rows,name,flight ? o.outbound().departure()+" / "+o.inbound().departure() : o.stay().source(),
                        new ProviderPrice(rub ? price.multiply(BigDecimal.valueOf(90)) : price,
                                Currency.getInstance(rub ? "RUB" : "USD")),true);
            }
        } else if (flight) {
            var request=new LivePlanningService.Request(from,city.id(),start,end,adults,
                    new ProviderPrice(draft.path("budget").path("amount").isNumber()
                            ? draft.path("budget").path("amount").decimalValue():BigDecimal.ONE,currency),Set.of(type));
            for (var f:live.getObject().agentFlights(request)) {
                var a=f.outbound().getFirst();
                var b=f.inbound().getFirst();
                add(rows,a.number()+" / "+b.number(),a.departureLocal()+" / "+b.departureLocal(),f.groupTotal(),
                        f.outbound().getLast().arrivalLocal().toLocalDate().equals(start)
                                && b.departureLocal().toLocalDate().equals(end));
            }
        } else {
            var query=new StayPort.Query(city.id(),city.name(),start,end,adults,type,currency);
            for (var s:live.getObject().agentStays(query))
                add(rows,s.name(),s.source(),s.stayTotal(),true);
        }
        if (rows.isEmpty()) result.put("warning","Подтверждённых цен нет.");
        return result;
    }

    private void add(ArrayNode rows,String name,String detail,ProviderPrice price,boolean compatible) {
        if (price==null || price.amount().signum()<=0 || rows.size()>=6
                || rows.values().stream().anyMatch(r->name.equals(r.path("name").asString())
                && detail.equals(r.path("detail").asString()))) return;
        rows.addObject().put("name",name).put("detail",detail).put("amount",price.amount())
                .put("currency",price.currency().getCurrencyCode()).put("compatible",compatible);
    }

    public JsonNode compare(JsonNode results,JsonNode draft) {
        var output=mapper.createObjectNode();
        var rows=output.putArray("rows");
        var budget=draft.path("budget");
        for (var flight:results.path("search_flights").path("rows")) {
            if (!flight.path("compatible").asBoolean(false)) continue;
            for (String key:List.of("search_hotels","search_apartments")) {
                for (var stay:results.path(key).path("rows")) {
                    var currency=flight.path("currency");
                    if (!currency.equals(stay.path("currency"))) continue;
                    var sum=flight.path("amount").decimalValue().add(stay.path("amount").decimalValue());
                    var item=rows.addObject().put("name",stay.path("name").asString())
                            .put("detail",flight.path("name").asString()).put("amount",sum)
                            .put("currency",currency.asString());
                    if (currency.equals(budget.path("currency")))
                        item.put("balance",budget.path("amount").decimalValue().subtract(sum));
                }
            }
        }
        if (rows.isEmpty()) return output.put("warning","Нет совместимых рейсов и жилья в одной валюте.");
        var sorted=rows.values().stream().sorted(Comparator.comparing(r->r.path("amount").decimalValue())).limit(5).toList();
        output.put("demo",results.path("search_flights").path("demo").asBoolean(false));
        return output.set("rows",mapper.valueToTree(sorted));
    }
}
