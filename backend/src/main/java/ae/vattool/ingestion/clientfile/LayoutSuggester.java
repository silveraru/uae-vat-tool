package ae.vattool.ingestion.clientfile;

import ae.vattool.ingestion.Templates;
import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.ingestion.clientfile.FileLayout.FieldSource;
import ae.vattool.ingestion.clientfile.FileLayout.FieldType;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Suggests a first layout for a client's file from its column names and values. It is only a starting point:
 * the preparer sees every choice, and the check shows what the rows would become before anything loads.
 */
public final class LayoutSuggester {

    /** A date format that reads a column, and whether another reading of it would work as well. */
    public record DateGuess(String format, boolean ambiguous) {}

    private static final Map<String, List<String>> SYNONYMS = loadSynonyms();
    private static final Pattern EUROPEAN = Pattern.compile("^[-(]?\\d{1,3}(\\.\\d{3})+(,\\d+)?\\)?-?$|^[-(]?\\d+,\\d{1,2}\\)?-?$");
    private static final Pattern SPACED = Pattern.compile("^[-(]?\\d{1,3}( \\d{3})+(,\\d+)?\\)?-?$");

    private LayoutSuggester() {}

    private static Map<String, List<String>> loadSynonyms() {
        try (InputStream in = new ClassPathResource("clientfile/synonyms.yaml").getInputStream()) {
            Map<String, List<String>> raw = YAMLMapper.builder().build().readValue(in, new TypeReference<Map<String, List<String>>>() {});
            Map<String, List<String>> out = new HashMap<>();
            raw.forEach((field, names) -> out.put(field, names.stream().map(LayoutSuggester::normalise).toList()));
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("The column name synonyms could not be read", e);
        }
    }

    /**
     * A first layout: columns matched to fields by name, the date and number formats the values are written in,
     * translations for the values of coded columns where their meaning is plain, and a skip rule on the column a
     * data row always fills.
     */
    public static FileLayout suggest(Kind kind, String sheet, ClientSheet.Header header, List<ClientSheet.Record> sample,
                                     Map<String, List<String>> distinctValues) {
        Map<String, String> matched = match(kind, header.columns());
        Map<String, FieldSource> fields = new LinkedHashMap<>();
        matched.forEach((field, column) -> {
            if (!"gross".equals(field)) {
                Map<String, String> translate = FileLayout.type(kind, field) == FieldType.CODE
                        ? translations(kind, field, distinctValues.getOrDefault(column, List.of()))
                        : Map.of();
                fields.put(field, new FieldSource(column, null, translate, false));
            }
        });
        boolean salesOrPurchases = Set.of(Kind.AR, Kind.AP, Kind.VAT_SUBLEDGER).contains(kind);
        if (salesOrPurchases && !fields.containsKey("net_amount") && matched.containsKey("gross") && fields.containsKey("vat_amount")) {
            fields.put("net_amount", new FieldSource(matched.get("gross"), null, Map.of(), true));
        }
        if ((kind == Kind.AR || kind == Kind.AP) && !fields.containsKey("doc_type")) {
            // Most lines in a sales or purchase listing are invoices. The fixed value is shown, so it is a choice.
            fields.put("doc_type", new FieldSource(null, "TAX_INVOICE", Map.of(), false));
        }

        List<String> dateValues = new ArrayList<>();
        List<String> amountValues = new ArrayList<>();
        fields.forEach((field, source) -> {
            if (source.column() == null) {
                return;
            }
            FieldType type = FileLayout.type(kind, field);
            for (ClientSheet.Record r : sample) {
                if (r.typed().contains(source.column())) {
                    continue;
                }
                String v = r.values().getOrDefault(source.column(), "");
                if (v.isEmpty()) {
                    continue;
                }
                if (type == FieldType.DATE) {
                    dateValues.add(v);
                } else if (type == FieldType.AMOUNT) {
                    amountValues.add(v);
                }
            }
        });
        DateGuess date = guessDateFormat(dateValues);
        String skip = skipColumn(kind, fields);
        boolean negatives = salesOrPurchases && hasNegative(sample, fields.get("net_amount"));
        return new FileLayout(sheet, header.rowNo(), null, date.format(), guessNumberFormat(amountValues), skip,
                negatives, false, fields).normalised();
    }

    /** Fields matched to columns, best first: a name that is a known one beats one that only contains a known word. */
    static Map<String, String> match(Kind kind, List<String> columns) {
        List<String> order = new ArrayList<>(Templates.fields(kind));
        order.add("gross");
        Map<String, String> out = new LinkedHashMap<>();
        Set<String> taken = new HashSet<>();
        for (int pass = 3; pass >= 1; pass--) {
            for (String field : order) {
                if (out.containsKey(field)) {
                    continue;
                }
                List<String> names = SYNONYMS.getOrDefault(field, List.of());
                for (String column : columns) {
                    if (!taken.contains(column) && score(normalise(column), names) == pass) {
                        out.put(field, column);
                        taken.add(column);
                        break;
                    }
                }
            }
        }
        return out;
    }

    private static int score(String column, List<String> names) {
        int best = 0;
        String padded = " " + column + " ";
        for (String name : names) {
            if (column.equals(name)) {
                return 3;
            }
            boolean phrase = name.contains(" ");
            if (phrase && padded.contains(" " + name + " ")) {
                best = Math.max(best, 2);
            } else if (!phrase && name.length() >= 3 && padded.contains(" " + name + " ")) {
                best = Math.max(best, 1);
            }
        }
        return best;
    }

