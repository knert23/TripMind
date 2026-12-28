package ru.tripmind.conversations;

import org.springframework.stereotype.Component;
import ru.tripmind.agent.TripCriteriaMerge;
import ru.tripmind.agent.AgentDecision;
import ru.tripmind.agent.AgentInput;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import ru.tripmind.agent.CriteriaPatch;
import ru.tripmind.agent.GigaChatAiClient;
import ru.tripmind.agent.TripTextAiClient;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.integration.http.ProviderAttempt;
import ru.tripmind.planning.place.PlaceDirectory.City;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Детерминированный адаптер первого сценария. Не вызывает модель, поиск или провайдеров. */
@Component
class LocalReply {
    static final String UNRESOLVED_FIELD = "unresolvedFields";
    private static final List<String> REQUIRED = List.of("originCityId", "destinationCityId",
            "outboundDate", "returnDate", "adults", "budget", "stayTypes");
    private static final Pattern ROUTE = Pattern.compile(
            "(?U)(?:^|\\s)(?:из|from)\\s+([^,;.!?\\n]+?)\\s+(?:в|во|to)\\s+([^,;.!?\\n]+)");
    private static final Pattern TO_PLACE = Pattern.compile(
            "(?U)(?:^|\\s)(?:в|во|to)\\s+(\\p{L}[^,;.!?\\n]*)");
    private final TripTextAiClient textCriteria = new TripTextAiClient();
    private final Clock clock;
    private final JsonMapper mapper;
    private final PlaceDirectory places;

    @Autowired
    LocalReply(JsonMapper mapper, PlaceDirectory places) { this(mapper, places, Clock.systemDefaultZone()); }

    LocalReply(JsonMapper mapper, PlaceDirectory places, Clock clock) {
        this.mapper = mapper;
        this.places = places;
        this.clock = clock;
    }

    LocalDate referenceDate() { return LocalDate.now(clock); }

    boolean isCity(String text) {
        return places.resolve(text).match() != PlaceDirectory.Match.UNKNOWN;
    }

    Decision answer(MessageInput input, ObjectNode previous) {
        return answer(input, previous, ConversationAgentPreflight.LiveCheck.LOCAL);
    }

