package ru.tripmind.conversations;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Server-side calculations for fields whose meaning does not depend on the model. */
final class DialogueSemantics {
    private static final String RETURN_ROLE = "(обратно|вернусь|возвращаюсь|возврат|обратный\\\\s+вылет)";
    private static final Pattern RELATIVE_WEEK = Pattern.compile("(?iuU)\\b(?:" + RETURN_ROLE + "\\s+)?через\\s+неделю\\b");
    private static final Pattern RELATIVE_DAY = Pattern.compile("(?iuU)\\b(?:" + RETURN_ROLE + "\\s+)?(послезавтра|завтра|сегодня)\\b");
    private static final Pattern DURATION_DAYS = Pattern.compile("(?iuU)\\bна\\s+(\\d{1,3})\\s+(?:день|дня|дней|суток|сутки)\\b");
    private static final Pattern DELEGATE = Pattern.compile("(?iuU)\\b(?:любой\\s+город|без\\s+разницы\\s+какой\\s+город|"
            + "(?:выбери|подбери|предложи|посоветуй)\\s+(?:мне\\s+)?(?:сам\\s+)?город|"
            + "город\\s+на\\s+(?:твой|ваш)\\s+вкус|на\\s+(?:твой|ваш)\\s+вкус)\\b");
    static String normalize(String utterance, JsonNode prior, Clock clock) {
        LocalDate today = LocalDate.now(clock);
        String out = RELATIVE_WEEK.matcher(GeographicHints.normalizeAbbreviations(utterance)).replaceAll(m ->
                (m.group(1) != null ? "обратно " : "вылет ") + today.plusWeeks(1));
        out = RELATIVE_DAY.matcher(out).replaceAll(m -> (m.group(1) != null ? "обратно " : "вылет ") + today.plusDays(
                switch (m.group(2).toLowerCase(Locale.ROOT)) { case "завтра" -> 1; case "послезавтра" -> 2; default -> 0; }));
        out = DURATION_DAYS.matcher(out).replaceAll("на $1 ночей");
        // Answering the accommodation question does not require the words 'hotel/apartment'.
        if (!prior.has("stayTypes") && (prior.has("destinationCityId") || PendingRecommendation.read(prior)!=null) && out.matches("(?isU)\\s*(?:искать\\s+)?(?:оба\\s+варианта|любой\\s+вариант|любое|без\\s+разницы|неважно|не\\s+важно)[.!?]?\\s*")) {
            out = "любое жильё";
        } else if (!prior.has("stayTypes") && (prior.has("destinationCityId") || PendingRecommendation.read(prior)!=null)
                && out.matches("(?isU).*(?:искать|подбирать)\\s+(?:любой|оба)\\s+вариант\\p{L}*.*")
                && !DELEGATE.matcher(out).find()) {
            out += ", любое жильё";
        }
        return out;
    }
    private static final Pattern RETRY = Pattern.compile("(?iuU)\\b(?:повтори\\p{L}*\\s+проверк\\p{L}*"
            + "|провер\\p{L}*\\s+(?:ещ[её]\\s+раз|снова|повторно)|попробу\\p{L}*\\s+(?:ещ[её]\\s+раз|снова))\\b");
    static boolean retryVerification(String text) {
        return RETRY.matcher(text).find()
                || text.matches("(?iuU)\\s*(?:да[, ]+)?(?:город\\s+)?подходит[.!]?\\s*");
    }
    static boolean declinedDelegation(String text) {
        return text.matches("(?isuU).*\\b(?:не\\s+(?:выбирай\\p{L}*|подбирай\\p{L}*|предлагай\\p{L}*|решай\\p{L}*)"
                + "|сам[а]?\\s+(?:выберу|решу)|без\\s+рекомендац\\p{L}*)\\b.*");
    }
    static boolean delegated(String text) { return DELEGATE.matcher(text).find(); }
    static boolean namesOnly(String text) {
        return text != null && text.matches("(?U)[\\p{L}][\\p{L} -]{0,59}") && text.split(" ").length <= 4;
    }
    private DialogueSemantics() {}
}
