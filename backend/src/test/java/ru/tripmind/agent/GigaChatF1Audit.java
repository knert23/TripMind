package ru.tripmind.agent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Standalone acceptance utility; not a Spring component and not executed by Maven tests. */
public final class GigaChatF1Audit {
    static final String OPT_IN = "--confirm-one-gigachat-request";
    private static final String TOKEN_ENV = "TRIPMIND_GIGACHAT_ACCESS_TOKEN";
    private static final String MODEL = GigaChatAiClient.CANDIDATE_MODEL;
    private static final String F1 = "Из Москвы в Стамбул с 10 по 17 июня 2027 года, двое взрослых, "
            + "бюджет 1 200 долларов, люблю историю";
    private static final LocalDate OUTBOUND = LocalDate.of(2027, 6, 10);
    private static final LocalDate RETURN = LocalDate.of(2027, 6, 17);
    private static final BigDecimal BUDGET = new BigDecimal("1200.00");
    private static final Set<String> HISTORY_WORDS = Set.of("история", "history", "исторические достопримечательности");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private GigaChatF1Audit() {}

    public static void main(String[] args) {
        boolean tracing = hasProperty("jdk.httpclient.HttpClient.log") || hasProperty("javax.net.debug")
                || hasProperty("java.security.debug");
        Outcome outcome = run(args, tracing, () -> System.getenv(TOKEN_ENV),
                token -> new GigaChatAiClient(MODEL, () -> token, GigaChatAiClient.DEFAULT_TIMEOUT, MAPPER));
        System.out.println(MAPPER.writeValueAsString(outcome.report()));
        if (outcome.exitCode() != 0) System.exit(outcome.exitCode());
    }

    // Only test code in this package can replace the client or token supplier.
    static Outcome run(String[] args, boolean tracing, Supplier<String> tokenFromEnv,
                       Function<String, AiClient> factory) {
        if (args.length != 1 || !OPT_IN.equals(args[0])) return report("NOT_AUTHORIZED", 0, 2);
        if (tracing) return report("UNSAFE_RUNTIME_LOGGING", 0, 2);
        String token;
        AiClient client;
        try {
            token = tokenFromEnv.get();
            if (token == null || !token.matches("[A-Za-z0-9._~+/-]{16,4096}={0,2}")) {
                return report("ACCESS_TOKEN_MISSING_OR_INVALID", 0, 2);
            }
            client = factory.apply(token);
            if (client == null) return report("CLIENT_SETUP_FAILED", 0, 2);
        } catch (RuntimeException ignored) {
            return report("CLIENT_SETUP_FAILED", 0, 2);
        }
        try {
            // This standalone diagnostic only interprets one reply. It cannot launch a search.
            var decision = client.decide(input());
            CriteriaPatch patch = switch (decision) {
                case AgentDecision.ProposeSearch proposal -> proposal.criteriaPatch();
                case AgentDecision.ChangeCriteria update -> update.criteriaPatch();
                default -> null;
            };
            var mismatches = mismatches(patch, decision instanceof AgentDecision.ProposeSearch proposal
                    && proposal.replan() != null);
            if (!mismatches.isEmpty()) {
                var failed = report("F1_EXPECTATIONS_NOT_MET", 1, 1);
                failed.report().put("action", decision.action().name());
                var labels = failed.report().putArray("mismatches");
                mismatches.forEach(label -> labels.add(label.name()));
                return failed;
            }

            var checked = report("F1_VALIDATED", 1, 0);
            checked.report().put("action", decision.action().name());
            // Re-emit only constants that were matched. Never serialize model text or its full result.
            var criteria = checked.report().putObject("criteria");
            criteria.put("originCityId", "RU:MOW").put("destinationCityId", "TR:IST")
                    .put("outboundDate", OUTBOUND.toString()).put("returnDate", RETURN.toString()).put("adults", 2);
            criteria.putObject("budget").put("amount", BUDGET).put("currency", "USD");
            criteria.putArray("interests").add("история");
            return checked;
        } catch (AgentFailure safe) {
            return report(switch (safe.kind()) {
                case INVALID_FORMAT -> "INVALID_PROVIDER_FORMAT";
                case TIMEOUT -> "MODEL_TIMEOUT";
                case PROVIDER_UNAVAILABLE, CREDENTIALS_UNAVAILABLE, AUTH_REJECTED -> "MODEL_UNAVAILABLE";
                case TRANSPORT -> "MODEL_TRANSPORT_FAILED";
            }, 1, 1);
        } catch (RuntimeException ignored) {
            return report("AUDIT_FAILED", 1, 1);
        }
    }

