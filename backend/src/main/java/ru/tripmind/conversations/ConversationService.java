package ru.tripmind.conversations;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.agent.AgentCardView;
import ru.tripmind.agent.AgentInput;
import ru.tripmind.agent.TravelAgent;
import ru.tripmind.agent.TravelScope;
import ru.tripmind.identity.OwnedResources;
import ru.tripmind.identity.TripActor;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.ConversationRepository;
import ru.tripmind.persistence.Message;
import ru.tripmind.persistence.MessageRepository;
import ru.tripmind.persistence.UserAccountRepository;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
@Profile({"dev", "test"})
class ConversationService {
    private static final TravelScope TRAVEL_SCOPE = new TravelScope();
    private static final TravelAgent LOCAL_AGENT = TravelAgent.withFixture();
    private final ConversationRepository conversations;
    private final UserAccountRepository users;
    private final MessageRepository messages;
    private final OwnedResources access;
    private final LocalReply replies;
    private final SearchHistory history;
    private final JsonMapper mapper;

    ConversationService(ConversationRepository conversations, UserAccountRepository users, MessageRepository messages,
                        OwnedResources access, LocalReply replies, SearchHistory history, JsonMapper mapper) {
        this.conversations = conversations;
        this.users = users;
        this.messages = messages;
        this.access = access;
        this.replies = replies;
        this.history = history;
        this.mapper = mapper;
    }

    @Transactional
    public Summary create(TripActor actor) {
        Instant now = now();
        Conversation conversation = switch (actor) {
            case TripActor.Account user ->
                    Conversation.forUser(users.getReferenceById(user.userId()), "Новая поездка", now);
            case TripActor.Guest guest -> Conversation.forGuest(guest.guestSessionId(), "Новая поездка", now);
        };
        return summary(conversations.save(conversation), null);
    }

    @Transactional(readOnly = true)
    public List<Summary> list(TripActor actor) {
        return access.listConversations(actor).stream()
                .map(c -> summary(c, messages.findFirstByConversation_IdOrderBySequenceDesc(c.getId()).orElse(null)))
                .toList();
    }

    @Transactional(readOnly = true)
    public Detail get(TripActor actor, UUID conversationId) {
        Conversation conversation = access.requireConversation(actor, conversationId);
        List<Message> entries = messages.findAllByConversation_IdOrderBySequenceAsc(conversationId);
        List<JsonNode> searches = history.forConversation(conversationId, entries);
        JsonNode latest = searches.isEmpty() ? null : searches.getLast();
        var currentDraft = draft(conversation);
        JsonNode criteria = replies.fullCriteria(currentDraft);
        if (criteria == null && latest != null) {
            criteria = latest.get("criteria");
        }
        return new Detail(summary(conversation, entries.isEmpty() ? null : entries.getLast()), criteria,
                selected(conversation.getSelectedSearchId(), conversation.getSelectedOptionId()),
                entries.stream().map(this::view).toList(), searches,
                latest == null ? null : UUID.fromString(latest.get("id").stringValue()),
                currentDraft.isEmpty() ? null : currentDraft);
    }

