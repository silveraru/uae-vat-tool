package ae.vattool.ingestion.clientfile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ae.vattool.ingestion.SftpInboxPoller;
import ae.vattool.support.IntegrationTest;
import ae.vattool.support.Scenario;
import ae.vattool.support.TestClient;
import ae.vattool.support.TestWorld.TestUser;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** A client's own spreadsheets, from the first mapping to next month's file, through the real API. */
class ClientFileTest extends IntegrationTest {

    @Autowired JdbcClient jdbc;
    @Autowired ClientFileService clientFiles;

    Scenario s;
    UUID entity;
    // Built once: a workbook records when it was made, so building it again a second later is a different file.
    byte[] jan;
    byte[] feb;

    @BeforeEach
    void setUp() throws Exception {
        s = new Scenario(mvc, world);
        entity = s.cleanEntity();
        jan = januaryBook();
        feb = februaryBook();
    }

    // ---- Files as a client sends them ----

    private static Object[] sale(String no, String date, String type, Object net, Object vat, String order) {
        return new Object[] {no, date, "Gulf Traders", Scenario.CUSTOMER, type, net, vat, "DXB-1", "S5", order};
    }

    /** A sales register as the client's system prints it: title lines above the columns and a totals line below. */
    private static byte[] salesBook(int extraTitleRows, String period, Object[]... rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Sales");
            int r = 0;
            sheet.createRow(r++).createCell(0).setCellValue("Gulf Furnishings Trading LLC - Sales register");
            sheet.createRow(r++).createCell(0).setCellValue("Period: " + period);
            for (int i = 0; i < extraTitleRows; i++) {
                sheet.createRow(r++).createCell(0).setCellValue("Printed by the accounts team");
            }
            r++;
            String[] head = {"Inv No.", "Date", "Customer", "Customer TRN", "Type", "Taxable Amount", "VAT", "Branch", "Tax Code", "Order No"};
            Row h = sheet.createRow(r++);
            for (int i = 0; i < head.length; i++) {
                h.createCell(i).setCellValue(head[i]);
            }
            for (Object[] row : rows) {
                Row x = sheet.createRow(r++);
                for (int i = 0; i < row.length; i++) {
                    if (row[i] instanceof Number n) {
                        x.createCell(i).setCellValue(n.doubleValue());
                    } else if (row[i] != null) {
                        x.createCell(i).setCellValue(row[i].toString());
                    }
                }
            }
            Row total = sheet.createRow(r);
            total.createCell(2).setCellValue("Total");
            total.createCell(5).setCellValue(9999);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] januaryBook() throws Exception {
        return salesBook(0, "January 2027",
                sale("INV-101", "05/01/2027", "Invoice", 1000, 50, "SO-9001"),
                sale("INV-102", "13/01/2027", "Invoice", "2,000.00", "100.00", "SO-9002"),
                sale("CN-7", "20/01/2027", "Credit Note", 500, 25, "SO-9003"));
    }

    private static byte[] februaryBook() throws Exception {
        return salesBook(1, "February 2027",
                sale("INV-201", "03/02/2027", "Invoice", 800, 40, "SO-9101"),
                sale("INV-202", "17/02/2027", "Invoice", "1,200.00", "60.00", "SO-9102"));
    }

    // ---- The API ----

    private ResultActions call(TestUser user, UUID to, String action, String fileName, byte[] content, Map<String, String> params) throws Exception {
        MockMultipartHttpServletRequestBuilder req = multipart("/api/entities/" + to + "/client-files/" + action)
                .file(new MockMultipartFile("file", fileName, "application/octet-stream", content));
        params.forEach(req::param);
        return mvc.perform(req.with(user.auth()));
    }

    private JsonNode ok(ResultActions r) throws Exception {
        return TestClient.read(r.andExpect(status().isOk()));
    }

    private JsonNode preview(String fileName, byte[] content) throws Exception {
        return ok(call(s.preparer, entity, "preview", fileName, content, Map.of("kind", "AR")));
    }

