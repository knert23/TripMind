package ru.tripmind.identity;

import java.util.UUID;

record ProfileResponse(UUID id, String email) {
    static ProfileResponse from(AccountPrincipal account) {
        return new ProfileResponse(account.userId(), account.email());
    }
}
