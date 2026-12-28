package ru.tripmind.planning;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.SearchOptionRepository;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashSet;
import java.util.Set;
import tools.jackson.databind.node.ObjectNode;

/** Единая проекция POST-снимка, GET поиска и хранимой истории. */
@Component
@Profile({"dev", "test"})
public class SearchProjection {
    private static final Set<String> DISPLAY_SOURCES = Set.of("Google Flights", "Google Hotels", "Airbnb",
            "SearchAPI.io", "Geoapify", "Open-Meteo", "Frankfurter");
    private final JsonMapper mapper;
    private final ObjectReader priceReader;
    private final SearchOptionRepository options;

    public SearchProjection(JsonMapper mapper, SearchOptionRepository options) {
        this.mapper = mapper;
        this.priceReader = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.options = options;
    }

    public ObjectNode snapshot(SearchJob job) {
        ObjectNode node = mapper.createObjectNode()
                .put("id", job.getId().toString()).put("conversationId", job.getConversation().getId().toString())
                .put("status", job.getStatus().name()).put("createdAt", job.getCreatedAt().toString());
        putJson(node, "criteria", job.getCriteria());
        putJson(node, "warnings", job.getWarnings());
        if (job.getFinishedAt() != null) {
            node.put("checkedAt", job.getFinishedAt().toString());
        }
        if (job.getNearestTotalAmount() != null) {
            node.putObject("nearestTotal").put("amount", job.getNearestTotalAmount())
                    .put("currency", job.getBudgetCurrency());
        }
        if (job.getSourceTripId() != null) {
            node.put("sourceTripId", job.getSourceTripId().toString());
        }
        var result = node.putArray("options");
        // При READ COMMITTED между чтением задания и опций мог завершиться worker.
        // Не смешиваем новый список с уже прочитанным PENDING/RUNNING.
        if (job.getStatus() == SearchJob.Status.COMPLETED || job.getStatus() == SearchJob.Status.PARTIAL) {
            options.findAllBySearch_IdOrderByPositionAsc(job.getId()).forEach(option -> result.add(option(option)));
        }
        return node;
    }

    public ObjectNode option(SearchOption option) {
        ObjectNode node = mapper.createObjectNode().put("id", option.getId().toString())
                .put("title", option.getTitle()).put("checkedAt", option.getCheckedAt().toString());
        putJson(node, "outbound", option.getOutboundSegments());
        putJson(node, "inbound", option.getInboundSegments());
        putJson(node, "stay", option.getStay());
        if (option.getPriceSnapshot() != null) {
            node.set("price", priceReader.readTree(option.getPriceSnapshot()));
        }
        putDisplaySources(node, option.getSources());
        if (option.getReason() != null) {
            node.put("reason", option.getReason());
        }
        return node;
    }

    private void putDisplaySources(ObjectNode target, String raw) {
        if (raw == null) {
            return;
        }
        var names = new LinkedHashSet<String>();
        for (var item : mapper.readTree(raw)) {
            if (item.isString() && DISPLAY_SOURCES.contains(item.stringValue())) {
                names.add(item.stringValue());
            }
        }
        if (!names.isEmpty()) {
            var output = target.putArray("sources");
            names.forEach(output::add);
        }
    }

    private void putJson(ObjectNode target, String key, String value) {
        if (value != null) {
            target.set(key, mapper.readTree(value));
        }
    }

}