    private JsonNode check(String fileName, byte[] content, JsonNode layout, String layoutId) throws Exception {
        return ok(call(s.preparer, entity, "check", fileName, content, layoutId == null
                ? Map.of("kind", "AR", "layout", layout.toString())
                : Map.of("kind", "AR", "layout", layout.toString(), "layoutId", layoutId)));
    }

    private JsonNode load(String fileName, byte[] content, JsonNode layout, String layoutId, String name, boolean removeEarlier) throws Exception {
        Map<String, String> params = new java.util.HashMap<>(Map.of("kind", "AR", "layout", layout.toString(), "removeEarlier", String.valueOf(removeEarlier)));
        if (layoutId != null) {
            params.put("layoutId", layoutId);
        }
        if (name != null) {
            params.put("name", name);
        }
        return ok(call(s.preparer, entity, "load", fileName, content, params));
    }

    private long count(String sql) {
        return world.queryInTenant(s.tenant, () -> jdbc.sql(sql).param(entity).query(Long.class).single());
    }

    private String openExceptions(UUID period) throws Exception {
        s.client.post(s.preparer, "/api/periods/" + period + "/reconcile", null);
        return s.client.get(s.preparer, "/api/periods/" + period + "/exceptions?status=OPEN").toString();
    }

    // ---- Reading and mapping ----

    @Test
    void aRegisterWithTitleLinesIsReadAndItsColumnsAreMapped() throws Exception {
        JsonNode p = preview("sales-jan.xlsx", jan);

        assertThat(p.get("headerRow").asInt()).isEqualTo(4);
        assertThat(p.get("sheet").asString()).isEqualTo("Sales");
        assertThat(p.get("fitsTemplate").asBoolean()).isFalse();
        assertThat(p.get("dataRows").asInt()).isEqualTo(4);
        JsonNode fields = p.get("suggested").get("fields");
        assertThat(fields.get("doc_number").get("column").asString()).isEqualTo("Inv No.");
        assertThat(fields.get("doc_date").get("column").asString()).isEqualTo("Date");
        assertThat(fields.get("net_amount").get("column").asString()).isEqualTo("Taxable Amount");
        assertThat(fields.get("vat_amount").get("column").asString()).isEqualTo("VAT");
        assertThat(fields.get("counterparty_trn").get("column").asString()).isEqualTo("Customer TRN");
        assertThat(fields.get("establishment_code").get("column").asString()).isEqualTo("Branch");
        assertThat(fields.get("doc_type").get("column").asString()).isEqualTo("Type");
        assertThat(fields.get("doc_type").get("translate").get("Invoice").asString()).isEqualTo("TAX_INVOICE");
        assertThat(fields.get("doc_type").get("translate").get("Credit Note").asString()).isEqualTo("CREDIT_NOTE");
        assertThat(p.get("suggested").get("dateFormat").asString()).isEqualTo("dd/MM/yyyy");
        assertThat(p.get("suggested").get("skipWhenBlank").asString()).isEqualTo("Inv No.");
        assertThat(p.get("dateAmbiguous").asBoolean()).isFalse();
    }

    @Test
    void aFileAlreadyInTheTemplateIsRecognised() throws Exception {
        byte[] csv = (Scenario.AR_HEAD + "TAX_INVOICE,A1,2027-01-05,100.00,5.00,S5,DXB-1," + Scenario.CUSTOMER + ",B2B\n").getBytes(StandardCharsets.UTF_8);

        assertThat(preview("template.csv", csv).get("fitsTemplate").asBoolean()).isTrue();
    }

