package ae.vattool.ingestion.clientfile;

import ae.vattool.ingestion.Templates;
import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.ingestion.clientfile.FileLayout.FieldSource;
import ae.vattool.ingestion.clientfile.FileLayout.FieldType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns one row of a client's own file into a template row, as its layout says. A value that cannot be converted
 * is passed through as it was, so the normal validation rejects that row with its usual reason. It is also
 * reported here, so the check can say which column and which rows. Nothing is guessed. A value the layout does
 * not cover stays as the client wrote it.
 */
public final class LayoutConverter {

    /** Something a value could not be turned into, with the value as the client wrote it. */
    public record Problem(String field, String code, String value) {}

    public record Converted(Map<String, String> row, List<Problem> problems, boolean creditNoteFromNegative) {}

    public static final String SKIP_BLANK_COLUMN = "BLANK_IN_SKIP_COLUMN";
    public static final String SKIP_REPEATED_HEADER = "REPEATED_HEADER";

    private static final Set<Kind> SALES_AND_PURCHASES = EnumSet.of(Kind.AR, Kind.AP, Kind.VAT_SUBLEDGER);
    private static final Pattern TIME_PART = Pattern.compile("^(.+?)[T ]\\d{1,2}:\\d{2}(:\\d{2}(\\.\\d+)?)?\\s*([AaPp][Mm])?$");
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern PLAIN_NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern CURRENCY = Pattern.compile(
            "^(?:(?i:[a-z]{3})|د\\.إ\\.?|دإ|(?i:dhs?)\\.?|[$€£₹])\\s*|\\s*(?:(?i:[a-z]{3})|د\\.إ\\.?|دإ|(?i:dhs?)\\.?|[$€£₹])$");
    private static final LocalDate EXCEL_EPOCH = LocalDate.of(1899, 12, 30);

    private final Kind kind;
    private final FileLayout layout;
    private final Map<String, String> columns;
    private final DateTimeFormatter dateFormat;
    private final Map<String, Map<String, String>> translations = new HashMap<>();
    private final Map<String, FieldType> types = new HashMap<>();
    private final List<String> layoutColumns;
    private final List<String> required;

    /**
     * @param columns each column the layout names, as this file spells it, since a later file may differ in case
     */
    public LayoutConverter(Kind kind, FileLayout layout, Map<String, String> columns) {
        this.kind = kind;
        this.layout = layout;
        this.columns = columns;
        this.dateFormat = layout.dateFormat() == null ? null : formatter(layout.dateFormat());
        this.layoutColumns = List.copyOf(layout.columns());
        this.required = Templates.required(kind);
        layout.fields().forEach((field, source) -> {
            Map<String, String> t = new HashMap<>();
            if (source.translate() != null) {
                source.translate().forEach((from, to) -> t.put(matchKey(from), to));
            }
            translations.put(field, t);
            types.put(field, FileLayout.type(kind, field));
        });
    }

    /**
     * Parses dates leniently about single digits (3/4/2027 as well as 03/04/2027) and the case of month names, and
     * strictly about everything else, so 31/02/2027 is a problem rather than 3 March.
     */
    static DateTimeFormatter formatter(String pattern) {
        String lenientDigits = pattern.replace("dd", "d").replaceAll("(?<!M)MM(?!M)", "M").replace("yyyy", "uuuu").replace("yy", "uu");
        return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(lenientDigits).toFormatter(Locale.ENGLISH)
                .withResolverStyle(ResolverStyle.STRICT);
    }

    /** The file's own name for the column a field comes from, or null when the field has a fixed value or none. */
    public String fileColumn(String field) {
        FieldSource source = layout.fields().get(field);
        return source == null || source.column() == null ? null : columns.getOrDefault(source.column(), source.column());
    }

    /** Why a row is not data, or nothing when it is. */
    public Optional<String> skipReason(Map<String, String> values) {
        String skip = layout.skipWhenBlank();
        if (skip != null && text(values, skip).isEmpty()) {
            return Optional.of(SKIP_BLANK_COLUMN);
        }
        // Some reports repeat their column names at the top of every printed page.
        boolean repeatsHeader = !layoutColumns.isEmpty() && layoutColumns.stream()
                .allMatch(c -> ClientSheet.key(text(values, c)).equals(ClientSheet.key(columns.getOrDefault(c, c))));
        return repeatsHeader ? Optional.of(SKIP_REPEATED_HEADER) : Optional.empty();
    }

