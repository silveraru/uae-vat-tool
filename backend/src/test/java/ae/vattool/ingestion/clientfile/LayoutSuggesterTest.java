package ae.vattool.ingestion.clientfile;

import static org.assertj.core.api.Assertions.assertThat;

import ae.vattool.ingestion.Templates.Kind;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LayoutSuggesterTest {

    @Test
    void englishColumnNamesFindTheirFields() {
        Map<String, String> m = LayoutSuggester.match(Kind.AR,
                List.of("Inv No.", "Invoice Date", "Due Date", "Customer", "Customer TRN", "Taxable Amount", "VAT", "Total", "Branch", "Tax Code"));

        assertThat(m).containsEntry("doc_number", "Inv No.").containsEntry("doc_date", "Invoice Date").containsEntry("agreed_payment_date", "Due Date")
                .containsEntry("counterparty_name", "Customer").containsEntry("counterparty_trn", "Customer TRN")
                .containsEntry("net_amount", "Taxable Amount").containsEntry("vat_amount", "VAT").containsEntry("establishment_code", "Branch")
                .containsEntry("tax_code", "Tax Code").containsEntry("gross", "Total");
    }

    @Test
    void arabicColumnNamesFindTheirFields() {
        Map<String, String> m = LayoutSuggester.match(Kind.AR,
                List.of("رقم الفاتورة", "التاريخ", "اسم العميل", "الرقم الضريبي", "المبلغ الخاضع للضريبة", "ضريبة القيمة المضافة", "الإجمالي"));

        assertThat(m).containsEntry("doc_number", "رقم الفاتورة").containsEntry("doc_date", "التاريخ").containsEntry("counterparty_name", "اسم العميل")
                .containsEntry("counterparty_trn", "الرقم الضريبي").containsEntry("net_amount", "المبلغ الخاضع للضريبة")
                .containsEntry("vat_amount", "ضريبة القيمة المضافة").containsEntry("gross", "الإجمالي");
    }

    @Test
    void aLineNumberIsNotTakenForTheDocumentNumber() {
        Map<String, String> m = LayoutSuggester.match(Kind.AR, List.of("Line No", "Invoice Number", "Date", "Net", "VAT"));

        assertThat(m).containsEntry("doc_number", "Invoice Number").containsEntry("line_no", "Line No");
    }

    @Test
    void aGrossColumnWithNoNetMakesNetTheGrossLessVat() {
        ClientSheet.Header header = new ClientSheet.Header(1, List.of("Bill No", "Date", "Total incl. VAT", "VAT"));

        FileLayout layout = LayoutSuggester.suggest(Kind.AP, null, header, List.of(), Map.of());

        assertThat(layout.fields().get("net_amount").column()).isEqualTo("Total incl. VAT");
        assertThat(layout.fields().get("net_amount").grossLessVat()).isTrue();
        assertThat(layout.fields().get("doc_type").fixed()).isEqualTo("TAX_INVOICE");
        assertThat(layout.skipWhenBlank()).isEqualTo("Bill No");
    }

    @Test
    void theDateFormatIsTheOneThatReadsEveryValue() {
        assertThat(LayoutSuggester.guessDateFormat(List.of("13/01/2027", "05/02/2027"))).isEqualTo(new LayoutSuggester.DateGuess("dd/MM/yyyy", false));
        assertThat(LayoutSuggester.guessDateFormat(List.of("01/13/2027", "02/05/2027")).format()).isEqualTo("MM/dd/yyyy");
        assertThat(LayoutSuggester.guessDateFormat(List.of("05-Jan-2027")).format()).isEqualTo("dd-MMM-yyyy");
        assertThat(LayoutSuggester.guessDateFormat(List.of("2027-01-05 00:00:00")).format()).isEqualTo("dd/MM/yyyy");
    }

    @Test
    void datesThatReadEitherWayAreFlagged() {
        assertThat(LayoutSuggester.guessDateFormat(List.of("01/02/2027", "03/04/2027"))).isEqualTo(new LayoutSuggester.DateGuess("dd/MM/yyyy", true));
    }

    @Test
    void theNumberFormatComesFromTheShapeOfTheAmounts() {
        assertThat(LayoutSuggester.guessNumberFormat(List.of("1.234,50"))).isEqualTo("1.234,56");
        assertThat(LayoutSuggester.guessNumberFormat(List.of("99,00"))).isEqualTo("1.234,56");
        assertThat(LayoutSuggester.guessNumberFormat(List.of("1 234,50"))).isEqualTo("1 234,56");
        assertThat(LayoutSuggester.guessNumberFormat(List.of("1,234.50", "AED 99.00"))).isEqualTo("1,234.56");
    }

    @Test
    void documentTypesAreTranslatedWhereTheirWordingIsPlain() {
        Map<String, String> t = LayoutSuggester.translations(Kind.AR, "doc_type",
                List.of("Invoice", "Credit Note", "Sales Return", "Debit Note", "Proforma", "TAX_INVOICE", "فاتورة ضريبية"));

        assertThat(t).containsEntry("Invoice", "TAX_INVOICE").containsEntry("Credit Note", "CREDIT_NOTE").containsEntry("Sales Return", "CREDIT_NOTE")
                .containsEntry("Debit Note", "DEBIT_NOTE").containsEntry("فاتورة ضريبية", "TAX_INVOICE")
                .doesNotContainKeys("Proforma", "TAX_INVOICE");
    }

    @Test
    void aSuggestionForASheetWithNegativeSalesTurnsThemIntoCreditNotes() {
        ClientSheet.Header header = new ClientSheet.Header(3, List.of("Invoice No", "Date", "Net", "VAT"));
        List<ClientSheet.Record> sample = List.of(
                new ClientSheet.Record(4, Map.of("Invoice No", "A1", "Date", "05/01/2027", "Net", "1,000.00", "VAT", "50.00"), Set.of()),
                new ClientSheet.Record(5, Map.of("Invoice No", "A2", "Date", "13/01/2027", "Net", "-200.00", "VAT", "-10.00"), Set.of()));

        FileLayout layout = LayoutSuggester.suggest(Kind.AR, "Sales", header, sample, Map.of());

        assertThat(layout.negativeIsCreditNote()).isTrue();
        assertThat(layout.dateFormat()).isEqualTo("dd/MM/yyyy");
        assertThat(layout.numberFormat()).isEqualTo("1,234.56");
        assertThat(layout.headerRow()).isEqualTo(3);
        assertThat(layout.sheet()).isEqualTo("Sales");
    }
}
