package ru.tripmind.planning.search;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import ru.tripmind.conversations.ArchivedSearches;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.identity.OwnedResources;
import ru.tripmind.identity.TripActor;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.Message;
import ru.tripmind.persistence.MessageRepository;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.planning.SearchProjection;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile({"dev", "test"})
class SearchService {
    private final SearchJobRepository jobs;
    private final MessageRepository messages;
    private final OwnedResources access;
    private final SearchProjection projection;
    private final ApplicationEventPublisher events;
    private final JsonMapper mapper;
    private final Environment environment;

    SearchService(SearchJobRepository jobs, MessageRepository messages, OwnedResources access,
                  SearchProjection projection, ApplicationEventPublisher events, JsonMapper mapper, Environment environment) {
        this.jobs = jobs;
        this.messages = messages;
        this.access = access;
        this.projection = projection;
        this.events = events;
        this.mapper = mapper;
        this.environment = environment;
    }

    @Transactional
    public Accepted start(TripActor actor, UUID key, SearchInput input) {
        var conversation = access.lockConversation(actor, input.conversationId());
        RequestOwner owner = switch (actor) {
            case TripActor.Account account -> new RequestOwner("ACCOUNT", account.userId());
            case TripActor.Guest guest -> new RequestOwner("GUEST", guest.guestSessionId());
        };
        var retry = replay(owner, conversation.getId(), key, input.body());
        if (retry.isPresent()) {
            return retry.get();
        }
        if (conversation.getCriteriaDraft()!=null
                && mapper.readTree(conversation.getCriteriaDraft()).path("unresolvedFields").size()>0) {
            throw SearchInput.bad("criteria","UNRESOLVED_CRITERIA","Уточните несогласованные изменения условий перед запуском подбора.");
        }
        verifyProposal(input);
        boolean live = LiveSearchResult.selected(environment);
        JsonNode pinned = input.replan() == null ? null : pinnedOption(actor, input, live);
        if (pinned != null && live && input.replan().window() != SearchInput.Window.MORNING) {
            throw SearchInput.bad("replan.inboundDepartureWindow", "NOT_SUPPORTED",
                    "Рабочая точечная замена пока поддерживает только утренний обратный рейс.");
        }
        return submit(conversation, owner, key, input.body(), input.criteria(), null, pinned);
    }

    @Transactional(readOnly = true)
    public JsonNode status(TripActor actor, UUID searchId) {
        return projection.snapshot(access.requireSearch(actor, searchId));
    }

    @Transactional
    public Accepted refresh(TripActor actor, UUID key, SearchInput input) {
        if (!(actor instanceof TripActor.Account account)) {
            throw new ApiProblemException(HttpStatus.UNAUTHORIZED,
                    new ApiProblem(ApiProblem.Code.AUTH_REQUIRED, "Войдите в аккаунт."));
        }
        UUID tripId = input.refreshTrip();
        RequestOwner owner = new RequestOwner("ACCOUNT", account.userId());
        var previous = replay(owner, tripId, key, input.body());
        if (previous.isPresent()) {
            // Уже принятая операция остаётся доступной даже после удаления оригинальной закладки.
            return previous.get();
        }
        var trip = access.requireSavedTrip(actor, tripId);
        var conversation = access.lockConversation(actor, trip.getConversation().getId());
        var concurrent = replay(owner, tripId, key, input.body());
        if (concurrent.isPresent()) {
            return concurrent.get();
        }
        var criteria = SearchInput.Criteria.parse(mapper.readTree(trip.getCriteriaSnapshot()));
        return submit(conversation, owner, key, input.body(), criteria, tripId, null);
    }

    private Accepted submit(Conversation conversation, RequestOwner owner, UUID key, JsonNode body,
                            SearchInput.Criteria c, UUID tripId, JsonNode pinned) {
        String criteria = mapper.writeValueAsString(c.data());
        var job = new SearchJob(conversation, c.origin(), c.destination(), c.outbound(), c.inbound(),
                c.adults(), c.budget(), c.currency(), criteria, SearchJob.Status.PENDING, "[]",
                Instant.now().truncatedTo(ChronoUnit.MICROS), null);
        ObjectNode stored = mapper.createObjectNode()
                .put("providerMode", LiveSearchResult.selected(environment) ? "LIVE" : "FIXTURE")
                .set("wireRequest", body);
        if (body.hasNonNull("proposalMessageId")) {
            stored.set("historyMessageId", body.get("proposalMessageId"));
        } else {
            messages.findFirstByConversation_IdOrderBySequenceDesc(conversation.getId())
                    .filter(message -> message.getRole() == Message.Role.ASSISTANT)
                    .ifPresent(message -> stored.put("historyMessageId", message.getId().toString()));
        }
        if (pinned != null) stored.set("pinnedReplanOption", pinned);
        job.rememberRequest(owner.kind(), owner.id(), key, tripId, mapper.writeValueAsString(stored));
        jobs.save(job);
        // Синхронная запись закончится до того, как AFTER_COMMIT поставит задачу в пул.
        events.publishEvent(new SearchQueued(job.getId()));
        return accepted(job.getId(), conversation.getId());
    }