    Decision answer(MessageInput input, ObjectNode previous, ConversationAgentPreflight.LiveCheck liveCheck) {
        if (liveCheck.manual()) {
            return new Decision("MANUAL_MODE", liveCheck.conversationalText() == null
                    ? "Не удалось подтвердить условия через ИИ. Укажите их в ручной форме." : liveCheck.conversationalText(),
                    previous, false, List.of(), List.of(), List.of(), null);
        }
        String text = input.text().strip().toLowerCase(Locale.ROOT);
        if (liveCheck.dialogueMode() == AgentDecision.DialogueMode.ADVICE) {
            String natural = safeAcknowledgment(liveCheck.conversationalText());
            return new Decision("CLARIFY",natural == null ? "Не удалось получить корректный ответ модели. Переформулируйте вопрос." : natural,previous,false,List.of(),List.of(),List.of(),null);
        }
        if (text.matches("(?s)^(?:напиши|напишите|создай|сгенерируй|write|generate)\\s+.{0,30}"
                + "(?:код|программ|скрипт|code|program|script).*")) {
            return new Decision("REFUSE", "Я помогаю только планировать путешествия.", previous, false,
                    List.of(), List.of(), List.of(), null);
        }

        ObjectNode draft = previous.deepCopy();
        if (input.form() != null) {
            refreshHint(draft, input.form(), "originText", "originCityId");
            refreshHint(draft, input.form(), "destinationText", "destinationCityId");
            input.form().properties().forEach(field -> draft.set(field.getKey(), field.getValue()));
        }
        Set<String> conflicts = new LinkedHashSet<>();
        Set<String> accepted = new LinkedHashSet<>();
        Set<String> unresolved = unresolvedFields(previous);
        for (String field : liveCheck.rejectedFields()) {
            String target = criterionField(field);
            if (sameStoredField(previous,liveCheck.patch(),field)) continue;
            conflicts.add(target);
        }
        if (input.form()!=null) {
            input.form().propertyNames().forEach(field -> accepted.add(switch(field) {
                case "originText" -> "originCityId";
                case "destinationText" -> "destinationCityId";
                default -> field;
            }));
        }
        boolean modelTurn = liveCheck.patch() != null && input.form() == null && input.city() == null;
        if (modelTurn) {
            var mentioned = GeographicHints.fromModel(input.text(),liveCheck.patch());
            for (String role : List.of("origin","destination")) {
                if (mentioned.containsKey(role) && sameStoredField(previous,liveCheck.patch(),role+"Text")
                        && validEvidence(liveCheck.evidence(),role+"Text",text))
                    accepted.add(role+"CityId");
            }
        }
        var route = ROUTE.matcher(text);
        // Роль города берём из проверенной кнопки, а не из её подписи.
        if (!modelTurn && input.city() == null && route.find()) {
            if (input.form() == null) {
                draft.remove("originCityId");
                draft.remove("destinationCityId");
                draft.remove("originText");
                draft.remove("destinationText");
            }
            mergePhrase(draft, "originText", "originCityId", route.group(1), conflicts);
            mergePhrase(draft, "destinationText", "destinationCityId", route.group(2), conflicts);
        } else if (!modelTurn && input.city() == null) {
            var to = TO_PLACE.matcher(text);
            if (to.find()) {
                String phrase = to.group(1);
                // Не переопределяем направление случайным «в городе» у уже заполненного диалога.
                if (!sameKnownCountry(draft, "destination", phrase)
                        && (!draft.has("destinationCityId") || places.leadingAlias(phrase).isPresent())) {
                    if (input.form() == null && places.leadingAlias(phrase).isPresent()) {
                        draft.remove("destinationCityId");
                        draft.remove("destinationText");
                    }
                    mergePhrase(draft, "destinationText", "destinationCityId", phrase, conflicts);
                }
            } else if (text.startsWith("из ") || isCity(text) && draft.has("destinationCityId") && !draft.has("originCityId")) {
                mergePhrase(draft, "originText", "originCityId", text.replaceFirst("^из ", ""), conflicts);
            } else if (isCity(text)) {
                mergePhrase(draft, "destinationText", "destinationCityId", text, conflicts);
            }
        }
        var locations = new java.util.LinkedHashMap<String,String>();
        if (modelTurn && !liveCheck.dynamicLocations()) {
            locations.putAll(GeographicHints.fromModel(input.text(), liveCheck.patch()));
            if (liveCheck.destinationIntent() == AgentDecision.DestinationIntent.KEEP
                    || liveCheck.destinationIntent() == AgentDecision.DestinationIntent.DECLINE) locations.remove("destination");
        }
        locations.putAll(liveCheck.locationHints());
        for (var resolved : locations.entrySet()) {
            String role = resolved.getKey(), hint = role + "Text", id = role + "CityId";
            if (conflicts.contains(id) && !(modelTurn && role.equals("destination")
                    && liveCheck.rejectedFields().contains("destinationRecommendation")
                    && !liveCheck.rejectedFields().contains("destinationText")
                    && !liveCheck.rejectedFields().contains("destinationCityId")
                    && !liveCheck.rejectedFields().contains("destinationIntent")
                    && places.countryCode(resolved.getValue()).isPresent())) continue;
            var place = places.resolve(resolved.getValue());
            if (sameKnownCountry(draft, role, resolved.getValue())) {
                accepted.add(id);
                continue;
            }
            // A new explicitly named place replaces an old hint; only the verified registry supplies a canonical ID.
            if (input.form() != null && input.form().has(id)) continue;
            if (draft.has(id) && !draft.path(id).asString("").equals(previous.path(id).asString(""))
                    && place.directCity().filter(city -> city.id().equals(draft.path(id).asString(""))).isEmpty()) {
                conflicts.add(id);
                continue;
            }
            draft.remove(id);
            draft.remove(hint);
            if (place.directCity().isPresent()) { draft.put(id, place.directCity().orElseThrow().id()); accepted.add(id); }
            else {
                draft.put(hint, resolved.getValue());
                if (place.match()!=PlaceDirectory.Match.UNKNOWN) accepted.add(id);
            }
        }
        if (text.matches("(?isU).*\\b(?:новый год|нового года|новогодн\\p{L}*|new year)\\b.*")) {
            draft.put("periodHint", "NEW_YEAR");
        }
        mergeHint(draft, "originText", "originCityId", conflicts);
        mergeHint(draft, "destinationText", "destinationCityId", conflicts);
        if (input.city() != null) {
            boolean origin = input.city().role().equals("ORIGIN");
            String field = origin ? "originCityId" : "destinationCityId";
            if (places.find(input.city().cityId()).isPresent()) {
                draft.put(field, input.city().cityId());
                draft.remove(origin ? "originText" : "destinationText");
                conflicts.remove(field);
                accepted.add(field);
            } else {
                conflicts.add(field);
            }
        }

        // Proposed city remains distinctly unverified and server-owned until registry verification.
        var oldPending = PendingRecommendation.read(previous);
        boolean manualDifferent = oldPending != null && input.form() != null && input.form().has("destinationText")
                && !places.countryCode(input.form().path("destinationText").asString("")).filter(oldPending.countryCode()::equals).isPresent()
                && !input.form().path("destinationText").asString("").equalsIgnoreCase(oldPending.city());
        if (liveCheck.clearRecommendation() && !conflicts.contains("destinationCityId") || manualDifferent || draft.has("destinationCityId")
                || input.city() != null && input.city().role().equals("DESTINATION")) {
            draft.remove(PendingRecommendation.FIELD);
        }
        if (liveCheck.pendingRecommendation() != null && !draft.has("destinationCityId")) {
            var pending = liveCheck.pendingRecommendation();
            String country = new Locale.Builder().setRegion(pending.countryCode()).build().getDisplayCountry(Locale.forLanguageTag("ru"));
            draft.put("destinationText",country);
            pending.write(draft);
        }
        if (draft.has("originCityId") && draft.get("originCityId").equals(draft.get("destinationCityId"))) {
            if (modelTurn) {
                boolean originChanged = !java.util.Objects.equals(previous.get("originCityId"),draft.get("originCityId"));
                boolean destinationChanged = !java.util.Objects.equals(previous.get("destinationCityId"),draft.get("destinationCityId"));
                if (originChanged) {
                    restoreFields(draft,previous,List.of("originText","originCityId"));
                    conflicts.add("originCityId");
                }
                if (destinationChanged || !originChanged) {
                    restoreFields(draft,previous,List.of("destinationText","destinationCityId",PendingRecommendation.FIELD));
                    conflicts.add("destinationCityId");
                }
            } else conflicts.add("destinationCityId");
        }
        if (!modelTurn && !conflicts.isEmpty()) {
            return new Decision("CLARIFY", questions(List.copyOf(conflicts), List.of()),
                    previous, false, List.of(), List.copyOf(conflicts), List.of(), null);
        }

        if (modelTurn) {
            supplement(draft, previous, liveCheck, text, conflicts, accepted);
        } else {
        String utterance = DialogueSemantics.normalize(input.text().strip(), draft, clock);
        if (utterance.matches("(?iu)\\d{1,2}\\s+\\p{L}+(?:\\s+\\d{4})?|\\d{4}-\\d{2}-\\d{2}")) {
            utterance = (draft.has("outboundDate") && !draft.has("returnDate") ? "обратно " : "вылет ") + utterance;
        }
        if (utterance.matches("(?iu)(?:бюджет\\s*(?:до\\s*)?)?\\d[\\d ]{2,}") && !previous.isEmpty()) utterance += " " + draft.path("budget").path("currency").asString("RUB");
        if (utterance.matches("(?iu)(?:без разницы|любое|неважно|не важно)[.!?]?")
                && !draft.has("stayTypes") && REQUIRED.stream().filter(k -> !k.equals("stayTypes")).allMatch(draft::has)) {
            utterance = "любое жильё";
        }
        var local = textCriteria.decide(new AgentInput(utterance, null, null, null, List.of(), List.of(), List.of()));
        if (local instanceof AgentDecision.ChangeCriteria change) {
            var parsed = change.criteriaPatch();
            // This path is the deliberately selected offline/manual interpreter, not a live-model fallback.
            if (parsed.outboundDate()!=null) accepted.add("outboundDate");
            if (parsed.returnDate()!=null) accepted.add("returnDate");
            if (parsed.durationNights()!=null) accepted.add("durationNights");
            if (parsed.adults()!=null) accepted.add("adults");
            if (parsed.budget()!=null) accepted.add("budget");
            if (parsed.stayTypes()!=null) accepted.add("stayTypes");
            if (parsed.interests()!=null) accepted.add("interests");
            if (parsed.outboundDate() != null && parsed.returnDate() == null && parsed.durationNights() == null
                    && previous.has("durationNights") && previous.path("durationNights").asInt() > 0) {
                parsed = new CriteriaPatch(null,null,parsed.outboundDate(),null,parsed.adults(),parsed.budget(),
                        parsed.stayTypes(),parsed.interests(),null,null,previous.path("durationNights").asInt());
                local = new AgentDecision.ChangeCriteria(parsed);
            }
        }
        TripCriteriaMerge.merge(local, input.form(), draft, conflicts);
        if (input.form() != null && !draft.has("stayTypes") && !conflicts.contains("stayTypes")) {
            draft.putArray("stayTypes").add("HOTEL").add("APARTMENT");
        }
        } // Offline/manual interpreter never runs on a successful model turn.
        if (draft.has("outboundDate") && draft.has("returnDate") && conflicts.isEmpty()) draft.remove("periodHint");
        if (draft.path("adults").asInt(0) > 9) {
            draft.remove("adults");
            conflicts.add("adults");
        }
        if (input.form()!=null) {
            for (String role : List.of("origin","destination")) {
                String id=role+"CityId";
                if (accepted.contains(id) && !places.find(draft.path(id).asString("")).isPresent()
                        && places.resolve(draft.path(role+"Text").asString("")).match()==PlaceDirectory.Match.UNKNOWN)
                    accepted.remove(id);
            }
        }
        // A rejected attempted correction is unresolved until a later explicitly accepted correction.
        // A harmless unrelated model answer may not silently re-propose the stale value.
        if (modelTurn || input.form()!=null || input.city()!=null || !unresolved.isEmpty() || liveCheck.dynamicLocations()) {
            accepted.removeAll(conflicts);
            unresolved.removeAll(accepted);
            unresolved.addAll(conflicts);
            draft.remove(UNRESOLVED_FIELD);
            if (!unresolved.isEmpty()) {
                var fields = draft.putArray(UNRESOLVED_FIELD);
                unresolved.forEach(fields::add);
            }
            conflicts.addAll(unresolved);
        }
        if (!conflicts.isEmpty()) {
            String question = questions(List.copyOf(conflicts), List.of());
            if (modelTurn) {
                String reason = liveCheck.recommendationText();
                question = (reason == null ? "Часть условий требует уточнения. Остальные данные сохранены." : reason)
                        + " " + question;
            }
            return new Decision("CLARIFY", question, draft, !draft.equals(previous), List.of(),
                    List.copyOf(conflicts), List.of(), null);
        }

        if (!modelTurn && (text.contains("на день позже") || text.contains("a day later"))) {
            return new Decision("CLARIFY", "На день позже вылет туда, обратный вылет или обе даты?",
                    draft, !draft.equals(previous), List.of("dateToShift"), List.of(), List.of(), null);
        }

        // Без предпочтения ищем оба типа, как переключатель «Любое» в форме.
        if (!modelTurn && previous.isEmpty() && !draft.has("stayTypes") && REQUIRED.stream()
                .filter(key -> !key.equals("stayTypes")).allMatch(draft::has)) {
            draft.putArray("stayTypes").add("HOTEL").add("APARTMENT");
        }
        List<String> missing = new ArrayList<>();
        for (String field : REQUIRED) {
            if (!draft.has(field)) missing.add(field);
        }
        List<CityChoice> choices = new ArrayList<>();
        offerCities(draft, "originText", "originCityId", "ORIGIN", choices);
        if (PendingRecommendation.read(draft) == null)
            offerCities(draft, "destinationText", "destinationCityId", "DESTINATION", choices);
        if (!modelTurn && !draft.has("destinationCityId") && !draft.has("destinationText") && text.contains("море")) {
            choices.add(new CityChoice("DESTINATION", places.resolve("Турция").candidates()));
        }
        ObjectNode confirmed = fullCriteria(draft);
        if (confirmed != null) {
            return new Decision("PROPOSE_SEARCH", recommended(liveCheck, draft, "Условия готовы. Подтвердите их, чтобы запустить подбор."),
                    draft, !draft.equals(previous), List.of(), List.of(), List.of(), confirmed);
        }
        if (draft.has("durationNights") && !draft.has("outboundDate")) missing.remove("returnDate");
        if (PendingRecommendation.read(draft) != null) missing.remove("destinationCityId");
        String message = recommended(liveCheck, draft, missingQuestions(draft, missing, liveCheck.questions(), liveCheck.dynamicLocations(), liveCheck.dialogueQuestions()));
        return new Decision("CLARIFY", message, draft, !draft.equals(previous), List.copyOf(missing), List.of(),
                List.copyOf(choices), null);
    }

