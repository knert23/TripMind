package ru.tripmind.conversations;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.persistence.Message;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.planning.SearchProjection;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Проекция уже хранимых выдач, не запускает и не обновляет поиск. */
@Component
@Profile({"dev", "test"})
class SearchHistory {
    private final JsonMapper mapper;
    private final SearchJobRepository searches;
    private final SearchProjection projection;

    SearchHistory(JsonMapper mapper, SearchJobRepository searches, SearchProjection projection) {
        this.mapper = mapper;
        this.searches = searches;
        this.projection = projection;
    }

    List<JsonNode> forConversation(UUID conversationId, List<Message> messages) {
        var entries = new LinkedHashMap<UUID, JsonNode>();
        for (Message message : messages) {
            for (JsonNode saved : ArchivedSearches.fromMessage(mapper, message)) {
                UUID id = UUID.fromString(saved.get("id").stringValue());
                // Снимок завершённого поиска фиксирует выдачу, а не запрашивает цены при чтении.
                entries.put(id, saved);
            }
        }
        for (SearchJob job : searches.findAllByConversation_IdOrderByCreatedAtDescIdDesc(conversationId)) {
            entries.computeIfAbsent(job.getId(), id -> snapshot(job));
        }
        return entries.values().stream()
                .sorted(Comparator.comparing((JsonNode node) -> Instant.parse(node.get("createdAt").stringValue()))
                        .thenComparing(node -> node.get("id").stringValue()))
                .toList();
    }

    JsonNode findSnapshot(List<Message> messages, MessageInput.OptionRef selected) {
        var result = ArchivedSearches.find(mapper, messages, selected.searchId(), selected.optionId());
        return result == null ? null : result.search();
    }

    ObjectNode snapshot(SearchJob job) {
        return projection.snapshot(job);
    }

}
