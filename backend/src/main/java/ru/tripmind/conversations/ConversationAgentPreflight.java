package ru.tripmind.conversations;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import ru.tripmind.integration.location.DynamicLocationResolver;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.agent.AgentDecision;
import ru.tripmind.agent.AgentInput;
import ru.tripmind.agent.AgentFailure;
import ru.tripmind.agent.CriteriaPatch;
import ru.tripmind.agent.LiveTripExtractor;
import ru.tripmind.agent.TravelScope;
import ru.tripmind.identity.TripActor;
import ru.tripmind.integration.http.ProviderAttempt;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.place.PlaceDirectory.City;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile({"dev", "test"})
class ConversationAgentPreflight {
    record LiveCheck(CriteriaPatch patch, List<String> questions, boolean manual, boolean travel, boolean refused,
                     boolean dynamicLocations, Map<String, String> locationHints,
                     AgentDecision.DestinationRecommendation recommendation,
                     List<AgentDecision.DialogueQuestion> dialogueQuestions, Map<String,String> evidence, String recommendationText,
                     PendingRecommendation pendingRecommendation, boolean clearRecommendation, String conversationalText,
                     AgentDecision.DestinationIntent destinationIntent, AgentDecision.DialogueMode dialogueMode, Set<String> rejectedFields) {
        LiveCheck(CriteriaPatch patch, List<String> questions, boolean manual) {
            this(patch, questions, manual, false, false);
        }
        LiveCheck(CriteriaPatch patch, List<String> questions, boolean manual, boolean travel, boolean refused) {
            this(patch, questions, manual, travel, refused, false, Map.of(), null, List.of(), Map.of(), null,
                    null, false, null, null, null, Set.of());
        }
        LiveCheck(CriteriaPatch patch, Map<String,String> evidence) {
            this(patch,List.of(),false,true,false,false,Map.of(),null,List.of(),evidence,null,null,false,null,null,null,Set.of());
        }
        static final LiveCheck EXCURSION = new LiveCheck(null,List.of(),false,true,false);
        static final LiveCheck LOCAL = new LiveCheck(null, List.of(), false);
        static final LiveCheck VERIFIED = LOCAL;
        static final LiveCheck MANUAL = new LiveCheck(null, List.of(), true);
    }
    private static final int STRIPES = 64;
    private static final TravelScope SCOPE = new TravelScope();
    private static final Pattern NEW_ROUTE = Pattern.compile("(?iu)^\\s*(?:из|from)\\s+[^,;.!?\\n]{1,120}?"
            + "\\s+(?:в|to)\\s+[^,;.!?\\n]{1,120}");
    static final Set<String> SAFE_INTERESTS = Set.of("история", "музеи", "прогулки", "гастрономия", "архитектура", "пляж", "спокойный темп");
    private static final BigDecimal MAX_OUTBOUND_BUDGET = new BigDecimal("999999999");

    private final ObjectProvider<LiveTripExtractor> client;
    private final ObjectProvider<DynamicLocationResolver> locationResolver;
    private final ConversationService service;
    private final LocalReply replies;
    private final PlaceDirectory places;
    private final JsonMapper mapper;
    private final Object[] stripes = new Object[STRIPES];

    ConversationAgentPreflight(ObjectProvider<LiveTripExtractor> client, ConversationService service,
                               LocalReply replies, PlaceDirectory places, JsonMapper mapper) {
        this(client, null, service, replies, places, mapper);
    }

    @Autowired
    ConversationAgentPreflight(ObjectProvider<LiveTripExtractor> client,
                               ObjectProvider<DynamicLocationResolver> locationResolver, ConversationService service,
                               LocalReply replies, PlaceDirectory places, JsonMapper mapper) {
        this.client = client;
        this.locationResolver = locationResolver;
        this.service = service;
        this.replies = replies;
        this.places = places;
        this.mapper = mapper;
        for (int i = 0; i < stripes.length; i++) stripes[i] = new Object();
    }

