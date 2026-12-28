package ru.tripmind.planning.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.core.env.Environment;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import ru.tripmind.planning.live.LivePlanningService;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@Profile({"dev", "test"})
class SearchPoolConfiguration {
    @Bean(name = "tripmindSearchPool", destroyMethod = "shutdownNow")
    ThreadPoolExecutor searchPool() {
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
                Thread.ofPlatform().name("tripmind-search-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }
}

@Component
@Profile({"dev", "test"})
class SearchDispatch implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(SearchDispatch.class);
    private final ThreadPoolExecutor executor;
    private final SearchState state;
    private final FixtureSearch fixture;
    private final ObjectProvider<LivePlanningService> live;
    private final Environment environment;
    private final JsonMapper mapper;
    private final long beforeClaimMs;
    private final long beforeFinishMs;
    private volatile boolean running;

    SearchDispatch(@Qualifier("tripmindSearchPool") ThreadPoolExecutor executor, SearchState state,
                   FixtureSearch fixture, ObjectProvider<LivePlanningService> live,
                   Environment environment, JsonMapper mapper, @Value("${tripmind.search.fixture-queue-delay-ms:0}") long beforeClaim,
                   @Value("${tripmind.search.fixture-run-delay-ms:0}") long beforeFinish) {
        this.executor = executor;
        this.state = state;
        this.fixture = fixture;
        this.live = live;
        this.environment = environment;
        this.mapper = mapper;
        this.beforeClaimMs = Math.clamp(beforeClaim, 0, 5_000);
        this.beforeFinishMs = Math.clamp(beforeFinish, 0, 5_000);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void submit(SearchService.SearchQueued event) {
        try {
            executor.execute(() -> run(event.id()));
        } catch (RejectedExecutionException rejected) {
            state.failIfActive(event.id(), new FixtureSearch.Warning("SEARCH_QUEUE_FULL", "SEARCH",
                    "Очередь подбора заполнена. Запустите новый поиск позже."));
        }
    }

    private void run(UUID id) {
        try {
            pause(beforeClaimMs);
            var claimed = state.claim(id);
            if (claimed.isEmpty()) {
                return;
            }
            pause(beforeFinishMs);
            FixtureSearch.Result result = LiveSearchResult.execute(claimed.get(), environment, fixture, live, mapper);
            state.finish(id, result);
        } catch (InterruptedException stopping) {
            // При остановке состояние остаётся в PostgreSQL; следующий старт завершит его как прерванное.
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            LOG.warn("TripMind search {} did not finish ({})", id, failure.getClass().getSimpleName());
            state.failIfActive(id, new FixtureSearch.Warning("SEARCH_EXECUTION_FAILED", "SEARCH",
                    "Поиск не завершился. Запустите новый поиск."));
        }
    }

    private static void pause(long milliseconds) throws InterruptedException {
        if (milliseconds > 0) {
            Thread.sleep(milliseconds);
        }
    }

    @Override
    public void start() {
        int recovered = state.recoverInterrupted();
        if (recovered > 0) {
            LOG.info("Marked {} interrupted TripMind search jobs as failed", recovered);
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Один экземпляр приложения: восстановить состояния до запуска HTTP-сервера.
        return Integer.MIN_VALUE + 1024;
    }
}