    @Test
    void aCheckSaysWhatWouldLoadAndKeepsNothing() throws Exception {
        JsonNode layout = preview("sales-jan.xlsx", jan).get("suggested");

        JsonNode c = check("sales-jan.xlsx", jan, layout, null);

        assertThat(c.get("rowsRead").asInt()).isEqualTo(3);
        assertThat(c.get("rowsSkipped").asInt()).isEqualTo(1);
        assertThat(c.get("problems")).isEmpty();
        assertThat(c.get("ledger").get("loaded").asInt()).isEqualTo(3);
        assertThat(c.get("ledger").get("rejected").asInt()).isZero();
        assertThat(new BigDecimal(c.get("totalNet").asString())).isEqualByComparingTo("2500");
        assertThat(new BigDecimal(c.get("totalVat").asString())).isEqualByComparingTo("125");
        assertThat(new BigDecimal(c.get("vatPctOfNet").asString())).isEqualByComparingTo("5.00");
        assertThat(c.get("months").get(0).get("month").asString()).isEqualTo("2027-01");
        assertThat(c.get("sample").get(0).get("row").asInt()).isEqualTo(5);
        assertThat(c.get("sample").get(0).get("values").get("doc_date").asString()).isEqualTo("2027-01-05");
        assertThat(count("SELECT COUNT(*) FROM tax_line WHERE filer_entity_id = ?")).isZero();
        assertThat(count("SELECT COUNT(*) FROM ingest_batch WHERE entity_id = ?")).isZero();
        assertThat(count("SELECT COUNT(*) FROM source_document WHERE filer_entity_id = ?")).isZero();
    }

    @Test
    void aCheckReportsValuesItCannotReadWithTheClientsRowNumbers() throws Exception {
        ObjectNode layout = (ObjectNode) preview("sales-jan.xlsx", jan).get("suggested");
        layout.put("dateFormat", "MM/dd/yyyy");

        JsonNode c = check("sales-jan.xlsx", jan, layout, null);

        JsonNode problem = c.get("problems").get(0);
        assertThat(problem.get("field").asString()).isEqualTo("doc_date");
        assertThat(problem.get("code").asString()).isEqualTo("DATE_UNREADABLE");
        assertThat(problem.get("rows").asInt()).isEqualTo(2);
        assertThat(problem.get("examples").get(0).get("row").asInt()).isEqualTo(6);
        assertThat(problem.get("examples").get(0).get("value").asString()).isEqualTo("13/01/2027");
        assertThat(c.get("ledger").get("rejected").asInt()).isEqualTo(2);
        assertThat(c.get("ledger").get("problems").toString()).contains("DOC_DATE_INVALID");
    }

    // ---- Loading ----

    @Test
    void loadingSavesTheLayoutAndKeepsEachRowsNumberInTheClientsFile() throws Exception {
        JsonNode layout = preview("sales-jan.xlsx", jan).get("suggested");

        JsonNode r = load("sales-jan.xlsx", jan, layout, null, "Sales register", false);

        assertThat(r.get("batch").get("rowsLoaded").asInt()).isEqualTo(3);
        assertThat(r.get("batch").get("layout").asString()).isEqualTo("Sales register v1");
        assertThat(r.get("batch").get("fileName").asString()).isEqualTo("sales-jan.xlsx");
        assertThat(r.get("newVersion").asBoolean()).isTrue();
        assertThat(r.get("rowsSkipped").asInt()).isEqualTo(1);
        String batch = r.get("batch").get("id").asString();
        List<Integer> rowNos = world.queryInTenant(s.tenant, () -> jdbc.sql("SELECT row_no FROM ingest_row WHERE batch_id = ?::uuid ORDER BY row_no")
                .param(batch).query(Integer.class).list());
        assertThat(rowNos).containsExactly(5, 6, 7);
        var doc = world.queryInTenant(s.tenant, () -> jdbc.sql("SELECT doc_date, doc_type FROM source_document WHERE doc_number = 'INV-102' AND filer_entity_id = ?")
                .param(entity).query().singleRow());
        assertThat(doc.get("doc_date").toString()).isEqualTo("2027-01-13");
        BigDecimal vat = world.queryInTenant(s.tenant, () -> jdbc.sql("SELECT SUM(vat_aed) FROM tax_line WHERE filer_entity_id = ? AND superseded_at IS NULL")
                .param(entity).query(BigDecimal.class).single());
        assertThat(vat).isEqualByComparingTo("125");
        JsonNode layouts = s.client.get(s.preparer, "/api/entities/" + entity + "/client-files/layouts");
        assertThat(layouts).hasSize(1);
        assertThat(layouts.get(0).get("loads").asInt()).isEqualTo(1);
        assertThat(layouts.get(0).get("columns").toString()).contains("Inv No.", "Taxable Amount");
    }

