package ru.tripmind.planning.search;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.SearchProjection;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.SearchOptionRepository;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile({"dev", "test"})
class SearchState {
    private final SearchJobRepository jobs;
    private final SearchOptionRepository options;
    private final JsonMapper mapper;
    private final EntityManager entityManager;
    private final SearchProjection projection;

    SearchState(SearchJobRepository jobs, SearchOptionRepository options, JsonMapper mapper,
                EntityManager entityManager, SearchProjection projection) {
        this.jobs = jobs;
        this.options = options;
        this.mapper = mapper;
        this.entityManager = entityManager;
        this.projection = projection;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<SearchInput.Criteria> claim(UUID id) {
        return jobs.lockById(id).filter(job -> job.getStatus() == SearchJob.Status.PENDING).map(job -> {
            job.markRunning();
            var criteria = SearchInput.Criteria.parse(exact(job.getCriteria()));
            if (job.getRequestBody() == null) return criteria;
            var stored = exact(job.getRequestBody());
            var pinned = stored.get("pinnedReplanOption");
            if (pinned == null) return criteria;
            var command = SearchInput.parse(SearchInput.originalRequest(stored));
            return criteria.withReplan(new SearchInput.ReplanWork(command.replan().window(), pinned));
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finish(UUID id, FixtureSearch.Result result) {
        var optional = lockForHistory(id).filter(job -> job.getStatus() == SearchJob.Status.RUNNING);
        if (optional.isEmpty()) {
            return;
        }
        SearchJob job = optional.get();
        Instant now = now();
        int position = 0;
        for (FixtureSearch.Card card : result.options()) {
            options.save(new SearchOption(job, ++position, card.title(), json(card.outbound()), json(card.inbound()),
                    json(card.stay()), json(card.price()), card.total(), job.getBudgetCurrency(), json(card.sources()),
                    card.reason(), now));
        }
        job.recordNearestTotal(result.nearest());
        job.finish(result.status(), mapper.writeValueAsString(result.warnings()), now);
        archive(job);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failIfActive(UUID id, FixtureSearch.Warning warning) {
        lockForHistory(id).filter(SearchState::active).ifPresent(job -> {
            job.finish(SearchJob.Status.FAILED, mapper.writeValueAsString(List.of(warning)), now());
            archive(job);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int recoverInterrupted() {
        return jobs.failInterrupted(mapper.writeValueAsString(List.of(new FixtureSearch.Warning(
                "SEARCH_INTERRUPTED", "SEARCH", "Поиск прервался при перезапуске. Запустите новый поиск."))));
    }

    private Optional<SearchJob> lockForHistory(UUID id) {
        // Та же первая блокировка, что при гостевом переносе: диалог → его записи.
        var owners = entityManager.createQuery("select j.conversation.id from SearchJob j where j.id = :id", UUID.class)
                .setParameter("id", id).getResultList();
        if (owners.isEmpty() || entityManager.find(Conversation.class, owners.getFirst(), LockModeType.PESSIMISTIC_WRITE) == null) {
            return Optional.empty();
        }
        return jobs.lockById(id);
    }

    private void archive(SearchJob job) {
        if (job.getRequestBody() == null) return;
        var stored = exact(job.getRequestBody());
        String anchor = stored.path("historyMessageId").asString("");
        if (anchor.isEmpty()) anchor = SearchInput.originalRequest(stored).path("proposalMessageId").asString("");
        if (anchor.isEmpty()) return; // Ручной запрос без настоящей реплики не создаёт искусственное сообщение.
        UUID messageId = UUID.fromString(anchor);
        // Операция не меняет ответ для идемпотентного повтора и не стирает другие версии.
        entityManager.flush();
        var snapshot = projection.snapshot(job);
        entityManager.createNativeQuery("""
                UPDATE messages
                SET context_snapshot = jsonb_set(context_snapshot, '{searchSnapshots}',
                    COALESCE(context_snapshot -> 'searchSnapshots', CAST('{}' AS jsonb))
                    || jsonb_build_object(CAST(:searchKey AS text), CAST(:snapshot AS jsonb)))
                WHERE id = :message AND conversation_id = :conversation
                  AND role = 'ASSISTANT' AND context_snapshot IS NOT NULL
                """)
                .setParameter("searchKey", job.getId().toString())
                .setParameter("snapshot", mapper.writeValueAsString(snapshot))
                .setParameter("message", messageId)
                .setParameter("conversation", job.getConversation().getId())
                .executeUpdate();
    }

    private JsonNode exact(String value) {
        return mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(value);
    }

    private static boolean active(SearchJob job) {
        return job.getStatus() == SearchJob.Status.PENDING || job.getStatus() == SearchJob.Status.RUNNING;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private String json(JsonNode value) {
        return value == null ? null : mapper.writeValueAsString(value);
    }
}