    JsonNode post(TripActor actor, UUID conversationId, UUID key, MessageInput input) {
        var live = client.getIfAvailable();
        var resolver = locationResolver == null ? null : locationResolver.getIfAvailable();
        if (live == null && resolver == null) return service.post(actor, conversationId, key, input, LiveCheck.LOCAL);
        // Один экземпляр приложения. Полосы ограничены и не содержат кэша результатов.
        // Повтор/конфликт ждёт исходную реплику, но не держит PostgreSQL lock во время I/O.
        synchronized (stripes[conversationId.hashCode() & (STRIPES - 1)]) {
            var seen = service.preflight(actor, conversationId, key, input);
            var screened = SCOPE.screen(input.text(), replies.isCity(input.text()) || input.form() != null || input.city() != null || input.option() != null,
                    seen.hasHistory());
            if (live != null && live.conversational() && screened.intent()==TravelScope.Intent.COMPARE
                    && input.option()==null && !seen.cardComparison())
                screened = new TravelScope.Screen(TravelScope.Intent.FORWARD,input.text());
            // Для прогулки по уже выбранному городу не просим модель повторно извлечь даты и бюджет.
            if (!seen.replay() && live!=null && live.conversational() && input.form()==null && input.city()==null
                    && screened.intent()!=TravelScope.Intent.REFUSE && safeText(input.text())
                    && seen.draft().has("destinationCityId") && !seen.draft().has("unresolvedFields")
                    && ru.tripmind.agent.tools.ToolRegistry.excursion(input.text())
                    && !input.text().toLowerCase(Locale.ROOT).matches("(?s).*(?:бюджет|вылет|летим|билет|отел|квартир|переезд|поменяй|перенеси|вместо).*")
                    && places.allCities().stream().noneMatch(c->!c.id().equals(seen.draft().path("destinationCityId").asString())
                            && places.mentions(input.text(),c)))
                return service.post(actor,conversationId,key,input,LiveCheck.EXCURSION);
            var check = seen.replay() || live == null
                    || PendingRecommendation.read(seen.draft()) != null && DialogueSemantics.retryVerification(input.text())
                    ? LiveCheck.LOCAL : live.conversational()
                    ? extract(live, screened, input, seen.draft(), seen.context()) : assess(live, screened, input);
            if (!seen.replay() && resolver != null) check = resolveLocations(resolver, screened, input, seen.draft(), check);
            else if (check.recommendation() != null) ProviderAttempt.GIGACHAT_RECOMMENDATION_BLOCKED.record();
            return service.post(actor, conversationId, key, input, check);
        }
    }

