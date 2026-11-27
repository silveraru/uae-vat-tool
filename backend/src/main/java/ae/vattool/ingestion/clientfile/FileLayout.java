package ae.vattool.ingestion.clientfile;

import ae.vattool.ingestion.Templates;
import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.platform.web.DomainException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * How one client's own file maps onto an upload template (ING-03). It names the file's columns rather than
 * their positions, so a column moving does not matter, and says how the client writes dates and amounts.
 * A saved layout is never changed: each change is a new version, and each load names the version it used.
 *
 * @param sheet the workbook sheet to read, or the first sheet when the workbook has none of this name
 * @param headerRow the row the column names were found in when the layout was made, as a hint
 * @param encoding a CSV file's character set, or null to detect it
 * @param dateFormat how the file writes dates, from {@link #DATE_FORMATS}; dates a workbook holds as dates need none
 * @param numberFormat how the file writes amounts, from {@link #NUMBER_FORMATS}; amounts a workbook holds as numbers need none
 * @param skipWhenBlank a column that is blank on every row that is not data, such as totals and notes
 * @param negativeIsCreditNote a sale or purchase with negative amounts is a credit note, loaded with positive amounts
 * @param roundToFils amounts with more than two decimals are rounded half up, rather than refused
 * @param fields the template fields, each from a column of the file or a fixed value
 */
public record FileLayout(String sheet, Integer headerRow, String encoding, String dateFormat, String numberFormat, String skipWhenBlank,
                         boolean negativeIsCreditNote, boolean roundToFils, Map<String, FieldSource> fields) {

    /**
     * Where one template field comes from: a column, or a fixed value in template form. Values in the column can
     * be translated into the template's codes, matched without regard to case. On net_amount, grossLessVat means
     * the column holds the gross amount and net is gross less VAT.
     */
    public record FieldSource(String column, String fixed, Map<String, String> translate, boolean grossLessVat) {}

    public enum FieldType { TEXT, CODE, DATE, AMOUNT, PERCENT, FLAG, NUMBER }

    public static final List<String> DATE_FORMATS = List.of(
            "dd/MM/yyyy", "MM/dd/yyyy", "yyyy-MM-dd", "yyyy/MM/dd", "dd-MM-yyyy", "dd.MM.yyyy", "dd-MMM-yyyy", "dd MMM yyyy", "dd/MM/yy");
    public static final List<String> NUMBER_FORMATS = List.of("1,234.56", "1.234,56", "1 234,56", "1234.56");
    public static final List<String> ENCODINGS = List.of("UTF-8", "UTF-16LE", "UTF-16BE", "windows-1256", "windows-1252");

    /** Kinds a client's own file can be. FX rates come from the Central Bank, and UBL has its own route. */
    public static final Set<Kind> KINDS = EnumSet.complementOf(EnumSet.of(Kind.FX, Kind.UBL));

    private static final Set<Kind> SALES_AND_PURCHASES = EnumSet.of(Kind.AR, Kind.AP, Kind.VAT_SUBLEDGER);
    private static final int MAX_NAME = 120;

    public static Kind kind(String kind) {
        Kind k = Templates.parseKind(kind);
        if (!KINDS.contains(k)) {
            throw DomainException.invalid("CLIENT_FILE_KIND_UNSUPPORTED", "A client's own file cannot be loaded as " + k + ". Use its own upload.");
        }
        return k;
    }

    /** What a template field holds, from its name, as the connector mapping reads it (see RowMapper). */
    public static FieldType type(Kind kind, String field) {
        if (!Templates.allowedValues(kind, field).isEmpty()) {
            return FieldType.CODE;
        }
        if (field.endsWith("_date") || Set.of("period_end", "tax_year_start", "first_used_on").contains(field)) {
            return FieldType.DATE;
        }
        if (field.endsWith("_amount") || field.endsWith("_aed") || Set.of("debit", "credit", "balance").contains(field)) {
            return FieldType.AMOUNT;
        }
        if (field.endsWith("_pct")) {
            return FieldType.PERCENT;
        }
        if (Set.of("has_tax_invoice", "void").contains(field)) {
            return FieldType.FLAG;
        }
        if ("line_no".equals(field)) {
            return FieldType.NUMBER;
        }
        return FieldType.TEXT;
    }

    /** The file's columns this layout reads. A later file fits the layout when it has all of them. */
    public Set<String> columns() {
        Set<String> out = new LinkedHashSet<>();
        if (fields != null) {
            fields.values().forEach(f -> {
                if (f != null && f.column() != null && !f.column().isBlank()) {
                    out.add(f.column());
                }
            });
        }
        if (skipWhenBlank != null && !skipWhenBlank.isBlank()) {
            out.add(skipWhenBlank);
        }
        return out;
    }

    /**
     * The same layout in one canonical form: blank entries dropped and keys sorted, so a layout saved again
     * without a real change is recognised as the version already saved.
     */
    public FileLayout normalised() {
        Map<String, FieldSource> out = new TreeMap<>();
        if (fields != null) {
            fields.forEach((field, f) -> {
                if (f == null) {
                    return;
                }
                String column = blankToNull(f.column());
                String fixed = column == null ? blankToNull(f.fixed()) : null;
                if (column == null && fixed == null) {
                    return;
                }
                Map<String, String> translate = new TreeMap<>();
                if (column != null && f.translate() != null) {
                    f.translate().forEach((from, to) -> {
                        if (from != null && !from.isBlank() && to != null && !to.isBlank()) {
                            translate.put(from.trim(), to.trim());
                        }
                    });
                }
                out.put(field, new FieldSource(column, fixed, translate, column != null && f.grossLessVat()));
            });
        }
        return new FileLayout(blankToNull(sheet), headerRow, blankToNull(encoding), blankToNull(dateFormat), blankToNull(numberFormat),
                blankToNull(skipWhenBlank), negativeIsCreditNote, roundToFils, out);
    }

    /**
     * Refuses a layout that cannot be loaded: a required field with no source, a column the file does not have,
     * or a fixed or translated value the template would refuse. Columns are matched without regard to case.
     */
    public void validate(Kind kind, Collection<String> fileColumns) {
        if (!KINDS.contains(kind)) {
            throw DomainException.invalid("CLIENT_FILE_KIND_UNSUPPORTED", "A client's own file cannot be loaded as " + kind + ". Use its own upload.");
        }
        Map<String, FieldSource> f = fields == null ? Map.of() : fields;
        List<String> known = Templates.fields(kind);
        List<String> unknown = f.keySet().stream().filter(name -> !known.contains(name)).toList();
        if (!unknown.isEmpty()) {
            throw DomainException.invalid("LAYOUT_FIELD_UNKNOWN", "Not fields of this template: " + String.join(", ", unknown));
        }
        List<String> missing = Templates.required(kind).stream().filter(name -> !f.containsKey(name)).toList();
        if (!missing.isEmpty()) {
            throw DomainException.invalid("LAYOUT_REQUIRED_FIELD_MISSING", "Say where these come from: " + String.join(", ", missing));
        }
        Set<String> present = new java.util.HashSet<>();
        fileColumns.forEach(c -> present.add(ClientSheet.key(c)));
        List<String> absent = columns().stream().filter(c -> !present.contains(ClientSheet.key(c))).toList();
        if (!absent.isEmpty()) {
            throw DomainException.invalid("LAYOUT_COLUMNS_MISSING", "The file has no column " + String.join(", ", absent));
        }
        if (dateFormat != null && !DATE_FORMATS.contains(dateFormat)) {
            throw DomainException.invalid("LAYOUT_DATE_FORMAT_INVALID", "Date format must be one of " + DATE_FORMATS);
        }
        if (numberFormat != null && !NUMBER_FORMATS.contains(numberFormat)) {
            throw DomainException.invalid("LAYOUT_NUMBER_FORMAT_INVALID", "Number format must be one of " + NUMBER_FORMATS);
        }
        if (encoding != null && !ENCODINGS.contains(encoding)) {
            throw DomainException.invalid("LAYOUT_ENCODING_INVALID", "Encoding must be one of " + ENCODINGS);
        }
        if (negativeIsCreditNote && !SALES_AND_PURCHASES.contains(kind)) {
            throw DomainException.invalid("LAYOUT_OPTION_INVALID", "Only sales and purchases can turn negative amounts into credit notes");
        }
        if (sheet != null && sheet.length() > MAX_NAME) {
            throw DomainException.invalid("LAYOUT_OPTION_INVALID", "The sheet name is too long");
        }
        f.forEach((field, source) -> {
            if (source.grossLessVat() && !("net_amount".equals(field) && f.containsKey("vat_amount") && SALES_AND_PURCHASES.contains(kind))) {
                throw DomainException.invalid("LAYOUT_OPTION_INVALID", "Only a sale's or purchase's net amount can be gross less VAT, and only with a VAT column");
            }
            List<String> allowed = Templates.allowedValues(kind, field);
            if (source.fixed() != null) {
                checkValue(kind, field, source.fixed(), allowed);
            }
            if (source.translate() != null && !allowed.isEmpty()) {
                source.translate().values().forEach(v -> checkValue(kind, field, v, allowed));
            }
        });
    }

    private static void checkValue(Kind kind, String field, String value, List<String> allowed) {
        String v = value.trim();
        boolean ok = switch (type(kind, field)) {
            case CODE -> allowed.contains(v.toUpperCase(Locale.ROOT));
            case DATE -> parses(() -> LocalDate.parse(v));
            case AMOUNT, PERCENT -> parses(() -> new BigDecimal(v));
            case NUMBER -> v.matches("[1-9][0-9]{0,8}");
            case FLAG -> Set.of("TRUE", "FALSE", "YES", "NO", "Y", "N", "1", "0").contains(v.toUpperCase(Locale.ROOT));
            case TEXT -> v.length() <= 500;
        };
        if (!ok) {
            throw DomainException.invalid("LAYOUT_VALUE_INVALID", "\"" + v + "\" is not a value " + field + " accepts"
                    + (allowed.isEmpty() ? "" : ": use one of " + String.join(", ", allowed)));
        }
    }

    private static boolean parses(Runnable parse) {
        try {
            parse.run();
            return true;
        } catch (DateTimeParseException | NumberFormatException e) {
            return false;
        }
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** A layout's name: what the preparer called it, trimmed and of a sensible length. */
    public static String name(String name) {
        String n = blankToNull(name);
        if (n == null) {
            throw DomainException.invalid("LAYOUT_NAME_REQUIRED", "Give the layout a name, such as the system the client exports from");
        }
        if (n.length() > MAX_NAME) {
            throw DomainException.invalid("LAYOUT_NAME_REQUIRED", "Keep the layout's name under " + MAX_NAME + " characters");
        }
        return n;
    }
}
