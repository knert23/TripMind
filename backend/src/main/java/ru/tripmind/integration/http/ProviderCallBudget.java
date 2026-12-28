package ru.tripmind.integration.http;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Один монотонный deadline на весь поиск; ограниченные повторы внутри одного GET. */
public final class ProviderCallBudget {
    private static final ThreadLocal<ProviderCallBudget> ACTIVE = new ThreadLocal<>();
    private static final Duration MIN_IO = Duration.ofMillis(1);
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final long started;
    private final long totalNanos;
    private final int maxRetries;
    private final Duration backoff;

    public ProviderCallBudget(Duration timeout, int maxRetries) {
        this(timeout, maxRetries, Duration.ofMillis(150), System::nanoTime, Thread::sleep);
    }

    ProviderCallBudget(Duration timeout, int maxRetries, Duration backoff, LongSupplier time, Sleeper sleeper) {
        if (timeout.compareTo(MIN_IO) < 0 || timeout.compareTo(Duration.ofMinutes(5)) > 0
                || maxRetries < 0 || maxRetries > 1 || backoff.isNegative()) {
            throw new IllegalArgumentException("Недопустимый бюджет вызовов поставщиков.");
        }
        this.nanoTime = Objects.requireNonNull(time);
        this.sleeper = Objects.requireNonNull(sleeper);
        this.started = time.getAsLong();
        this.totalNanos = timeout.toNanos();
        this.maxRetries = maxRetries;
        this.backoff = backoff;
    }

    public Duration remaining() {
        long elapsed = nanoTime.getAsLong() - started;
        return Duration.ofNanos(Math.max(0L, totalNanos - Math.max(0L, elapsed)));
    }

    public <T> T inScope(Supplier<T> work) {
        var previous = ACTIVE.get();
        ACTIVE.set(this);
        try {
            return work.get();
        } finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    static ProviderCallBudget active() { return ACTIVE.get(); }

    void ensureTime() {
        if (Thread.currentThread().isInterrupted() || remaining().compareTo(MIN_IO) < 0) {
            throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT, 0, null);
        }
    }

    <T> T call(Function<Duration, T> attempt) {
        return call(attempt, () -> {});
    }

    <T> T call(Function<Duration, T> attempt, Runnable onDeadline) {
        return call(attempt, null, onDeadline, onDeadline);
    }

    /** Per-attempt ceiling independent of the shared whole-search deadline. */
    <T> T call(Function<Duration, T> attempt, Duration maxAttempt, Runnable onDeadline, Runnable onAttemptDeadline) {
        for (int i = 0; ; i++) {
            ensureTime();
            try {
                T value = boundedAttempt(attempt, maxAttempt, onDeadline, onAttemptDeadline);
                ensureTime();
                return value;
            } catch (ProviderFailure failure) {
                Duration delay = failure.retryAfter().orElse(backoff);
                if (Thread.currentThread().isInterrupted() || i >= maxRetries || !canRetry(failure)
                        || remaining().minus(MIN_IO).compareTo(delay) <= 0) {
                    throw failure;
                }
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT, 0, null);
                }
            }
        }
    }

    private <T> T boundedAttempt(Function<Duration, T> attempt, Duration maxAttempt,
                                 Runnable onDeadline, Runnable onAttemptDeadline) {
        Duration left = remaining();
        boolean attemptLimited = maxAttempt != null && maxAttempt.compareTo(left) < 0;
        Duration limit = attemptLimited ? maxAttempt : left;
        var task = new FutureTask<T>(() -> {
            ensureTime();
            Duration available = remaining();
            return attempt.apply(available.compareTo(limit) < 0 ? available : limit);
        });
        // Даже медленный поток ответа или DNS не удерживает планировщик дольше дедлайна.
        Thread.startVirtualThread(task);
        try {
            Duration available = remaining();
            return task.get(Math.min(available.toNanos(), limit.toNanos()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            task.cancel(true);
            (attemptLimited ? onAttemptDeadline : onDeadline).run();
            throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT, 0, null);
        } catch (InterruptedException stopped) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT, 0, null);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failed.getCause() instanceof Error fatal) throw fatal;
            throw new IllegalStateException("Не удалось обработать ответ поставщика.");
        }
    }

    private static boolean canRetry(ProviderFailure failure) {
        return switch (failure.kind()) {
            case RATE_LIMIT, UPSTREAM, TIMEOUT -> true;
            default -> false;
        };
    }

    @FunctionalInterface
    interface Sleeper { void sleep(Duration duration) throws InterruptedException; }
}
