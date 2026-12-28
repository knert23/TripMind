package ru.tripmind.integration.location;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** JDK and pinned CLDR territory names. Only unique exact names or bounded grammatical forms. */
final class IsoCountryHints {
    private static final Locale RU = Locale.forLanguageTag("ru");
    private static final Set<String> ISO = Set.of(Locale.getISOCountries());
    private static final Map<String, Set<String>> INDEX = build();

    static Optional<String> code(String text) {
        if (text == null) return Optional.empty();
        var codes = INDEX.getOrDefault(norm(text), Set.of());
        return codes.size() == 1 ? Optional.of(codes.iterator().next()) : Optional.empty();
    }

    static String name(String code, Locale language) {
        return new Locale.Builder().setRegion(code).build().getDisplayCountry(language);
    }

    static String russian(String code) { return name(code,RU); }

    private static Map<String, Set<String>> build() {
        var result = new HashMap<String,Set<String>>();
        for (String code : ISO) {
            var locale = new Locale.Builder().setRegion(code).build();
            addLabel(result,code,name(code,Locale.ENGLISH));
            addLabel(result,code,russian(code));
            add(result,code,locale.getISO3Country());
        }
        // Source rows are filtered to ISO countries at generation and checked again at load.
        // Never import CLDR numeric geographic regions (e.g. 019 = Америка).
        try (var stream = IsoCountryHints.class.getResourceAsStream("/places/iso-territory-aliases.tsv")) {
            if (stream == null) throw new IllegalStateException("Отсутствуют локализованные названия стран.");
            try (var reader = new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))) {
                for (String line; (line=reader.readLine()) != null;) {
                    if (line.isBlank() || line.startsWith("#")) continue;
                    var fields=line.split("\\t",-1);
                    if (fields.length!=4 || !ISO.contains(fields[0]) || !Set.of("ru","en").contains(fields[1])
                            || !fields[2].matches(fields[0]+"(?:-alt-(?:short|variant))?") || fields[3].isBlank())
                        throw new IllegalStateException("Некорректные локализованные названия стран.");
                    addLabel(result,fields[0],fields[3]);
                }
            }
        } catch (IOException unavailable) { throw new IllegalStateException("Не удалось загрузить названия стран."); }
        return result;
    }

    private static void addLabel(Map<String, Set<String>> result, String code, String label) {
        add(result,code,label);
        // Derive initials only from formal title-cased multi-word names, including
        // hyphenated terms (Южно-Африканская Республика -> ЮАР). Never prefixes.
        var words=label.split("[\\s-]+");
        if (words.length>=3 && words.length<=6) {
            var acronym=new StringBuilder();
            boolean valid=true;
            for (String word:words) {
                if (!word.matches("[\\p{Lu}][\\p{L}\\p{M}]+")) { valid=false; break; }
                acronym.appendCodePoint(word.codePointAt(0));
            }
            if(valid) add(result,code,acronym.toString());
        }
        // Derive conservative grammatical variants only for one Cyrillic word.
        // No stemming or prefix matching; collisions remain ambiguous.
        var word=norm(label);
        if (!word.matches("[а-я]{4,}") || label.equals(label.toUpperCase(RU))) return;
        if (word.endsWith("ия")) {
            append(result,code,word.substring(0,word.length()-1),"ю","и","ей","ею");
        } else if (word.endsWith("ая")) {
            append(result,code,word.substring(0,word.length()-2),"ую","ой","ою");
        } else if (word.endsWith("а")) {
            append(result,code,word.substring(0,word.length()-1),"у","ы","и","е","ой","ою");
        } else if (word.endsWith("я")) {
            append(result,code,word.substring(0,word.length()-1),"ю","и","е","ей","ею");
        } else if (word.endsWith("й")) {
            append(result,code,word.substring(0,word.length()-1),"я","ю","е","ем");
        } else if (word.endsWith("ь")) {
            append(result,code,word.substring(0,word.length()-1),"я","ю","е","ем","и","ью");
        } else if (word.matches(".*[бвгджзклмнпрстфхцчшщ]$")) {
            append(result,code,word,"а","у","е","ом","ем");
        }
    }

    private static String norm(String value) {
        String text=Normalizer.normalize(value,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT)
                .replace('ё','е').replaceAll("(?U)\\s+"," ");
        // Dotted/space-separated initials only; do not remove punctuation from ordinary city/region names.
        if(text.matches("[а-яa-z](?:[. ]+[а-яa-z]){1,5}\\.?"))
            return text.replace(".","").replace(" ","");
        if (text.matches("[а-яa-z]{2,6}\\.")) return text.substring(0,text.length()-1);
        return text;
    }
    private static void append(Map<String,Set<String>> map,String code,String stem,String... endings) {
        for(String suffix:endings) add(map,code,stem+suffix);
    }
    private static void add(Map<String,Set<String>> map,String code,String name) {
        map.computeIfAbsent(norm(name),n->new LinkedHashSet<>()).add(code);
    }
}
