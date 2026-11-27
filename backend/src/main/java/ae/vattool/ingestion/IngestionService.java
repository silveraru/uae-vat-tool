package ae.vattool.ingestion;

import ae.vattool.ingestion.Templates.Kind;
import ae.vattool.ledger.Ledger;
import ae.vattool.masterdata.LegalEntity;
import ae.vattool.platform.audit.AuditLog;
import ae.vattool.platform.storage.VaultStorage;
import ae.vattool.platform.tenancy.RequestContext;
import ae.vattool.platform.web.DomainException;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads a file or API payload into the ledger (ING-03, ING-07). Work is split into short
 * transactions so a large file does not hold locks for its whole duration. If a load is
 * interrupted it can be resent: finished rows are recognised and skipped.
 */
@Service
public class IngestionService {

    /** Raw source files must stay available for at least the 5-year retention rule. */
    private static final int RAW_RETENTION_YEARS = 5;
    private static final int CHUNK_SIZE = 500;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    /** Kinds whose rows become source documents, which are what a corrected reading can take back out. */
    private static final Set<Kind> DOCUMENT_KINDS = EnumSet.of(Kind.AR, Kind.AP, Kind.VAT_SUBLEDGER, Kind.CUSTOMS, Kind.MARGIN);

    public record Batch(UUID id, UUID entityId, String kind, String templateVersion, String channel, String fileName,
                        String contentHash, String storageKey, String status, int rowsTotal, int rowsLoaded,
                        int rowsUnchanged, int rowsRejected, int rowsHeld, String createdBy, OffsetDateTime createdAt,
                        OffsetDateTime finishedAt, UUID layoutVersionId, String layout) {
        static final String SELECT = """
                SELECT id, entity_id, kind, template_version, channel, file_name, content_hash, storage_key, status,
                       rows_total, rows_loaded, rows_unchanged, rows_rejected, rows_held, created_by, created_at, finished_at,
                       layout_version_id,
                       (SELECT l.name || ' v' || v.version_no FROM client_file_layout_version v
                        JOIN client_file_layout l ON l.id = v.layout_id WHERE v.id = ingest_batch.layout_version_id) AS layout
                FROM ingest_batch
                """;
    }

    public record LoadResult(Batch batch, boolean alreadyProcessed) {}

    public record RowView(UUID id, int rowNo, String status, String[] errors, String raw, UUID documentId) {}

    /** What reading a file again did to the earlier readings of the same file. */
    public record Reread(List<UUID> earlierBatches, int problemsClosed, int documentsRemoved, int documentsInLockedPeriods) {
        public static final Reread NONE = new Reread(List.of(), 0, 0, 0);
    }

    public record MappedLoad(LoadResult load, Reread reread) {}

    /** A row a check would reject or hold, under its own row number. */
    public record CheckedRow(int rowNo, String status, List<String> errors) {}

    /**
     * What a load would do, from the real checks and the real ledger, with nothing kept. The keys are the
     * documents the rows would write, as source system, direction and natural key.
     */
    public record DryRun(int loaded, int unchanged, int rejected, int held, List<CheckedRow> problems, Set<String> documentKeys) {}

