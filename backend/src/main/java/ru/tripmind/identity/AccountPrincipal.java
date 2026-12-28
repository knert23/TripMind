package ru.tripmind.identity;

import java.io.Serializable;
import java.security.Principal;
import java.util.UUID;

/** Субъект сессии; не содержит пароль, хеш или сущность JPA. */
public record AccountPrincipal(UUID userId, String email) implements Principal, Serializable {
    @Override
    public String getName() {
        return userId.toString();
    }
}