    Decision clarifyMissing(ObjectNode draft) { return clarifyMissing(draft, false); }

    Decision clarifyMissing(ObjectNode draft, boolean dynamicLocations) {
        if (!unresolvedFields(draft).isEmpty()) {
            var fields=List.copyOf(unresolvedFields(draft));
            return new Decision("CLARIFY","Остались несогласованные изменения. " + questions(fields,List.of()),
                    draft,false,List.of(),fields,List.of(),null);
        }
        var missing = REQUIRED.stream()
                .filter(field -> !draft.has(field) || unresolvedFields(draft).contains(field))
                .filter(field -> !(field.equals("destinationCityId") && PendingRecommendation.read(draft) != null))
                .filter(field -> !(field.equals("returnDate") && draft.has("durationNights") && !draft.has("outboundDate")))
                .toList();
        var pending = PendingRecommendation.read(draft);
        if (missing.isEmpty()) {
            return new Decision("CLARIFY", pending == null ? "Условия поездки уже указаны. Что хотите изменить или узнать?" : pending.description(),
                    draft, false, List.of(), List.of(), List.of(), null);
        }
        var choices = new ArrayList<CityChoice>();
        offerCities(draft, "originText", "originCityId", "ORIGIN", choices);
        if (PendingRecommendation.read(draft) == null)
            offerCities(draft, "destinationText", "destinationCityId", "DESTINATION", choices);
        return new Decision("CLARIFY", (pending == null ? "" : pending.description() + " ")
                + missingQuestions(draft, missing, List.of(), dynamicLocations, List.of()), draft, false, missing,
                List.of(), List.copyOf(choices), null);
    }

