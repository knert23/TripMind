package ru.tripmind.identity;

import java.util.Objects;
import java.util.UUID;

/** Источник прав на поездку; значение создаёт сервер из текущей сессии, не из DTO. */
public sealed interface TripActor permits TripActor.Account, TripActor.Guest {
    record Account(UUID userId) implements TripActor {
        public Account {
            Objects.requireNonNull(userId);
        }
    }

    record Guest(UUID guestSessionId) implements TripActor {
        public Guest {
            Objects.requireNonNull(guestSessionId);
        }
    }
}