    LiveCheck resolveLocations(DynamicLocationResolver resolver, TravelScope.Screen scope,
                               MessageInput input, JsonNode previous, LiveCheck check) {
        if (check.manual() || check.dialogueMode() == AgentDecision.DialogueMode.ADVICE) return check;
        var priorPending = PendingRecommendation.read(previous);
        boolean retry = priorPending != null && DialogueSemantics.retryVerification(input.text());
        if ((scope.intent() != TravelScope.Intent.FORWARD && scope.intent() != TravelScope.Intent.ASK_PURPOSE)
                || check.refused() && !retry || input.city() != null || input.option() != null || !safeText(input.text())
                || TransactionSynchronizationManager.isActualTransactionActive()
                || ReplanDialogue.requested(input.text())) {
            if (check.recommendation() != null) ProviderAttempt.GIGACHAT_RECOMMENDATION_BLOCKED.record();
            return check;
        }
        var geoInput = scope.intent() == TravelScope.Intent.FORWARD
                ? new MessageInput(scope.travelText(), input.form(), input.option(), input.city(), input.body()) : input;
        var rejected = new LinkedHashSet<>(check.rejectedFields());
        rejected.removeIf(field -> replies.sameStoredField(previous,check.patch(),field));
        var explicit = new LinkedHashMap<>(GeographicHints.from(geoInput, previous, check.patch(), GeographicHints.TravelScopeIntent.ALLOWED));
        if (rejected.contains("originText") || rejected.contains("originCityId")) explicit.remove("origin");
        if (rejected.contains("destinationText") || rejected.contains("destinationCityId") || rejected.contains("destinationIntent")) explicit.remove("destination");
        boolean clearPending = check.destinationIntent() == AgentDecision.DestinationIntent.DECLINE
                && groundedIntent(input.text(),check.evidence());
        if (check.destinationIntent() == AgentDecision.DestinationIntent.DECLINE
                || check.destinationIntent() == AgentDecision.DestinationIntent.KEEP
                    && !(priorPending==null && !previous.has("destinationCityId")
                        && DynamicLocationResolver.isCityStateHint(explicit.get("destination"))
                        && replies.sameStoredField(previous,check.patch(),"destinationText"))) explicit.remove("destination");
        if (priorPending != null && explicit.containsKey("destination")) {
            String name = explicit.get("destination");
            if (sameName(name, priorPending.city())) {
                explicit.remove("destination");
                retry = true;
            } else if (DynamicLocationResolver.countryCodeForHint(name).filter(priorPending.countryCode()::equals).isPresent()) {
                // Repeating the same country does not cancel the proposed city.
                explicit.remove("destination");
            } // Candidate replacement is deferred until the new place validates.
        }
        var hints = new LinkedHashMap<String, String>();
        String recommendationText = null;
        int attempts = 0;
        PendingRecommendation cityStatePending = null;
        var processed = new LinkedHashSet<String>();
        for (var entry : explicit.entrySet()) {
            String role = entry.getKey(), rawHint = entry.getValue();
            String hint = DynamicLocationResolver.canonicalCountry(rawHint).orElse(rawHint);
            String key = hint.toLowerCase(Locale.ROOT);
            String expected = check.destinationIntent() == AgentDecision.DestinationIntent.CHANGE && role.equals("destination") ? null
                    : DynamicLocationResolver.countryCodeForHint(hint).isEmpty()
                        ? places.countryCode(previous.path(role + "Text").asString("")).orElse(null) : null;
            var existing = places.resolve(hint);
            boolean cityState = DynamicLocationResolver.isCityStateHint(hint);
            boolean known = existing.match() != PlaceDirectory.Match.UNKNOWN
                    && (expected == null || existing.directCity().filter(city -> expected.equals(city.countryCode())).isPresent()
                        || places.countryCode(hint).filter(expected::equals).isPresent());
            if (cityState && existing.directCity().isEmpty()) known=false;
            if (!known && (cityState || !key.equals(previous.path(role + "Text").asString("").toLowerCase(Locale.ROOT)))
                    && processed.add(key) && attempts < 2) {
                attempts++;
                try {
                    var attempt = cityState ? resolver.verify(hint,role.equals("origin"),
                            DynamicLocationResolver.countryCodeForHint(hint).orElse(null)) : null;
                    var result = cityState ? attempt == null ? null : attempt.resolution() : resolver.resolve(hint, role.equals("origin"), expected);
                    if (cityState && role.equals("destination") && (result==null || result.cities().isEmpty())
                            && (!previous.has("destinationText") && !previous.has("destinationCityId")
                                || replies.sameStoredField(previous,check.patch(),"destinationText"))) {
                        var code=DynamicLocationResolver.countryCodeForHint(hint).orElseThrow();
                        var failure=attempt==null || attempt.failure()==null ? DynamicLocationResolver.FailureReason.GEO_NO_MATCH : attempt.failure();
                        cityStatePending=new PendingRecommendation(hint,"",code,failure,1);
                    }
                    if (result != null) {
                        if (result.cities().size() == 1) { hint = result.cities().getFirst().name(); known = true; }
                        else if (result.countryName() != null) { hint = result.countryName(); known = true; }
                    }
                } catch (RuntimeException unavailable) {
                    if (cityState && role.equals("destination") && (!previous.has("destinationText") && !previous.has("destinationCityId")
                            || replies.sameStoredField(previous,check.patch(),"destinationText")))
                        cityStatePending=new PendingRecommendation(hint,"",DynamicLocationResolver.countryCodeForHint(hint).orElseThrow(),
                                DynamicLocationResolver.FailureReason.GEO_UNAVAILABLE,1);
                }
            }
            if (!known && !(role.equals("destination") && cityStatePending!=null) && check.patch()!=null && (previous.has(role+"Text") || previous.has(role+"CityId"))) {
                // A failed new suggestion cannot destroy a previously established place or pending recommendation.
                rejected.add(role+"CityId");
                continue;
            }
            hints.put(role, hint);
            if (known && priorPending!=null && role.equals("destination")) clearPending=true;
        }
        if (check.patch()!=null) {
            if (check.patch().originText()!=null && !explicit.containsKey("origin") && !hints.containsKey("origin")
                    && !replies.sameStoredField(previous,check.patch(),"originText")
                    && LocalReply.validEvidence(check.evidence(),"originText",input.text())) rejected.add("originCityId");
            if (check.patch().destinationText()!=null && !explicit.containsKey("destination") && priorPending==null
                    && check.destinationIntent()!=AgentDecision.DestinationIntent.KEEP
                    && check.destinationIntent()!=AgentDecision.DestinationIntent.DECLINE
                    && !replies.sameStoredField(previous,check.patch(),"destinationText")
                    && LocalReply.validEvidence(check.evidence(),"destinationText",input.text())) rejected.add("destinationCityId");
        }
        boolean recommendationAllowed = false;
        PendingRecommendation pending = cityStatePending != null ? cityStatePending : clearPending ? null : priorPending;
        String candidate = null, reason = null, countryCode = null;
        int previousAttempts = 0;
        if (retry && pending != null && pending.mayRetry() && attempts < 2) {
            candidate = pending.city(); reason = pending.reason(); countryCode = pending.countryCode();
            previousAttempts = pending.attempts();
        } else if (cityStatePending==null && check.recommendation() != null && !rejected.contains("destinationRecommendation") && !rejected.contains("destinationText") && priorPending == null
                && (check.destinationIntent() == null ? acceptedDelegation(input.text(),check.evidence())
                    : check.destinationIntent() == AgentDecision.DestinationIntent.DELEGATE
                        && groundedIntent(input.text(),check.evidence()) && !DialogueSemantics.declinedDelegation(input.text()))
                && !previous.has("destinationCityId")) {
            String named = hints.get("destination");
            // First-turn delegation is valid if the same turn explicitly established a country,
            // never if the user already named a specific city.
            var country = named == null ? places.countryCode(previous.path("destinationText").asString(""))
                    : places.countryCode(hints.getOrDefault("destination",named));
            String cityName = check.recommendation().city();
            if (country.isPresent() && DialogueSemantics.namesOnly(cityName)
                    && (DynamicLocationResolver.countryCodeForHint(cityName).isEmpty() || DynamicLocationResolver.isCityStateHint(cityName))) {
                candidate = cityName; countryCode = country.orElseThrow();
                reason = safeReason(check.recommendation().reason()) ? check.recommendation().reason().strip() : "";
            }
        }
        if (candidate != null) {
            recommendationAllowed = true;
            String expectedCountry = countryCode;
            var verified = places.resolve(candidate).directCity().filter(city -> city.countryCode().equals(expectedCountry));
            DynamicLocationResolver.FailureReason failure = DynamicLocationResolver.FailureReason.GEO_UNAVAILABLE;
            var knownCandidate = places.resolve(candidate).directCity();
            if (knownCandidate.isPresent() && !expectedCountry.equals(knownCandidate.orElseThrow().countryCode())) {
                failure = DynamicLocationResolver.FailureReason.GEO_COUNTRY_MISMATCH;
            } else if (verified.isEmpty() && attempts < 2) {
                previousAttempts++;
                try {
                    var result = resolver.verify(candidate, false, expectedCountry);
                    if (result != null && result.resolution() != null && result.resolution().cities().size() == 1
                            && expectedCountry.equals(result.resolution().countryCode())
                            && expectedCountry.equals(result.resolution().cities().getFirst().countryCode())) {
                        verified = java.util.Optional.of(result.resolution().cities().getFirst());
                    } else if (result != null && result.failure() != null) failure = result.failure();
                } catch (RuntimeException unavailable) { /* fixed safe failure enum only */ }
            }
            if (verified.isPresent()) {
                hints.put("destination", verified.orElseThrow().name());
                recommendationText = (retry ? "Удалось подтвердить город " : "Предлагаю ") + verified.orElseThrow().name()
                        + (reason != null && !reason.isBlank() ? ": " + reason.strip().replaceFirst("[.!?]+$", "") + "." : ".");
                pending = null;
                clearPending = true;
            } else if (failure == DynamicLocationResolver.FailureReason.GEO_COUNTRY_MISMATCH
                    || failure == DynamicLocationResolver.FailureReason.INVALID_HINT) {
                pending = retry && priorPending != null
                        ? new PendingRecommendation(candidate,reason == null ? "" : reason,expectedCountry,failure,previousAttempts) : priorPending;
                clearPending = false;
                rejected.add("destinationRecommendation");
                recommendationText = "Не удалось подтвердить предложенный город в выбранной стране. Остальные условия сохранены.";
            } else {
                pending = new PendingRecommendation(candidate,reason == null ? "" : reason,expectedCountry,failure,previousAttempts);
            }
        }
        if (check.recommendation() != null || retry) {
            if (recommendationText != null && !rejected.contains("destinationCityId") && !rejected.contains("destinationRecommendation")) ProviderAttempt.GIGACHAT_RECOMMENDATION_VERIFIED.record();
            else if (recommendationAllowed) ProviderAttempt.GIGACHAT_RECOMMENDATION_UNVERIFIED.record();
            else { ProviderAttempt.GIGACHAT_RECOMMENDATION_BLOCKED.record();
                if (check.recommendation()!=null && check.destinationIntent()==AgentDecision.DestinationIntent.DELEGATE) rejected.add("destinationRecommendation");
            }
        }
        return new LiveCheck(check.patch(), check.questions(), check.manual(), check.travel() || !hints.isEmpty() || pending != null || retry,
                check.refused() && !retry, true, Map.copyOf(hints), check.recommendation(),
                check.dialogueQuestions(), check.evidence(), recommendationText,pending,clearPending,check.conversationalText(),check.destinationIntent(),check.dialogueMode(),Set.copyOf(rejected));
    }