    @Test
    void nextMonthsFileFindsTheSavedLayoutAndLoadsWithoutChangingIt() throws Exception {
        JsonNode first = load("sales-jan.xlsx", jan, preview("sales-jan.xlsx", jan).get("suggested"), null, "Sales register", false);
        String layoutId = first.get("layout").get("layoutId").asString();

        JsonNode p = preview("sales-feb.xlsx", feb);

        assertThat(p.get("suggestedLayoutId").asString()).isEqualTo(layoutId);
        assertThat(p.get("headerRow").asInt()).isEqualTo(5);
        assertThat(p.get("layouts").get(0).get("fits").asBoolean()).isTrue();
        JsonNode r = load("sales-feb.xlsx", feb, p.get("suggested"), layoutId, null, false);
        assertThat(r.get("newVersion").asBoolean()).isFalse();
        assertThat(r.get("layout").get("versionNo").asInt()).isEqualTo(1);
        assertThat(r.get("batch").get("rowsLoaded").asInt()).isEqualTo(2);
    }

    @Test
    void theSameFileThroughTheSameLayoutTwiceChangesNothing() throws Exception {
        JsonNode first = load("sales-jan.xlsx", jan, preview("sales-jan.xlsx", jan).get("suggested"), null, "Sales register", false);
        String layoutId = first.get("layout").get("layoutId").asString();

        JsonNode again = load("sales-jan.xlsx", jan, first.get("layout").get("spec"), layoutId, null, false);

        assertThat(again.get("alreadyProcessed").asBoolean()).isTrue();
        assertThat(again.get("batch").get("id").asString()).isEqualTo(first.get("batch").get("id").asString());
        assertThat(count("SELECT COUNT(*) FROM ingest_batch WHERE entity_id = ?")).isEqualTo(1);
    }

