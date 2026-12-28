package ru.tripmind.trips;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.persistence.SavedTrip;
import ru.tripmind.persistence.Walk;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;

@Component
@Profile({"dev", "test"})
class TripProjection {
    private final JsonMapper mapper;

    TripProjection(JsonMapper mapper) {
        this.mapper = mapper;
    }

    View view(SavedTrip trip) {
        UUID conversation = trip.getConversation().getId();
        return new View(trip.getId(), conversation, trip.getSourceSearchId(), trip.getSourceOptionId(),
                "/api/v1/conversations/" + conversation, mapper.readTree(trip.getCriteriaSnapshot()),
                mapper.readTree(trip.getOptionSnapshot()), trip.getWalkSnapshot() == null
                    ? null : mapper.readTree(trip.getWalkSnapshot()), trip.getSavedAt());
    }

    ObjectNode walk(Walk walk) {
        ObjectNode snapshot = mapper.createObjectNode().put("id", walk.getId().toString())
                .put("optionId", walk.getOption().getId().toString());
        snapshot.set("stops", mapper.readTree(walk.getStops()));
        snapshot.set("weather", mapper.readTree(walk.getWeather()));
        snapshot.set("warnings", mapper.readTree(walk.getWarnings()));
        if (walk.getDistanceMeters() != null) {
            snapshot.put("distanceMeters", walk.getDistanceMeters());
        }
        if (walk.getWalkingSeconds() != null) {
            snapshot.put("walkingSeconds", walk.getWalkingSeconds());
        }
        if (walk.getGeometry() != null) {
            snapshot.set("geometry", mapper.readTree(walk.getGeometry()));
        }
        return snapshot;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record View(UUID id, UUID conversationId, UUID sourceSearchId, UUID sourceOptionId,
                String conversationUrl, JsonNode criteria, JsonNode option, JsonNode walk, Instant savedAt) {
    }
}