    List<AgentInput.PriorMessage> safeDialogueContext(JsonNode draft) { return safeDialogueContext(draft, null); }
    List<AgentInput.PriorMessage> safeDialogueContext(JsonNode draft, JsonNode lastReply) {
        if (draft == null || draft.isEmpty()) return List.of();
        var pending = PendingRecommendation.read(draft);
        var missing = REQUIRED.stream().filter(field -> !draft.has(field))
                .filter(field -> !(field.equals("destinationCityId") && pending != null))
                .filter(field -> !(field.equals("returnDate") && draft.has("durationNights") && !draft.has("outboundDate"))).toList();
        var summary = new StringBuilder("Предыдущий вопрос ассистента (смысл): ");
        if (!unresolvedFields(draft).isEmpty()) summary.append("Несогласованные изменения: ").append(questions(List.copyOf(unresolvedFields(draft)),List.of())).append(" ");
        if (lastReply != null) {
            var asked = new LinkedHashSet<String>();
            for (String key : List.of("missingFields","conflictingFields")) {
                lastReply.path(key).forEach(value -> {
                    String field = value.asString("");
                    if (REQUIRED.contains(field) || field.equals("durationNights")) asked.add(field);
                });
            }
            if (!asked.isEmpty()) summary.append("В сохранённой последней реплике запрашивались: ")
                    .append(questions(List.copyOf(asked),List.of())).append(" ");
            if ("PROPOSE_SEARCH".equals(lastReply.path("action").asString("")))
                summary.append("Предложение подготовлено; запуск подбора требует явного подтверждения. ");
        }
        if (pending != null) {
            summary.append("Рекомендация города сохранена, проверка не завершена. Не проси пользователя повторно выбрать город; "
                    + "не утверждай, что он проверен. Уточняй только остальные параметры. ");
        } else if (!draft.has("destinationCityId") && places.countryCode(draft.path("destinationText").asString("")).isPresent())
            summary.append("Страна назначения указана, нужен город; пользователь может поручить выбор города ассистенту. ");
        if ("NEW_YEAR".equals(draft.path("periodHint").asString("")))
            summary.append("Предпочтительный период — Новый год, точные даты не согласованы. ");
        if (draft.has("durationNights"))
            summary.append("Указанная длительность сохраняется при уточнении даты вылета. ");
        if (missing.isEmpty()) summary.append("Все остальные условия известны, не спрашивай их заново. ");
        else summary.append(questions(missing, List.of())).append(" ");
        summary.append("Условия из confirmedCriteria уже известны; меняй только то, что явно изменил пользователь.");
        return List.of(new AgentInput.PriorMessage(AgentInput.Role.ASSISTANT, summary.toString()));
    }

    private String recommended(ConversationAgentPreflight.LiveCheck check, ObjectNode draft, String message) {
        var pending = PendingRecommendation.read(draft);
        String prefix = pending != null ? pending.description() : check.recommendationText();
        String natural = safePlanningAcknowledgment(check.conversationalText());
        if (natural != null && (pending == null && check.recommendationText() == null
                || !natural.toLowerCase(Locale.ROOT).matches("(?s).*(?:предлага|рекоменд|выбрал|советую).*"))) {
            prefix = (prefix == null ? "" : prefix + " ") + natural;
        }
        return (prefix == null ? "" : prefix.strip() + (message.isBlank() ? "" : " ")) + message.strip();
    }
    private static String safePlanningAcknowledgment(String raw) {
        String natural = safeAcknowledgment(raw);
        if (natural == null) return null;
        // Planning questions are exclusively the validated field-keyed list. The model's prose
        // may acknowledge known facts, but cannot append another imperative clarification.
        if (natural.matches("(?isuU).*(?:\\b(?:уточн|сообщ|укаж|назов|предостав|скаж|ответ|выбер|выбира|определ|подскаж|напиш|расскаж)\\p{L}*|\\b(?:нужно|необходимо|осталось|надо|требуется|давайте)\\s+(?:уточн|выясн|определ|выбер|выбира|назов|узна|реш)\\p{L}*|\\b(?:какой|какая|какие|сколько|когда|откуда|куда)\\s+).*$")) return null;
        return natural;
    }