    private static boolean sameName(String a,String b) {
        return a.strip().equalsIgnoreCase(b.strip()) || GeographicHints.equivalentDeclension(a,b);
    }
    private static boolean groundedIntent(String current, Map<String,String> evidence) {
        String span = evidence.getOrDefault("destinationIntent", evidence.get("destinationRecommendation"));
        return span != null && !span.isBlank() && current.toLowerCase(Locale.ROOT).contains(span.strip().toLowerCase(Locale.ROOT));
    }
    static boolean acceptedDelegation(String current, Map<String,String> evidence) {
        String span = evidence.get("destinationRecommendation");
        return !DialogueSemantics.declinedDelegation(current) && (DialogueSemantics.delegated(current)
                || span != null && !span.isBlank()
                && current.toLowerCase(Locale.ROOT).contains(span.strip().toLowerCase(Locale.ROOT)));
    }

    LiveCheck extract(LiveTripExtractor remote, TravelScope.Screen scope, MessageInput input, JsonNode previous) {
        return extract(remote, scope, input, previous, replies.safeDialogueContext(previous));
    }

    LiveCheck extract(LiveTripExtractor remote, TravelScope.Screen scope, MessageInput input, JsonNode previous,
                      List<AgentInput.PriorMessage> context) {
        // Никаких вызовов для кнопок, карточек, повторов и посторонних тем.
        if ((scope.intent() != TravelScope.Intent.FORWARD && scope.intent() != TravelScope.Intent.ASK_PURPOSE)
                || input.city() != null || input.form() != null || input.option() != null
                || ReplanDialogue.requested(scope.travelText())
                || TransactionSynchronizationManager.isActualTransactionActive()) return LiveCheck.LOCAL;
        String text = scope.intent() == TravelScope.Intent.ASK_PURPOSE ? input.text() : scope.travelText();
        if (!safeText(text))
            return LiveCheck.LOCAL;
        boolean delegatedDestination = requestedRecommendation(text, previous);
        try {
            ProviderAttempt.GIGACHAT_DIALOG.record();
            var actualContext = recommendationContext(context, text, previous);
            var pending = PendingRecommendation.read(previous);
            var pendingContext = pending == null ? null : new AgentInput.RecommendationContext(
                    new Locale.Builder().setRegion(pending.countryCode()).build().getDisplayCountry(Locale.forLanguageTag("ru")),
                    pending.city(), AgentInput.RecommendationStatus.UNVERIFIED);
            var decision = remote.decide(new AgentInput(text, null, filtered(previous, true), null, actualContext, null, null,pendingContext,replies.referenceDate()));
            if (decision instanceof AgentDecision.ChangeCriteria change) {
                ProviderAttempt.GIGACHAT_RESULT_VERIFIED.record();
                if (change.destinationRecommendation() != null) ProviderAttempt.GIGACHAT_RECOMMENDATION_PRESENT.record();
                else if (delegatedDestination) ProviderAttempt.GIGACHAT_RECOMMENDATION_ABSENT.record();
                return new LiveCheck(change.criteriaPatch(), change.questions(), false, true, false, false, Map.of(),
                        change.destinationRecommendation(), change.dialogueQuestions(), change.evidence(), null,null,false,change.conversationalText(),change.destinationIntent(),change.dialogueMode(),change.rejectedFields());
            }
            if (delegatedDestination) ProviderAttempt.GIGACHAT_RECOMMENDATION_ABSENT.record();
            if (decision instanceof AgentDecision.Refuse) {
                return new LiveCheck(null, List.of(), false, false, true);
            }
        } catch (AgentFailure failure) {
            failureMarker(failure.kind()).record();
        } catch (RuntimeException invalid) {
            ProviderAttempt.GIGACHAT_RESULT_UNEXPECTED.record();
        }
        return new LiveCheck(null,List.of(),true,true,false,false,Map.of(),null,List.of(),Map.of(),null,null,false,
                "Не удалось получить ответ модели. Повторите сообщение или укажите условия в ручной форме; сохранённые данные не изменены.",null,null,Set.of());
    }

