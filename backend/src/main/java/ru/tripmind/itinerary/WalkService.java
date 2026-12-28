package ru.tripmind.itinerary;

import java.util.Arrays;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import ru.tripmind.identity.TripActor;

@Service
@Profile({"dev", "test"})
class WalkService {
    // Не держим соединение с БД, пока отвечают провайдеры. На экземпляр — фиксированное число блокировок.
    private final Object[] gates = new Object[64];
    private final WalkStore store;
    private final WalkPlanner planner;

    WalkService(WalkStore store, WalkPlanner planner) {
        this.store = store;
        this.planner = planner;
        Arrays.setAll(gates, index -> new Object());
    }

    WalkStore.Saved createOrRead(TripActor actor, UUID search, UUID option) {
        // Чужой или уже сохранённый вариант не ждёт занятую сетевую блокировку.
        var first = store.read(actor, search, option);
        if (first.cached() != null) {
            return new WalkStore.Saved(first.cached(), false);
        }
        synchronized (gates[Math.floorMod(option.hashCode(), gates.length)]) {
            var current = store.read(actor, search, option);
            if (current.cached() != null) {
                return new WalkStore.Saved(current.cached(), false);
            }
            var plan = planner.build(current.input());
            return store.persist(actor, search, option, plan);
        }
    }
}
