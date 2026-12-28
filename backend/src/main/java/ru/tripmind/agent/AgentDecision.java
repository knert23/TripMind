package ru.tripmind.agent;

import java.util.List;
import java.util.UUID;

/** Закрытый внутренний список предложений, без произвольного текста и операций. */
public sealed interface AgentDecision permits AgentDecision.Clarify, AgentDecision.ChangeCriteria,
        AgentDecision.ProposeSearch, AgentDecision.Compare, AgentDecision.ProposeWalk, AgentDecision.Refuse {
    enum Action { CLARIFY, CHANGE_CRITERIA, PROPOSE_SEARCH, COMPARE, PROPOSE_WALK, REFUSE }
    enum CityRole { ORIGIN, DESTINATION }
    enum Focus { PRICE, RETURN_TIME, ARRIVAL_AIRPORT, SUMMARY }
    enum Reason { OUT_OF_SCOPE, UNSUPPORTED_TRAVEL_REQUEST }
    enum Replacement { INBOUND_FLIGHT }
    enum DepartureWindow { MORNING, AFTERNOON, EVENING, NIGHT }
    Action action();

    record Clarify(List<String> missingFields, List<String> conflictingFields,
                   List<CityRole> ambiguousCityRoles) implements AgentDecision {
        public Clarify {
            missingFields = List.copyOf(missingFields);
            conflictingFields = List.copyOf(conflictingFields);
            ambiguousCityRoles = List.copyOf(ambiguousCityRoles);
        }
        @Override public Action action() { return Action.CLARIFY; }
    }
    /** Model suggestions are untrusted until the conversation service validates the requested action. */
    record DestinationRecommendation(String city, String reason) {}
    /** Semantic decision about the city; never a permission to call search/book. */
    enum DestinationIntent { KEEP, DELEGATE, SELECT, CHANGE, DECLINE }
    enum DialogueMode { PLANNING, ADVICE }
    record DialogueQuestion(String field, String text) {}

    record ChangeCriteria(CriteriaPatch criteriaPatch, List<String> questions,
                          DestinationRecommendation destinationRecommendation,
                          List<DialogueQuestion> dialogueQuestions,
                          java.util.Map<String, String> evidence,
                          String conversationalText, DestinationIntent destinationIntent, DialogueMode dialogueMode,
                          java.util.Set<String> rejectedFields) implements AgentDecision {
        public ChangeCriteria(CriteriaPatch patch) { this(patch, List.of()); }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions) {
            this(patch, questions, null, List.of(), java.util.Map.of());
        }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions,
                              DestinationRecommendation recommendation, List<DialogueQuestion> dialogueQuestions) {
            this(patch, questions, recommendation, dialogueQuestions, java.util.Map.of());
        }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions,
                              DestinationRecommendation recommendation, List<DialogueQuestion> dialogueQuestions,
                              java.util.Map<String, String> evidence) {
            this(patch, questions, recommendation, dialogueQuestions, evidence, null);
        }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions,
                              DestinationRecommendation recommendation, List<DialogueQuestion> dialogueQuestions,
                              java.util.Map<String, String> evidence, String conversationalText) {
            this(patch, questions, recommendation, dialogueQuestions, evidence, conversationalText, null);
        }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions,
                              DestinationRecommendation recommendation, List<DialogueQuestion> dialogueQuestions,
                              java.util.Map<String, String> evidence, String conversationalText, DestinationIntent destinationIntent) {
            this(patch, questions, recommendation, dialogueQuestions, evidence, conversationalText, destinationIntent, null);
        }
        public ChangeCriteria(CriteriaPatch patch, List<String> questions,
                              DestinationRecommendation recommendation, List<DialogueQuestion> dialogueQuestions,
                              java.util.Map<String, String> evidence, String conversationalText, DestinationIntent destinationIntent,
                              DialogueMode dialogueMode) {
            this(patch, questions, recommendation, dialogueQuestions, evidence, conversationalText, destinationIntent,
                    dialogueMode, java.util.Set.of());
        }
        public ChangeCriteria {
            rejectedFields = java.util.Set.copyOf(rejectedFields);
            questions = List.copyOf(questions);
            dialogueQuestions = List.copyOf(dialogueQuestions);
            evidence = java.util.Map.copyOf(evidence);
        }
        @Override public Action action() { return Action.CHANGE_CRITERIA; }
    }
    record Replan(UUID baseOptionId, boolean keepStay, Replacement replace, DepartureWindow inboundDepartureWindow) {}
    record ProposeSearch(CriteriaPatch criteriaPatch, Replan replan) implements AgentDecision {
        @Override public Action action() { return Action.PROPOSE_SEARCH; }
    }
    record Compare(List<UUID> optionIds, Focus focus) implements AgentDecision {
        public Compare { optionIds = List.copyOf(optionIds); }
        @Override public Action action() { return Action.COMPARE; }
    }
    record ProposeWalk(UUID optionId) implements AgentDecision {
        @Override public Action action() { return Action.PROPOSE_WALK; }
    }
    record Refuse(Reason reason) implements AgentDecision {
        @Override public Action action() { return Action.REFUSE; }
    }
}