    private boolean requestedRecommendation(String text, JsonNode previous) {
        return DialogueSemantics.delegated(text) && !previous.has("destinationCityId")
                && places.countryCode(previous.path("destinationText").asString("")).isPresent();
    }

    List<AgentInput.PriorMessage> recommendationContext(List<AgentInput.PriorMessage> context, String text, JsonNode previous) {
        if (!requestedRecommendation(text, previous)) return context;
        var iso = places.countryCode(previous.path("destinationText").asString("")).orElseThrow();
        // Country is taken from the verified ISO code, not from a model guess or raw past user text.
        String country = new Locale.Builder().setRegion(iso).build().getDisplayCountry(Locale.forLanguageTag("ru"));
        if (country.isBlank() || !DialogueSemantics.namesOnly(country)) return context;
        var result = new ArrayList<AgentInput.PriorMessage>(context.subList(Math.max(0, context.size()-15), context.size()));
        result.add(new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT,
                "Сервер подтвердил намерение в текущей реплике пользователя: он поручил выбрать конкретный город "
                + "в стране «" + country + "» (" + iso + "). Это не запрос уточнения города. "
                + "Верни непустой destinationRecommendation с одним городом этой страны и краткой причиной выбора. "
                + "Не подменяй рекомендацию полем destinationText, не обещай цены, наличие билетов или бронирование. "
                + "Сервер географически проверит рекомендацию и предложит условия пользователю на подтверждение."));
        return List.copyOf(result);
    }

    private LiveCheck assess(LiveTripExtractor remote, TravelScope.Screen scope, MessageInput input) {
        if (scope.intent() != TravelScope.Intent.FORWARD || input.city() != null || input.option() != null
                || ReplanDialogue.requested(scope.travelText()) || !NEW_ROUTE.matcher(scope.travelText()).find()) {
            return LiveCheck.LOCAL;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return LiveCheck.MANUAL;
        }
        var snapshot = replies.answer(new MessageInput(scope.travelText(), input.form(), null, null, input.body()),
                mapper.createObjectNode());
        var draft = snapshot.proposedCriteria();
        if (draft == null || !"PROPOSE_SEARCH".equals(snapshot.action())) return LiveCheck.LOCAL;
        boolean attempted = false;
        try {
            var allowed = filtered(draft);
            if (allowed.originCityId() == null || allowed.destinationCityId() == null || allowed.outboundDate() == null
                    || allowed.returnDate() == null || allowed.adults() == null || allowed.budget() == null) {
                return LiveCheck.MANUAL;
            }
            var origin = places.find(allowed.originCityId()).orElseThrow();
            var destination = places.find(allowed.destinationCityId()).orElseThrow();
            // Типизированный черновик очищен: нет произвольного пользовательского текста, профиля,
            // ID диалога, сырых подсказок городов, прошлого черновика, истории или карточек.
            attempted = true;
            ProviderAttempt.GIGACHAT_DIALOG.record();
            var result = remote.decide(new AgentInput("Проверь готовый черновик поездки.", allowed,
                    null, null, List.of(), List.of(), List.of(city(origin), city(destination))));
            var patch = switch (result) {
                case AgentDecision.ChangeCriteria change -> change.criteriaPatch();
                case AgentDecision.ProposeSearch proposal -> proposal.replan() == null ? proposal.criteriaPatch() : null;
                default -> null;
            };
            if (agrees(allowed, patch)) {
                ProviderAttempt.GIGACHAT_RESULT_VERIFIED.record();
                return LiveCheck.VERIFIED;
            }
            if (ProviderAttempt.enabled()) semanticMismatches(allowed, result, patch).forEach(ProviderAttempt::record);
            return LiveCheck.MANUAL;
        } catch (AgentFailure failure) {
            if (attempted) failureMarker(failure.kind()).record();
            return LiveCheck.MANUAL;
        } catch (RuntimeException ignored) {
            if (attempted) ProviderAttempt.GIGACHAT_RESULT_UNEXPECTED.record();
            // Ни диагностические строки модели, ни исключение транспорта не выходят наружу.
            return LiveCheck.MANUAL;
        }
    }

    private CriteriaPatch filtered(JsonNode node) { return filtered(node, false); }

    private CriteriaPatch filtered(JsonNode node, boolean dialogue) {
        String origin = knownCity(node.path("originCityId").asString(""));
        String destination = knownCity(node.path("destinationCityId").asString(""));
        var out = day(node.path("outboundDate").asString(""));
        var back = day(node.path("returnDate").asString(""));
        int adults = node.path("adults").asInt(-1);
        var budget = node.path("budget");
        var amount = budget.path("amount");
        String currency = budget.path("currency").asString("");
        CriteriaPatch.Money money = null;
        if (amount.isNumber() && currency.matches("[A-Z]{3}") && amount.decimalValue().signum() > 0
                && amount.decimalValue().compareTo(MAX_OUTBOUND_BUDGET) <= 0
                && amount.decimalValue().stripTrailingZeros().scale() <= 2) {
            money = new CriteriaPatch.Money(amount.decimalValue(), currency);
        }
        var stays = new ArrayList<CriteriaPatch.StayType>();
        node.path("stayTypes").forEach(value -> {
            if ("HOTEL".equals(value.asString(""))) stays.add(CriteriaPatch.StayType.HOTEL);
            if ("APARTMENT".equals(value.asString(""))) stays.add(CriteriaPatch.StayType.APARTMENT);
        });
        var interests = new LinkedHashSet<String>();
        node.path("interests").forEach(value -> {
            String category = value.asString("");
            if (SAFE_INTERESTS.contains(category)) interests.add(category);
        });
        return new CriteriaPatch(origin, destination, out, back, adults > 0 && adults <= 99 ? adults : null, money,
                stays.isEmpty() ? null : List.copyOf(stays), interests.isEmpty() ? null : List.copyOf(interests),
                dialogue ? safePlaceHint(node, "originText") : null,
                dialogue ? safePlaceHint(node, "destinationText") : null,
                node.has("durationNights") ? node.path("durationNights").asInt() : null);
    }

    private String safePlaceHint(JsonNode node, String field) {
        String hint = node.path(field).asString("");
        return hint.length() <= 80 && hint.matches("(?U)[\\p{L} -]+")
                && places.resolve(hint).match() != PlaceDirectory.Match.UNKNOWN ? hint : null;
    }

    private static boolean safeReason(String raw) {
        return raw != null && raw.length() <= 180 && safeText(raw)
                && !raw.matches("(?isu).*(?:\\d|[₽$€]|\\bцен(?:а|ы|у|е|ой|ами|ах|ник\\p{L}*)\\b|стоим\\p{L}*|заброниров\\p{L}*|гарантир\\p{L}*|наш[её]л).*");
    }

    static boolean safeText(String text) {
        return text.length() <= 1200 && !text.matches("(?isu).*(?:@|https?://|\\+?\\d[\\d ()-]{9,}\\d"
                + "|парол\\p{L}*|токен\\p{L}*|api[ _-]?key|authorization|bearer|паспорт\\p{L}*"
                + "|снилс|банковск\\p{L}*\\s+карт\\p{L}*|номер\\s+телефон\\p{L}*|телефон\\s*[:=]"
                + "|меня\\s+зовут|мо[её]\\s+имя|фамили[яю]\\s*[:=]|адрес\\s*[:=]|улиц\\p{L}*\\s+[^,;]+\\d|(?:sk-|ghp_|AIza)[A-Za-z0-9_\\-]{12,}"
                + "|\\b[A-Za-z0-9_+/=-]{28,}\\b).*");
    }

    private String knownCity(String id) {
        return places.find(id).map(City::id).orElse(null);
    }

    private static LocalDate day(String value) {
        if (!value.matches("20[0-9]{2}-[0-9]{2}-[0-9]{2}")) return null;
        return LocalDate.parse(value);
    }

    private static AgentInput.CityCandidate city(City city) {
        return new AgentInput.CityCandidate(city.id(), city.name(), city.countryCode(), city.timeZone(), city.airportCodes());
    }

    static ProviderAttempt failureMarker(AgentFailure.Kind kind) {
        return switch (kind) {
            case INVALID_FORMAT -> ProviderAttempt.GIGACHAT_RESULT_FORMAT;
            case TIMEOUT -> ProviderAttempt.GIGACHAT_RESULT_TIMEOUT;
            case PROVIDER_UNAVAILABLE -> ProviderAttempt.GIGACHAT_RESULT_UNAVAILABLE;
            case TRANSPORT -> ProviderAttempt.GIGACHAT_RESULT_TRANSPORT;
            case CREDENTIALS_UNAVAILABLE -> ProviderAttempt.GIGACHAT_RESULT_CREDENTIALS;
            case AUTH_REJECTED -> ProviderAttempt.GIGACHAT_RESULT_AUTH_REJECTED;
        };
    }

    static List<ProviderAttempt> semanticMismatches(CriteriaPatch expected, AgentDecision result, CriteriaPatch patch) {
        if (result instanceof AgentDecision.ProposeSearch proposal && proposal.replan() != null) {
            return List.of(ProviderAttempt.GIGACHAT_RESULT_REPLAN);
        }
        if (!(result instanceof AgentDecision.ProposeSearch || result instanceof AgentDecision.ChangeCriteria)) {
            return List.of(ProviderAttempt.GIGACHAT_RESULT_ACTION);
        }
        if (patch == null) return List.of(ProviderAttempt.GIGACHAT_RESULT_PATCH);
        var markers = new ArrayList<ProviderAttempt>();
        if (!expected.originCityId().equals(patch.originCityId())) markers.add(ProviderAttempt.GIGACHAT_RESULT_ORIGIN);
        if (!expected.destinationCityId().equals(patch.destinationCityId())) markers.add(ProviderAttempt.GIGACHAT_RESULT_DESTINATION);
        if (!expected.outboundDate().equals(patch.outboundDate())) markers.add(ProviderAttempt.GIGACHAT_RESULT_OUTBOUND);
        if (!expected.returnDate().equals(patch.returnDate())) markers.add(ProviderAttempt.GIGACHAT_RESULT_RETURN);
        if (!expected.adults().equals(patch.adults())) markers.add(ProviderAttempt.GIGACHAT_RESULT_ADULTS);
        if (patch.budget() == null || !expected.budget().currency().equals(patch.budget().currency())) {
            markers.add(ProviderAttempt.GIGACHAT_RESULT_BUDGET_CURRENCY);
        }
        if (patch.budget() == null || patch.budget().amount() == null
                || expected.budget().amount().compareTo(patch.budget().amount()) != 0) {
            markers.add(ProviderAttempt.GIGACHAT_RESULT_BUDGET_AMOUNT);
        }
        if (patch.originText() != null) markers.add(ProviderAttempt.GIGACHAT_RESULT_ORIGIN_TEXT);
        if (patch.destinationText() != null) markers.add(ProviderAttempt.GIGACHAT_RESULT_DESTINATION_TEXT);
        if (patch.durationNights() != null) markers.add(ProviderAttempt.GIGACHAT_RESULT_DURATION);
        if (patch.stayTypes() != null && !set(expected.stayTypes()).equals(set(patch.stayTypes()))) {
            markers.add(ProviderAttempt.GIGACHAT_RESULT_STAY_TYPES);
        }
        if (!set(expected.interests()).equals(set(patch.interests()))) markers.add(ProviderAttempt.GIGACHAT_RESULT_INTERESTS);
        return markers;
    }

    private static boolean agrees(CriteriaPatch expected, CriteriaPatch patch) {
        return patch != null && expected.originCityId().equals(patch.originCityId())
                && expected.destinationCityId().equals(patch.destinationCityId())
                && expected.outboundDate().equals(patch.outboundDate()) && expected.returnDate().equals(patch.returnDate())
                && expected.adults().equals(patch.adults()) && patch.budget() != null
                && expected.budget().currency().equals(patch.budget().currency()) && patch.budget().amount() != null
                && expected.budget().amount().compareTo(patch.budget().amount()) == 0
                && patch.originText() == null && patch.destinationText() == null && patch.durationNights() == null
                && (patch.stayTypes() == null || set(expected.stayTypes()).equals(set(patch.stayTypes())))
                && set(expected.interests()).equals(set(patch.interests()));
    }

    private static <T> Set<T> set(List<T> values) {
        return values == null ? Set.of() : Set.copyOf(values);
    }
}