    public Converted convert(Map<String, String> values, Set<String> typed) {
        Map<String, String> out = new LinkedHashMap<>();
        List<Problem> problems = new ArrayList<>();
        Map<String, BigDecimal> amounts = new HashMap<>();
        for (Map.Entry<String, FieldSource> e : layout.fields().entrySet()) {
            String field = e.getKey();
            FieldSource source = e.getValue();
            if (source.fixed() != null) {
                out.put(field, source.fixed());
                if (types.get(field) == FieldType.AMOUNT) {
                    amounts.put(field, new BigDecimal(source.fixed()));
                }
                continue;
            }
            String raw = text(values, source.column());
            boolean isTyped = typed.contains(columns.getOrDefault(source.column(), source.column()));
            String translated = translate(field, raw);
            if (translated != null) {
                out.put(field, translated);
                continue;
            }
            switch (types.get(field)) {
                case DATE -> out.put(field, date(field, raw, problems));
                case AMOUNT -> {
                    BigDecimal amount = number(field, raw, isTyped, problems, "AMOUNT_UNREADABLE");
                    if (amount != null) {
                        amounts.put(field, amount);
                    }
                    out.put(field, amount == null ? raw : ClientSheet.plain(amount));
                }
                case PERCENT -> {
                    BigDecimal pct = number(field, raw.replace("%", "").strip(), isTyped, problems, "PERCENT_UNREADABLE");
                    out.put(field, pct == null ? raw : ClientSheet.plain(pct));
                }
                case CODE -> out.put(field, code(field, raw, problems));
                case TEXT -> out.put(field, "counterparty_trn".equals(field) ? trn(raw) : raw);
                case FLAG, NUMBER -> out.put(field, raw);
            }
        }
        FieldSource net = layout.fields().get("net_amount");
        if (net != null && net.grossLessVat() && amounts.containsKey("net_amount") && amounts.containsKey("vat_amount")) {
            BigDecimal value = amounts.get("net_amount").subtract(amounts.get("vat_amount"));
            amounts.put("net_amount", value);
            out.put("net_amount", ClientSheet.plain(value));
        }
        boolean credit = false;
        if (layout.negativeIsCreditNote() && SALES_AND_PURCHASES.contains(kind)) {
            credit = creditNote(out, amounts, problems);
        }
        roundOrFlag(out, amounts, problems);
        for (String field : required) {
            if (out.getOrDefault(field, "").isBlank()) {
                problems.add(new Problem(field, "REQUIRED_BLANK", ""));
            }
        }
        return new Converted(out, problems, credit);
    }

    /**
     * A sale or purchase with negative amounts is a credit note, which the template takes with positive amounts.
     * Amounts of opposite signs are left as they are and reported, because they are not a credit note either way.
     */
    private boolean creditNote(Map<String, String> out, Map<String, BigDecimal> amounts, List<Problem> problems) {
        BigDecimal net = amounts.get("net_amount");
        BigDecimal vat = amounts.get("vat_amount");
        if (net == null || vat == null || (net.signum() >= 0 && vat.signum() >= 0)) {
            return false;
        }
        if (net.signum() > 0 || vat.signum() > 0) {
            problems.add(new Problem("net_amount", "SIGNS_DIFFER", out.get("net_amount") + " / " + out.get("vat_amount")));
            return false;
        }
        amounts.put("net_amount", net.negate());
        amounts.put("vat_amount", vat.negate());
        out.put("net_amount", ClientSheet.plain(net.negate()));
        out.put("vat_amount", ClientSheet.plain(vat.negate()));
        String type = out.getOrDefault("doc_type", "").toUpperCase(Locale.ROOT);
        if (!"CREDIT_NOTE".equals(type) && !"TOURIST_REFUND".equals(type)) {
            out.put("doc_type", "CREDIT_NOTE");
        }
        return true;
    }

    /** Amounts are kept to the fils. More is rounded only when the layout says so, and reported otherwise. */
    private void roundOrFlag(Map<String, String> out, Map<String, BigDecimal> amounts, List<Problem> problems) {
        amounts.forEach((field, value) -> {
            if (value.stripTrailingZeros().scale() <= 2) {
                return;
            }
            if (layout.roundToFils()) {
                out.put(field, ClientSheet.plain(value.setScale(2, RoundingMode.HALF_UP)));
            } else {
                problems.add(new Problem(field, "TOO_PRECISE", out.get(field)));
            }
        });
    }