    @Test
    void aSecondLayoutCannotTakeANameAlreadyUsed() throws Exception {
        JsonNode layout = preview("sales-jan.xlsx", jan).get("suggested");
        load("sales-jan.xlsx", jan, layout, null, "Sales register", false);

        call(s.preparer, entity, "load", "sales-feb.xlsx", feb, Map.of("kind", "AR", "layout", layout.toString(), "name", "sales REGISTER"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAYOUT_NAME_TAKEN"));
    }

    // ---- Fixing a mapping mistake ----

    @Test
    void aCorrectedReadingClosesTheEarlierProblemsAndTakesOutWhatOnlyItLoaded() throws Exception {
        ObjectNode wrong = (ObjectNode) preview("sales-jan.xlsx", jan).get("suggested");
        wrong.put("dateFormat", "MM/dd/yyyy");
        JsonNode first = load("sales-jan.xlsx", jan, wrong, null, "Sales register", false);
        String layoutId = first.get("layout").get("layoutId").asString();
        // 05/01/2027 read month first is 1 May. The other two dates cannot be read that way at all.
        assertThat(first.get("batch").get("rowsLoaded").asInt()).isEqualTo(1);
        assertThat(first.get("batch").get("rowsRejected").asInt()).isEqualTo(2);
        UUID january = s.client.periodId(entity, "2027-01-01");
        assertThat(openExceptions(january)).contains("\"ruleId\":\"D02\"");

        ObjectNode right = wrong.deepCopy();
        right.put("dateFormat", "dd/MM/yyyy");
        JsonNode c = check("sales-jan.xlsx", jan, right, layoutId);
        assertThat(c.get("layoutChanged").asBoolean()).isTrue();
        assertThat(c.get("earlier").get("batches")).hasSize(1);
        assertThat(c.get("earlier").get("openProblems").asInt()).isEqualTo(2);
        assertThat(c.get("earlier").get("documentsOnlyThere").asInt()).isEqualTo(1);
        assertThat(c.get("earlier").get("examples").toString()).contains("INV-101");

        JsonNode second = load("sales-jan.xlsx", jan, right, layoutId, null, true);

        assertThat(second.get("newVersion").asBoolean()).isTrue();
        assertThat(second.get("layout").get("versionNo").asInt()).isEqualTo(2);
        assertThat(second.get("reread").get("problemsClosed").asInt()).isEqualTo(2);
        assertThat(second.get("reread").get("documentsRemoved").asInt()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM source_document WHERE filer_entity_id = ? AND doc_number = 'INV-101' AND doc_date = '2027-05-01' AND voided_at IS NOT NULL"))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM tax_line WHERE filer_entity_id = ? AND superseded_at IS NULL")).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM ingest_row WHERE entity_id = ? AND status = 'REJECTED' AND resolved_at IS NULL")).isZero();
        assertThat(openExceptions(january)).doesNotContain("\"ruleId\":\"D02\"");
        String audit = world.queryInTenant(s.tenant, () -> jdbc.sql("SELECT after_json FROM audit_event WHERE action = 'FILE_REREAD' AND object_id = ?")
                .param(second.get("batch").get("id").asString()).query(String.class).single());
        assertThat(audit).contains("INV-101");
    }

    @Test
    void aCorrectedReadingLeavesDocumentsInALockedPeriodToTheCorrectionsFlow() throws Exception {
        byte[] book = salesBook(0, "January 2027",
                sale("INV-101", "05/01/2027", "Invoice", 1000, 50, "SO-9001"),
                sale("INV-102", "13/01/2027", "Invoice", 2000, 100, "SO-9002"));
        ObjectNode wrong = (ObjectNode) preview("sales-jan.xlsx", book).get("suggested");
        ((ObjectNode) wrong.get("fields").get("doc_number")).put("column", "Order No");
        JsonNode first = load("sales-jan.xlsx", book, wrong, null, "Sales register", false);
        assertThat(first.get("batch").get("rowsLoaded").asInt()).isEqualTo(2);
        s.client.uploadCsv(entity, "GL", "account_code,account_type,period_end,balance_aed\n2201,OUTPUT,2027-01-31,150.00\n");
        UUID january = s.client.periodId(entity, "2027-01-01");
        s.toApproved(january);

        ObjectNode right = wrong.deepCopy();
        ((ObjectNode) right.get("fields").get("doc_number")).put("column", "Inv No.");
        JsonNode second = load("sales-jan.xlsx", book, right, first.get("layout").get("layoutId").asString(), null, true);

        assertThat(second.get("reread").get("documentsRemoved").asInt()).isZero();
        assertThat(second.get("reread").get("documentsInLockedPeriods").asInt()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM source_document WHERE filer_entity_id = ? AND doc_number LIKE 'SO-%' AND voided_at IS NULL")).isEqualTo(2);
    }

    // ---- Who may, and which client ----

    @Test
    void onlyPeopleWhoLoadDataCanReadOrLoadAClientsFile() throws Exception {
        TestUser auditor = world.newUser(s.tenant, "EXTERNAL", "AUDITOR");

        call(auditor, entity, "preview", "sales-jan.xlsx", jan, Map.of("kind", "AR")).andExpect(status().isForbidden());
        call(s.approver, entity, "preview", "sales-jan.xlsx", jan, Map.of("kind", "AR")).andExpect(status().isForbidden());
    }

    @Test
    void oneClientsLayoutCannotBeReadOrUsedForAnother() throws Exception {
        JsonNode first = load("sales-jan.xlsx", jan, preview("sales-jan.xlsx", jan).get("suggested"), null, "Sales register", false);
        String layoutId = first.get("layout").get("layoutId").asString();
        UUID other = s.client.simpleEntity(null);

        call(s.preparer, other, "check", "sales-jan.xlsx", jan, Map.of("kind", "AR", "layout", first.get("layout").get("spec").toString(), "layoutId", layoutId))
                .andExpect(status().isNotFound());
        s.client.getRaw(s.preparer, "/api/entities/" + other + "/client-files/layouts/" + layoutId).andExpect(status().isNotFound());
        assertThat(s.client.get(s.preparer, "/api/entities/" + other + "/client-files/layouts")).isEmpty();
    }

    @Test
    void ratesAreNotAClientsOwnFile() throws Exception {
        call(s.preparer, entity, "preview", "rates.csv", "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8), Map.of("kind", "FX"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CLIENT_FILE_KIND_UNSUPPORTED"));
    }

    // ---- Other shapes of file ----

    @Test
    void aSemicolonExportInWindowsArabicLoadsWithItsArabicNames() throws Exception {
        String text = "المبيعات - يناير 2027\n"
                + "رقم الفاتورة;التاريخ;اسم العميل;الرقم الضريبي;المبلغ الخاضع للضريبة;ضريبة القيمة المضافة;الفرع;رمز الضريبة\n"
                + "A-1;05/01/2027;شركة الخليج;" + Scenario.CUSTOMER + ";1.000,00;50,00;DXB-1;S5\n"
                + "A-2;06/01/2027;شركة الخليج;" + Scenario.CUSTOMER + ";2.000,00;100,00;DXB-1;S5\n";
        byte[] csv = text.getBytes(Charset.forName("windows-1256"));

        JsonNode p = preview("مبيعات.csv", csv);

        assertThat(p.get("encoding").asString()).isEqualTo("windows-1256");
        assertThat(p.get("delimiter").asString()).isEqualTo(";");
        assertThat(p.get("headerRow").asInt()).isEqualTo(2);
        assertThat(p.get("suggested").get("numberFormat").asString()).isEqualTo("1.234,56");
        JsonNode r = load("sales.csv", csv, p.get("suggested"), null, "المبيعات", false);
        assertThat(r.get("batch").get("rowsLoaded").asInt()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM source_document WHERE filer_entity_id = ? AND counterparty_name = 'شركة الخليج'")).isEqualTo(2);
        BigDecimal net = world.queryInTenant(s.tenant, () -> jdbc.sql("SELECT SUM(net_aed) FROM tax_line WHERE filer_entity_id = ? AND superseded_at IS NULL")
                .param(entity).query(BigDecimal.class).single());
        assertThat(net).isEqualByComparingTo("3000");
    }

    // ---- Through SFTP ----

    @Test
    void anSftpDropInTheClientsOwnLayoutLoadsThroughIt(@TempDir Path inbox) throws Exception {
        load("sales-jan.xlsx", jan, preview("sales-jan.xlsx", jan).get("suggested"), null, "Sales register", false);
        Path dir = inbox.resolve(entity.toString()).resolve("AR");
        Files.createDirectories(dir);
        Files.write(dir.resolve("sales-feb.xlsx"), feb);

        new SftpInboxPoller(clientFiles, inbox.toString()).pollTenant(s.tenant, inbox);

        assertThat(dir.resolve("processed/sales-feb.xlsx")).exists();
        var batch = world.queryInTenant(s.tenant, () -> jdbc.sql("""
                SELECT channel, created_by, rows_loaded, layout_version_id FROM ingest_batch WHERE entity_id = ? AND file_name = 'sales-feb.xlsx'
                """).param(entity).query().singleRow());
        assertThat(batch.get("channel")).isEqualTo("SFTP");
        assertThat(batch.get("created_by")).isEqualTo("sftp-inbox");
        assertThat(batch.get("rows_loaded")).isEqualTo(2);
        assertThat(batch.get("layout_version_id")).isNotNull();
    }

    @Test
    void anSftpDropThatTwoLayoutsFitIsSetAsideWithTheReason(@TempDir Path inbox) throws Exception {
        JsonNode layout = preview("sales-jan.xlsx", jan).get("suggested");
        load("sales-jan.xlsx", jan, layout, null, "Sales register", false);
        load("sales-feb.xlsx", feb, layout, null, "Sales register (copy)", false);
        Path dir = inbox.resolve(entity.toString()).resolve("AR");
        Files.createDirectories(dir);
        Files.write(dir.resolve("sales-mar.xlsx"), salesBook(0, "March 2027", sale("INV-301", "02/03/2027", "Invoice", 100, 5, "SO-9201")));

        new SftpInboxPoller(clientFiles, inbox.toString()).pollTenant(s.tenant, inbox);

        assertThat(dir.resolve("failed/sales-mar.xlsx")).exists();
        assertThat(Files.readString(dir.resolve("failed/sales-mar.xlsx.error.txt"))).contains("More than one saved layout fits the file");
    }
}