    private Optional<Accepted> replay(RequestOwner owner, UUID resource, UUID key, JsonNode body) {
        return jobs.findByRequestOwnerKindAndRequestOwnerIdAndRequestResourceIdAndRequestKey(
                owner.kind(), owner.id(), resource, key).map(first -> {
                    if (!SearchInput.sameJson(SearchInput.originalRequest(exact(first.getRequestBody())), body)) {
                        throw new ApiProblemException(HttpStatus.CONFLICT,
                                new ApiProblem(ApiProblem.Code.IDEMPOTENCY_CONFLICT,
                                        "Ключ уже использован для другого запроса."));
                    }
                    return accepted(first.getId(), first.getConversation().getId());
                });
    }

    private void verifyProposal(SearchInput input) {
        if (input.proposal() == null) {
            return;
        }
        Message message = messages.findByIdAndConversation_Id(input.proposal(), input.conversationId())
                .orElseThrow(ApiProblemException::notFound);
        if (message.getRole() != Message.Role.ASSISTANT || message.getContextSnapshot() == null) {
            throw ApiProblemException.notFound();
        }
        JsonNode proposal = exact(message.getContextSnapshot()).path("reply").path("proposal");
        JsonNode proposed = proposal.path("criteria");
        if (proposed.isMissingNode()) {
            throw ApiProblemException.notFound();
        }
        if (!SearchInput.sameJson(proposed, input.criteria().data())) {
            throw SearchInput.bad("criteria", "PROPOSAL_MISMATCH", "Условия не совпадают с предложением агента.");
        }
        if (!SearchInput.sameJson(proposal.path("replan"), input.body().path("replan"))) {
            throw SearchInput.bad("replan", "PROPOSAL_MISMATCH", "Замена не совпадает с предложением агента.");
        }
    }

    private JsonNode pinnedOption(TripActor actor, SearchInput input, boolean liveMode) {
        if (!input.replan().keepStay()) {
            throw SearchInput.bad("replan.keepStay", "INVALID_OPTION", "Для замены только обратного рейса закрепите жильё.");
        }
        var ref = input.replan();
        var live = access.findOption(actor, ref.search(), ref.option());
        JsonNode original;
        JsonNode pinned;
        if (live.isPresent() && input.conversationId().equals(live.get().getSearch().getConversation().getId())) {
            var option = live.get();
            var source = option.getSearch();
            if (liveMode && (source.getRequestBody() == null
                    || !"LIVE".equals(exact(source.getRequestBody()).path("providerMode").asString("")))) {
                throw liveSourceRequired();
            }
            original = exact(source.getCriteria());
            pinned = projection.option(option);
        } else {
            var archived = ArchivedSearches.find(mapper,
                    messages.findAllByConversation_IdOrderBySequenceAsc(input.conversationId()), ref.search(), ref.option());
            if (archived == null) throw ApiProblemException.notFound();
            // Публичный исторический DTO не несёт серверной метки источника.
            if (liveMode) throw liveSourceRequired();
            original = archived.search().path("criteria");
            pinned = archived.option();
        }
        if (!SearchInput.sameJson(original, input.criteria().data())) {
            throw SearchInput.bad("criteria", "PROPOSAL_MISMATCH",
                    "Для замены одного рейса сохраните условия исходного подбора.");
        }
        if (!pinned.path("stay").isObject() || !pinned.path("outbound").isArray()
                || pinned.path("outbound").isEmpty() || !pinned.path("inbound").isArray()
                || pinned.path("inbound").isEmpty()) {
            throw SearchInput.bad("replan.baseOption", "INVALID_OPTION", "В исходной карточке не подтверждены жильё или оба рейса.");
        }
        return pinned;
    }

    private static ApiProblemException liveSourceRequired() {
        return SearchInput.bad("replan.baseOption", "NOT_SUPPORTED",
                "Для рабочей замены нужен вариант из нового рабочего подбора. Тестовая или архивная цена не используется.");
    }

    private JsonNode exact(String raw) {
        return mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(raw);
    }

    private static Accepted accepted(UUID id, UUID conversationId) {
        return new Accepted(id, conversationId, SearchJob.Status.PENDING, "/api/v1/searches/" + id);
    }

    record Accepted(UUID id, UUID conversationId, SearchJob.Status status, String statusUrl) {
    }

    record SearchQueued(UUID id) {
    }

    private record RequestOwner(String kind, UUID id) {
    }
}
