package ru.tripmind.conversations;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import ru.tripmind.persistence.Message;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Сохранённые сервером снимки: прежний выбор и финальные версии реальных поисков. */
public final class ArchivedSearches {
    private ArchivedSearches() {}

    static List<JsonNode> fromMessage(JsonMapper mapper, Message message) {
        if (message.getContextSnapshot() == null || message.getRole() != Message.Role.ASSISTANT) return List.of();
        var root = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .readTree(message.getContextSnapshot());
        var entries = new ArrayList<JsonNode>();
        var selected = root.get("searchSnapshot");
        if (selected != null && selected.isObject()) entries.add(selected);
        root.path("searchSnapshots").forEach(node -> {
            if (node.isObject()) entries.add(node);
        });
        return List.copyOf(entries);
    }

    /** Точный поиск только среди предоставленных реплик уже проверенного диалога. */
    public static Selection find(JsonMapper mapper, List<Message> messages, UUID search, UUID option) {
        for (Message message : messages.reversed()) {
            for (JsonNode snapshot : fromMessage(mapper, message).reversed()) {
                if (!search.toString().equals(snapshot.path("id").asString(""))) continue;
                for (JsonNode card : snapshot.path("options")) {
                    if (option.toString().equals(card.path("id").asString(""))) return new Selection(snapshot, card);
                }
            }
        }
        return null;
    }

    public record Selection(JsonNode search, JsonNode option) {}
}