    private static String safeAcknowledgment(String raw) {
        if (raw == null || raw.isBlank() || raw.length()>520 || raw.contains("?")
                || raw.matches("(?isuU).*(?:https?://|[@<>]|парол|токен|паспорт|телефон|стоимост|[₽$€]|\\d\\s*(?:руб|доллар|евро)|цен(?:а|ы|у|е)\\b|налич|оплат|брон|провер|подтверд|найден|перейдите).*")) return null;
        return raw.strip();
    }

    // Successful model turn: validate typed fields, never reinterpret utterance using TripTextAiClient.
    private void supplement(ObjectNode draft, ObjectNode previous, ConversationAgentPreflight.LiveCheck check,
                            String text, Set<String> conflicts, Set<String> accepted) {
        var model = check.patch();
        var evidence = new java.util.LinkedHashMap<>(check.evidence());
        check.rejectedFields().stream().filter(field -> !sameStoredField(previous,model,field)).forEach(evidence::remove);
        // Context echos with copied evidence must not veto another field actually changed now.
        // If an unchanged field shares the precise span with a changed one, it supplies no independent correction.
        for (String field : List.copyOf(evidence.keySet())) {
            if (sameStoredField(previous,model,field)
                    && evidence.entrySet().stream().anyMatch(other -> !other.getKey().equals(field)
                            && !sameStoredField(previous,model,other.getKey())
                            && normalizedEvidence(other.getValue()).equals(normalizedEvidence(evidence.get(field)))))
                evidence.remove(field);
        }
        var interests = new LinkedHashSet<String>();
        draft.path("interests").forEach(x -> interests.add(x.asString()));
        if (!conflicts.contains("interests") && validEvidence(evidence, "interests", text) && model.interests() != null) model.interests().stream()
                .filter(ConversationAgentPreflight.SAFE_INTERESTS::contains).forEach(interests::add);
        LocalDate today = LocalDate.now(clock);
        var out = !conflicts.contains("outboundDate") && semanticField(previous,"outboundDate",evidence,text)
                && dateEvidence(evidence.get("outboundDate")) && !holidayOnly(evidence.get("outboundDate"))
                && validModelDay(model.outboundDate(),today) ? model.outboundDate() : null;
        var back = !conflicts.contains("returnDate") && semanticField(previous,"returnDate",evidence,text)
                && dateEvidence(evidence.get("returnDate")) && !holidayOnly(evidence.get("returnDate"))
                && validModelDay(model.returnDate(),today) ? model.returnDate() : null;
        Integer count = !conflicts.contains("adults") && semanticField(previous,"adults",evidence,text)
                && model.adults() != null && model.adults() >= 1 && model.adults() <= 9 ? model.adults() : null;
        if (model.adults() == null) ProviderAttempt.GIGACHAT_ADULTS_MERGE_ABSENT.record();
        else if (count == null) ProviderAttempt.GIGACHAT_ADULTS_MERGE_BLOCKED.record();
        else ProviderAttempt.GIGACHAT_ADULTS_MERGE_ACCEPTED.record();
        var money = !conflicts.contains("budget") && semanticField(previous,"budget",evidence,text)
                && model.budget() != null && TripTextAiClient.validBudget(model.budget().amount(), model.budget().currency()) ? model.budget() : null;
        Integer nights = !conflicts.contains("durationNights") && semanticField(previous,"durationNights",evidence,text)
                && model.durationNights() != null && model.durationNights() > 0 && model.durationNights() <= 365 ? model.durationNights() : null;
        var stays = !conflicts.contains("stayTypes") && semanticField(previous,"stayTypes",evidence,text)
                && model.stayTypes() != null && !model.stayTypes().isEmpty() && model.stayTypes().size() <= 2
                && model.stayTypes().stream().allMatch(java.util.Objects::nonNull)
                && model.stayTypes().stream().distinct().count()==model.stayTypes().size() ? model.stayTypes() : null;
        if (out!=null && validEvidence(evidence,"outboundDate",text)) accepted.add("outboundDate");
        if (back!=null && validEvidence(evidence,"returnDate",text)) accepted.add("returnDate");
        if (nights!=null && validEvidence(evidence,"durationNights",text)) accepted.add("durationNights");
        if (count!=null && validEvidence(evidence,"adults",text)) accepted.add("adults");
        if (money!=null && validEvidence(evidence,"budget",text)) accepted.add("budget");
        if (stays!=null && validEvidence(evidence,"stayTypes",text)) accepted.add("stayTypes");
        if (!conflicts.contains("interests") && model.interests()!=null && validEvidence(evidence,"interests",text)) accepted.add("interests");
        if (out!=null && back!=null && accepted.contains("outboundDate") && accepted.contains("returnDate")) accepted.add("durationNights");
        boolean newDateOrDuration = out!=null && !sameStoredField(previous,model,"outboundDate")
                || back!=null && !sameStoredField(previous,model,"returnDate")
                || nights!=null && !sameStoredField(previous,model,"durationNights");
        if ((out != null ^ back != null) && nights == null && previous.path("durationNights").asInt(0) > 0
                && !(previous.has("outboundDate") && previous.has("returnDate")))
            nights = previous.path("durationNights").asInt();
        // «На неделю» задаёт длительность. Придуманная моделью дата не должна оставлять вечный конфликт.
        if (model.outboundDate()!=null && (previous.has("outboundDate") || dateEvidence(evidence.get("outboundDate")))
                && semanticField(previous,"outboundDate",evidence,text) && out==null) conflicts.add("outboundDate");
        if (model.returnDate()!=null && (previous.has("returnDate") || dateEvidence(evidence.get("returnDate")))
                && semanticField(previous,"returnDate",evidence,text) && back==null) conflicts.add("returnDate");
        if (model.durationNights()!=null && semanticField(previous,"durationNights",evidence,text) && nights==null) conflicts.add("durationNights");
        if (model.adults()!=null && semanticField(previous,"adults",evidence,text) && count==null) conflicts.add("adults");
        if (model.budget()!=null && semanticField(previous,"budget",evidence,text) && money==null) conflicts.add("budget");
        if (model.stayTypes()!=null && semanticField(previous,"stayTypes",evidence,text) && stays==null) conflicts.add("stayTypes");
        if (!newDateOrDuration) { out=null; back=null; nights=null; }
        var extra = new CriteriaPatch(null, null, out, back, count, money, stays,
                interests.isEmpty() ? null : List.copyOf(interests), null, null, nights);
        var dateFields = List.of("outboundDate","returnDate","durationNights");
        var priorDateConflicts = conflicts.stream().filter(dateFields::contains).collect(java.util.stream.Collectors.toSet());
        TripCriteriaMerge.merge(new AgentDecision.ChangeCriteria(extra), null, draft, conflicts);
        // A well-typed but inconsistent interval cannot replace the previously coherent date group.
        // Other individual fields were independently merged and are retained.
        if (conflicts.stream().anyMatch(k -> dateFields.contains(k) && !priorDateConflicts.contains(k))) {
            restoreFields(draft,previous,dateFields);
            accepted.removeAll(dateFields);
        }
        for (String dateField : List.of("outboundDate","returnDate")) {
            if (draft.has(dateField) && !validModelDay(LocalDate.parse(draft.path(dateField).asString()),today)) {
                restoreFields(draft,previous,dateFields);
                accepted.removeAll(dateFields);
                conflicts.add(dateField);
            }
        }
        // Если дата вычислена из нового начала и известной длительности, старое уточнение закрыто.
        if (accepted.contains("outboundDate") && draft.has("durationNights") && draft.has("returnDate")
                && !previous.has("returnDate") && !conflicts.contains("durationNights"))
            accepted.add("returnDate");
    }

