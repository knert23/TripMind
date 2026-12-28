package ru.tripmind.planning.place;

import javax.sql.DataSource;
import java.sql.SQLException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Атомарная запись проверенного справочника отдельно от транзакции диалога. */
final class PlaceRegistryStore {
    private final DataSource source;
    private final JsonMapper mapper;
    PlaceRegistryStore(DataSource source, JsonMapper mapper) { this.source = source; this.mapper = mapper; }
    ObjectNode load() {
        try (var c = source.getConnection(); var s = c.prepareStatement("SELECT payload::text FROM place_registry WHERE singleton = true"); var rows = s.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Отсутствует реестр направлений.");
            return (ObjectNode)mapper.readTree(rows.getString(1));
        } catch (SQLException e) { throw new IllegalStateException("Не удалось загрузить реестр направлений.", e); }
    }
    void save(ObjectNode previous, ObjectNode next) {
        try (var c = source.getConnection()) {
            c.setAutoCommit(true);
            try (var s = c.prepareStatement("UPDATE place_registry SET payload = CAST(? AS jsonb) WHERE singleton = true AND payload = CAST(? AS jsonb)")) {
                s.setString(1,mapper.writeValueAsString(next)); s.setString(2,mapper.writeValueAsString(previous));
                if (s.executeUpdate() != 1) throw new IllegalStateException("Реестр изменился параллельно; требуется перезагрузка.");
            }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось сохранить реестр направлений.", e); }
    }
}
