package ru.tripmind.integration.http;

import java.util.concurrent.atomic.AtomicInteger;

/** Optional JVM-lifetime cap, shared across all SearchAPI clients and calculations. */
final class SearchApiProcessCap {
    private static final class Process {
        private static final SearchApiProcessCap CAP =
                from(System.getenv("TRIPMIND_SEARCHAPI_MAX_PROCESS_ATTEMPTS"));
    }

    private final AtomicInteger remaining;

    private SearchApiProcessCap(int permits) {
        remaining = new AtomicInteger(permits);
    }

    static SearchApiProcessCap process() {
        return Process.CAP;
    }

    static SearchApiProcessCap from(String value) {
        if (value == null) return null;
        if (!value.matches("[0-9]{1,9}")) {
            throw new IllegalArgumentException("Некорректный лимит SearchAPI.");
        }
        return new SearchApiProcessCap(Integer.parseInt(value));
    }

    void acquire() {
        if (remaining.getAndUpdate(value -> value > 0 ? value - 1 : 0) == 0) {
            // No retry hint, outbound call, or attempt marker when the ceiling is reached.
            throw new ProviderFailure(ProviderFailure.Kind.RATE_LIMIT, 0, null);
        }
    }
}