    /** Earlier readings of a file, and what of theirs a new reading would leave behind. */
    public record EarlierReading(List<UUID> batches, int openProblems, int documentsOnlyThere, int documentsInLockedPeriods,
                                 List<String> examples) {
        public static final EarlierReading NONE = new EarlierReading(List.of(), 0, 0, 0, List.of());
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditLog audit;
    private final VaultStorage storage;
    private final RowProcessor rows;
    private final Ledger ledger;
    private final MeterRegistry metrics;

    public IngestionService(JdbcClient jdbc, TransactionTemplate tx, AuditLog audit, VaultStorage storage, RowProcessor rows, Ledger ledger,
                            MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.storage = storage;
        this.rows = rows;
        this.ledger = ledger;
        this.metrics = metrics;
    }

    public LoadResult loadFile(UUID filerId, Kind kind, String templateVersion, String channel, String fileName, byte[] content) {
        TabularFile.Parsed parsed = TabularFile.read(fileName, content);
        Templates.checkHeaders(kind, templateVersion, parsed.headers());
        String hash = VaultStorage.sha256(content);
        String key = rawKey(filerId, kind, hash, sanitise(fileName));
        return load(filerId, kind, templateVersion, channel, fileName, hash, null, SourceRow.numbered(parsed.rows()), parsed.rows().size(),
                () -> storage.put(key, content, "application/octet-stream", LocalDate.now().plusYears(RAW_RETENTION_YEARS)).key());
    }

    /**
     * Loads a file from disk. A CSV is never held in memory: it is read once to check every row parses,
     * so a damaged file is refused before any of it loads, then read again in chunks. A workbook is still
     * read whole, so very large files should come as CSV.
     */
    public LoadResult loadFile(UUID filerId, Kind kind, String templateVersion, String channel, String fileName, Path file) {
        if (!TabularFile.isCsv(fileName)) {
            try {
                return loadFile(filerId, kind, templateVersion, channel, fileName, Files.readAllBytes(file));
            } catch (IOException e) {
                throw DomainException.invalid("FILE_UNREADABLE", "The file could not be read: " + e.getMessage());
            }
        }
        String hash = VaultStorage.sha256(file);
        int total;
        try (TabularFile.CsvRows check = TabularFile.openCsv(file)) {
            Templates.checkHeaders(kind, templateVersion, check.headers());
            total = check.count();
        }
        String key = rawKey(filerId, kind, hash, sanitise(fileName));
        try (TabularFile.CsvRows csv = TabularFile.openCsv(file)) {
            return load(filerId, kind, templateVersion, channel, fileName, hash, null, SourceRow.numbered(csv), total,
                    () -> storage.put(key, file, "application/octet-stream", LocalDate.now().plusYears(RAW_RETENTION_YEARS)).key());
        }
    }

    public LoadResult loadRows(UUID filerId, Kind kind, String templateVersion, List<Map<String, String>> payload) {
        if (payload == null || payload.isEmpty()) {
            throw DomainException.invalid("NO_ROWS", "The payload has no rows");
        }
        java.util.Set<String> headers = new java.util.LinkedHashSet<>();
        payload.forEach(r -> headers.addAll(r.keySet()));
        Templates.checkHeaders(kind, templateVersion, headers);
        byte[] raw = JSON.writeValueAsBytes(payload);
        String hash = VaultStorage.sha256(raw);
        String key = rawKey(filerId, kind, hash, "payload.json");
        return load(filerId, kind, templateVersion, "API", "api-" + hash.substring(0, 12) + ".json", hash, null, SourceRow.numbered(payload),
                payload.size(), () -> storage.put(key, raw, "application/json", LocalDate.now().plusYears(RAW_RETENTION_YEARS)).key());
    }

    /** UBL files are parsed elsewhere, then follow the same path: same batch, row records and idempotency. */
    LoadResult loadParsed(UUID filerId, Kind kind, String channel, String fileName, byte[] raw, String contentType, List<Map<String, String>> parsedRows) {
        String hash = VaultStorage.sha256(raw);
        String key = rawKey(filerId, kind, hash, sanitise(fileName));
        return load(filerId, kind, Templates.CURRENT_VERSION, channel, fileName, hash, null, SourceRow.numbered(parsedRows), parsedRows.size(),
                () -> storage.put(key, raw, contentType, LocalDate.now().plusYears(RAW_RETENTION_YEARS)).key());
    }

    /**
     * Loads a client's own file, whose rows a saved layout has already put in template form (ING-03). The file
     * kept is the one the client sent, and the batch names the layout version that read it. The same file read
     * through another layout version is therefore a new reading of it rather than a repeat. When it is, the
     * earlier readings' open problems are closed, and if asked, the documents only they produced are taken out.
     */
    public MappedLoad loadMapped(UUID filerId, Kind kind, String channel, String fileName, Path original, UUID layoutVersionId,
                                 Iterable<SourceRow> mappedRows, int total, boolean removeEarlier) {
        String hash = VaultStorage.sha256(original);
        String key = rawKey(filerId, kind, hash, sanitise(fileName));
        LoadResult result = load(filerId, kind, Templates.CURRENT_VERSION, channel, fileName, hash, layoutVersionId, mappedRows, total,
                () -> storage.put(key, original, "application/octet-stream", LocalDate.now().plusYears(RAW_RETENTION_YEARS)).key());
        if (result.alreadyProcessed()) {
            return new MappedLoad(result, Reread.NONE);
        }
        Reread reread = tx.execute(s -> supersedeEarlierReadings(result.batch(), removeEarlier));
        return new MappedLoad(result, reread);
    }

    private LoadResult load(UUID filerId, Kind kind, String version, String channel, String fileName, String hash, UUID layoutVersionId,
                            Iterable<SourceRow> parsedRows, int total, Supplier<String> storeRaw) {
        LegalEntity filer = requireFiler(filerId);
        Optional<Batch> existing = findReading(filerId, kind, hash, layoutVersionId);
        if (existing.isPresent() && "PROCESSED".equals(existing.get().status())) {
            // ING-07: reloading a file already processed changes nothing.
            return new LoadResult(existing.get(), true);
        }
        long started = System.nanoTime();
        String storageKey = storeRaw.get();
        UUID batchId = existing.map(Batch::id)
                .orElseGet(() -> createBatch(filerId, kind, version, channel, fileName, hash, storageKey, layoutVersionId));

        RowProcessor.Counts counts = new RowProcessor.Counts();
        RowProcessor.FileContext context = new RowProcessor.FileContext(filer, kind, batchId);
        // Rows go to the ledger a chunk at a time, so neither a list nor a stream of rows is ever held whole.
        List<SourceRow> chunk = new ArrayList<>(CHUNK_SIZE);
        for (SourceRow row : parsedRows) {
            chunk.add(row);
            if (chunk.size() == CHUNK_SIZE) {
                processChunk(context, chunk, counts);
                chunk = new ArrayList<>(CHUNK_SIZE);
            }
        }
        if (!chunk.isEmpty()) {
            processChunk(context, chunk, counts);
        }
        Batch done = tx.execute(s -> finish(batchId, filerId, kind, fileName, hash, layoutVersionId, total, counts));
        String tenant = RequestContext.requireTenant().toString();
        metrics.counter("vat.ingest.rows", "tenant", tenant, "result", "loaded").increment(counts.loaded);
        metrics.counter("vat.ingest.rows", "tenant", tenant, "result", "unchanged").increment(counts.unchanged);
        metrics.counter("vat.ingest.rows", "tenant", tenant, "result", "rejected").increment(counts.rejected);
        metrics.counter("vat.ingest.rows", "tenant", tenant, "result", "held").increment(counts.held);
        metrics.timer("vat.ingest.duration", "tenant", tenant, "kind", kind.name()).record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        if (kind == Kind.FX) {
            rows.reprocessHeld();
        }
        return new LoadResult(done, false);
    }

    private void processChunk(RowProcessor.FileContext context, List<SourceRow> chunk, RowProcessor.Counts counts) {
        tx.executeWithoutResult(s -> rows.processChunk(context, chunk, counts));
    }

    /**
     * Runs rows through the real checks and the ledger and keeps nothing, which is how a client's own file is
     * checked before it loads. Each chunk runs in its own transaction and is rolled back, so locks last no longer
     * than in a real load. Rows seen so far are remembered across chunks, so a duplicate in the file is still
     * caught, but nothing a rolled-back chunk wrote is.
     */
    public DryRun dryRun(UUID filerId, Kind kind, Iterable<SourceRow> mappedRows, int maxProblems) {
        LegalEntity filer = requireFiler(filerId);
        RowProcessor.Counts counts = new RowProcessor.Counts();
        Map<String, Integer> seen = new HashMap<>();
        List<CheckedRow> problems = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        List<SourceRow> chunk = new ArrayList<>(CHUNK_SIZE);
        for (SourceRow row : mappedRows) {
            chunk.add(row);
            if (chunk.size() == CHUNK_SIZE) {
                dryChunk(filer, kind, chunk, seen, counts, problems, keys, maxProblems);
                chunk = new ArrayList<>(CHUNK_SIZE);
            }
        }
        if (!chunk.isEmpty()) {
            dryChunk(filer, kind, chunk, seen, counts, problems, keys, maxProblems);
        }
        return new DryRun(counts.loaded, counts.unchanged, counts.rejected, counts.held, problems, keys);
    }

    private void dryChunk(LegalEntity filer, Kind kind, List<SourceRow> chunk, Map<String, Integer> seen, RowProcessor.Counts counts,
                          List<CheckedRow> problems, Set<String> keys, int maxProblems) {
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            UUID batchId = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO ingest_batch (id, tenant_id, entity_id, kind, template_version, channel, file_name, content_hash, status, created_by)
                    VALUES (:id, :tenant, :entity, :kind, :version, 'UPLOAD', 'check', :hash, 'PROCESSING', :by)
                    """)
                    .param("id", batchId).param("tenant", RequestContext.requireTenant()).param("entity", filer.id())
                    .param("kind", kind.name()).param("version", Templates.CURRENT_VERSION).param("hash", "check-" + batchId)
                    .param("by", RequestContext.requireActor().actorId())
                    .update();
            rows.processChunk(new RowProcessor.FileContext(filer, kind, batchId, seen), chunk, counts);
            int room = maxProblems - problems.size();
            if (room > 0) {
                problems.addAll(jdbc.sql("""
                        SELECT row_no, status, errors FROM ingest_row
                        WHERE batch_id = ? AND status IN ('REJECTED', 'HELD') ORDER BY row_no LIMIT ?
                        """).params(batchId, room)
                        .query((rs, n) -> new CheckedRow(rs.getInt("row_no"), rs.getString("status"),
                                List.of((String[]) rs.getArray("errors").getArray())))
                        .list());
            }
            keys.addAll(jdbc.sql("""
                    SELECT DISTINCT d.source_system || '|' || d.direction || '|' || d.natural_key
                    FROM ingest_row r JOIN source_document d ON d.id = r.document_id
                    WHERE r.batch_id = ?
                    """).param(batchId).query(String.class).list());
        });
    }

    /**
     * The earlier readings of a file, as a layout version other than this one read it (or the template did), and
     * what of theirs the new reading would leave behind: their open problems, and the documents that only they
     * produced and that the new reading's rows do not write.
     */
    public EarlierReading earlierReading(UUID filerId, Kind kind, String hash, UUID layoutVersionId, Set<String> keysNow) {
        return tx.execute(s -> {
            List<UUID> earlier = jdbc.sql("""
                    SELECT id FROM ingest_batch
                    WHERE entity_id = ? AND kind = ? AND content_hash = ? AND layout_version_id IS DISTINCT FROM CAST(? AS uuid)
                    ORDER BY created_at
                    """).params(filerId, kind.name(), hash, layoutVersionId).query(UUID.class).list();
            if (earlier.isEmpty()) {
                return EarlierReading.NONE;
            }
            int open = jdbc.sql("""
                    SELECT COUNT(*) FROM ingest_row WHERE batch_id IN (:earlier) AND status IN ('REJECTED', 'HELD') AND resolved_at IS NULL
                    """).param("earlier", earlier).query(Integer.class).single();
            int only = 0;
            int locked = 0;
            List<String> examples = new ArrayList<>();
            if (DOCUMENT_KINDS.contains(kind)) {
                for (EarlierDocument d : earlierOnlyDocuments(earlier)) {
                    if (keysNow.contains(d.key())) {
                        continue;
                    }
                    if (d.locked()) {
                        locked++;
                    } else {
                        only++;
                    }
                    if (examples.size() < 10) {
                        examples.add(d.docNumber());
                    }
                }
            }
            return new EarlierReading(earlier, open, only, locked, examples);
        });
    }

    private record EarlierDocument(UUID id, String key, String docNumber, boolean locked) {}

    /** Documents that only these readings produced: no other file has written them since, and none is voided. */
    private List<EarlierDocument> earlierOnlyDocuments(List<UUID> earlier) {
        return jdbc.sql("""
                SELECT d.id, d.source_system || '|' || d.direction || '|' || d.natural_key AS key, d.doc_number,
                       EXISTS (SELECT 1 FROM tax_line t JOIN tax_period p ON p.id = t.period_id
                               WHERE t.document_id = d.id AND t.superseded_at IS NULL AND p.state NOT IN ('OPEN', 'IN_REVIEW')) AS locked
                FROM source_document d
                WHERE d.id IN (SELECT r.document_id FROM ingest_row r WHERE r.batch_id IN (:earlier) AND r.document_id IS NOT NULL)
                  AND d.voided_at IS NULL AND d.first_batch_id IN (:earlier) AND d.last_batch_id IN (:earlier)
                ORDER BY d.doc_date, d.doc_number
                """).param("earlier", earlier).query(EarlierDocument.class).list();
    }

    /**
     * After a new reading of a file loads, the earlier readings' rejected and held rows are no longer open: the
     * new reading's own rows say what is wrong with the file now, and a held row must not replay the old layout
     * when its rate arrives. Documents that only the earlier readings produced are taken out when asked, unless
     * a line of theirs is in a locked period, where only the corrections flow may change a return.
     */
    private Reread supersedeEarlierReadings(Batch batch, boolean removeEarlier) {
        List<UUID> earlier = jdbc.sql("SELECT id FROM ingest_batch WHERE entity_id = ? AND kind = ? AND content_hash = ? AND id <> ? ORDER BY created_at")
                .params(batch.entityId(), batch.kind(), batch.contentHash(), batch.id()).query(UUID.class).list();
        if (earlier.isEmpty()) {
            return Reread.NONE;
        }
        Set<UUID> periods = new LinkedHashSet<>();
        List<UUID> closed = jdbc.sql("""
                UPDATE ingest_row SET resolved_at = now()
                WHERE batch_id IN (:earlier) AND status IN ('REJECTED', 'HELD') AND resolved_at IS NULL
                RETURNING period_id
                """).param("earlier", earlier).query(UUID.class).list();
        closed.stream().filter(Objects::nonNull).forEach(periods::add);
        int removed = 0;
        int locked = 0;
        List<String> removedNumbers = new ArrayList<>();
        if (removeEarlier && DOCUMENT_KINDS.contains(Kind.valueOf(batch.kind()))) {
            for (EarlierDocument d : earlierOnlyDocuments(earlier)) {
                if (d.locked()) {
                    locked++;
                    continue;
                }
                rows.voidDocument(d.id(), batch.id());
                removed++;
                if (removedNumbers.size() < 200) {
                    removedNumbers.add(d.docNumber());
                }
            }
        }
        // D01 and D02 run again where the closed problems sat, and on the earliest open period, which is where
        // check D02 reports rows that never reached a period.
        jdbc.sql("SELECT id FROM tax_period WHERE entity_id = ? AND state IN ('OPEN', 'IN_REVIEW') ORDER BY period_start LIMIT 1")
                .param(batch.entityId()).query(UUID.class).optional().ifPresent(periods::add);
        periods.forEach(ledger::requestRecompute);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("file", batch.fileName());
        after.put("sha256", batch.contentHash());
        after.put("earlierBatches", earlier.stream().map(UUID::toString).toList());
        after.put("problemsClosed", closed.size());
        after.put("documentsRemoved", removed);
        after.put("removedDocumentNumbers", removedNumbers);
        after.put("documentsLeftInLockedPeriods", locked);
        audit.record("FILE_REREAD", "INGEST_BATCH", batch.id(), batch.entityId(), null, after, null);
        return new Reread(earlier, closed.size(), removed, locked);
    }

    private UUID createBatch(UUID filerId, Kind kind, String version, String channel, String fileName, String hash, String storageKey,
                             UUID layoutVersionId) {
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(s -> jdbc.sql("""
                INSERT INTO ingest_batch (id, tenant_id, entity_id, kind, template_version, channel, file_name, content_hash,
                                          storage_key, status, created_by, layout_version_id)
                VALUES (:id, :tenant, :entity, :kind, :version, :channel, :file, :hash, :key, 'PROCESSING', :by, :layout)
                """)
                .param("id", id).param("tenant", RequestContext.requireTenant()).param("entity", filerId)
                .param("kind", kind.name()).param("version", version).param("channel", channel)
                .param("file", fileName).param("hash", hash).param("key", storageKey)
                .param("by", RequestContext.requireActor().actorId()).param("layout", layoutVersionId)
                .update());
        return id;
    }

    private Batch finish(UUID batchId, UUID filerId, Kind kind, String fileName, String hash, UUID layoutVersionId, int total, RowProcessor.Counts c) {
        jdbc.sql("""
                UPDATE ingest_batch SET status = 'PROCESSED', finished_at = now(), rows_total = :total, rows_loaded = :loaded,
                       rows_unchanged = :unchanged, rows_rejected = :rejected, rows_held = :held
                WHERE id = :id
                """)
                .param("total", total).param("loaded", c.loaded).param("unchanged", c.unchanged)
                .param("rejected", c.rejected).param("held", c.held).param("id", batchId)
                .update();
        // One audit event per file, not per row, so the chain does not throttle ingestion.
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("kind", kind.name());
        after.put("file", fileName);
        after.put("sha256", hash);
        after.put("rows", total);
        after.put("loaded", c.loaded);
        after.put("unchanged", c.unchanged);
        after.put("rejected", c.rejected);
        after.put("held", c.held);
        if (layoutVersionId != null) {
            after.put("layoutVersionId", layoutVersionId.toString());
        }
        audit.record("DATA_LOADED", "INGEST_BATCH", batchId, filerId, null, after, null);
        return get(batchId);
    }

    @Transactional(readOnly = true)
    public Batch get(UUID id) {
        return jdbc.sql(Batch.SELECT + " WHERE id = ?").param(id).query(Batch.class).optional()
                .orElseThrow(() -> DomainException.notFound("Data load"));
    }

    @Transactional(readOnly = true)
    public List<Batch> list(UUID entityId) {
        return jdbc.sql(Batch.SELECT + " WHERE entity_id = ? ORDER BY created_at DESC LIMIT 200")
                .param(entityId).query(Batch.class).list();
    }

    @Transactional(readOnly = true)
    public List<RowView> rows(UUID batchId, String status, int limit) {
        return jdbc.sql("""
                SELECT id, row_no, status, errors, raw::text AS raw, document_id FROM ingest_row
                WHERE batch_id = :batch AND (CAST(:status AS text) IS NULL OR status = :status)
                ORDER BY row_no LIMIT :limit
                """)
                .param("batch", batchId).param("status", status).param("limit", Math.min(limit, 5000))
                .query((rs, n) -> new RowView(rs.getObject("id", UUID.class), rs.getInt("row_no"), rs.getString("status"),
                        (String[]) rs.getArray("errors").getArray(), rs.getString("raw"), rs.getObject("document_id", UUID.class)))
                .list();
    }

    /** One reading of a file: the same bytes read the same way, by the template or by one layout version. */
    private Optional<Batch> findReading(UUID filerId, Kind kind, String hash, UUID layoutVersionId) {
        return tx.execute(s -> jdbc.sql(Batch.SELECT + """
                 WHERE entity_id = ? AND kind = ? AND content_hash = ? AND layout_version_id IS NOT DISTINCT FROM CAST(? AS uuid)
                """)
                .params(filerId, kind.name(), hash, layoutVersionId).query(Batch.class).optional());
    }

    /** The TRN the filer reports under, for asking the e-invoicing platform about it. */
    public String filerTrn(UUID filerId) {
        return requireFiler(filerId).trn();
    }

    /** Refuses a group member, whose data loads to its group representative, before anything is read. */
    public LegalEntity requireFiler(UUID id) {
        LegalEntity entity = tx.execute(s -> jdbc.sql(LegalEntity.SELECT + " WHERE id = ?").param(id)
                .query(LegalEntity.class).optional().orElseThrow(() -> DomainException.notFound("Entity")));
        if (!entity.isFiler()) {
            throw DomainException.invalid("LOAD_TO_FILER", "Load data to the group representative, not a member");
        }
        return entity;
    }

    private static String rawKey(UUID filerId, Kind kind, String hash, String name) {
        return "t/" + RequestContext.requireTenant() + "/raw/" + filerId + "/" + kind + "/" + hash + "/" + name;
    }

    private static String sanitise(String name) {
        return name == null ? "file" : name.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
