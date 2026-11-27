package ae.vattool.ingestion.clientfile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ae.vattool.platform.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientSheetTest {

    @TempDir Path dir;

    private Path write(String name, byte[] content) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, content);
        return p;
    }

    private static List<ClientSheet.Record> records(ClientSheet sheet, String sheetName) {
        ClientSheet.Header header = ClientSheet.detectHeader(sheet.top(sheetName, ClientSheet.HEADER_SEARCH_ROWS));
        try (Stream<ClientSheet.Record> rows = sheet.records(sheetName, header)) {
            return rows.toList();
        }
    }

    @Test
    void aSemicolonExportWithATitleLineFindsItsColumnNamesAndKeepsTheClientsRowNumbers() throws Exception {
        Path file = write("sales.csv", "Sales register January 2027\n\nInvoice No;Date;Amount\nA1;05/01/2027;1.234,50\nA2;06/01/2027;99,00\n"
                .getBytes(StandardCharsets.UTF_8));

        try (ClientSheet sheet = ClientSheet.open("sales.csv", file, null)) {
            assertThat(sheet.delimiter()).isEqualTo(";");
            assertThat(sheet.encoding()).isEqualTo("UTF-8");
            ClientSheet.Header header = ClientSheet.detectHeader(sheet.top(null, 30));
            assertThat(header.rowNo()).isEqualTo(3);
            assertThat(header.columns()).containsExactly("Invoice No", "Date", "Amount");
            List<ClientSheet.Record> rows = records(sheet, null);
            assertThat(rows).extracting(ClientSheet.Record::rowNo).containsExactly(4, 5);
            assertThat(rows.get(0).values()).containsEntry("Invoice No", "A1").containsEntry("Amount", "1.234,50");
        }
    }

    @Test
    void textInWindowsArabicIsReadAsArabic() throws Exception {
        String text = "رقم الفاتورة,اسم العميل\nA-1,شركة الخليج\n";
        Path file = write("arabic.csv", text.getBytes(Charset.forName("windows-1256")));

        try (ClientSheet sheet = ClientSheet.open("arabic.csv", file, null)) {
            assertThat(sheet.encoding()).isEqualTo("windows-1256");
            assertThat(records(sheet, null).get(0).values()).containsEntry("اسم العميل", "شركة الخليج");
        }
    }

    @Test
    void unicodeTextFromExcelIsReadWithOrWithoutItsMark() throws Exception {
        byte[] body = "Invoice No\tAmount\nA1\t10.00\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] withMark = new byte[body.length + 2];
        withMark[0] = (byte) 0xFF;
        withMark[1] = (byte) 0xFE;
        System.arraycopy(body, 0, withMark, 2, body.length);

        for (Path file : List.of(write("marked.txt", withMark), write("unmarked.txt", body))) {
            try (ClientSheet sheet = ClientSheet.open(file.getFileName().toString(), file, null)) {
                assertThat(sheet.encoding()).isEqualTo("UTF-16LE");
                assertThat(sheet.delimiter()).isEqualTo("\t");
                assertThat(records(sheet, null).get(0).values()).containsEntry("Invoice No", "A1").containsEntry("Amount", "10.00");
            }
        }
    }

    @Test
    void aGivenEncodingWinsOverDetection() throws Exception {
        Path file = write("latin.csv", "Name,Amount\nCafé,1\n".getBytes(Charset.forName("windows-1252")));

        try (ClientSheet sheet = ClientSheet.open("latin.csv", file, "windows-1252")) {
            assertThat(records(sheet, null).get(0).values()).containsEntry("Name", "Café");
        }
    }

    @Test
    void blankAndRepeatedColumnNamesStillGetNamesOfTheirOwn() throws Exception {
        Path file = write("dup.csv", "Amount,,Amount,Note\n1,2,3,x\n".getBytes(StandardCharsets.UTF_8));

        try (ClientSheet sheet = ClientSheet.open("dup.csv", file, null)) {
            assertThat(ClientSheet.detectHeader(sheet.top(null, 30)).columns()).containsExactly("Amount", "Column B", "Amount (2)", "Note");
        }
    }

    @Test
    void invisibleMarksAroundArabicTextAreDropped() {
        assertThat(ClientSheet.clean("‏شركة الخليج‎ ")).isEqualTo("شركة الخليج");
        assertThat(ClientSheet.clean("﻿Invoice No")).isEqualTo("Invoice No");
    }

    @Test
    void columnLettersRunLikeExcels() {
        assertThat(List.of(ClientSheet.letters(0), ClientSheet.letters(25), ClientSheet.letters(26), ClientSheet.letters(27), ClientSheet.letters(701)))
                .containsExactly("A", "Z", "AA", "AB", "ZZ");
    }

    @Test
    void aWorkbookIsReadByItsSheetAndItsTypedCellsAreMarked() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.createSheet("Notes").createRow(0).createCell(0).setCellValue("Ignore me");
            Sheet s = wb.createSheet("Sales");
            s.createRow(0).createCell(0).setCellValue("Sales register");
            Row h = s.createRow(2);
            String[] head = {"Invoice No", "Date", "Amount", "Rate", "Sum"};
            for (int i = 0; i < head.length; i++) {
                h.createCell(i).setCellValue(head[i]);
            }
            Row r = s.createRow(3);
            r.createCell(0).setCellValue("A1");
            CellStyle date = wb.createCellStyle();
            date.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
            var d = r.createCell(1);
            d.setCellValue(LocalDate.of(2027, 1, 5));
            d.setCellStyle(date);
            r.createCell(2).setCellValue(0.1 + 0.2);
            CellStyle pct = wb.createCellStyle();
            pct.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("0%"));
            var p = r.createCell(3);
            p.setCellValue(0.05);
            p.setCellStyle(pct);
            r.createCell(4).setCellFormula("100.1+0.2");
            wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            wb.write(out);
            xlsx = out.toByteArray();
        }
        Path file = write("book.xlsx", xlsx);

        try (ClientSheet sheet = ClientSheet.open("book.xlsx", file, null)) {
            assertThat(sheet.sheets()).containsExactly("Notes", "Sales");
            assertThat(sheet.sheetName("Sales")).isEqualTo("Sales");
            assertThat(sheet.sheetName("March")).isEqualTo("Notes");
            List<ClientSheet.Record> rows = records(sheet, "Sales");
            assertThat(rows).hasSize(1);
            ClientSheet.Record row = rows.get(0);
            assertThat(row.rowNo()).isEqualTo(4);
            assertThat(row.values()).containsEntry("Date", "2027-01-05").containsEntry("Amount", "0.3").containsEntry("Rate", "5")
                    .containsEntry("Sum", "100.3");
            assertThat(row.typed()).contains("Date", "Amount", "Rate", "Sum").doesNotContain("Invoice No");
        }
    }

    @Test
    void anOldExcelFileIsRead() throws Exception {
        byte[] xls;
        try (Workbook wb = new HSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet s = wb.createSheet("Data");
            Row h = s.createRow(0);
            h.createCell(0).setCellValue("Invoice No");
            h.createCell(1).setCellValue("Amount");
            Row r = s.createRow(1);
            r.createCell(0).setCellValue("A1");
            r.createCell(1).setCellValue(1234.5);
            wb.write(out);
            xls = out.toByteArray();
        }
        Path file = write("old.xls", xls);

        try (ClientSheet sheet = ClientSheet.open("old.xls", file, null)) {
            assertThat(records(sheet, "Data").get(0).values()).containsEntry("Invoice No", "A1").containsEntry("Amount", "1234.5");
        }
    }

    @Test
    void theColumnNamesAreFoundWhereverTheTitleEndsThisMonth() {
        List<ClientSheet.Row> top = List.of(
                new ClientSheet.Row(1, List.of("Sales register"), new java.util.BitSet()),
                new ClientSheet.Row(2, List.of("Period: February 2027"), new java.util.BitSet()),
                new ClientSheet.Row(3, List.of("Printed 3 March"), new java.util.BitSet()),
                new ClientSheet.Row(4, List.of("INVOICE NO", "date ", "Amount"), new java.util.BitSet()));

        assertThat(ClientSheet.findHeader(top, List.of("Invoice No", "Date"), 3)).get().extracting(ClientSheet.Header::rowNo).isEqualTo(4);
        assertThat(ClientSheet.findHeader(top, List.of("Invoice No", "Customer"), 3)).isEmpty();
    }

    @Test
    void aFileOfAnotherKindIsRefused() throws Exception {
        Path file = write("scan.pdf", "%PDF".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> ClientSheet.open("scan.pdf", file, null)).isInstanceOf(DomainException.class)
                .extracting("code").isEqualTo("CLIENT_FILE_TYPE_UNSUPPORTED");
    }
}