    @Transactional(readOnly = true)
    public Preflight preflight(TripActor actor, UUID conversationId, UUID key, MessageInput input) {
        Conversation conversation = access.requireConversation(actor, conversationId);
        boolean replay = previousReply(owner(actor), conversationId, key, input) != null;
        var draft = draft(conversation);
        // Server summary plus at most six previous safe exchanges; never provider result snapshots,
        // identity/profile fields, raw request JSON or unrelated/private user messages.
        var latest = replay ? List.<Message>of() : messages.findTop12ByConversation_IdOrderBySequenceDesc(conversationId);
        var last = latest.isEmpty() ? null : latest.getFirst();
        var lastReply = last == null || last.getRole() != Message.Role.ASSISTANT || last.getContextSnapshot() == null
                ? null : mapper.readTree(last.getContextSnapshot()).path("reply");
        var context = new java.util.ArrayList<AgentInput.PriorMessage>();
        if (!replay && conversation.getLastMessageAt() != null) {
            context.addAll(replies.safeDialogueContext(draft,lastReply));
            var ordered = latest.reversed();
            for (int i=0;i+1<ordered.size();i+=2) {
                var user = ordered.get(i); var assistant = ordered.get(i+1);
                if (user.getRole()!=Message.Role.USER || assistant.getRole()!=Message.Role.ASSISTANT
                        || user.getSearchId()!=null || assistant.getSearchId()!=null
                        || user.getSelectedOptionId()!=null || assistant.getSelectedOptionId()!=null
                        || assistant.getContextSnapshot()==null) continue;
                var saved=mapper.readTree(assistant.getContextSnapshot());
                if (!saved.path("modelContextEligible").asBoolean(false)) continue;
                var action=saved.path("reply").path("action").asString("");
                if (!java.util.Set.of("CLARIFY","PROPOSE_SEARCH").contains(action)) continue;
                var screen=TRAVEL_SCOPE.screen(user.getText(),replies.isCity(user.getText()),true);
                if (!java.util.Set.of(TravelScope.Intent.FORWARD,TravelScope.Intent.ASK_PURPOSE).contains(screen.intent())) continue;
                String text = screen.intent()==TravelScope.Intent.FORWARD ? screen.travelText() : user.getText();
                // If input was blocked for private data, avoid even the remaining fragment.
                if (!ConversationAgentPreflight.safeText(user.getText()) || !ConversationAgentPreflight.safeText(text)
                        || !ConversationAgentPreflight.safeText(assistant.getText())
                        || text.isBlank() || assistant.getText().isBlank()) continue;
                context.add(new AgentInput.PriorMessage(AgentInput.Role.USER,text));
                context.add(new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT,assistant.getText()));
            }
        }
        boolean cardComparison = !replay && input.option() == null
                && TRAVEL_SCOPE.screen(input.text(),false,conversation.getLastMessageAt()!=null).intent() == TravelScope.Intent.COMPARE
                && (conversation.getSelectedOptionId()!=null || history.forConversation(conversationId,
                    messages.findAllByConversation_IdOrderBySequenceAsc(conversationId)).stream().anyMatch(result -> !result.path("options").isEmpty()));
        return new Preflight(conversation.getLastMessageAt() != null, replay, draft, List.copyOf(context),cardComparison);
    }

    record Preflight(boolean hasHistory, boolean replay, ObjectNode draft, List<AgentInput.PriorMessage> context,boolean cardComparison) {}

    @Transactional
    public JsonNode post(TripActor actor, UUID conversationId, UUID key, MessageInput input,
                         ConversationAgentPreflight.LiveCheck liveCheck) {
        // Один row lock на диалог защищает и распределение sequence, и повтор команды;
        // проверка владельца включена в сам запрос. Внешних вызовов внутри нет.
        Conversation conversation = access.lockConversation(actor, conversationId);
        RequestOwner owner = owner(actor);
        JsonNode existing = previousReply(owner, conversationId, key, input);
        if (existing != null) return existing;

        ObjectNode previousDraft = draft(conversation);
        var scope = TRAVEL_SCOPE.screen(input.text(), replies.isCity(input.text()) ||
                input.form() != null || input.city() != null || input.option() != null,
                conversation.getLastMessageAt() != null);
        if ((scope.intent() == TravelScope.Intent.ASK_PURPOSE || scope.intent() == TravelScope.Intent.COMPARE && input.option()==null) && liveCheck.travel()) {
            scope = new TravelScope.Screen(TravelScope.Intent.FORWARD, input.text());
        } else if ((scope.intent() == TravelScope.Intent.ASK_PURPOSE || scope.intent() == TravelScope.Intent.FORWARD || scope.intent() == TravelScope.Intent.COMPARE && input.option()==null) && liveCheck.refused()) {
            scope = new TravelScope.Screen(TravelScope.Intent.REFUSE, "");
        }
        LocalReply.Decision decision;
        JsonNode pickedSnapshot = null;
        ObjectNode replan = null;
        if (liveCheck==ConversationAgentPreflight.LiveCheck.EXCURSION && scope.intent()!=TravelScope.Intent.REFUSE) {
            decision=readOnlyDecision(new TravelAgent.Reply(TravelAgent.Action.CLARIFY,
                    "Проверю доступные данные для выбранного города.",List.of()),previousDraft);
        } else if (scope.intent() == TravelScope.Intent.FORWARD && ReplanDialogue.requested(scope.travelText())
                && !LocalReply.unresolvedFields(previousDraft).isEmpty()) {
            decision = replies.clarifyMissing(previousDraft,liveCheck.dynamicLocations());
        } else if (scope.intent() == TravelScope.Intent.FORWARD && ReplanDialogue.requested(scope.travelText())) {
            var base = input.option() != null ? input.option()
                    : selected(conversation.getSelectedSearchId(), conversation.getSelectedOptionId());
            var snapshot = base == null ? null : chooseSnapshot(actor, conversationId, base);
            var explanation = ReplanDialogue.propose(scope.travelText(), previousDraft, input.form(),
                    snapshot, base == null ? null : base.optionId());
            decision = explanation.decision();
            replan = explanation.plan();
            if (replan != null) {
                pickedSnapshot = snapshot;
                conversation.selectOption(base.searchId(), base.optionId());
            }
        } else if (scope.intent() == TravelScope.Intent.FORWARD) {
            validateCityChoice(conversationId, input.city());
            pickedSnapshot = input.option() == null ? null : chooseSnapshot(actor, conversationId, input.option());
            // Храним исходную реплику, но локальному планировщику отдаём только допустимую часть.
            decision = replies.answer(new MessageInput(scope.travelText(), input.form(), input.option(),
                    input.city(), input.body()), previousDraft, liveCheck);
            if (decision.action().equals("REFUSE")) {
                decision = readOnlyDecision(LOCAL_AGENT.withoutModel(TravelScope.Intent.REFUSE), previousDraft);
                pickedSnapshot = null;
            } else {
                if (decision.updateDraft()) {
                    conversation.updateCriteriaDraft(mapper.writeValueAsString(decision.draft()));
                }
                if (input.option() != null) {
                    conversation.selectOption(input.option().searchId(), input.option().optionId());
                }
            }
        } else if (scope.intent() == TravelScope.Intent.ARRIVAL_AIRPORT || scope.intent() == TravelScope.Intent.COMPARE) {
            JsonNode snapshot = null;
            UUID selected = null;
            if (input.option() != null) {
                snapshot = chooseSnapshot(actor, conversationId, input.option());
                selected = input.option().optionId();
            } else {
                var entries = messages.findAllByConversation_IdOrderBySequenceAsc(conversationId);
                var available = history.forConversation(conversationId, entries);
                if ((scope.intent() == TravelScope.Intent.ARRIVAL_AIRPORT || TravelAgent.refersToSelection(scope))
                        && conversation.getSelectedSearchId() != null) {
                    String id = conversation.getSelectedSearchId().toString();
                    snapshot = available.stream().filter(r -> id.equals(r.path("id").asString(""))).findFirst().orElse(null);
                    selected = conversation.getSelectedOptionId();
                }
                if (snapshot == null) {
                    snapshot = available.reversed().stream().filter(r -> !r.path("options").isEmpty()).findFirst().orElse(null);
                }
            }
            decision = readOnlyDecision(LOCAL_AGENT.readSnapshot(scope, AgentCardView.facts(snapshot), selected), previousDraft);
        } else if (scope.intent() == TravelScope.Intent.ASK_PURPOSE) {
            decision = replies.clarifyMissing(previousDraft, liveCheck.dynamicLocations());
        } else {
            // Отказ и безопасное уточнение не читают выбранные ресурсы и не меняют подбор.
            decision = readOnlyDecision(LOCAL_AGENT.withoutModel(scope.intent()), previousDraft);
        }

        UUID selectedSearchId = conversation.getSelectedSearchId();
        UUID selectedOptionId = conversation.getSelectedOptionId();
        int last = messages.findFirstByConversation_IdOrderBySequenceDesc(conversationId)
                .map(Message::getSequence).orElse(0);
        Instant now = now();
        Instant previousAt = conversation.getLastMessageAt();
        if (previousAt != null && !now.isAfter(previousAt)) {
            now = previousAt.plus(1, ChronoUnit.MICROS);
        }
        Message user = messages.save(new Message(conversation, Math.addExact(last, 1), Message.Role.USER,
                input.text(), now, null, selectedSearchId, selectedOptionId));
        Message assistant = messages.save(new Message(conversation, Math.addExact(last, 2), Message.Role.ASSISTANT,
                decision.text(), now, null, selectedSearchId, selectedOptionId));
        conversation.recordActivity(now);

        ObjectNode response = mapper.createObjectNode();
        response.set("userMessage", mapper.valueToTree(view(user)));
        response.set("assistantMessage", mapper.valueToTree(view(assistant)));
        response.put("action", decision.action());
        if (!decision.draft().isEmpty()) {
            response.set("criteriaDraft", decision.draft());
        }
        if (!decision.missing().isEmpty()) {
            response.set("missingFields", mapper.valueToTree(decision.missing()));
        }
        if (!decision.conflicts().isEmpty()) {
            response.set("conflictingFields", mapper.valueToTree(decision.conflicts()));
        }
        if (!decision.choices().isEmpty()) {
            response.set("cityChoices", mapper.valueToTree(decision.choices()));
        }
        if (decision.proposedCriteria() != null) {
            var proposal = response.putObject("proposal");
            proposal.set("criteria", decision.proposedCriteria());
            if (replan != null) proposal.set("replan", replan);
        }
        ObjectNode context = mapper.createObjectNode().set("reply", response);
        context.put("modelContextEligible", liveCheck.patch() != null && liveCheck.travel() && !liveCheck.refused()
                && ConversationAgentPreflight.safeText(input.text()) && ConversationAgentPreflight.safeText(decision.text()));
        if (pickedSnapshot != null && !decision.action().equals("REFUSE")) {
            context.set("searchSnapshot", pickedSnapshot);
        }
        assistant.rememberRequest(owner.kind(), owner.id(), key, mapper.writeValueAsString(input.body()),
                mapper.writeValueAsString(context));
        return response;
    }

    private static LocalReply.Decision readOnlyDecision(TravelAgent.Reply reply, ObjectNode draft) {
        return new LocalReply.Decision(reply.action().name(), reply.text(), draft, false, reply.missingFields(),
                List.of(), List.of(), null);
    }

    private void validateCityChoice(UUID conversationId, MessageInput.CitySelection selection) {
        if (selection == null) {
            return;
        }
        Message source = messages.findByIdAndConversation_Id(selection.assistantMessageId(), conversationId)
                .orElseThrow(ApiProblemException::notFound);
        if (source.getRole() != Message.Role.ASSISTANT || source.getContextSnapshot() == null) {
            throw ApiProblemException.notFound();
        }
        JsonNode choices = mapper.readTree(source.getContextSnapshot()).path("reply").path("cityChoices");
        for (JsonNode list : choices) {
            if (selection.role().equals(list.path("role").asString(""))) {
                for (JsonNode city : list.path("cities")) {
                    if (selection.cityId().equals(city.path("id").asString(""))) {
                        return;
                    }
                }
            }
        }
        throw ApiProblemException.notFound();
    }

    private JsonNode chooseSnapshot(TripActor actor, UUID conversationId, MessageInput.OptionRef selected) {
        var liveOption = access.findOption(actor, selected.searchId(), selected.optionId());
        if (liveOption.isPresent()
                && conversationId.equals(liveOption.get().getSearch().getConversation().getId())) {
            return history.snapshot(liveOption.get().getSearch());
        }
        // Видимая историческая карточка остаётся доступной в том же диалоге даже после очистки.
        JsonNode snapshot = history.findSnapshot(messages.findAllByConversation_IdOrderBySequenceAsc(conversationId),
                selected);
        if (snapshot == null) {
            throw ApiProblemException.notFound();
        }
        return snapshot;
    }

    private ObjectNode draft(Conversation conversation) {
        return conversation.getCriteriaDraft() == null ? mapper.createObjectNode()
                : (ObjectNode) mapper.readTree(conversation.getCriteriaDraft());
    }

    private JsonNode previousReply(RequestOwner owner, UUID conversationId, UUID key, MessageInput input) {
        return messages.findByConversation_IdAndRequestOwnerKindAndRequestOwnerIdAndRequestKey(
                conversationId, owner.kind(), owner.id(), key).map(previous -> {
                    if (!sameJson(mapper.readTree(previous.getRequestBody()), input.body())) {
                        throw new ApiProblemException(HttpStatus.CONFLICT,
                                new ApiProblem(ApiProblem.Code.IDEMPOTENCY_CONFLICT,
                                        "Ключ уже использован для другого запроса."));
                    }
                    return mapper.readTree(previous.getContextSnapshot()).get("reply");
                }).orElse(null);
    }

    private static boolean sameJson(JsonNode original, JsonNode retry) {
        return original.equals((left, right) -> left.isNumber() && right.isNumber()
                ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1, retry);
    }

    private static RequestOwner owner(TripActor actor) {
        return switch (actor) {
            case TripActor.Account user -> new RequestOwner("ACCOUNT", user.userId());
            case TripActor.Guest guest -> new RequestOwner("GUEST", guest.guestSessionId());
        };
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static Summary summary(Conversation conversation, Message last) {
        String text = last == null ? null : last.getText();
        if (text != null && text.codePointCount(0, text.length()) > 160) {
            text = text.substring(0, text.offsetByCodePoints(0, 160));
        }
        return new Summary(conversation.getId(), conversation.getTitle(), conversation.getCreatedAt(),
                conversation.getLastMessageAt(), text);
    }

    private static MessageInput.OptionRef selected(UUID searchId, UUID optionId) {
        return optionId == null ? null : new MessageInput.OptionRef(searchId, optionId);
    }

    private MessageView view(Message message) {
        return new MessageView(message.getId(), message.getSequence(), message.getRole(), message.getText(),
                message.getCreatedAt(), message.getSearchId(), selected(message.getSearchId(), message.getSelectedOptionId()),
                message.getContextSnapshot()==null ? null : mapper.readTree(message.getContextSnapshot()).get("tools"));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Summary(UUID id, String title, Instant createdAt, Instant lastMessageAt, String lastMessagePreview) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(Summary summary, JsonNode criteria, MessageInput.OptionRef selectedOption,
                  List<MessageView> messages, List<JsonNode> searches, UUID latestSearchId, JsonNode criteriaDraft) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MessageView(UUID id, int sequence, Message.Role role, String text, Instant createdAt, UUID searchId,
                       MessageInput.OptionRef selectedOption, JsonNode tools) {
    }

    private record RequestOwner(String kind, UUID id) {
    }
}
