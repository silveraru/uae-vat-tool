package ae.vattool.ingestion.clientfile;

import ae.vattool.ingestion.IngestionService;
import ae.vattool.ingestion.SourceRow;
import ae.vattool.ingestion.Templates;
import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.ingestion.clientfile.ClientSheet.Header;
import ae.vattool.ingestion.clientfile.ClientSheet.Record;
import ae.vattool.ingestion.clientfile.FileLayout.FieldType;
import ae.vattool.platform.audit.AuditLog;
import ae.vattool.platform.storage.VaultStorage;
import ae.vattool.platform.tenancy.RequestContext;
import ae.vattool.platform.web.DomainException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads a client's own spreadsheets through a column layout saved for that client (ING-03). A preparer reads a
 * file, maps its columns, checks what the rows would become, and loads it. The layout is kept, so the client's
 * next file loads in one step, by upload or through SFTP. Every row then follows the normal path. That means the
 * same validation, ledger, duplicate handling and lineage as a template upload, with the client's own file kept
 * as the evidence.
 */
@Service
public class ClientFileService {

    private static final int SAMPLE_ROWS = 20;
    private static final int SUGGEST_ROWS = 500;
    private static final int DISTINCT_LIMIT = 30;
    private static final int TOP_ROWS = 15;
    private static final int EXAMPLES = 5;
    private static final int LEDGER_PROBLEMS = 200;
    private static final Set<String> NOT_THE_TEMPLATE = Set.of("TEMPLATE_COLUMNS_MISSING", "TEMPLATE_COLUMNS_UNKNOWN", "FILE_TYPE_UNSUPPORTED");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record ValueCount(String value, int rows) {}

    /** A column of the file: what it holds, and its values when there are few of them, for translating codes. */
    public record ColumnView(String name, List<String> samples, List<ValueCount> values, boolean manyValues, boolean typed) {}

    /** A template field the layout can fill. */
    public record FieldView(String name, boolean required, String type, List<String> allowed) {}

    public record LayoutView(UUID id, String kind, String name, int versionNo, UUID versionId, List<String> columns, String savedBy,
                             OffsetDateTime savedAt, int loads, OffsetDateTime lastLoadedAt) {}

    public record VersionView(UUID id, UUID layoutId, String name, String kind, int versionNo, FileLayout spec, List<String> columns,
                              String note, String createdBy, OffsetDateTime createdAt) {}

    public record LayoutHistory(LayoutView layout, List<VersionView> versions) {}

    /** A saved layout's current version, and whether this file has every column it reads. */
    public record LayoutFit(UUID layoutId, String name, int versionNo, FileLayout spec, boolean fits, List<String> missing) {}

    public record TopRow(int rowNo, List<String> cells) {}

    public record Preview(String fileName, String kind, List<String> sheets, String sheet, String encoding, String delimiter, int headerRow,
                          List<TopRow> topRows, List<ColumnView> columns, int dataRows, boolean fitsTemplate, List<LayoutFit> layouts,
                          UUID suggestedLayoutId, FileLayout suggested, boolean dateAmbiguous, List<FieldView> fields,
                          List<String> dateFormats, List<String> numberFormats, List<String> encodings) {}

    public record Example(int row, String value) {}

    public record ProblemView(String field, String code, int rows, List<Example> examples) {}

    public record SkipView(String reason, int rows, List<Integer> examples) {}

    public record MonthView(String month, int rows, BigDecimal net, BigDecimal vat) {}

    public record SampleRow(int row, Map<String, String> values) {}

    public record LedgerView(int loaded, int unchanged, int rejected, int held, List<IngestionService.CheckedRow> problems) {}

    /**
     * What loading the file would do. It covers the rows read and skipped, values that could not be converted, the
     * figures by month to compare with the client's own totals, what the ledger would make of each row, and what
     * an earlier reading of the same file would leave behind.
     */
    public record CheckResult(int rowsRead, int rowsSkipped, List<SkipView> skipped, List<ProblemView> problems, int creditNotesFromNegatives,
                              List<MonthView> months, BigDecimal totalNet, BigDecimal totalVat, BigDecimal vatPctOfNet,
                              List<SampleRow> sample, LedgerView ledger, IngestionService.EarlierReading earlier, boolean alreadyLoaded,
                              boolean layoutChanged, boolean dateAmbiguous) {}

    public record LoadOutcome(IngestionService.Batch batch, boolean alreadyProcessed, VersionView layout, boolean newVersion,
                              IngestionService.Reread reread, int rowsSkipped) {}

