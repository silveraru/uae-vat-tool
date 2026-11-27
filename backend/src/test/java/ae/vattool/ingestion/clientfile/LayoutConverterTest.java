package ae.vattool.ingestion.clientfile;

import static org.assertj.core.api.Assertions.assertThat;

import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.ingestion.clientfile.FileLayout.FieldSource;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LayoutConverterTest {

    private static FieldSource column(String name) {
        return new FieldSource(name, null, Map.of(), false);
    }

    /** A sales layout over columns named after their fields, with the given overrides. */
    private static FileLayout sales(String dateFormat, String numberFormat, boolean negativeIsCredit, boolean round, Map<String, FieldSource> extra) {
        Map<String, FieldSource> fields = new LinkedHashMap<>();
        fields.put("doc_type", new FieldSource(null, "TAX_INVOICE", Map.of(), false));
        fields.put("doc_number", column("No"));
        fields.put("doc_date", column("Date"));
        fields.put("net_amount", column("Net"));
        fields.put("vat_amount", column("VAT"));
        fields.putAll(extra);
        return new FileLayout(null, 1, null, dateFormat, numberFormat, "No", negativeIsCredit, round, fields).normalised();
    }

    private static LayoutConverter converter(FileLayout layout) {
        Map<String, String> columns = new HashMap<>();
        layout.columns().forEach(c -> columns.put(c, c));
        return new LayoutConverter(Kind.AR, layout, columns);
    }

    private static Map<String, String> row(String... pairs) {
        Map<String, String> r = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            r.put(pairs[i], pairs[i + 1]);
        }
        return r;
    }

    private static LayoutConverter.Converted convert(FileLayout layout, Map<String, String> values) {
        return converter(layout).convert(values, Set.of());
    }

    @ParameterizedTest
    @CsvSource({
            "dd/MM/yyyy, 03/04/2027, 2027-04-03",
            "dd/MM/yyyy, 3/4/2027, 2027-04-03",
            "dd/MM/yyyy, 03/04/2027 00:00:00, 2027-04-03",
            "MM/dd/yyyy, 04/03/2027, 2027-04-03",
            "yyyy-MM-dd, 2027-04-03, 2027-04-03",
            "yyyy/MM/dd, 2027/4/3, 2027-04-03",
            "dd-MM-yyyy, 03-04-2027, 2027-04-03",
            "dd.MM.yyyy, 03.04.2027, 2027-04-03",
            "dd-MMM-yyyy, 03-Apr-2027, 2027-04-03",
            "dd MMM yyyy, 3 APR 2027, 2027-04-03",
            "dd/MM/yy, 03/04/27, 2027-04-03",
            "dd/MM/yyyy, 46480, 2027-04-03",
    })
    void datesAreReadAsTheClientWritesThem(String format, String written, String expected) {
        LayoutConverter.Converted c = convert(sales(format, null, false, false, Map.of()), row("No", "A1", "Date", written, "Net", "1", "VAT", "0.05"));

        assertThat(c.row()).containsEntry("doc_date", expected);
        assertThat(c.problems()).isEmpty();
    }

    @Test
    void anImpossibleDateIsReportedAndPassedThroughSoTheLoadRejectsIt() {
        LayoutConverter.Converted c = convert(sales("dd/MM/yyyy", null, false, false, Map.of()), row("No", "A1", "Date", "31/02/2027", "Net", "1", "VAT", "0"));

        assertThat(c.row()).containsEntry("doc_date", "31/02/2027");
        assertThat(c.problems()).extracting(LayoutConverter.Problem::code).containsExactly("DATE_UNREADABLE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1,234.56 | 1,234.50 | 1234.5",
            "1,234.56 | (1,234.50) | -1234.5",
            "1,234.56 | 1,234.50- | -1234.5",
            "1,234.56 | AED 1,234.50 | 1234.5",
            "1,234.56 | 1,234.50 aed | 1234.5",
            "1,234.56 | د.إ 1,234.50 | 1234.5",
            "1,234.56 | ١٬٢٣٤٫٥٠ | 1234.5",
            "1.234,56 | 1.234,50 | 1234.5",
            "1.234,56 | -50,00 | -50",
            "1 234,56 | 1 234,50 | 1234.5",
            "1234.56 | 1234.50 | 1234.5",
    })
    void amountsAreReadAsTheClientWritesThem(String format, String written, String expected) {
        assertThat(LayoutConverter.parseNumber(written, format)).isEqualByComparingTo(new BigDecimal(expected));
    }

    @Test
    void whatIsNotAnAmountIsNotGuessedAt() {
        assertThat(LayoutConverter.parseNumber("abc", "1,234.56")).isNull();
        assertThat(LayoutConverter.parseNumber("1,234.50", "1234.56")).isNull();
        LayoutConverter.Converted c = convert(sales("dd/MM/yyyy", null, false, false, Map.of()), row("No", "A1", "Date", "01/01/2027", "Net", "n/a", "VAT", "0"));
        assertThat(c.row()).containsEntry("net_amount", "n/a");
        assertThat(c.problems()).extracting(LayoutConverter.Problem::code).containsExactly("AMOUNT_UNREADABLE");
    }

    @Test
    void aWorkbookNumberIsReadAsANumberWhateverTheFormat() {
        FileLayout layout = sales("dd/MM/yyyy", "1.234,56", false, false, Map.of());

        LayoutConverter.Converted c = converter(layout).convert(row("No", "A1", "Date", "2027-01-05", "Net", "1234.5", "VAT", "61.73"), Set.of("Net", "VAT"));

        assertThat(c.row()).containsEntry("net_amount", "1234.5").containsEntry("vat_amount", "61.73");
    }

    @Test
    void codedValuesAreTranslatedAndUnknownOnesReported() {
        FileLayout layout = sales("dd/MM/yyyy", null, false, false, Map.of(
                "doc_type", new FieldSource("Type", null, Map.of("Invoice", "TAX_INVOICE", "credit note", "CREDIT_NOTE"), false)));
        LayoutConverter conv = converter(layout);

        assertThat(conv.convert(row("No", "A1", "Date", "01/01/2027", "Net", "1", "VAT", "0", "Type", "INVOICE"), Set.of()).row())
                .containsEntry("doc_type", "TAX_INVOICE");
        assertThat(conv.convert(row("No", "A2", "Date", "01/01/2027", "Net", "1", "VAT", "0", "Type", "Credit  Note"), Set.of()).row())
                .containsEntry("doc_type", "CREDIT_NOTE");
        assertThat(conv.convert(row("No", "A3", "Date", "01/01/2027", "Net", "1", "VAT", "0", "Type", "tax_invoice"), Set.of()).row())
                .containsEntry("doc_type", "TAX_INVOICE");
        LayoutConverter.Converted unknown = conv.convert(row("No", "A4", "Date", "01/01/2027", "Net", "1", "VAT", "0", "Type", "Proforma"), Set.of());
        assertThat(unknown.row()).containsEntry("doc_type", "Proforma");
        assertThat(unknown.problems()).extracting(LayoutConverter.Problem::code).containsExactly("VALUE_NOT_TRANSLATED");
    }

    @Test
    void aFixedValueFillsEveryRow() {
        FileLayout layout = sales("dd/MM/yyyy", null, false, false, Map.of("currency", new FieldSource(null, "AED", Map.of(), false)));

        assertThat(convert(layout, row("No", "A1", "Date", "01/01/2027", "Net", "1", "VAT", "0")).row())
                .containsEntry("currency", "AED").containsEntry("doc_type", "TAX_INVOICE");
    }

    @Test
    void negativeAmountsBecomeACreditNoteWithPositiveAmountsWhenTheLayoutSaysSo() {
        LayoutConverter.Converted c = convert(sales("dd/MM/yyyy", null, true, false, Map.of()), row("No", "R1", "Date", "01/01/2027", "Net", "-100.00", "VAT", "(5.00)"));

        assertThat(c.creditNoteFromNegative()).isTrue();
        assertThat(c.row()).containsEntry("doc_type", "CREDIT_NOTE").containsEntry("net_amount", "100").containsEntry("vat_amount", "5");
        assertThat(convert(sales("dd/MM/yyyy", null, false, false, Map.of()), row("No", "R1", "Date", "01/01/2027", "Net", "-100.00", "VAT", "-5.00")).row())
                .containsEntry("doc_type", "TAX_INVOICE").containsEntry("net_amount", "-100");
    }

    @Test
    void amountsOfOppositeSignsAreNotTakenForACreditNote() {
        LayoutConverter.Converted c = convert(sales("dd/MM/yyyy", null, true, false, Map.of()), row("No", "R1", "Date", "01/01/2027", "Net", "-100", "VAT", "5"));

        assertThat(c.creditNoteFromNegative()).isFalse();
        assertThat(c.row()).containsEntry("doc_type", "TAX_INVOICE");
        assertThat(c.problems()).extracting(LayoutConverter.Problem::code).containsExactly("SIGNS_DIFFER");
    }

    @Test
    void netCanBeTheGrossLessVat() {
        FileLayout layout = sales("dd/MM/yyyy", null, false, false, Map.of("net_amount", new FieldSource("Total", null, Map.of(), true)));

        assertThat(convert(layout, row("No", "A1", "Date", "01/01/2027", "Total", "1,050.00", "VAT", "50.00")).row())
                .containsEntry("net_amount", "1000");
    }

    @Test
    void moreThanFilsIsRoundedOnlyWhenTheLayoutSaysSo() {
        Map<String, String> values = row("No", "A1", "Date", "01/01/2027", "Net", "1040.50", "VAT", "52.025");

        assertThat(convert(sales("dd/MM/yyyy", null, false, true, Map.of()), values).row()).containsEntry("vat_amount", "52.03");
        LayoutConverter.Converted strict = convert(sales("dd/MM/yyyy", null, false, false, Map.of()), values);
        assertThat(strict.row()).containsEntry("vat_amount", "52.025");
        assertThat(strict.problems()).extracting(LayoutConverter.Problem::code).containsExactly("TOO_PRECISE");
    }

    @Test
    void rowsThatAreNotDataAreSkippedWithAReason() {
        LayoutConverter conv = converter(sales("dd/MM/yyyy", null, false, false, Map.of()));

        assertThat(conv.skipReason(row("No", "", "Date", "", "Net", "3,000.00", "VAT", "150.00"))).contains(LayoutConverter.SKIP_BLANK_COLUMN);
        assertThat(conv.skipReason(row("No", "No", "Date", "Date", "Net", "Net", "VAT", "VAT"))).contains(LayoutConverter.SKIP_REPEATED_HEADER);
        assertThat(conv.skipReason(row("No", "A1", "Date", "01/01/2027", "Net", "1", "VAT", "0"))).isEmpty();
    }

    @Test
    void aRequiredFieldLeftBlankIsReported() {
        FileLayout noSkip = new FileLayout(null, 1, null, "dd/MM/yyyy", null, null, false, false,
                sales("dd/MM/yyyy", null, false, false, Map.of()).fields());

        assertThat(convert(noSkip, row("No", "A1", "Date", "", "Net", "1", "VAT", "0")).problems())
                .extracting(LayoutConverter.Problem::field, LayoutConverter.Problem::code)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("doc_date", "REQUIRED_BLANK"));
    }

    @Test
    void aTrnWrittenInGroupsIsStillItsFifteenDigits() {
        FileLayout layout = sales("dd/MM/yyyy", null, false, false, Map.of("counterparty_trn", column("TRN")));

        assertThat(convert(layout, row("No", "A1", "Date", "01/01/2027", "Net", "1", "VAT", "0", "TRN", "100-0000-0000-0901")).row())
                .containsEntry("counterparty_trn", "100000000000901");
    }

    @Test
    void theOutputHoldsTemplateFieldsOnly() {
        LayoutConverter.Converted c = convert(sales("dd/MM/yyyy", null, false, false, Map.of()),
                row("No", "A1", "Date", "01/01/2027", "Net", "1", "VAT", "0", "Salesperson", "Omar"));

        assertThat(c.row().keySet()).containsExactlyInAnyOrderElementsOf(List.of("doc_type", "doc_number", "doc_date", "net_amount", "vat_amount"));
    }
}