    private static AgentInput input() {
        return new AgentInput(F1, null, null, null, List.of(), List.of(), List.of(
                new AgentInput.CityCandidate("RU:MOW", "Москва", "RU", "Europe/Moscow",
                        List.of("SVO", "DME", "VKO", "ZIA")),
                new AgentInput.CityCandidate("TR:IST", "Стамбул", "TR", "Europe/Istanbul",
                        List.of("IST", "SAW"))
        ));
    }

    private enum Mismatch {
        ORIGIN_MISSING, ORIGIN_MISMATCH, DESTINATION_MISSING, DESTINATION_MISMATCH,
        OUTBOUND_MISSING, OUTBOUND_MISMATCH, RETURN_MISSING, RETURN_MISMATCH,
        ADULTS_MISSING, ADULTS_MISMATCH, BUDGET_CURRENCY_MISSING, BUDGET_CURRENCY_MISMATCH,
        BUDGET_AMOUNT_MISSING, BUDGET_AMOUNT_MISMATCH, INTERESTS_MISSING, INTERESTS_MISMATCH,
        REPLAN_UNEXPECTED
    }

    private static List<Mismatch> mismatches(CriteriaPatch patch, boolean replan) {
        List<Mismatch> labels = new ArrayList<>();
        check(labels, patch == null ? null : patch.originCityId(), "RU:MOW",
                Mismatch.ORIGIN_MISSING, Mismatch.ORIGIN_MISMATCH);
        check(labels, patch == null ? null : patch.destinationCityId(), "TR:IST",
                Mismatch.DESTINATION_MISSING, Mismatch.DESTINATION_MISMATCH);
        check(labels, patch == null ? null : patch.outboundDate(), OUTBOUND,
                Mismatch.OUTBOUND_MISSING, Mismatch.OUTBOUND_MISMATCH);
        check(labels, patch == null ? null : patch.returnDate(), RETURN,
                Mismatch.RETURN_MISSING, Mismatch.RETURN_MISMATCH);
        check(labels, patch == null ? null : patch.adults(), 2,
                Mismatch.ADULTS_MISSING, Mismatch.ADULTS_MISMATCH);
        var budget = patch == null ? null : patch.budget();
        check(labels, budget == null ? null : budget.currency(), "USD",
                Mismatch.BUDGET_CURRENCY_MISSING, Mismatch.BUDGET_CURRENCY_MISMATCH);
        var amount = budget == null ? null : budget.amount();
        if (amount == null) labels.add(Mismatch.BUDGET_AMOUNT_MISSING);
        else if (BUDGET.compareTo(amount) != 0) labels.add(Mismatch.BUDGET_AMOUNT_MISMATCH);
        var interests = patch == null ? null : patch.interests();
        if (interests == null || interests.isEmpty()) labels.add(Mismatch.INTERESTS_MISSING);
        else if (!interests.stream().allMatch(value -> HISTORY_WORDS.contains(value.strip().toLowerCase(Locale.ROOT)))) {
            labels.add(Mismatch.INTERESTS_MISMATCH);
        }
        if (replan) labels.add(Mismatch.REPLAN_UNEXPECTED);
        return labels;
    }

    private static void check(List<Mismatch> labels, Object actual, Object expected,
                              Mismatch missing, Mismatch mismatch) {
        if (actual == null) labels.add(missing);
        else if (!expected.equals(actual)) labels.add(mismatch);
    }

    private static Outcome report(String status, int invocations, int exitCode) {
        return new Outcome(MAPPER.createObjectNode().put("status", status).put("requestedModel", MODEL)
                .put("clientInvocations", invocations), exitCode);
    }

    private static boolean hasProperty(String name) {
        return !System.getProperty(name, "").isBlank();
    }

    record Outcome(ObjectNode report, int exitCode) {}
}
