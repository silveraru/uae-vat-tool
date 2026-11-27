package ae.vattool.ingestion.clientfile;

import ae.vattool.platform.web.DomainException;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

/**
 * Reads a client's own file as it came. That is a CSV or text export in whatever character set and separator
 * the client's system writes, or a workbook with several sheets and title rows above the column names. Rows keep
 * the number the client sees in Excel, so a problem can be found in the client's own file.
 */
public final class ClientSheet implements AutoCloseable {

    /** One row as it stands in the file. A cell is typed when a workbook holds it as a number or a date. */
    public record Row(int rowNo, List<String> cells, BitSet typed) {
        public String cell(int i) {
            return i < cells.size() ? cells.get(i) : "";
        }

        public boolean isBlank() {
            return cells.stream().allMatch(String::isEmpty);
        }

        int filled() {
            return (int) cells.stream().filter(c -> !c.isEmpty()).count();
        }
    }

    /** The row holding the column names, and the names a layout refers to. */
    public record Header(int rowNo, List<String> columns) {}

    /** A data row keyed by column name, and which of its cells the workbook typed. */
    public record Record(int rowNo, Map<String, String> values, Set<String> typed) {}

    /** Rows searched for the column names, from the top of the sheet. */
    public static final int HEADER_SEARCH_ROWS = 30;

    private static final MathContext EXCEL_PRECISION = new MathContext(15);
    private static final char[] DELIMITERS = {',', ';', '\t', '|'};
    private static final Charset ARABIC_WINDOWS = Charset.forName("windows-1256");

    private final Path file;
    private final Workbook workbook;
    private final Charset charset;
    private final int bomLength;
    private final char delimiter;

    private ClientSheet(Path file, Workbook workbook, Charset charset, int bomLength, char delimiter) {
        this.file = file;
        this.workbook = workbook;
        this.charset = charset;
        this.bomLength = bomLength;
        this.delimiter = delimiter;
    }