    static String criterionField(String field) {
        return switch(field) {
            case "originText" -> "originCityId";
            case "destinationText","destinationIntent","destinationRecommendation" -> "destinationCityId";
            default -> field;
        };
    }

    boolean sameStoredField(JsonNode prior,CriteriaPatch model,String field) {
        if (model == null || prior == null) return false;
        return switch(field) {
            case "originText" -> sameStoredPlace(prior,"origin",model.originText());
            case "destinationText" -> sameStoredPlace(prior,"destination",model.destinationText());
            case "originCityId" -> model.originCityId()!=null && model.originCityId().equals(prior.path(field).asString(""));
            case "destinationCityId" -> model.destinationCityId()!=null && model.destinationCityId().equals(prior.path(field).asString(""));
            case "outboundDate" -> model.outboundDate()!=null && model.outboundDate().toString().equals(prior.path(field).asString(""));
            case "returnDate" -> model.returnDate()!=null && model.returnDate().toString().equals(prior.path(field).asString(""));
            case "durationNights" -> model.durationNights()!=null && prior.has(field) && model.durationNights()==prior.path(field).asInt();
            case "adults" -> model.adults()!=null && prior.has(field) && model.adults()==prior.path(field).asInt();
            case "budget" -> model.budget()!=null && model.budget().amount()!=null && prior.path(field).path("amount").isNumber()
                    && model.budget().amount().compareTo(prior.path(field).path("amount").decimalValue())==0
                    && java.util.Objects.equals(model.budget().currency(),prior.path(field).path("currency").asString(""));
            case "stayTypes" -> model.stayTypes()!=null && sameStoredList(prior.path(field),model.stayTypes().stream().map(Enum::name).toList());
            case "interests" -> model.interests()!=null && sameStoredList(prior.path(field),model.interests());
            default -> false;
        };
    }
    private static boolean sameStoredList(JsonNode stored,List<String> proposed) {
        if (!stored.isArray()) return false;
        var old = new LinkedHashSet<String>();
        stored.forEach(x->old.add(x.asString()));
        return old.equals(new LinkedHashSet<>(proposed));
    }
    private boolean sameStoredPlace(JsonNode prior,String role,String name) {
        if (name==null || name.isBlank()) return false;
        if (prior.has(role+"CityId")) {
            String id=prior.path(role+"CityId").asString("");
            return places.resolve(name).directCity().filter(city->city.id().equals(id)).isPresent()
                    || sameKnownCountry(prior.deepCopy(),role,name);
        }
        String old=prior.path(role+"Text").asString("");
        if (old.isBlank()) return false;
        return normalizedEvidence(name).equals(normalizedEvidence(old)) || GeographicHints.equivalentDeclension(name,old)
                || ru.tripmind.integration.location.DynamicLocationResolver.countryCodeForHint(name)
                    .filter(code->ru.tripmind.integration.location.DynamicLocationResolver.countryCodeForHint(old).filter(code::equals).isPresent()).isPresent();
    }

    static Set<String> unresolvedFields(JsonNode draft) {
        var fields = new LinkedHashSet<String>();
        if (draft != null) draft.path(UNRESOLVED_FIELD).forEach(field -> {
            String value=field.asString("");
            if (REQUIRED.contains(value) || value.equals("durationNights") || value.equals("interests")) fields.add(value);
        });
        return fields;
    }

    private static void restoreFields(ObjectNode draft,ObjectNode previous,List<String> fields) {
        for (String field : fields) {
            if (previous.has(field)) draft.set(field,previous.get(field));
            else draft.remove(field);
        }
    }