    /** Lower case, punctuation as spaces, Arabic without diacritics and with one form of alef. */
    static String normalise(String s) {
        String v = s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\u064B-\\u065F\\u0670\\u0640]", "")
                .replaceAll("[أإآ]", "ا")
                .replaceAll("[\\p{Punct}–—]", " ")
                .replaceAll("\\s+", " ")
                .strip();
        return v;
    }

    /** Translations for a coded column's values whose meaning is plain from their wording. Others stay for the preparer. */
    static Map<String, String> translations(Kind kind, String field, List<String> values) {
        List<String> allowed = Templates.allowedValues(kind, field);
        Map<String, String> out = new TreeMap<>();
        for (String value : values) {
            if (allowed.contains(value.toUpperCase(Locale.ROOT))) {
                continue;
            }
            String v = normalise(value);
            String guess = switch (field) {
                case "doc_type" -> docType(kind, v);
                case "customer_type" -> v.contains("gov") ? "B2G" : v.contains("consumer") || v.contains("individual") || v.contains("retail") ? "B2C"
                        : v.contains("business") || v.contains("company") || v.contains("corporate") ? "B2B" : null;
                case "goods_or_services" -> v.startsWith("good") || v.contains("product") || v.contains("item") ? "GOODS"
                        : v.startsWith("serv") ? "SERVICES" : null;
                case "direction" -> Set.of("sale", "sales", "output", "out", "ar", "s", "مبيعات").contains(v) ? "OUT"
                        : Set.of("purchase", "purchases", "input", "in", "ap", "p", "مشتريات").contains(v) ? "IN" : null;
                default -> null;
            };
            if (guess != null && allowed.contains(guess)) {
                out.put(value, guess);
            }
        }
        return out;
    }

    private static String docType(Kind kind, String v) {
        Set<String> words = Set.of(v.split(" "));
        if (v.contains("credit") || words.contains("cn") || words.contains("crn") || words.contains("return")
                || v.contains("اشعار دائن") || v.contains("مرتجع")) {
            return "CREDIT_NOTE";
        }
        if (v.contains("debit") || words.contains("dn") || words.contains("drn") || v.contains("اشعار مدين")) {
            return "DEBIT_NOTE";
        }
        if (v.contains("tourist")) {
            return "TOURIST_REFUND";
        }
        if (kind == Kind.AR && (v.contains("cash sale") || words.contains("pos") || words.contains("retail") || words.contains("b2c"))) {
            return "B2C_SALE";
        }
        if (kind == Kind.AP && (v.contains("expense") || v.contains("مصروف"))) {
            return "EXPENSE";
        }
        if (v.contains("invoice") || words.contains("inv") || words.contains("bill") || Set.of("sale", "sales", "purchase", "purchases").contains(v)
                || v.contains("فاتورة")) {
            return "TAX_INVOICE";
        }
        return null;
    }

    /**
     * The format that reads the most values, preferring the day first as UAE documents write it. When reading
     * the month first would read every value as well, the column is ambiguous and the preparer is told so.
     */
    public static DateGuess guessDateFormat(List<String> values) {
        // ISO dates and Excel day counts read the same whatever the format, so they say nothing about it.
        List<String> text = values.stream().map(v -> v.replaceFirst("[T ]\\d{1,2}:\\d{2}.*$", "").strip())
                .filter(v -> !v.matches("\\d{4}-\\d{2}-\\d{2}") && !v.matches("\\d{5}")).limit(2000).toList();
        if (text.isEmpty()) {
            return new DateGuess("dd/MM/yyyy", false);
        }
        String best = null;
        int bestCount = -1;
        Map<String, Integer> counts = new HashMap<>();
        for (String format : FileLayout.DATE_FORMATS) {
            DateTimeFormatter f = LayoutConverter.formatter(format);
            int n = 0;
            for (String v : text) {
                try {
                    LocalDate.parse(v, f);
                    n++;
                } catch (DateTimeParseException e) {
                    // not this format
                }
            }
            counts.put(format, n);
            if (n > bestCount) {
                best = format;
                bestCount = n;
            }
        }
        boolean ambiguous = ("dd/MM/yyyy".equals(best) && counts.get("MM/dd/yyyy") == bestCount)
                || ("MM/dd/yyyy".equals(best) && counts.get("dd/MM/yyyy") == bestCount);
        return new DateGuess(best, ambiguous && bestCount > 0);
    }

    public static String guessNumberFormat(List<String> values) {
        for (String v : values) {
            String s = v.replaceAll("^(?i:[a-z]{3})\\s*|\\s*(?i:[a-z]{3})$", "").strip();
            if (SPACED.matcher(s).matches()) {
                return "1 234,56";
            }
            if (EUROPEAN.matcher(s).matches()) {
                return "1.234,56";
            }
        }
        return "1,234.56";
    }

    /** The column every data row fills: the document's number, or the first required text field's column. */
    private static String skipColumn(Kind kind, Map<String, FieldSource> fields) {
        for (String field : List.of("doc_number", "declaration_number", "transaction_id", "account_code", "reference")) {
            FieldSource f = fields.get(field);
            if (f != null && f.column() != null) {
                return f.column();
            }
        }
        for (String field : Templates.required(kind)) {
            FieldSource f = fields.get(field);
            if (f != null && f.column() != null && FileLayout.type(kind, field) == FieldType.TEXT) {
                return f.column();
            }
        }
        return null;
    }

    private static boolean hasNegative(List<ClientSheet.Record> sample, FieldSource net) {
        if (net == null || net.column() == null) {
            return false;
        }
        for (ClientSheet.Record r : sample) {
            String v = r.values().getOrDefault(net.column(), "").strip();
            if (v.startsWith("-") || v.endsWith("-") || (v.startsWith("(") && v.endsWith(")"))) {
                return true;
            }
        }
        return false;
    }
}
