package ru.tripmind.itinerary;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.identity.OwnedResources;
import ru.tripmind.identity.TripActor;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.Walk;
import ru.tripmind.persistence.WalkRepository;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@Profile({"dev", "test"})
class WalkStore {
    private final OwnedResources access;
    private final WalkRepository walks;
    private final JsonMapper mapper;

    WalkStore(OwnedResources access, WalkRepository walks, JsonMapper mapper) {
        this.access = access;
        this.walks = walks;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public Ready read(TripActor actor, UUID search, UUID option) {
        SearchOption owned = access.requireOption(actor, search, option);
        return walks.findByOption_Id(option)
                .map(walk -> new Ready(view(walk), null))
                .orElseGet(() -> new Ready(null, input(owned)));
    }

    @Transactional
    public Saved persist(TripActor actor, UUID search, UUID option, WalkPlanner.Plan plan) {
        var owned = access.requireOption(actor, search, option);
        access.lockConversation(actor, owned.getSearch().getConversation().getId());
        var locked = walks.lockOption(option).orElseThrow(ApiProblemException::notFound);
        var existing = walks.findByOption_Id(option);
        if (existing.isPresent()) {
            return new Saved(view(existing.get()), false);
        }
        var route = plan.route();
        Walk saved = walks.saveAndFlush(new Walk(locked, mapper.writeValueAsString(plan.stops()),
                route == null ? null : route.distanceMeters(), route == null ? null : route.walkingSeconds(),
                route == null ? null : mapper.writeValueAsString(route.geometry()),
                mapper.writeValueAsString(plan.weather()), mapper.writeValueAsString(plan.warnings()),
                mapper.writeValueAsString(route == null ? List.of() : route.legs())));
        return new Saved(view(saved), true);
    }

    private WalkPlanner.Input input(SearchOption option) {
        var job = option.getSearch();
        var criteria = mapper.readTree(job.getCriteria());
        var interests = new ArrayList<String>();
        criteria.path("interests").forEach(value -> {
            if (value.isString()) {
                interests.add(value.stringValue());
            }
        });
        var stay = option.getStay() == null ? null : mapper.readTree(option.getStay());
        LocalDate from = stay == null ? null : localDate(stay.path("checkIn"));
        LocalDate through = stay == null ? null : localDate(stay.path("checkOut"));
        if (from == null) {
            from = airportDate(option.getOutboundSegments(), "arrival", true);
        }
        if (through == null) {
            through = airportDate(option.getInboundSegments(), "departure", false);
        }
        return new WalkPlanner.Input(job.getDestinationCityId(), from == null ? job.getOutboundDate() : from,
                through == null ? job.getReturnDate() : through, List.copyOf(interests));
    }

    private LocalDate airportDate(String stored, String field, boolean last) {
        if (stored == null) {
            return null;
        }
        var legs = mapper.readTree(stored);
        if (!legs.isArray() || legs.isEmpty()) {
            return null;
        }
        String value = legs.path(last ? legs.size() - 1 : 0).path(field).asString("");
        try {
            return LocalDateTime.parse(value).toLocalDate();
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private static LocalDate localDate(JsonNode value) {
        try {
            return value.isString() ? LocalDate.parse(value.stringValue()) : null;
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    private ObjectNode view(Walk walk) {
        ObjectNode node = mapper.createObjectNode().put("id", walk.getId().toString())
                .put("optionId", walk.getOption().getId().toString());
        node.set("stops", mapper.readTree(walk.getStops()));
        node.set("weather", mapper.readTree(walk.getWeather()));
        node.set("warnings", mapper.readTree(walk.getWarnings()));
        if (walk.getDistanceMeters() != null) {
            node.put("distanceMeters", walk.getDistanceMeters());
        }
        if (walk.getWalkingSeconds() != null) {
            node.put("walkingSeconds", walk.getWalkingSeconds());
        }
        if (walk.getGeometry() != null) {
            node.set("geometry", mapper.readTree(walk.getGeometry()));
        }
        return node;
    }

    record Ready(ObjectNode cached, WalkPlanner.Input input) {
    }

    record Saved(ObjectNode view, boolean created) {
    }
}