    static boolean validEvidence(Map<String,String> evidence, String field, String text) {
        String span = evidence.get(field);
        return span != null && !span.isBlank() && span.length() <= 180
                && normalizedEvidence(text).contains(normalizedEvidence(span));
    }
    private static String normalizedEvidence(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('ё','е').replaceAll("(?U)\\s+"," ").strip();
    }
    private static boolean semanticField(JsonNode previous,String field,Map<String,String> evidence,String text) {
        // A known value cannot change on ambiguous context alone. Typed model changes require
        // current literal evidence; a single genuinely missing field may use the preceding question.
        if (validEvidence(evidence,field,text)) {
            String span = normalizedEvidence(evidence.get(field));
            // One span cannot silently supply unrelated semantic fields. Dates and duration may share a phrase.
            for (var other : evidence.entrySet()) {
                if (other.getKey().equals(field)) continue;
                if (Set.of("outboundDate","returnDate","durationNights").contains(field)
                        && Set.of("outboundDate","returnDate","durationNights").contains(other.getKey())) continue;
                if (normalizedEvidence(other.getValue()).equals(span)) return false;
            }
            return true;
        }
        if (previous.has(field)) return false;
        var pending = PendingRecommendation.read(previous);
        var missing = REQUIRED.stream().filter(k -> !previous.has(k))
                .filter(k -> pending == null || !k.equals("destinationCityId")).toList();
        return missing.size()==1 && missing.contains(field) && !text.isBlank();
    }
    private static boolean holidayOnly(String span) {
        return span != null && span.strip().matches("(?iuU)(?:на |к |до |после )?(?:новый год|нового года|новому году|новогодние праздники|new year)");
    }
    private static boolean dateEvidence(String span) {
        if (span == null) return false;
        String value = normalizedEvidence(span);
        return value.matches("(?sU).*(?:\\d{4}-\\d{2}-\\d{2}|\\d{1,2}[./-]\\d{1,2}|\\d{1,2}\\s+"
                + "(?:январ|феврал|март|апрел|мая|июн|июл|август|сентябр|октябр|ноябр|декабр)\\p{L}*"
                + "|сегодня|завтра|послезавтра|через\\s+(?:\\d+\\s+(?:день|дня|дней|недел\\p{L}*)|неделю)).*"
        );
    }
    private static boolean validModelDay(LocalDate date,LocalDate today) {
        return date != null && !date.isBefore(today) && !date.isAfter(today.plusYears(2));
    }

    private String missingQuestions(ObjectNode draft, List<String> fields, List<String> suggested, boolean dynamicLocations,
                                    List<AgentDecision.DialogueQuestion> naturalQuestions) {
        var remaining = new ArrayList<>(fields);
        var unavailable = new ArrayList<String>();
        for (String role : List.of("origin", "destination")) {
            String id = role + "CityId", hint = role + "Text";
            if (remaining.contains(id) && unknown(draft, hint, id)) {
                unavailable.add((role.equals("origin") ? "город вылета" : "направление")
                        + " «" + draft.path(hint).asString("") + "»");
                remaining.remove(id);
            }
        }
        String period = "NEW_YEAR".equals(draft.path("periodHint").asString(""))
                && (remaining.contains("outboundDate") || remaining.contains("returnDate"))
                ? "Понял, поездка на Новый год. Нужны точные даты. " : "";
        var knownRegion = new ArrayList<String>();
        for (String role : List.of("origin", "destination")) {
            String id = role + "CityId", hint = role + "Text";
            if (remaining.contains(id) && draft.has(hint)
                    && ru.tripmind.integration.location.DynamicLocationResolver.isCityStateHint(draft.path(hint).asString(""))) {
                knownRegion.add("Направление или город вылета «" + draft.path(hint).asString("") + "» ещё не удалось проверить.");
                remaining.remove(id);
            } else if (remaining.contains(id) && draft.has(hint)
                    && places.resolve(draft.path(hint).asString("")).match() == PlaceDirectory.Match.SELECT_CITY) {
                knownRegion.add("Понял, " + (role.equals("origin") ? "страна вылета" : "направление")
                        + " — «" + draft.path(hint).asString("") + "». "
                        + (places.resolve(draft.path(hint).asString("")).candidates().isEmpty()
                            ? "Укажите конкретный город." : "Выберите конкретный город из списка либо назовите другой."));
                // Не убираем поле из missingFields; текст просит именно город, а не направление заново.
                remaining.remove(id);
            }
        }
        String context = (knownRegion.isEmpty() ? "" : String.join(" ", knownRegion) + " ") + period;
        if (unavailable.isEmpty()) return context + (remaining.isEmpty() ? "" : questions(remaining, suggested, naturalQuestions));
        String known = (dynamicLocations ? "Не удалось подтвердить местоположение или аэропорты: "
                : "Не нашли в справочнике ") + String.join(", ", unavailable)
                + ". Уточните название города.";
        return remaining.isEmpty() ? known : known + " " + context + questions(remaining, suggested, naturalQuestions);
    }