    /** Opens a file by its name's extension. A text file's character set is detected unless one is given. */
    public static ClientSheet open(String fileName, Path file, String encoding) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        try {
            if (name.endsWith(".xlsx") || name.endsWith(".xlsm") || name.endsWith(".xls")) {
                return new ClientSheet(file, WorkbookFactory.create(file.toFile(), null, true), null, 0, ',');
            }
            if (name.endsWith(".csv") || name.endsWith(".txt") || name.endsWith(".tsv")) {
                Detected d = detectCharset(file, encoding);
                return new ClientSheet(file, null, d.charset(), d.bomLength(), detectDelimiter(file, d));
            }
        } catch (IOException | RuntimeException e) {
            if (e instanceof DomainException d) {
                throw d;
            }
            throw DomainException.invalid("FILE_UNREADABLE", "The file could not be read: " + e.getMessage());
        }
        throw DomainException.invalid("CLIENT_FILE_TYPE_UNSUPPORTED", "Upload a .csv, .txt, .xlsx or .xls file");
    }

    public boolean isWorkbook() {
        return workbook != null;
    }

    /** The workbook's sheets in order, or none for a text file. */
    public List<String> sheets() {
        List<String> out = new ArrayList<>();
        if (workbook != null) {
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                out.add(workbook.getSheetName(i));
            }
        }
        return out;
    }

    /** The sheet that is read for a wanted name: that sheet, or the first when there is none of that name. */
    public String sheetName(String wanted) {
        if (workbook == null) {
            return null;
        }
        if (wanted != null && workbook.getSheet(wanted) != null) {
            return wanted;
        }
        if (workbook.getNumberOfSheets() == 0) {
            throw DomainException.invalid("FILE_EMPTY", "The workbook has no sheets");
        }
        return workbook.getSheetName(0);
    }

    public String encoding() {
        return charset == null ? null : charset.name();
    }

    public String delimiter() {
        return workbook == null ? String.valueOf(delimiter) : null;
    }

    /**
     * Every row from the top of the sheet (a text file has one sheet). The stream must be closed. A file that cannot
     * be read to the end fails as it is read, so a caller that needs every row to parse reads it through once first.
     */
    public Stream<Row> rows(String sheet) {
        Iterator<Row> rows = workbook == null ? textRows() : sheetRows(sheetName(sheet));
        AutoCloseable closer = rows instanceof AutoCloseable c ? c : null;
        Stream<Row> stream = StreamSupport.stream(Spliterators.spliteratorUnknownSize(rows, Spliterator.ORDERED), false);
        return closer == null ? stream : stream.onClose(() -> {
            try {
                closer.close();
            } catch (Exception e) {
                throw new UncheckedIOException(new IOException(e));
            }
        });
    }

    /** The first rows of a sheet, for finding its column names. */
    public List<Row> top(String sheet, int count) {
        try (Stream<Row> rows = rows(sheet)) {
            return rows.limit(count).toList();
        }
    }

    /** The data rows under a header, keyed by column name. Blank rows are not data and are left out. */
    public Stream<Record> records(String sheet, Header header) {
        List<String> columns = header.columns();
        return rows(sheet).filter(r -> r.rowNo() > header.rowNo() && !r.isBlank()).map(r -> {
            Map<String, String> values = new LinkedHashMap<>();
            Set<String> typed = new HashSet<>();
            for (int i = 0; i < columns.size(); i++) {
                values.put(columns.get(i), r.cell(i));
                if (r.typed().get(i)) {
                    typed.add(columns.get(i));
                }
            }
            return new Record(r.rowNo(), values, typed);
        });
    }

    /**
     * Guesses which row holds the column names: the first that is filled across most of the width and is mostly
     * words, which passes over a report's title and date lines. Failing that, the first row with anything in it.
     */
    public static Header detectHeader(List<Row> top) {
        int widest = top.stream().mapToInt(Row::filled).max().orElse(0);
        for (Row r : top) {
            int filled = r.filled();
            if (filled >= Math.max(2, (widest + 1) / 2) && wordShare(r) >= 0.6) {
                return header(r);
            }
        }
        return top.stream().filter(r -> !r.isBlank()).findFirst().map(ClientSheet::header)
                .orElseThrow(() -> DomainException.invalid("FILE_EMPTY", "The file has no rows"));
    }

    /** The first row, trying the hinted one first, that has every one of these columns. */
    public static Optional<Header> findHeader(List<Row> top, Collection<String> columns, Integer hint) {
        Set<String> wanted = new HashSet<>();
        columns.forEach(c -> wanted.add(key(c)));
        List<Row> order = new ArrayList<>();
        top.stream().filter(r -> hint != null && r.rowNo() == hint).forEach(order::add);
        top.stream().filter(r -> hint == null || r.rowNo() != hint).forEach(order::add);
        for (Row r : order) {
            if (r.isBlank()) {
                continue;
            }
            Header h = header(r);
            Set<String> keys = new HashSet<>();
            h.columns().forEach(c -> keys.add(key(c)));
            if (keys.containsAll(wanted)) {
                return Optional.of(h);
            }
        }
        return Optional.empty();
    }

    /** Column names from a row: a blank name becomes its column letter, and a repeated name is numbered. */
    public static Header header(Row r) {
        int last = -1;
        for (int i = 0; i < r.cells().size(); i++) {
            if (!r.cell(i).isEmpty()) {
                last = i;
            }
        }
        List<String> names = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 0; i <= last; i++) {
            String name = r.cell(i).replaceAll("\\s+", " ").trim();
            if (name.isEmpty()) {
                name = "Column " + letters(i);
            }
            int n = seen.merge(key(name), 1, Integer::sum);
            names.add(n == 1 ? name : name + " (" + n + ")");
        }
        return new Header(r.rowNo(), names);
    }

    /** A column name as it is matched: case, and spacing inside and around it, do not matter. */
    public static String key(String column) {
        return column == null ? "" : column.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    static String letters(int index) {
        StringBuilder s = new StringBuilder();
        for (int i = index; i >= 0; i = i / 26 - 1) {
            s.insert(0, (char) ('A' + i % 26));
        }
        return s.toString();
    }

    private static double wordShare(Row r) {
        int filled = 0;
        int words = 0;
        for (int i = 0; i < r.cells().size(); i++) {
            String c = r.cell(i);
            if (c.isEmpty()) {
                continue;
            }
            filled++;
            if (!r.typed().get(i) && !c.matches("[-+(]?[\\d.,\\s/:%-]+\\)?")) {
                words++;
            }
        }
        return filled == 0 ? 0 : (double) words / filled;
    }

    // ---- Workbooks ----

    private Iterator<Row> sheetRows(String name) {
        Sheet sheet = workbook.getSheet(name);
        Iterator<org.apache.poi.ss.usermodel.Row> it = sheet.rowIterator();
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return it.hasNext();
            }

            @Override
            public Row next() {
                org.apache.poi.ss.usermodel.Row r = it.next();
                int width = Math.max(0, r.getLastCellNum());
                List<String> cells = new ArrayList<>(width);
                BitSet typed = new BitSet();
                for (int c = 0; c < width; c++) {
                    cells.add(cellText(r.getCell(c), typed, c));
                }
                return new Row(r.getRowNum() + 1, cells, typed);
            }
        };
    }

    /**
     * A workbook cell as text. A number is rounded to the 15 digits Excel itself keeps, which removes the binary
     * noise a formula leaves (100.00000000000001) without changing any value a person could have entered. A date
     * becomes an ISO date, and a percentage the number it shows.
     */
    static String cellText(Cell cell, BitSet typed, int index) {
        if (cell == null) {
            return "";
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        switch (type) {
            case STRING:
                return clean(cell.getStringCellValue());
            case BOOLEAN:
                return cell.getBooleanCellValue() ? "TRUE" : "FALSE";
            case NUMERIC:
                typed.set(index);
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE);
                }
                BigDecimal value = new BigDecimal(cell.getNumericCellValue()).round(EXCEL_PRECISION);
                String format = cell.getCellStyle() == null ? null : cell.getCellStyle().getDataFormatString();
                if (format != null && format.contains("%")) {
                    value = value.movePointRight(2);
                }
                return plain(value);
            case ERROR:
                try {
                    return FormulaError.forInt(cell.getErrorCellValue()).getString();
                } catch (RuntimeException e) {
                    return "#ERROR";
                }
            default:
                return "";
        }
    }

    static String plain(BigDecimal value) {
        if (value.signum() == 0) {
            return "0";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    // ---- Text files ----

    private record Detected(Charset charset, int bomLength) {}

    private static Detected detectCharset(Path file, String encoding) throws IOException {
        byte[] start;
        try (InputStream in = Files.newInputStream(file)) {
            start = in.readNBytes(4096);
        }
        int bom = 0;
        Charset fromBom = null;
        if (start.length >= 3 && (start[0] & 0xFF) == 0xEF && (start[1] & 0xFF) == 0xBB && (start[2] & 0xFF) == 0xBF) {
            fromBom = StandardCharsets.UTF_8;
            bom = 3;
        } else if (start.length >= 2 && (start[0] & 0xFF) == 0xFF && (start[1] & 0xFF) == 0xFE) {
            fromBom = StandardCharsets.UTF_16LE;
            bom = 2;
        } else if (start.length >= 2 && (start[0] & 0xFF) == 0xFE && (start[1] & 0xFF) == 0xFF) {
            fromBom = StandardCharsets.UTF_16BE;
            bom = 2;
        }
        if (encoding != null) {
            Charset chosen;
            try {
                chosen = Charset.forName(encoding);
            } catch (RuntimeException e) {
                throw DomainException.invalid("LAYOUT_ENCODING_INVALID", "Unknown character set: " + encoding);
            }
            return new Detected(chosen, chosen.equals(fromBom) ? bom : 0);
        }
        if (fromBom != null) {
            return new Detected(fromBom, bom);
        }
        // Excel's "Unicode text" without its mark: every other byte of plain text is zero.
        int oddZeros = 0;
        int evenZeros = 0;
        for (int i = 0; i < start.length; i++) {
            if (start[i] == 0) {
                if (i % 2 == 1) {
                    oddZeros++;
                } else {
                    evenZeros++;
                }
            }
        }
        int half = Math.max(1, start.length / 2);
        if (oddZeros > half * 0.3) {
            return new Detected(StandardCharsets.UTF_16LE, 0);
        }
        if (evenZeros > half * 0.3) {
            return new Detected(StandardCharsets.UTF_16BE, 0);
        }
        return new Detected(isUtf8(file) ? StandardCharsets.UTF_8 : ARABIC_WINDOWS, 0);
    }

    /** Whether the whole file is valid UTF-8. A file that is not is most often Windows Arabic in the UAE. */
    private static boolean isUtf8(Path file) throws IOException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            ByteBuffer bytes = ByteBuffer.allocate(64 * 1024);
            CharBuffer chars = CharBuffer.allocate(64 * 1024);
            byte[] chunk = new byte[32 * 1024];
            int n;
            while ((n = in.read(chunk)) != -1) {
                bytes.put(chunk, 0, n);
                bytes.flip();
                if (decoder.decode(bytes, chars, false).isError()) {
                    return false;
                }
                chars.clear();
                bytes.compact();
            }
            bytes.flip();
            return !decoder.decode(bytes, chars, true).isError() && !decoder.flush(chars).isError();
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /** The separator that splits the first lines most consistently, so a title line above the columns does not mislead. */
    private static char detectDelimiter(Path file, Detected d) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(reader(file, d.charset(), d.bomLength()))) {
            String line;
            while (lines.size() < 50 && (line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
        }
        char best = ',';
        int bestScore = 0;
        int bestCount = 0;
        for (char c : DELIMITERS) {
            Map<Integer, Integer> counts = new HashMap<>();
            for (String line : lines) {
                int n = countOutsideQuotes(line, c);
                if (n > 0) {
                    counts.merge(n, 1, Integer::sum);
                }
            }
            for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
                int score = e.getValue();
                if (score > bestScore || (score == bestScore && e.getKey() > bestCount)) {
                    best = c;
                    bestScore = score;
                    bestCount = e.getKey();
                }
            }
        }
        return best;
    }

    private static int countOutsideQuotes(String line, char c) {
        int n = 0;
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                quoted = !quoted;
            } else if (ch == c && !quoted) {
                n++;
            }
        }
        return n;
    }

    private static Reader reader(Path file, Charset charset, int bomLength) throws IOException {
        InputStream in = new BufferedInputStream(Files.newInputStream(file));
        try {
            in.skipNBytes(Math.min(bomLength, Files.size(file)));
        } catch (IOException e) {
            in.close();
            throw e;
        }
        // The character set is decided already, so a stray byte becomes a visible replacement rather than a failure.
        CharsetDecoder decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        return new InputStreamReader(in, decoder);
    }

    private Iterator<Row> textRows() {
        CSVParser parser;
        try {
            CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setIgnoreEmptyLines(false).setTrim(true)
                    .setIgnoreSurroundingSpaces(true).setTrailingData(true).setLenientEof(true).get();
            parser = format.parse(reader(file, charset, bomLength));
        } catch (IOException e) {
            throw DomainException.invalid("FILE_UNREADABLE", "The file could not be read: " + e.getMessage());
        }
        Iterator<CSVRecord> records = parser.iterator();
        return new TextRows(parser, records);
    }

    private static final class TextRows implements Iterator<Row>, AutoCloseable {
        private final CSVParser parser;
        private final Iterator<CSVRecord> records;

        TextRows(CSVParser parser, Iterator<CSVRecord> records) {
            this.parser = parser;
            this.records = records;
        }

        @Override
        public boolean hasNext() {
            try {
                return records.hasNext();
            } catch (UncheckedIOException | IllegalStateException e) {
                throw unreadable(e);
            }
        }

        @Override
        public Row next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            try {
                CSVRecord record = records.next();
                List<String> cells = new ArrayList<>(record.size());
                record.forEach(v -> cells.add(clean(v)));
                return new Row((int) record.getRecordNumber(), cells, new BitSet());
            } catch (UncheckedIOException | IllegalStateException e) {
                throw unreadable(e);
            }
        }

        @Override
        public void close() throws IOException {
            parser.close();
        }

        private static DomainException unreadable(RuntimeException e) {
            return DomainException.invalid("FILE_UNREADABLE", "The file could not be read: " + e.getMessage());
        }
    }

    /**
     * Trims a cell and drops the invisible marks some exports carry. Those are byte order marks, zero-width spaces
     * and the direction marks around Arabic text, and they would otherwise stop a value matching.
     */
    static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("[\\uFEFF\\u200B\\u200C\\u200D\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "")
                .replace(' ', ' ').replace(' ', ' ').strip();
    }

    @Override
    public void close() {
        if (workbook != null) {
            try {
                workbook.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
