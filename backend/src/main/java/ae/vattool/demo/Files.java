package ae.vattool.demo;

import ae.vattool.ingestion.Templates;
import ae.vattool.ingestion.clientfile.FileLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The files a client would send: template CSVs, bank statements in both formats, and UBL e-invoices. */
final class Files {

    private Files() {}

    // ---- Template CSV ----

    /** A template file in the column order of the template, so it reads like the downloaded one. */
    static byte[] csv(Templates.Kind kind, List<Map<String, String>> rows) {
        String header = Templates.headerLine(kind, Templates.CURRENT_VERSION);
        List<String> columns = Arrays.asList(header.split(","));
        Set<String> known = Set.copyOf(columns);
        StringBuilder b = new StringBuilder(header).append('\n');
        for (Map<String, String> row : rows) {
            for (String key : row.keySet()) {
                if (!known.contains(key)) {
                    throw new IllegalArgumentException("Column " + key + " is not in the " + kind + " template");
                }
            }
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    b.append(',');
                }
                b.append(cell(row.get(columns.get(i))));
            }
            b.append('\n');
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String cell(String v) {
        if (v == null) {
            return "";
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    /** A row builder, so the generators read as a list of named fields. */
    static Map<String, String> row(Object... pairs) {
        Map<String, String> row = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            Object v = pairs[i + 1];
            if (v != null) {
                row.put(String.valueOf(pairs[i]), v instanceof BigDecimal d ? d.setScale(2, RoundingMode.HALF_UP).toPlainString() : String.valueOf(v));
            }
        }
        return row;
    }

    // ---- Bank statements ----

    record BankLine(LocalDate booked, BigDecimal amount, boolean debit, String reference, String counterparty, String narrative) {}

    private static final DateTimeFormatter YYMMDD = DateTimeFormatter.ofPattern("yyMMdd");
    private static final DateTimeFormatter MMDD = DateTimeFormatter.ofPattern("MMdd");

    /** SWIFT MT940 with a decimal comma. The closing balance can be given wrong on purpose, to show the balance check. */
    static byte[] mt940(String reference, String account, int sequence, LocalDate from, LocalDate to, BigDecimal opening,
                        List<BankLine> lines, BigDecimal closingOverride) {
        StringBuilder b = new StringBuilder();
        b.append(":20:").append(reference).append('\n');
        b.append(":25:").append(account).append('\n');
        b.append(":28C:").append(String.format("%05d/001", sequence)).append('\n');
        b.append(":60F:").append(balance(opening, from)).append('\n');
        BigDecimal running = opening;
        for (BankLine l : lines) {
            String ref = l.reference() == null ? "NONREF" : l.reference().replace("/", "-").replace("\n", " ");
            b.append(":61:").append(l.booked().format(YYMMDD)).append(l.booked().format(MMDD)).append(l.debit() ? 'D' : 'C')
                    .append(comma(l.amount())).append("NTRF").append(ref).append("//").append(bankRef(l)).append('\n');
            String narrative = (l.counterparty() == null ? "" : l.counterparty() + " ") + (l.narrative() == null ? "" : l.narrative());
            b.append(":86:").append(narrative.trim().replace("\n", " ")).append('\n');
            running = l.debit() ? running.subtract(l.amount()) : running.add(l.amount());
        }
        b.append(":62F:").append(balance(closingOverride != null ? closingOverride : running, to)).append('\n');
        b.append("-\n");
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String balance(BigDecimal amount, LocalDate on) {
        return (amount.signum() < 0 ? "D" : "C") + on.format(YYMMDD) + "AED" + comma(amount.abs());
    }

    private static String comma(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',');
    }

    private static String bankRef(BankLine l) {
        return "B" + Integer.toHexString((l.booked().toString() + l.amount() + l.reference() + l.narrative()).hashCode()).toUpperCase();
    }

    /** ISO 20022 CAMT.053, as the larger UAE banks send it. */
    static byte[] camt053(String id, String iban, LocalDate from, LocalDate to, BigDecimal opening, List<BankLine> lines) {
        BigDecimal closing = opening;
        StringBuilder entries = new StringBuilder();
        for (BankLine l : lines) {
            closing = l.debit() ? closing.subtract(l.amount()) : closing.add(l.amount());
            entries.append("""
                          <Ntry>
                            <Amt Ccy="AED">%s</Amt>
                            <CdtDbtInd>%s</CdtDbtInd>
                            <Sts>BOOK</Sts>
                            <BookgDt><Dt>%s</Dt></BookgDt>
                            <ValDt><Dt>%s</Dt></ValDt>
                            <AcctSvcrRef>%s</AcctSvcrRef>
                            <NtryDtls><TxDtls>
                              <Refs><EndToEndId>%s</EndToEndId></Refs>
                              <RltdPties><%s><Nm>%s</Nm></%s></RltdPties>
                              <RmtInf><Ustrd>%s</Ustrd></RmtInf>
                            </TxDtls></NtryDtls>
                          </Ntry>
                    """.formatted(plain(l.amount()), l.debit() ? "DBIT" : "CRDT", l.booked(), l.booked(), bankRef(l),
                    xml(l.reference() == null ? "NOTPROVIDED" : l.reference()), l.debit() ? "Cdtr" : "Dbtr", xml(l.counterparty() == null ? "-" : l.counterparty()),
                    l.debit() ? "Cdtr" : "Dbtr", xml(l.narrative() == null ? "" : l.narrative())));
        }
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.02">
                  <BkToCstmrStmt>
                    <GrpHdr><MsgId>%s</MsgId><CreDtTm>%sT23:59:00</CreDtTm></GrpHdr>
                    <Stmt>
                      <Id>%s</Id>
                      <CreDtTm>%sT23:59:00</CreDtTm>
                      <FrToDt><FrDtTm>%sT00:00:00</FrDtTm><ToDtTm>%sT23:59:59</ToDtTm></FrToDt>
                      <Acct><Id><IBAN>%s</IBAN></Id><Ccy>AED</Ccy></Acct>
                      <Bal><Tp><CdOrPrtry><Cd>OPBD</Cd></CdOrPrtry></Tp><Amt Ccy="AED">%s</Amt><CdtDbtInd>%s</CdtDbtInd><Dt><Dt>%s</Dt></Dt></Bal>
                      <Bal><Tp><CdOrPrtry><Cd>CLBD</Cd></CdOrPrtry></Tp><Amt Ccy="AED">%s</Amt><CdtDbtInd>%s</CdtDbtInd><Dt><Dt>%s</Dt></Dt></Bal>
                %s    </Stmt>
                  </BkToCstmrStmt>
                </Document>
                """.formatted(id, to, id, to, from, to, iban, plain(opening.abs()), opening.signum() < 0 ? "DBIT" : "CRDT", from,
                plain(closing.abs()), closing.signum() < 0 ? "DBIT" : "CRDT", to, entries);
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    private static String plain(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // ---- UBL ----

    /** A PINT AE style invoice from another ASP, with the fields reconciliation reads. */
    static String ubl(UUID uuid, String number, LocalDate issued, String supplierTrn, String supplierName, String buyerTrn, String buyerName,
                      BigDecimal net, BigDecimal vat) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"
                         xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"
                         xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2">
                  <cbc:CustomizationID>urn:peppol:pint:billing-1@ae-1</cbc:CustomizationID>
                  <cbc:ID>%s</cbc:ID>
                  <cbc:UUID>%s</cbc:UUID>
                  <cbc:IssueDate>%s</cbc:IssueDate>
                  <cbc:InvoiceTypeCode>380</cbc:InvoiceTypeCode>
                  <cbc:DocumentCurrencyCode>AED</cbc:DocumentCurrencyCode>
                  <cac:AccountingSupplierParty><cac:Party>
                    <cbc:EndpointID schemeID="0235">%s</cbc:EndpointID>
                    <cac:PartyName><cbc:Name>%s</cbc:Name></cac:PartyName>
                    <cac:PartyTaxScheme><cbc:CompanyID>%s</cbc:CompanyID><cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme></cac:PartyTaxScheme>
                  </cac:Party></cac:AccountingSupplierParty>
                  <cac:AccountingCustomerParty><cac:Party>
                    <cac:PartyName><cbc:Name>%s</cbc:Name></cac:PartyName>
                    <cac:PartyTaxScheme><cbc:CompanyID>%s</cbc:CompanyID><cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme></cac:PartyTaxScheme>
                  </cac:Party></cac:AccountingCustomerParty>
                  <cac:TaxTotal><cbc:TaxAmount currencyID="AED">%s</cbc:TaxAmount></cac:TaxTotal>
                  <cac:LegalMonetaryTotal>
                    <cbc:TaxExclusiveAmount currencyID="AED">%s</cbc:TaxExclusiveAmount>
                    <cbc:TaxInclusiveAmount currencyID="AED">%s</cbc:TaxInclusiveAmount>
                    <cbc:PayableAmount currencyID="AED">%s</cbc:PayableAmount>
                  </cac:LegalMonetaryTotal>
                </Invoice>
                """.formatted(xml(number), uuid, issued, supplierTrn.substring(0, 10), xml(supplierName), supplierTrn, xml(buyerName), buyerTrn,
                plain(vat), plain(net), plain(net.add(vat)), plain(net.add(vat)));
    }

    static byte[] zip(Map<String, String> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    // ---- A client's own export ----

    /** The sales fields the demo's rows carry, in template order. A client's own export has a column for each. */
    static final List<String> SALES_FIELDS = List.of("doc_type", "doc_number", "doc_date", "net_amount", "vat_amount", "line_no", "currency",
            "counterparty_name", "counterparty_trn", "counterparty_country", "customer_type", "establishment_code", "gl_account", "tax_code",
            "description", "goods_or_services", "original_doc_number", "paid_date", "einvoice_uuid", "posting_date");

    /** English column names as a sales register commonly has them. A client renames a few to make the export its own. */
    static Map<String, String> salesColumns(String... renames) {
        String[] names = {"Type", "Invoice No", "Invoice Date", "Taxable Amount", "VAT", "Line", "Currency", "Customer", "Customer TRN",
                "Country", "Customer Type", "Branch", "Revenue Account", "Tax Code", "Item Description", "Goods/Services", "Against Invoice",
                "Paid On", "E-invoice UUID", "Posted On"};
        Map<String, String> columns = new LinkedHashMap<>();
        for (int i = 0; i < SALES_FIELDS.size(); i++) {
            columns.put(SALES_FIELDS.get(i), names[i]);
        }
        for (int i = 0; i + 1 < renames.length; i += 2) {
            columns.put(renames[i], renames[i + 1]);
        }
        return columns;
    }

    /** The same register with Arabic column names, as an Arabic edition of an accounting package exports it. */
    static Map<String, String> arabicSalesColumns() {
        String[] names = {"النوع", "رقم الفاتورة", "تاريخ الفاتورة", "المبلغ الخاضع للضريبة", "ضريبة القيمة المضافة", "السطر", "العملة",
                "اسم العميل", "الرقم الضريبي", "البلد", "نوع العميل", "الفرع", "حساب الإيرادات", "رمز الضريبة", "الوصف", "سلع أو خدمات",
                "الفاتورة الأصلية", "تاريخ السداد", "المعرف الفريد للفاتورة الإلكترونية", "تاريخ الترحيل"};
        Map<String, String> columns = new LinkedHashMap<>();
        for (int i = 0; i < SALES_FIELDS.size(); i++) {
            columns.put(SALES_FIELDS.get(i), names[i]);
        }
        return columns;
    }

    static final Map<String, String> DOC_TYPES = Map.of("TAX_INVOICE", "Tax Invoice", "CREDIT_NOTE", "Credit Note", "DEBIT_NOTE", "Debit Note",
            "B2C_SALE", "Cash Sale", "TOURIST_REFUND", "Tourist Refund");

    /**
     * How a client's own system writes its sales register: its column names, its date and number formats, its words
     * for document types, and a title above the columns and a totals line below them. The layout that reads the file
     * back comes from the same description, so the client's own files load exactly as the template files did.
     */
    record OwnExport(String layoutName, boolean workbook, char delimiter, String dateFormat, String numberFormat, boolean negativeCreditNotes,
                     Map<String, String> columns, Map<String, String> docTypes) {

        String extension() {
            return workbook ? "xlsx" : "csv";
        }

        FileLayout layout() {
            Map<String, FileLayout.FieldSource> fields = new LinkedHashMap<>();
            columns.forEach((field, column) -> {
                Map<String, String> translate = new LinkedHashMap<>();
                if ("doc_type".equals(field)) {
                    docTypes.forEach((template, wording) -> translate.put(wording, template));
                }
                fields.put(field, new FileLayout.FieldSource(column, null, translate, false));
            });
            return new FileLayout(workbook ? "Sales" : null, 4, null, dateFormat, numberFormat, columns.get("doc_number"), negativeCreditNotes,
                    false, fields);
        }
    }

    /** A month's sales rows as the client's own export, with every value written the client's way. */
    static byte[] ownExport(OwnExport f, String company, java.time.YearMonth month, List<Map<String, String>> rows) {
        List<String> fields = List.copyOf(f.columns().keySet());
        List<List<Object>> table = new java.util.ArrayList<>();
        BigDecimal net = BigDecimal.ZERO;
        BigDecimal vat = BigDecimal.ZERO;
        for (Map<String, String> row : rows) {
            for (String key : row.keySet()) {
                if (!f.columns().containsKey(key)) {
                    throw new IllegalArgumentException("The own export has no column for " + key);
                }
            }
            boolean credit = f.negativeCreditNotes() && "CREDIT_NOTE".equals(row.get("doc_type"));
            List<Object> cells = new java.util.ArrayList<>();
            for (String field : fields) {
                String v = row.get(field);
                if (v == null) {
                    cells.add(null);
                } else if (field.endsWith("_date")) {
                    cells.add(LocalDate.parse(v));
                } else if (field.equals("net_amount") || field.equals("vat_amount")) {
                    BigDecimal d = new BigDecimal(v);
                    cells.add(credit ? d.negate() : d);
                } else if (field.equals("doc_type")) {
                    cells.add(f.docTypes().getOrDefault(v, v));
                } else {
                    cells.add(v);
                }
            }
            BigDecimal sign = "CREDIT_NOTE".equals(row.get("doc_type")) ? BigDecimal.ONE.negate() : BigDecimal.ONE;
            net = net.add(new BigDecimal(row.get("net_amount")).multiply(sign));
            vat = vat.add(new BigDecimal(row.get("vat_amount")).multiply(sign));
            table.add(cells);
        }
        String title = company + " - Sales register";
        String period = "Period: " + month.format(DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.ENGLISH));
        return f.workbook() ? ownWorkbook(f, title, period, fields, table, net, vat) : ownText(f, title, period, fields, table, net, vat);
    }

    private static byte[] ownText(OwnExport f, String title, String period, List<String> fields, List<List<Object>> table, BigDecimal net, BigDecimal vat) {
        DateTimeFormatter dates = DateTimeFormatter.ofPattern(f.dateFormat(), java.util.Locale.ENGLISH);
        String d = String.valueOf(f.delimiter());
        StringBuilder b = new StringBuilder();
        b.append(ownCell(title, f.delimiter())).append('\n').append(ownCell(period, f.delimiter())).append("\n\n");
        b.append(String.join(d, fields.stream().map(x -> ownCell(f.columns().get(x), f.delimiter())).toList())).append('\n');
        for (List<Object> cells : table) {
            List<String> out = new java.util.ArrayList<>();
            for (Object c : cells) {
                out.add(c == null ? "" : c instanceof LocalDate day ? day.format(dates)
                        : c instanceof BigDecimal amount ? ownCell(ownNumber(amount, f.numberFormat()), f.delimiter()) : ownCell(c.toString(), f.delimiter()));
            }
            b.append(String.join(d, out)).append('\n');
        }
        List<String> total = new java.util.ArrayList<>();
        for (String field : fields) {
            total.add(switch (field) {
                case "counterparty_name" -> "Total";
                case "net_amount" -> ownCell(ownNumber(net, f.numberFormat()), f.delimiter());
                case "vat_amount" -> ownCell(ownNumber(vat, f.numberFormat()), f.delimiter());
                default -> "";
            });
        }
        b.append(String.join(d, total)).append('\n');
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] ownWorkbook(OwnExport f, String title, String period, List<String> fields, List<List<Object>> table, BigDecimal net, BigDecimal vat) {
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Sales");
            org.apache.poi.ss.usermodel.CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd/mm/yyyy"));
            org.apache.poi.ss.usermodel.CellStyle amountStyle = wb.createCellStyle();
            amountStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("#,##0.00"));
            sheet.createRow(0).createCell(0).setCellValue(title);
            sheet.createRow(1).createCell(0).setCellValue(period);
            org.apache.poi.ss.usermodel.Row header = sheet.createRow(3);
            for (int i = 0; i < fields.size(); i++) {
                header.createCell(i).setCellValue(f.columns().get(fields.get(i)));
            }
            int r = 4;
            for (List<Object> cells : table) {
                org.apache.poi.ss.usermodel.Row row = sheet.createRow(r++);
                for (int i = 0; i < cells.size(); i++) {
                    Object c = cells.get(i);
                    if (c == null) {
                        continue;
                    }
                    org.apache.poi.ss.usermodel.Cell cell = row.createCell(i);
                    if (c instanceof LocalDate day) {
                        cell.setCellValue(day);
                        cell.setCellStyle(dateStyle);
                    } else if (c instanceof BigDecimal amount) {
                        cell.setCellValue(amount.doubleValue());
                        cell.setCellStyle(amountStyle);
                    } else {
                        cell.setCellValue(c.toString());
                    }
                }
            }
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(r);
            total.createCell(fields.indexOf("counterparty_name")).setCellValue("Total");
            total.createCell(fields.indexOf("net_amount")).setCellValue(net.doubleValue());
            total.createCell(fields.indexOf("vat_amount")).setCellValue(vat.doubleValue());
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String ownNumber(BigDecimal amount, String format) {
        java.text.DecimalFormatSymbols symbols = new java.text.DecimalFormatSymbols(java.util.Locale.ROOT);
        switch (format) {
            case "1.234,56" -> {
                symbols.setGroupingSeparator('.');
                symbols.setDecimalSeparator(',');
            }
            case "1 234,56" -> {
                symbols.setGroupingSeparator(' ');
                symbols.setDecimalSeparator(',');
            }
            default -> {
                symbols.setGroupingSeparator(',');
                symbols.setDecimalSeparator('.');
            }
        }
        java.text.DecimalFormat df = new java.text.DecimalFormat("#,##0.00", symbols);
        df.setGroupingUsed(!"1234.56".equals(format));
        return df.format(amount);
    }

    private static String ownCell(String v, char delimiter) {
        return v.indexOf(delimiter) >= 0 || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