    private String translate(String field, String raw) {
        Map<String, String> t = translations.get(field);
        if (t == null || t.isEmpty() || raw.isEmpty()) {
            return null;
        }
        return t.get(matchKey(raw));
    }

    private String date(String field, String raw, List<Problem> problems) {
        if (raw.isEmpty()) {
            return "";
        }
        if (ISO_DATE.matcher(raw).matches()) {
            return raw;
        }
        // A date held as a plain number is Excel's day count: a workbook cell not formatted as a date, or a CSV
        // saved from one. No date format reads five bare digits, so this cannot hide a real problem.
        if (raw.matches("\\d{5}")) {
            int serial = Integer.parseInt(raw);
            if (serial >= 20000 && serial <= 80000) {
                return EXCEL_EPOCH.plusDays(serial).toString();
            }
        }
        String value = raw;
        Matcher time = TIME_PART.matcher(value);
        if (time.matches()) {
            value = time.group(1).strip();
            if (ISO_DATE.matcher(value).matches()) {
                return value;
            }
        }
        if (dateFormat != null) {
            try {
                return LocalDate.parse(value, dateFormat).toString();
            } catch (DateTimeParseException e) {
                // reported below
            }
        }
        problems.add(new Problem(field, "DATE_UNREADABLE", raw));
        return raw;
    }

    private BigDecimal number(String field, String raw, boolean typed, List<Problem> problems, String code) {
        if (raw.isEmpty()) {
            return null;
        }
        if (typed && PLAIN_NUMBER.matcher(raw).matches()) {
            return new BigDecimal(raw);
        }
        BigDecimal parsed = parseNumber(raw, layout.numberFormat());
        if (parsed == null) {
            problems.add(new Problem(field, code, raw));
        }
        return parsed;
    }

    /**
     * Reads an amount as people write it: thousands separators, a currency code or symbol either side, a minus in
     * front or behind, brackets for a negative, and Arabic-Indic digits. Anything else is not an amount.
     */
    static BigDecimal parseNumber(String raw, String format) {
        String v = toAsciiDigits(raw).replace(' ', ' ').replace(' ', ' ').strip();
        boolean negative = false;
        if (v.startsWith("(") && v.endsWith(")")) {
            negative = true;
            v = v.substring(1, v.length() - 1).strip();
        }
        String previous;
        do {
            previous = v;
            v = CURRENCY.matcher(v).replaceAll("").strip();
        } while (!v.equals(previous));
        if (v.endsWith("-")) {
            negative = !negative;
            v = v.substring(0, v.length() - 1).strip();
        } else if (v.startsWith("-")) {
            negative = !negative;
            v = v.substring(1).strip();
        } else if (v.startsWith("+")) {
            v = v.substring(1).strip();
        }
        String f = format == null ? "1,234.56" : format;
        v = switch (f) {
            case "1.234,56" -> v.replace(".", "").replace(" ", "").replace(',', '.');
            case "1 234,56" -> v.replace(" ", "").replace(',', '.');
            case "1234.56" -> v;
            default -> v.replace(",", "").replace(" ", "");
        };
        if (!PLAIN_NUMBER.matcher(v).matches()) {
            return null;
        }
        BigDecimal d = new BigDecimal(v);
        return negative ? d.negate() : d;
    }

    private static String toAsciiDigits(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c >= '٠' && c <= '٩') {
                b.append((char) ('0' + c - '٠'));
            } else if (c >= '۰' && c <= '۹') {
                b.append((char) ('0' + c - '۰'));
            } else if (c == '٫') {
                b.append('.');
            } else if (c == '٬') {
                b.append(',');
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    private String code(String field, String raw, List<Problem> problems) {
        if (raw.isEmpty()) {
            return "";
        }
        List<String> allowed = Templates.allowedValues(kind, field);
        String upper = raw.toUpperCase(Locale.ROOT);
        if (allowed.contains(upper)) {
            return upper;
        }
        problems.add(new Problem(field, "VALUE_NOT_TRANSLATED", raw));
        return raw;
    }

    /** A TRN written in groups (100 1234 5678 9003, or with dashes) is still 15 digits. */
    private static String trn(String raw) {
        String digits = raw.replaceAll("[\\s-]", "");
        return digits.matches("\\d+") ? digits : raw;
    }

    private String text(Map<String, String> values, String column) {
        if (column == null) {
            return "";
        }
        String v = values.get(columns.getOrDefault(column, column));
        return v == null ? "" : v.strip();
    }

    static String matchKey(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }
}