    /** A file opened through a layout: the sheet, its column names, and the converter for its rows. */
    private record Opened(ClientSheet sheet, String sheetName, Header header, LayoutConverter converter) {}

    private record Stored(VersionView view, String specHash) {}

    private record Saved(VersionView version, boolean created) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditLog audit;
    private final IngestionService ingestion;

    public ClientFileService(JdbcClient jdbc, TransactionTemplate tx, AuditLog audit, IngestionService ingestion) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.ingestion = ingestion;
    }

    // ---- Reading a file ----

    public Preview preview(UUID entityId, String kindName, String fileName, Path file, String sheetWanted, Integer headerWanted) {
        return preview(entityId, kindName, fileName, file, sheetWanted, headerWanted, null);
    }

    /**
     * Reads a file for mapping. A saved layout that fits it is offered first, the one loaded most recently if several
     * do. Otherwise a layout is guessed from the column names. A sheet, header row or character set the preparer chose
     * wins over both.
     */
    public Preview preview(UUID entityId, String kindName, String fileName, Path file, String sheetWanted, Integer headerWanted,
                           String encodingWanted) {
        Kind kind = FileLayout.kind(kindName);
        ingestion.requireFiler(entityId);
        if (encodingWanted != null && !FileLayout.ENCODINGS.contains(encodingWanted)) {
            throw DomainException.invalid("LAYOUT_ENCODING_INVALID", "Encoding must be one of " + FileLayout.ENCODINGS);
        }
        try (ClientSheet sheet = ClientSheet.open(fileName, file, encodingWanted)) {
            List<LayoutFit> fits = new ArrayList<>();
            for (Stored s : latestVersions(entityId, kind)) {
                fits.add(fit(s, sheet, fileName, file));
            }
            Optional<LayoutFit> chosen = sheetWanted == null && headerWanted == null && encodingWanted == null
                    ? fits.stream().filter(LayoutFit::fits).findFirst() : Optional.empty();
            String sheetName = sheet.sheetName(sheetWanted != null ? sheetWanted : chosen.map(c -> c.spec().sheet()).orElse(null));
            List<ClientSheet.Row> top = sheet.top(sheetName, ClientSheet.HEADER_SEARCH_ROWS);
            if (top.stream().allMatch(ClientSheet.Row::isBlank)) {
                throw DomainException.invalid("FILE_EMPTY", "The file has no rows");
            }
            Header header;
            if (headerWanted != null) {
                header = top.stream().filter(r -> r.rowNo() == headerWanted && !r.isBlank()).findFirst().map(ClientSheet::header)
                        .orElseThrow(() -> DomainException.invalid("HEADER_ROW_INVALID",
                                "Row " + headerWanted + " is not one of the first " + ClientSheet.HEADER_SEARCH_ROWS + " rows with something in it"));
            } else if (chosen.isPresent()) {
                header = ClientSheet.findHeader(top, chosen.get().spec().columns(), chosen.get().spec().headerRow()).orElseThrow();
            } else {
                header = ClientSheet.detectHeader(top);
            }

            Map<String, LinkedHashMap<String, Integer>> distinct = new LinkedHashMap<>();
            Map<String, List<String>> samples = new LinkedHashMap<>();
            Set<String> many = new HashSet<>();
            Set<String> typed = new HashSet<>();
            header.columns().forEach(c -> {
                distinct.put(c, new LinkedHashMap<>());
                samples.put(c, new ArrayList<>());
            });
            List<Record> sample = new ArrayList<>();
            int rows = 0;
            try (Stream<Record> records = sheet.records(sheetName, header)) {
                for (Record r : (Iterable<Record>) records::iterator) {
                    rows++;
                    if (sample.size() < SUGGEST_ROWS) {
                        sample.add(r);
                    }
                    typed.addAll(r.typed());
                    r.values().forEach((column, value) -> {
                        if (value.isEmpty()) {
                            return;
                        }
                        List<String> s = samples.get(column);
                        if (s.size() < 5 && !s.contains(value)) {
                            s.add(value);
                        }
                        if (!many.contains(column)) {
                            LinkedHashMap<String, Integer> d = distinct.get(column);
                            d.merge(value, 1, Integer::sum);
                            if (d.size() > DISTINCT_LIMIT) {
                                many.add(column);
                                d.clear();
                            }
                        }
                    });
                }
            }
            List<ColumnView> columns = header.columns().stream().map(c -> new ColumnView(c, samples.get(c),
                    many.contains(c) ? List.of() : distinct.get(c).entrySet().stream()
                            .sorted((a, b) -> b.getValue() - a.getValue()).map(e -> new ValueCount(e.getKey(), e.getValue())).toList(),
                    many.contains(c), typed.contains(c))).toList();

            FileLayout suggested;
            UUID suggestedLayoutId = null;
            if (chosen.isPresent()) {
                // Offered exactly as saved, so loading with it leaves the layout as it is.
                suggested = chosen.get().spec();
                suggestedLayoutId = chosen.get().layoutId();
            } else {
                Map<String, List<String>> values = new LinkedHashMap<>();
                columns.forEach(c -> values.put(c.name(), c.values().stream().map(ValueCount::value).toList()));
                suggested = LayoutSuggester.suggest(kind, sheet.isWorkbook() ? sheetName : null, header, sample, values);
                if (encodingWanted != null && !sheet.isWorkbook()) {
                    suggested = new FileLayout(suggested.sheet(), suggested.headerRow(), encodingWanted, suggested.dateFormat(),
                            suggested.numberFormat(), suggested.skipWhenBlank(), suggested.negativeIsCreditNote(), suggested.roundToFils(),
                            suggested.fields());
                }
            }
            boolean ambiguous = LayoutSuggester.guessDateFormat(dateTexts(kind, suggested, header, sample)).ambiguous();
            List<TopRow> topRows = top.stream().filter(r -> !r.isBlank()).limit(TOP_ROWS)
                    .map(r -> new TopRow(r.rowNo(), r.cells().stream().limit(8).map(v -> v.length() > 40 ? v.substring(0, 40) + "…" : v).toList()))
                    .toList();
            return new Preview(fileName, kind.name(), sheet.sheets(), sheetName, sheet.encoding(), sheet.delimiter(), header.rowNo(), topRows, columns,
                    rows, fitsTemplate(kind, fileName, sheet, sheetName, top), fits, suggestedLayoutId, suggested, ambiguous, fields(kind),
                    FileLayout.DATE_FORMATS, FileLayout.NUMBER_FORMATS, FileLayout.ENCODINGS);
        }
    }

    public static List<FieldView> fields(Kind kind) {
        List<String> required = Templates.required(kind);
        return Templates.fields(kind).stream()
                .map(f -> new FieldView(f, required.contains(f), FileLayout.type(kind, f).name(), Templates.allowedValues(kind, f)))
                .toList();
    }

    /** Whether the file could go through the template upload as it is: the template's columns in the first row of a plain CSV or the first sheet. */
    private static boolean fitsTemplate(Kind kind, String fileName, ClientSheet sheet, String sheetName, List<ClientSheet.Row> top) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        boolean plainText = (name.endsWith(".csv") || name.endsWith(".txt")) && ",".equals(sheet.delimiter()) && "UTF-8".equals(sheet.encoding());
        boolean firstSheet = name.endsWith(".xlsx") && sheet.sheets().indexOf(sheetName) == 0;
        if (!(plainText || firstSheet) || top.isEmpty() || top.get(0).rowNo() != 1 || top.get(0).isBlank()) {
            return false;
        }
        Set<String> headers = new LinkedHashSet<>();
        top.get(0).cells().forEach(c -> {
            if (!c.isEmpty()) {
                headers.add(c.trim().toLowerCase(Locale.ROOT).replace(' ', '_'));
            }
        });
        try {
            Templates.checkHeaders(kind, Templates.CURRENT_VERSION, headers);
            return true;
        } catch (DomainException e) {
            return false;
        }
    }

    // ---- Checking ----

    /**
     * Converts every row and runs it through the real checks and the ledger, keeping nothing. When the file was loaded
     * before through another layout, it also says what of that reading the new one would leave behind.
     */
    public CheckResult check(UUID entityId, String kindName, String fileName, Path file, FileLayout layoutIn, UUID layoutId) {
        Kind kind = FileLayout.kind(kindName);
        ingestion.requireFiler(entityId);
        FileLayout layout = layoutIn.normalised();
        Optional<Stored> current = layoutId == null ? Optional.empty() : Optional.of(latestVersion(entityId, kind, layoutId));
        boolean changed = current.map(s -> !s.specHash().equals(specHash(layout))).orElse(true);
        // A layout not yet saved has no version, so every reading of the file is an earlier one.
        UUID reading = changed ? UUID.randomUUID() : current.get().view().id();
        Opened o = open(fileName, file, kind, layout);
        try {
            int read = 0;
            int credit = 0;
            Map<String, SkipView> skipped = new LinkedHashMap<>();
            Map<String, ProblemView> problems = new LinkedHashMap<>();
            Map<String, MonthView> months = new TreeMap<>();
            List<SampleRow> sample = new ArrayList<>();
            List<String> dates = new ArrayList<>();
            String[] amounts = amountFields(kind);
            String dateField = placingDate(kind);
            String dateColumn = o.converter().fileColumn(dateField);
            BigDecimal net = amounts == null ? null : BigDecimal.ZERO;
            BigDecimal vat = amounts == null ? null : BigDecimal.ZERO;
            try (Stream<Record> records = o.sheet().records(o.sheetName(), o.header())) {
                for (Record r : (Iterable<Record>) records::iterator) {
                    Optional<String> skip = o.converter().skipReason(r.values());
                    if (skip.isPresent()) {
                        SkipView s = skipped.getOrDefault(skip.get(), new SkipView(skip.get(), 0, new ArrayList<>()));
                        if (s.examples().size() < 10) {
                            s.examples().add(r.rowNo());
                        }
                        skipped.put(skip.get(), new SkipView(s.reason(), s.rows() + 1, s.examples()));
                        continue;
                    }
                    read++;
                    LayoutConverter.Converted c = o.converter().convert(r.values(), r.typed());
                    if (c.creditNoteFromNegative()) {
                        credit++;
                    }
                    for (LayoutConverter.Problem p : c.problems()) {
                        String key = p.field() + "|" + p.code();
                        ProblemView v = problems.getOrDefault(key, new ProblemView(p.field(), p.code(), 0, new ArrayList<>()));
                        if (v.examples().size() < EXAMPLES) {
                            v.examples().add(new Example(r.rowNo(), p.value()));
                        }
                        problems.put(key, new ProblemView(v.field(), v.code(), v.rows() + 1, v.examples()));
                    }
                    if (sample.size() < SAMPLE_ROWS) {
                        sample.add(new SampleRow(r.rowNo(), c.row()));
                    }
                    String date = c.row().getOrDefault("tax_point_date", "");
                    if (date.isEmpty()) {
                        date = c.row().getOrDefault(dateField, "");
                    }
                    String month = date.matches("\\d{4}-\\d{2}-\\d{2}") ? date.substring(0, 7) : "?";
                    BigDecimal rowNet = amounts == null ? null : signed(c.row(), amounts[0]);
                    BigDecimal rowVat = amounts == null ? null : signed(c.row(), amounts[1]);
                    MonthView m = months.getOrDefault(month, new MonthView(month, 0, net == null ? null : BigDecimal.ZERO, vat == null ? null : BigDecimal.ZERO));
                    months.put(month, new MonthView(month, m.rows() + 1, add(m.net(), rowNet), add(m.vat(), rowVat)));
                    net = add(net, rowNet);
                    vat = add(vat, rowVat);
                    if (dateColumn != null && dates.size() < 2000 && !r.typed().contains(dateColumn)) {
                        String raw = r.values().getOrDefault(dateColumn, "");
                        if (!raw.isEmpty()) {
                            dates.add(raw);
                        }
                    }
                }
            }
            if (read == 0) {
                throw DomainException.invalid("NO_ROWS", "The file has no data rows under row " + o.header().rowNo());
            }
            IngestionService.DryRun dry = dryRun(entityId, kind, o);
            String hash = VaultStorage.sha256(file);
            boolean alreadyLoaded = !changed && readingDone(entityId, kind, hash, reading);
            IngestionService.EarlierReading earlier = alreadyLoaded ? IngestionService.EarlierReading.NONE
                    : ingestion.earlierReading(entityId, kind, hash, reading, dry.documentKeys());
            BigDecimal pct = net == null || net.signum() == 0 ? null
                    : vat.multiply(BigDecimal.valueOf(100)).divide(net, 2, RoundingMode.HALF_UP);
            boolean dayOrMonthFirst = "dd/MM/yyyy".equals(layout.dateFormat()) || "MM/dd/yyyy".equals(layout.dateFormat());
            boolean ambiguous = dayOrMonthFirst && LayoutSuggester.guessDateFormat(dates).ambiguous();
            return new CheckResult(read, skipped.values().stream().mapToInt(SkipView::rows).sum(), List.copyOf(skipped.values()),
                    List.copyOf(problems.values()), credit, List.copyOf(months.values()), net, vat, pct, sample,
                    new LedgerView(dry.loaded(), dry.unchanged(), dry.rejected(), dry.held(), dry.problems()), earlier, alreadyLoaded,
                    changed, ambiguous);
        } finally {
            o.sheet().close();
        }
    }

    private IngestionService.DryRun dryRun(UUID entityId, Kind kind, Opened o) {
        List<Stream<?>> streams = new ArrayList<>();
        try {
            return ingestion.dryRun(entityId, kind, mapped(o, streams), LEDGER_PROBLEMS);
        } finally {
            streams.forEach(Stream::close);
        }
    }

    // ---- Loading ----

    /**
     * Saves the layout as a new version if it changed, then loads the file through it. The file is read to the end
     * first, so a damaged file is refused before any of it loads. Reading a file again through a corrected layout
     * closes the earlier reading's open problems, and with removeEarlier takes out what only that reading loaded.
     */
    public LoadOutcome load(UUID entityId, String kindName, String fileName, Path file, String channel, FileLayout layoutIn,
                            UUID layoutId, String name, String note, boolean removeEarlier) {
        Kind kind = FileLayout.kind(kindName);
        ingestion.requireFiler(entityId);
        FileLayout layout = layoutIn.normalised();
        Opened o = open(fileName, file, kind, layout);
        try {
            int total = 0;
            int skipped = 0;
            try (Stream<Record> records = o.sheet().records(o.sheetName(), o.header())) {
                for (Record r : (Iterable<Record>) records::iterator) {
                    if (o.converter().skipReason(r.values()).isPresent()) {
                        skipped++;
                    } else {
                        total++;
                    }
                }
            }
            if (total == 0) {
                throw DomainException.invalid("NO_ROWS", "The file has no data rows under row " + o.header().rowNo());
            }
            Saved saved = saveVersion(entityId, kind, layoutId, name, layout, note);
            List<Stream<?>> streams = new ArrayList<>();
            try {
                IngestionService.MappedLoad m = ingestion.loadMapped(entityId, kind, channel, fileName, file, saved.version().id(),
                        mapped(o, streams), total, removeEarlier);
                return new LoadOutcome(m.load().batch(), m.load().alreadyProcessed(), saved.version(), saved.created(), m.reread(), skipped);
            } finally {
                streams.forEach(Stream::close);
            }
        } finally {
            o.sheet().close();
        }
    }

    /**
     * A file dropped through SFTP that is not in the template loads through the one saved layout that fits it. If
     * none fits, or several do, it is refused with the template's own complaint, so the note beside it says why.
     */
    public IngestionService.LoadResult loadFromInbox(UUID entityId, Kind kind, String fileName, Path file) {
        try {
            return ingestion.loadFile(entityId, kind, Templates.CURRENT_VERSION, "SFTP", fileName, file);
        } catch (DomainException e) {
            if (!NOT_THE_TEMPLATE.contains(e.code()) || !FileLayout.KINDS.contains(kind)) {
                throw e;
            }
            List<LayoutFit> fitting = new ArrayList<>();
            try (ClientSheet sheet = ClientSheet.open(fileName, file, null)) {
                for (Stored s : latestVersions(entityId, kind)) {
                    LayoutFit f = fit(s, sheet, fileName, file);
                    if (f.fits()) {
                        fitting.add(f);
                    }
                }
            } catch (DomainException unreadable) {
                throw e;
            }
            if (fitting.isEmpty()) {
                throw DomainException.invalid("CLIENT_FILE_NO_LAYOUT", e.getMessage() + ". No saved layout for this client fits the file either.");
            }
            if (fitting.size() > 1) {
                throw DomainException.invalid("CLIENT_FILE_LAYOUT_AMBIGUOUS", e.getMessage() + ". More than one saved layout fits the file ("
                        + String.join(", ", fitting.stream().map(LayoutFit::name).toList()) + "), so it was not loaded.");
            }
            LayoutFit f = fitting.get(0);
            LoadOutcome out = load(entityId, kind.name(), fileName, file, "SFTP", f.spec(), f.layoutId(), null, null, false);
            return new IngestionService.LoadResult(out.batch(), out.alreadyProcessed());
        }
    }

    // ---- Layouts ----

    public List<LayoutView> layouts(UUID entityId) {
        return tx.execute(s -> jdbc.sql(LAYOUT_SELECT + " WHERE l.entity_id = :entity ORDER BY last_loaded_at DESC NULLS LAST, l.name")
                .param("entity", entityId).query(ClientFileService::layoutView).list());
    }

    public LayoutHistory history(UUID entityId, UUID layoutId) {
        return tx.execute(s -> {
            LayoutView layout = jdbc.sql(LAYOUT_SELECT + " WHERE l.entity_id = :entity AND l.id = :layout")
                    .param("entity", entityId).param("layout", layoutId).query(ClientFileService::layoutView).optional()
                    .orElseThrow(() -> DomainException.notFound("File layout"));
            List<VersionView> versions = jdbc.sql(VERSION_SELECT + " WHERE v.layout_id = ? ORDER BY v.version_no DESC").param(layoutId)
                    .query((rs, n) -> stored(rs).view()).list();
            return new LayoutHistory(layout, versions);
        });
    }

    private static final String LAYOUT_SELECT = """
            SELECT l.id, l.kind, l.name, v.version_no, v.id AS version_id, v.columns, v.created_by AS saved_by, v.created_at AS saved_at,
                   (SELECT COUNT(*) FROM ingest_batch b JOIN client_file_layout_version x ON x.id = b.layout_version_id
                    WHERE x.layout_id = l.id) AS loads,
                   (SELECT MAX(b.created_at) FROM ingest_batch b JOIN client_file_layout_version x ON x.id = b.layout_version_id
                    WHERE x.layout_id = l.id) AS last_loaded_at
            FROM client_file_layout l
            JOIN LATERAL (SELECT * FROM client_file_layout_version WHERE layout_id = l.id ORDER BY version_no DESC LIMIT 1) v ON true
            """;

    private static final String VERSION_SELECT = """
            SELECT v.id, v.layout_id, l.name, l.kind, v.version_no, v.spec::text AS spec, v.spec_hash, v.columns, v.note, v.created_by, v.created_at
            FROM client_file_layout_version v JOIN client_file_layout l ON l.id = v.layout_id
            """;

    private static LayoutView layoutView(ResultSet rs, int n) throws SQLException {
        return new LayoutView(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("name"), rs.getInt("version_no"),
                rs.getObject("version_id", UUID.class), List.of((String[]) rs.getArray("columns").getArray()), rs.getString("saved_by"),
                rs.getObject("saved_at", OffsetDateTime.class), rs.getInt("loads"), rs.getObject("last_loaded_at", OffsetDateTime.class));
    }

    private static Stored stored(ResultSet rs) throws SQLException {
        FileLayout spec = JSON.readValue(rs.getString("spec"), FileLayout.class);
        return new Stored(new VersionView(rs.getObject("id", UUID.class), rs.getObject("layout_id", UUID.class), rs.getString("name"),
                rs.getString("kind"), rs.getInt("version_no"), spec, List.of((String[]) rs.getArray("columns").getArray()), rs.getString("note"),
                rs.getString("created_by"), rs.getObject("created_at", OffsetDateTime.class)), rs.getString("spec_hash"));
    }

    /** The current version of each of a client's layouts for one kind of data, the most recently loaded first. */
    private List<Stored> latestVersions(UUID entityId, Kind kind) {
        return tx.execute(s -> jdbc.sql(VERSION_SELECT + """
                 WHERE l.entity_id = :entity AND l.kind = :kind
                   AND v.version_no = (SELECT MAX(x.version_no) FROM client_file_layout_version x WHERE x.layout_id = l.id)
                 ORDER BY (SELECT MAX(b.created_at) FROM ingest_batch b JOIN client_file_layout_version y ON y.id = b.layout_version_id
                           WHERE y.layout_id = l.id) DESC NULLS LAST, l.name
                """).param("entity", entityId).param("kind", kind.name()).query((rs, n) -> stored(rs)).list());
    }

    private Stored latestVersion(UUID entityId, Kind kind, UUID layoutId) {
        return tx.execute(s -> latestOf(entityId, kind, layoutId)).orElseThrow(() -> DomainException.notFound("File layout"));
    }

    private Optional<Stored> latestOf(UUID entityId, Kind kind, UUID layoutId) {
        return jdbc.sql(VERSION_SELECT + " WHERE l.entity_id = :entity AND l.kind = :kind AND l.id = :layout ORDER BY v.version_no DESC LIMIT 1")
                .param("entity", entityId).param("kind", kind.name()).param("layout", layoutId).query((rs, n) -> stored(rs)).optional();
    }

    /** Whether a file has every column a saved layout reads, in the layout's sheet, within the first rows. */
    private static LayoutFit fit(Stored s, ClientSheet shared, String fileName, Path file) {
        FileLayout spec = s.view().spec();
        boolean ownEncoding = !shared.isWorkbook() && spec.encoding() != null && !spec.encoding().equalsIgnoreCase(shared.encoding());
        ClientSheet sheet = ownEncoding ? ClientSheet.open(fileName, file, spec.encoding()) : shared;
        try {
            List<ClientSheet.Row> top = sheet.top(sheet.sheetName(spec.sheet()), ClientSheet.HEADER_SEARCH_ROWS);
            boolean fits = ClientSheet.findHeader(top, spec.columns(), spec.headerRow()).isPresent();
            List<String> missing = List.of();
            if (!fits) {
                Set<String> present = new HashSet<>();
                if (top.stream().anyMatch(r -> !r.isBlank())) {
                    ClientSheet.detectHeader(top).columns().forEach(c -> present.add(ClientSheet.key(c)));
                }
                missing = spec.columns().stream().filter(c -> !present.contains(ClientSheet.key(c))).toList();
            }
            return new LayoutFit(s.view().layoutId(), s.view().name(), s.view().versionNo(), spec, fits, missing);
        } finally {
            if (ownEncoding) {
                sheet.close();
            }
        }
    }

    /**
     * Saves a layout's spec as its next version, unless it is the version already saved. The header row is only a hint
     * for finding the column names, so a report whose title grows by a line does not make a new version.
     */
    private Saved saveVersion(UUID entityId, Kind kind, UUID layoutId, String name, FileLayout layout, String note) {
        return tx.execute(s -> {
            // One save at a time per client. NO KEY UPDATE lets loads that only refer to the client carry on.
            jdbc.sql("SELECT id FROM legal_entity WHERE id = ? FOR NO KEY UPDATE").param(entityId).query(UUID.class).optional()
                    .orElseThrow(() -> DomainException.notFound("Entity"));
            UUID target = layoutId;
            Optional<Stored> latest = Optional.empty();
            if (target == null) {
                String n = FileLayout.name(name);
                boolean taken = jdbc.sql("SELECT EXISTS (SELECT 1 FROM client_file_layout WHERE entity_id = ? AND kind = ? AND lower(name) = lower(?))")
                        .params(entityId, kind.name(), n).query(Boolean.class).single();
                if (taken) {
                    throw DomainException.conflict("LAYOUT_NAME_TAKEN", "This client already has a layout called " + n
                            + " for this kind of data. Choose another name, or change that layout.");
                }
                target = UUID.randomUUID();
                jdbc.sql("""
                        INSERT INTO client_file_layout (id, tenant_id, entity_id, kind, name, created_by)
                        VALUES (:id, :tenant, :entity, :kind, :name, :by)
                        """)
                        .param("id", target).param("tenant", RequestContext.requireTenant()).param("entity", entityId).param("kind", kind.name())
                        .param("name", n).param("by", RequestContext.requireActor().actorId())
                        .update();
            } else {
                latest = latestOf(entityId, kind, target);
                if (latest.isEmpty()) {
                    throw DomainException.notFound("File layout");
                }
            }
            String hash = specHash(layout);
            if (latest.isPresent() && latest.get().specHash().equals(hash)) {
                return new Saved(latest.get().view(), false);
            }
            int next = latest.map(v -> v.view().versionNo() + 1).orElse(1);
            UUID versionId = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO client_file_layout_version (id, tenant_id, layout_id, version_no, spec, spec_hash, columns, note, created_by)
                    VALUES (:id, :tenant, :layout, :no, CAST(:spec AS jsonb), :hash, string_to_array(:columns, chr(31)), :note, :by)
                    """)
                    .param("id", versionId).param("tenant", RequestContext.requireTenant()).param("layout", target).param("no", next)
                    .param("spec", JSON.writeValueAsString(layout)).param("hash", hash)
                    .param("columns", String.join("\u001F", layout.columns())).param("note", FileLayout.blankToNull(note))
                    .param("by", RequestContext.requireActor().actorId())
                    .update();
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("versionNo", next);
            after.put("kind", kind.name());
            after.put("spec", layout);
            audit.record("FILE_LAYOUT_SAVED", "CLIENT_FILE_LAYOUT", target, entityId, latest.map(v -> v.view().spec()).orElse(null), after,
                    FileLayout.blankToNull(note));
            Stored saved = jdbc.sql(VERSION_SELECT + " WHERE v.id = ?").param(versionId).query((rs, n) -> stored(rs)).single();
            return new Saved(saved.view(), true);
        });
    }

    // ---- Helpers ----

    /** Opens a file through a layout: finds the row with the layout's columns and checks the layout against them. */
    private static Opened open(String fileName, Path file, Kind kind, FileLayout layout) {
        ClientSheet sheet = ClientSheet.open(fileName, file, layout.encoding());
        try {
            String sheetName = sheet.sheetName(layout.sheet());
            List<ClientSheet.Row> top = sheet.top(sheetName, ClientSheet.HEADER_SEARCH_ROWS);
            if (top.stream().allMatch(ClientSheet.Row::isBlank)) {
                throw DomainException.invalid("FILE_EMPTY", "The file has no rows");
            }
            Set<String> columns = layout.columns();
            Header header;
            if (columns.isEmpty()) {
                header = ClientSheet.detectHeader(top);
            } else {
                header = ClientSheet.findHeader(top, columns, layout.headerRow()).orElseThrow(() -> {
                    Set<String> present = new HashSet<>();
                    ClientSheet.detectHeader(top).columns().forEach(c -> present.add(ClientSheet.key(c)));
                    List<String> missing = columns.stream().filter(c -> !present.contains(ClientSheet.key(c))).toList();
                    return DomainException.invalid("LAYOUT_COLUMNS_MISSING", "No row in the first " + ClientSheet.HEADER_SEARCH_ROWS
                            + " has all the layout's columns. Missing: " + String.join(", ", missing.isEmpty() ? List.copyOf(columns) : missing));
                });
            }
            layout.validate(kind, header.columns());
            Map<String, String> byKey = new LinkedHashMap<>();
            header.columns().forEach(c -> byKey.putIfAbsent(ClientSheet.key(c), c));
            Map<String, String> resolved = new LinkedHashMap<>();
            columns.forEach(c -> resolved.put(c, byKey.getOrDefault(ClientSheet.key(c), c)));
            return new Opened(sheet, sheetName, header, new LayoutConverter(kind, layout, resolved));
        } catch (RuntimeException e) {
            sheet.close();
            throw e;
        }
    }

    /** The converted rows as a load reads them: read from the file again each time, and never held whole. */
    private static Iterable<SourceRow> mapped(Opened o, List<Stream<?>> opened) {
        return () -> {
            Stream<Record> records = o.sheet().records(o.sheetName(), o.header());
            opened.add(records);
            return records.filter(r -> o.converter().skipReason(r.values()).isEmpty())
                    .map(r -> new SourceRow(r.rowNo(), o.converter().convert(r.values(), r.typed()).row()))
                    .iterator();
        };
    }

    private boolean readingDone(UUID entityId, Kind kind, String hash, UUID versionId) {
        return tx.execute(s -> jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM ingest_batch WHERE entity_id = ? AND kind = ? AND content_hash = ? AND layout_version_id = ?
                               AND status = 'PROCESSED')
                """).params(entityId, kind.name(), hash, versionId).query(Boolean.class).single());
    }

    /** The hash that says whether a layout changed. The header row is left out: it is only a hint for finding the names. */
    static String specHash(FileLayout layout) {
        FileLayout n = layout.normalised();
        FileLayout withoutHint = new FileLayout(n.sheet(), null, n.encoding(), n.dateFormat(), n.numberFormat(), n.skipWhenBlank(),
                n.negativeIsCreditNote(), n.roundToFils(), n.fields());
        return VaultStorage.sha256(JSON.writeValueAsString(withoutHint));
    }

    /** The amounts a check sums, as net and VAT, for the kinds that have them. */
    private static String[] amountFields(Kind kind) {
        return switch (kind) {
            case AR, AP, VAT_SUBLEDGER -> new String[] {"net_amount", "vat_amount"};
            case CUSTOMS -> new String[] {"customs_value_aed", "vat_aed"};
            default -> null;
        };
    }

    /** The date that places a row in a month, for the check's figures by month: the kind's own first date. */
    private static String placingDate(Kind kind) {
        return Templates.required(kind).stream().filter(f -> FileLayout.type(kind, f) == FieldType.DATE).findFirst().orElse("doc_date");
    }

    /** An amount as it affects the return: a credit note's reduces it. */
    private static BigDecimal signed(Map<String, String> row, String field) {
        String v = row.getOrDefault(field, "");
        if (!v.matches("-?\\d+(\\.\\d+)?")) {
            return BigDecimal.ZERO;
        }
        BigDecimal d = new BigDecimal(v);
        return "CREDIT_NOTE".equalsIgnoreCase(row.getOrDefault("doc_type", "").strip()) ? d.negate() : d;
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? a : a.add(b);
    }

    /** The dates a layout's date columns hold as text, for saying whether they could be read two ways. */
    private static List<String> dateTexts(Kind kind, FileLayout layout, Header header, List<Record> sample) {
        Map<String, String> byKey = new LinkedHashMap<>();
        header.columns().forEach(c -> byKey.putIfAbsent(ClientSheet.key(c), c));
        List<String> out = new ArrayList<>();
        layout.fields().forEach((field, source) -> {
            if (source.column() == null || FileLayout.type(kind, field) != FieldType.DATE) {
                return;
            }
            String column = byKey.get(ClientSheet.key(source.column()));
            if (column == null) {
                return;
            }
            for (Record r : sample) {
                String v = r.values().getOrDefault(column, "");
                if (!v.isEmpty() && !r.typed().contains(column)) {
                    out.add(v);
                }
            }
        });
        return out;
    }
}