    private String questions(List<String> fields, List<String> suggested) {
        return questions(fields, suggested, List.of());
    }
    private String questions(List<String> fields, List<String> suggested, List<AgentDecision.DialogueQuestion> naturalQuestions) {
        var result = new ArrayList<String>();
        var ordered = new ArrayList<String>();
        for (var question : naturalQuestions) {
            if (fields.contains(question.field()) && safeQuestion(question.field(), question.text())
                    && !ordered.contains(question.field())) ordered.add(question.field());
        }
        if (ordered.isEmpty()) ordered.addAll(fields);
        for (String field : ordered) {
            String natural = naturalQuestions.stream().filter(q -> q.field().equals(field))
                    .map(AgentDecision.DialogueQuestion::text).filter(q -> safeQuestion(field,q)).findFirst().orElse(null);
            if (natural != null) { result.add(natural); continue; }
            String question = GigaChatAiClient.QUESTIONS.get(field);
            if (question != null && suggested.contains(question)) result.add(question);
            else result.add(switch (field) {
                case "originCityId" -> "Из какого города вылетаете?";
                case "destinationCityId" -> "В какой город хотите поехать?";
                case "outboundDate" -> "Когда хотите вылететь?";
                case "returnDate" -> "Когда вернётесь или сколько ночей планируете провести в поездке?";
                case "durationNights" -> "Сколько ночей планируете провести в поездке?";
                case "adults" -> "Сколько взрослых поедет (от 1 до 9)?";
                case "budget" -> "Какой общий бюджет на перелёт и жильё? Укажите сумму и валюту.";
                case "stayTypes" -> "Искать отели, квартиры или оба варианта?";
                case "interests" -> "Что вам интересно в поездке?";
                default -> "Куда хотите поехать?";
            });
        }
        return result.isEmpty() ? "Для этого маршрута нет подбора. Куда ещё хотите поехать?"
                : String.join(" ", result) + (result.size() > 1 ? " Можно ответить одним сообщением." : "");
    }

    private static boolean safeQuestion(String field, String text) {
        if (text == null || text.length() > 180 || !text.endsWith("?")
                || text.indexOf('?') != text.length()-1 || !text.matches("(?U)[\\p{L} ,ёЁ-]+\\?")) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        Map<String,String> cue = Map.of("originCityId","откуда|город.*вылет|город.*отправ",
                "destinationCityId","куда|город.*назнач|какой.*город", "outboundDate","когда.*вылет|дат.*вылет",
                "returnDate","когда.*верн|дат.*возврат|обратн", "adults","сколько.*(?:человек|взросл|путешеств)",
                "budget","бюджет|сумм", "stayTypes","жиль|отел|квартир");
        if (!cue.containsKey(field)) return false;
        for (var entry : cue.entrySet()) if (!entry.getKey().equals(field) && Pattern.compile(entry.getValue()).matcher(lower).find()) return false;
        return !lower.matches("(?s).*(?:брон|оплат|гарант|парол|паспорт|телефон|адрес).*");
    }

    ObjectNode fullCriteria(JsonNode draft) {
        if (draft == null || !unresolvedFields(draft).isEmpty() || !draft.propertyNames().containsAll(REQUIRED)
                || places.route(draft.path("originCityId").asString(""), draft.path("destinationCityId").asString("")).isEmpty()) {
            return null;
        }
        ObjectNode criteria = mapper.createObjectNode();
        REQUIRED.forEach(key -> criteria.set(key, draft.get(key)));
        if (draft.has("interests")) criteria.set("interests", draft.get("interests"));
        return criteria;
    }

    private static void refreshHint(ObjectNode target, ObjectNode form, String hint, String id) {
        if (form.has(hint) && !form.has(id) && !form.get(hint).equals(target.get(hint))) {
            target.remove(id);
        } else if (form.has(id) && !form.has(hint)) {
            target.remove(hint);
        }
    }

    private boolean sameKnownCountry(JsonNode draft, String role, String phrase) {
        var alias = places.leadingAlias(phrase).orElse(phrase);
        return places.countryCode(alias).flatMap(code ->
                places.find(draft.path(role + "CityId").asString(""))
                        .filter(city -> city.countryCode().equals(code))).isPresent();
    }

    private void mergePhrase(ObjectNode draft, String hint, String id, String phrase, Set<String> conflicts) {
        String name = places.leadingAlias(phrase).orElse(phrase.strip());
        // Поле критериев допускает только короткую подсказку, не длинную реплику.
        name = name.codePoints().limit(120).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
        var match = places.resolve(name);
        if (match.directCity().isPresent()) {
            mergeCity(draft, id, match.directCity().orElseThrow().id(), conflicts);
        } else if (!draft.has(hint)) {
            draft.put(hint, name);
        }
    }

    private void mergeHint(ObjectNode draft, String hint, String id, Set<String> conflicts) {
        if (draft.has(id) && places.find(draft.get(id).stringValue()).isEmpty()) conflicts.add(id);
        if (draft.has(hint)) {
            var match = places.resolve(draft.get(hint).stringValue());
            match.directCity().ifPresent(city -> mergeCity(draft, id, city.id(), conflicts));
            if (draft.has(id) && match.match() == PlaceDirectory.Match.SELECT_CITY
                    && match.candidates().stream().noneMatch(city -> city.id().equals(draft.get(id).stringValue()))) {
                conflicts.add(id);
            }
        }
    }

    private static void mergeCity(ObjectNode draft, String key, String candidate, Set<String> conflicts) {
        if (draft.has(key) && !draft.get(key).stringValue().equals(candidate)) conflicts.add(key);
        else draft.put(key, candidate);
    }

    private void offerCities(JsonNode draft, String hint, String id, String role, List<CityChoice> choices) {
        if (!draft.has(id) && draft.has(hint)) {
            var match = places.resolve(draft.get(hint).stringValue());
            if (match.match() == PlaceDirectory.Match.SELECT_CITY && !match.candidates().isEmpty())
                choices.add(new CityChoice(role, match.candidates()));
        }
    }

    private boolean unknown(JsonNode draft, String hint, String id) {
        return !draft.has(id) && draft.has(hint)
                && places.resolve(draft.get(hint).stringValue()).match() == PlaceDirectory.Match.UNKNOWN;
    }

    record Decision(String action, String text, ObjectNode draft, boolean updateDraft, List<String> missing,
                    List<String> conflicts, List<CityChoice> choices, ObjectNode proposedCriteria) {}

    record CityChoice(String role, List<City> cities) {}
}
