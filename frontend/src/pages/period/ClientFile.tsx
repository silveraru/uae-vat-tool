import { useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { api } from "../../api/client";
import type { ClientFileCheck, ClientFileColumn, ClientFileField, ClientFileLoad, ClientFilePreview, FieldSource, LayoutSpec } from "../../api/types";
import { ErrorAlert, Field, Money, Stat, useAction, useRoles } from "../../components/ui";
import { usePeriod } from "./PeriodLayout";

const KINDS = ["AR", "AP", "VAT_SUBLEDGER", "CUSTOMS", "MARGIN", "GL", "GL_JOURNAL", "OPENING_AP", "OPENING_ASSETS", "OPENING_APPORTIONMENT"];
const SALES_AND_PURCHASES = ["AR", "AP", "VAT_SUBLEDGER"];
const FIXED = "__fixed__";

type Edit = (update: (layout: LayoutSpec) => LayoutSpec) => void;
type Reread = (change: { sheet?: string; headerRow?: number; encoding?: string | null }) => void;

/**
 * A layout in one canonical text, so an unchanged saved layout is recognised. The header row is left out: it is
 * only where the column names were last found, and the server ignores it when deciding whether a layout changed.
 */
function canonical(spec: LayoutSpec | null): string {
  if (!spec) return "";
  const fields: Record<string, unknown> = {};
  Object.keys(spec.fields).sort().forEach((name) => {
    const f = spec.fields[name];
    const column = f.column?.trim() || null;
    const fixed = column ? null : f.fixed?.trim() || null;
    if (!column && !fixed) return;
    const translate: Record<string, string> = {};
    if (column) Object.keys(f.translate ?? {}).sort().forEach((k) => { if (k.trim() && f.translate[k]) translate[k.trim()] = f.translate[k]; });
    fields[name] = { column, fixed, translate, grossLessVat: !!column && f.grossLessVat };
  });
  return JSON.stringify([spec.sheet ?? null, spec.encoding ?? null, spec.dateFormat ?? null, spec.numberFormat ?? null, spec.skipWhenBlank ?? null,
    spec.negativeIsCreditNote, spec.roundToFils, fields]);
}

/**
 * A client's own file, loaded as it came. The preparer reads it, maps its columns once and checks what the rows
 * would become. The layout is then saved for this client, so next month's file loads in one step, through here or
 * through SFTP. Every row still goes through the same checks as a template file.
 */
export function ClientFileCard() {
  const { t } = useTranslation();
  const { entity, periodId } = usePeriod();
  const roles = useRoles(entity.id);
  const fileRef = useRef<HTMLInputElement>(null);
  const [kind, setKind] = useState("AR");
  const [file, setFile] = useState<File | null>(null);
  const [preview, setPreview] = useState<ClientFilePreview | null>(null);
  const [layout, setLayout] = useState<LayoutSpec | null>(null);
  const [saved, setSaved] = useState<{ id: string; name: string; versionNo: number; spec: LayoutSpec } | null>(null);
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState("");
  const [note, setNote] = useState("");
  const [check, setCheck] = useState<ClientFileCheck | null>(null);
  const [removeEarlier, setRemoveEarlier] = useState(false);
  const [result, setResult] = useState<ClientFileLoad | null>(null);
  const base = `/entities/${entity.id}/client-files`;

  const read = useAction((a: { file: File; sheet?: string; headerRow?: number; encoding?: string | null }) => {
    const fields: Record<string, string> = { kind };
    if (a.sheet) fields.sheet = a.sheet;
    if (a.headerRow) fields.headerRow = String(a.headerRow);
    if (a.encoding) fields.encoding = a.encoding;
    return api.upload<ClientFilePreview>(`${base}/preview`, a.file, fields);
  });
  const layoutFields = (): Record<string, string> => ({ kind, layout: JSON.stringify(layout), ...(saved ? { layoutId: saved.id } : {}) });
  const runCheck = useAction(() => api.upload<ClientFileCheck>(`${base}/check`, file as File, layoutFields()));
  const runLoad = useAction(
    () => api.upload<ClientFileLoad>(`${base}/load`, file as File, {
      ...layoutFields(), ...(saved ? {} : { name }), ...(note.trim() ? { note } : {}), removeEarlier: String(removeEarlier),
    }),
    [["batches", entity.id], ["return", periodId], ["exceptions", periodId], ["file-layouts", entity.id]],
  );

  if (!roles.isPreparer) return null;

  const unchanged = saved !== null && canonical(layout) === canonical(saved.spec);

  function begin(p: ClientFilePreview) {
    const match = p.layouts.find((l) => l.layoutId === p.suggestedLayoutId) ?? null;
    setPreview(p);
    setLayout(p.suggested);
    setSaved(match ? { id: match.layoutId, name: match.name, versionNo: match.versionNo, spec: match.spec } : null);
    setEditing(!match && !p.fitsTemplate);
    setName(match ? match.name : t("clientFile.defaultName", { kind: t(`kind.${p.kind}`) }));
    setNote("");
    setCheck(null);
    setRemoveEarlier(false);
  }

  const reread: Reread = (change) => {
    if (!file || !preview) return;
    const encoding = "encoding" in change ? change.encoding : layout?.encoding;
    read.mutate({ file, sheet: change.sheet ?? preview.sheet ?? undefined, headerRow: change.headerRow, encoding }, {
      onSuccess: (r) => {
        const p = r as ClientFilePreview;
        // The columns were read again, so the mapping starts again from a fresh guess.
        setPreview(p);
        setLayout(p.suggested);
        setCheck(null);
      },
    });
  };

  const edit: Edit = (update) => {
    setLayout((l) => (l ? update(l) : l));
    setCheck(null);
  };

  function clear() {
    setPreview(null);
    setLayout(null);
    setSaved(null);
    setCheck(null);
    setEditing(false);
  }

  function load() {
    runLoad.mutate(undefined, {
      onSuccess: (r) => {
        setResult(r as ClientFileLoad);
        clear();
        setFile(null);
        if (fileRef.current) fileRef.current.value = "";
      },
    });
  }

  return (
    <section className="card" id="client-file" aria-labelledby="client-file-title">
      <h2 id="client-file-title">{t("clientFile.title")}</h2>
      <p className="muted">{t("clientFile.explain")}</p>
      {result && <LoadedBanner result={result} />}
      <ErrorAlert error={read.error ?? runCheck.error ?? runLoad.error} />
      <form
        onSubmit={(e) => {
          e.preventDefault();
          const f = fileRef.current?.files?.[0];
          if (!f) return;
          setFile(f);
          setResult(null);
          read.mutate({ file: f }, { onSuccess: (p) => begin(p as ClientFilePreview) });
        }}
      >
        <div className="form-grid">
          <Field label={t("clientFile.kind")}>
            <select value={kind} onChange={(e) => { setKind(e.target.value); clear(); }}>
              {KINDS.map((k) => <option key={k} value={k}>{t(`kind.${k}`)}</option>)}
            </select>
          </Field>
          <Field label={t("clientFile.file")} hint={t("clientFile.fileHint")}>
            <input ref={fileRef} type="file" accept=".csv,.txt,.tsv,.xlsx,.xlsm,.xls" required onChange={clear} />
          </Field>
        </div>
        <button type="submit" disabled={read.isPending}>{read.isPending ? t("clientFile.reading") : t("clientFile.read")}</button>
      </form>

      {preview && layout && file && (
        <div className="client-file">
          <p className="muted">
            {t("clientFile.summary", { rows: preview.dataRows, row: preview.headerRow })}
            {preview.sheet && <> · {t("clientFile.sheetIs", { sheet: preview.sheet })}</>}
            {preview.encoding && <> · <span className="ltr">{preview.encoding}</span></>}
          </p>
          {preview.fitsTemplate && <div className="alert ok" role="status">{t("clientFile.fitsTemplate")}</div>}
          {saved && !editing && <div className="alert ok" role="status">{t("clientFile.matches", { name: saved.name, version: saved.versionNo })}</div>}
          {!saved && preview.layouts.length > 0 && (
            <div className="alert warn" role="status">
              <p>{t("clientFile.noneFit")}</p>
              <ul>
                {preview.layouts.map((l) => <li key={l.layoutId}>{t("clientFile.layoutMissing", { name: l.name, columns: l.missing.join(", ") || "–" })}</li>)}
              </ul>
            </div>
          )}
          {editing && (
            <MappingEditor preview={preview} layout={layout} kind={kind} edit={edit} reread={reread} isNew={!saved} name={name} setName={setName}
              note={note} setNote={setNote} />
          )}
          <div className="row" style={{ marginBlock: 12 }}>
            {!editing && <button type="button" onClick={() => setEditing(true)}>{saved ? t("clientFile.change") : t("clientFile.map")}</button>}
            <button type="button" disabled={runCheck.isPending} onClick={() => runCheck.mutate(undefined, { onSuccess: (c) => setCheck(c as ClientFileCheck) })}>
              {runCheck.isPending ? t("clientFile.checking") : t("clientFile.check")}
            </button>
            {unchanged && (
              <button type="button" className="primary" disabled={runLoad.isPending} onClick={load}>
                {runLoad.isPending ? t("data.loading") : t("clientFile.load")}
              </button>
            )}
          </div>
          {check && <CheckReport check={check} fields={preview.fields} removeEarlier={removeEarlier} setRemoveEarlier={setRemoveEarlier} />}
          {check && !unchanged && (
            <div className="row">
              {saved && <p className="muted">{t("clientFile.newVersionOf", { name: saved.name, version: saved.versionNo + 1 })}</p>}
              <button type="button" className="primary" disabled={runLoad.isPending || (!saved && !name.trim())} onClick={load}>
                {runLoad.isPending ? t("data.loading") : t("clientFile.saveAndLoad")}
              </button>
            </div>
          )}
        </div>
      )}
    </section>
  );
}

function LoadedBanner({ result }: { result: ClientFileLoad }) {
  const { t } = useTranslation();
  const b = result.batch;
  return (
    <div className={`alert ${b.rowsRejected + b.rowsHeld > 0 ? "warn" : "ok"}`} role="status">
      <p>
        {result.alreadyProcessed ? t("data.alreadyLoaded") : t("data.loaded", {
          file: b.fileName, loaded: b.rowsLoaded, unchanged: b.rowsUnchanged, rejected: b.rowsRejected, held: b.rowsHeld,
        })}
      </p>
      <p>
        {result.newVersion
          ? t("clientFile.savedVersion", { name: result.layout.name, version: result.layout.versionNo })
          : t("clientFile.usedVersion", { name: result.layout.name, version: result.layout.versionNo })}
      </p>
      {result.reread.earlierBatches.length > 0 && (
        <p>{t("clientFile.rereadDone", { closed: result.reread.problemsClosed, removed: result.reread.documentsRemoved })}</p>
      )}
      {result.reread.documentsInLockedPeriods > 0 && <p>{t("clientFile.rereadLocked", { count: result.reread.documentsInLockedPeriods })}</p>}
    </div>
  );
}

function MappingEditor({ preview, layout, kind, edit, reread, isNew, name, setName, note, setNote }: {
  preview: ClientFilePreview; layout: LayoutSpec; kind: string; edit: Edit; reread: Reread; isNew: boolean;
  name: string; setName: (v: string) => void; note: string; setNote: (v: string) => void;
}) {
  const { t } = useTranslation();
  const columns = preview.columns;
  const byName = new Map(columns.map((c) => [c.name, c]));
  const samplesOf = (type: string) => preview.fields.filter((f) => f.type === type)
    .flatMap((f) => (layout.fields[f.name]?.column ? byName.get(layout.fields[f.name].column as string)?.samples ?? [] : []))
    .slice(0, 3);
  const dates = samplesOf("DATE");
  const amounts = samplesOf("AMOUNT");
  const required = preview.fields.filter((f) => f.required);
  const mapped = preview.fields.filter((f) => !f.required && layout.fields[f.name]);
  const unmapped = preview.fields.filter((f) => !f.required && !layout.fields[f.name]);
  return (
    <div className="mapping">
      <h3>{t("clientFile.theFile")}</h3>
      <div className="form-grid">
        {preview.sheets.length > 1 && (
          <Field label={t("clientFile.sheet")}>
            <select value={preview.sheet ?? ""} onChange={(e) => reread({ sheet: e.target.value })}>
              {preview.sheets.map((s) => <option key={s} value={s}>{s}</option>)}
            </select>
          </Field>
        )}
        <Field label={t("clientFile.headerRow")} hint={t("clientFile.headerRowHint")}>
          <select value={preview.headerRow} onChange={(e) => reread({ headerRow: Number(e.target.value) })}>
            {preview.topRows.map((r) => (
              <option key={r.rowNo} value={r.rowNo}>{t("clientFile.rowOption", { row: r.rowNo, cells: r.cells.filter(Boolean).slice(0, 4).join(" · ") })}</option>
            ))}
          </select>
        </Field>
        {preview.encoding && (
          <Field label={t("clientFile.encoding")}>
            <select value={layout.encoding ?? ""} onChange={(e) => reread({ encoding: e.target.value || null })}>
              <option value="">{t("clientFile.encodingAuto", { detected: preview.encoding })}</option>
              {preview.encodings.map((x) => <option key={x} value={x}>{x}</option>)}
            </select>
          </Field>
        )}
        <Field label={t("clientFile.dateFormat")} hint={dates.length > 0 ? t("clientFile.inTheFileNow", { values: dates.join(", ") }) : undefined}>
          <select value={layout.dateFormat ?? "dd/MM/yyyy"} onChange={(e) => edit((l) => ({ ...l, dateFormat: e.target.value }))}>
            {preview.dateFormats.map((f) => <option key={f} value={f}>{f}</option>)}
          </select>
        </Field>
        <Field label={t("clientFile.numberFormat")} hint={amounts.length > 0 ? t("clientFile.inTheFileNow", { values: amounts.join(", ") }) : undefined}>
          <select value={layout.numberFormat ?? "1,234.56"} onChange={(e) => edit((l) => ({ ...l, numberFormat: e.target.value }))}>
            {preview.numberFormats.map((f) => <option key={f} value={f}>{f}</option>)}
          </select>
        </Field>
        <Field label={t("clientFile.skipWhenBlank")} hint={t("clientFile.skipWhenBlankHint")}>
          <select value={layout.skipWhenBlank ?? ""} onChange={(e) => edit((l) => ({ ...l, skipWhenBlank: e.target.value || null }))}>
            <option value="">{t("clientFile.noSkip")}</option>
            {columns.map((c) => <option key={c.name} value={c.name}>{c.name}</option>)}
          </select>
        </Field>
      </div>
      {preview.dateAmbiguous && <p className="alert warn">{t("clientFile.dateAmbiguous")}</p>}
      {SALES_AND_PURCHASES.includes(kind) && (
        <label className="check-row">
          <input type="checkbox" checked={layout.negativeIsCreditNote} onChange={(e) => edit((l) => ({ ...l, negativeIsCreditNote: e.target.checked }))} />
          {t("clientFile.negativeIsCreditNote")}
        </label>
      )}
      <label className="check-row">
        <input type="checkbox" checked={layout.roundToFils} onChange={(e) => edit((l) => ({ ...l, roundToFils: e.target.checked }))} />
        {t("clientFile.roundToFils")}
      </label>

      <h3>{t("clientFile.fields")}</h3>
      <p className="muted">{t("clientFile.fieldsExplain")}</p>
      <FieldTable fields={[...required, ...mapped]} layout={layout} columns={columns} edit={edit} />
      {unmapped.length > 0 && (
        <details>
          <summary>{t("clientFile.moreFields", { count: unmapped.length })}</summary>
          <FieldTable fields={unmapped} layout={layout} columns={columns} edit={edit} />
        </details>
      )}
      <div className="form-grid">
        {isNew && (
          <Field label={t("clientFile.name")} hint={t("clientFile.nameHint")}>
            <input value={name} required maxLength={120} onChange={(e) => setName(e.target.value)} />
          </Field>
        )}
        <Field label={isNew ? t("common.note") : t("clientFile.changeNote")}>
          <input value={note} onChange={(e) => setNote(e.target.value)} />
        </Field>
      </div>
    </div>
  );
}

function FieldTable({ fields, layout, columns, edit }: { fields: ClientFileField[]; layout: LayoutSpec; columns: ClientFileColumn[]; edit: Edit }) {
  const { t } = useTranslation();
  return (
    <div className="table-wrap">
      <table className="mapping-table">
        <thead><tr><th>{t("clientFile.fieldHeader")}</th><th>{t("clientFile.from")}</th><th>{t("clientFile.value")}</th></tr></thead>
        <tbody>
          {fields.map((f) => <FieldRow key={f.name} field={f} source={layout.fields[f.name]} columns={columns} edit={edit} />)}
        </tbody>
      </table>
    </div>
  );
}

function fixedDefault(field: ClientFileField): string {
  if (field.type === "CODE") return field.allowed[0] ?? "";
  if (field.type === "FLAG") return "TRUE";
  return "";
}

function FieldRow({ field, source, columns, edit }: { field: ClientFileField; source: FieldSource | undefined; columns: ClientFileColumn[]; edit: Edit }) {
  const { t } = useTranslation();
  const label = t(`clientFile.field.${field.name}`, { defaultValue: field.name });
  const mode = source?.column ? source.column : source && source.fixed !== null ? FIXED : "";
  const column = source?.column ? columns.find((c) => c.name === source.column) : undefined;
  const set = (s: FieldSource | null) => edit((l) => {
    const next = { ...l.fields };
    if (s) next[field.name] = s;
    else delete next[field.name];
    return { ...l, fields: next };
  });
  const translatable = (field.type === "CODE" || field.type === "FLAG") && column && column.values.length > 0 && source;
  return (
    <>
      <tr>
        <th scope="row">
          {label}
          {field.required && <span aria-hidden="true"> *</span>}
          {field.required && <span className="sr-only"> {t("clientFile.required")}</span>}
          <br /><small className="muted ltr">{field.name}</small>
        </th>
        <td>
          <select aria-label={t("clientFile.sourceFor", { field: label })} value={mode} onChange={(e) => {
            const v = e.target.value;
            if (!v) set(null);
            else if (v === FIXED) set({ column: null, fixed: fixedDefault(field), translate: {}, grossLessVat: false });
            else set({ column: v, fixed: null, translate: {}, grossLessVat: false });
          }}>
            <option value="">{t("clientFile.notInFile")}</option>
            <option value={FIXED}>{t("clientFile.fixedValue")}</option>
            {columns.map((c) => <option key={c.name} value={c.name}>{c.samples[0] ? `${c.name} (${c.samples[0]})` : c.name}</option>)}
          </select>
          {field.name === "net_amount" && source?.column && (
            <label className="check-row">
              <input type="checkbox" checked={source.grossLessVat} onChange={(e) => set({ ...source, grossLessVat: e.target.checked })} />
              {t("clientFile.grossLessVat")}
            </label>
          )}
        </td>
        <td>
          {mode === FIXED
            ? <FixedInput field={field} label={label} value={source?.fixed ?? ""} onChange={(v) => set({ column: null, fixed: v, translate: {}, grossLessVat: false })} />
            : column ? <small className="muted ltr">{column.samples.slice(0, 3).join(" · ") || "–"}</small> : <span className="muted">–</span>}
        </td>
      </tr>
      {translatable && (
        <tr>
          <td colSpan={3}>
            <Translations field={field} column={column} source={source} set={set} />
          </td>
        </tr>
      )}
    </>
  );
}

function FixedInput({ field, label, value, onChange }: { field: ClientFileField; label: string; value: string; onChange: (v: string) => void }) {
  const { t } = useTranslation();
  const aria = t("clientFile.fixedFor", { field: label });
  if (field.type === "CODE") {
    return <select aria-label={aria} value={value} onChange={(e) => onChange(e.target.value)}>{field.allowed.map((v) => <option key={v} value={v}>{v}</option>)}</select>;
  }
  if (field.type === "FLAG") {
    return (
      <select aria-label={aria} value={value} onChange={(e) => onChange(e.target.value)}>
        <option value="TRUE">{t("common.yes")}</option>
        <option value="FALSE">{t("common.no")}</option>
      </select>
    );
  }
  if (field.type === "DATE") return <input aria-label={aria} type="date" value={value} onChange={(e) => onChange(e.target.value)} />;
  if (field.type === "AMOUNT" || field.type === "PERCENT" || field.type === "NUMBER") {
    return <input aria-label={aria} type="number" step="0.01" dir="ltr" value={value} onChange={(e) => onChange(e.target.value)} />;
  }
  return <input aria-label={aria} value={value} onChange={(e) => onChange(e.target.value)} />;
}

/** What the client's own codes become in the template, value by value. */
function Translations({ field, column, source, set }: { field: ClientFileField; column: ClientFileColumn; source: FieldSource; set: (s: FieldSource) => void }) {
  const { t } = useTranslation();
  const options = field.type === "FLAG" ? ["TRUE", "FALSE"] : field.allowed;
  const key = (v: string) => v.trim().replace(/\s+/g, " ").toLowerCase();
  return (
    <table className="translations">
      <caption>{t("clientFile.translateCaption", { column: column.name })}</caption>
      <thead><tr><th>{t("clientFile.inTheFile")}</th><th className="num">{t("clientFile.rows")}</th><th>{t("clientFile.becomes")}</th></tr></thead>
      <tbody>
        {column.values.map((v) => {
          const current = Object.entries(source.translate ?? {}).find(([k]) => key(k) === key(v.value))?.[1] ?? "";
          const asWritten = options.includes(v.value.toUpperCase());
          return (
            <tr key={v.value}>
              <td className="ltr">{v.value}</td>
              <td className="num">{v.rows}</td>
              <td>
                <select aria-label={t("clientFile.becomesFor", { value: v.value })} value={current} onChange={(e) => {
                  const translate = Object.fromEntries(Object.entries(source.translate ?? {}).filter(([k]) => key(k) !== key(v.value)));
                  if (e.target.value) translate[v.value] = e.target.value;
                  set({ ...source, translate });
                }}>
                  <option value="">{asWritten ? t("clientFile.asWritten") : t("clientFile.notTranslated")}</option>
                  {options.map((o) => <option key={o} value={o}>{o}</option>)}
                </select>
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function CheckReport({ check, fields, removeEarlier, setRemoveEarlier }: {
  check: ClientFileCheck; fields: ClientFileField[]; removeEarlier: boolean; setRemoveEarlier: (v: boolean) => void;
}) {
  const { t } = useTranslation();
  const label = (f: string) => t(`clientFile.field.${f}`, { defaultValue: f });
  const shown = fields.map((f) => f.name).filter((f) => check.sample.some((r) => r.values[f] !== undefined));
  const ledger = check.ledger;
  return (
    <div className="check-report" aria-live="polite">
      <h3>{t("clientFile.checkTitle")}</h3>
      {check.alreadyLoaded && <div className="alert ok" role="status">{t("clientFile.alreadyLoaded")}</div>}
      <div className="stat-grid">
        <Stat label={t("clientFile.rowsRead")} value={check.rowsRead} />
        <Stat label={t("clientFile.wouldLoad")} value={ledger.loaded + ledger.unchanged} />
        <Stat label={t("clientFile.wouldReject")} value={ledger.rejected} tone={ledger.rejected > 0 ? "bad" : ""} />
        <Stat label={t("clientFile.wouldHold")} value={ledger.held} tone={ledger.held > 0 ? "warn" : ""} />
        <Stat label={t("clientFile.skippedRows")} value={check.rowsSkipped} />
      </div>
      {check.dateAmbiguous && <p className="alert warn">{t("clientFile.dateAmbiguous")}</p>}
      {check.skipped.length > 0 && (
        <ul>
          {check.skipped.map((s) => (
            <li key={s.reason}>
              {s.reason === "REPEATED_HEADER"
                ? t("clientFile.skipRepeatedHeader", { count: s.rows, rows: s.examples.join(", ") })
                : t("clientFile.skipBlank", { count: s.rows, rows: s.examples.join(", ") })}
            </li>
          ))}
        </ul>
      )}
      {check.problems.length > 0 && (
        <>
          <h4>{t("clientFile.problemsTitle")}</h4>
          <div className="table-wrap">
            <table>
              <thead><tr><th>{t("clientFile.fieldHeader")}</th><th>{t("data.problem")}</th><th className="num">{t("clientFile.rows")}</th><th>{t("clientFile.examples")}</th></tr></thead>
              <tbody>
                {check.problems.map((p) => (
                  <tr key={p.field + p.code}>
                    <td>{label(p.field)}</td>
                    <td>{t(`clientFile.problem.${p.code}`, { defaultValue: p.code })}</td>
                    <td className="num">{p.rows}</td>
                    <td className="ltr"><small>{p.examples.map((e) => t("clientFile.example", { row: e.row, value: e.value || "–" })).join(" · ")}</small></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
      {ledger.problems.length > 0 && (
        <>
          <h4>{t("clientFile.ledgerProblemsTitle")}</h4>
          <div className="table-wrap">
            <table>
              <thead><tr><th className="num">{t("data.row")}</th><th>{t("common.status")}</th><th>{t("data.problem")}</th></tr></thead>
              <tbody>
                {ledger.problems.map((p) => (
                  <tr key={p.rowNo}><td className="num">{p.rowNo}</td><td>{p.status}</td><td className="ltr">{p.errors.join(", ")}</td></tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
      <h4>{t("clientFile.byMonth")}</h4>
      <div className="table-wrap">
        <table>
          <thead>
            <tr>
              <th>{t("clientFile.month")}</th><th className="num">{t("clientFile.rows")}</th>
              {check.totalNet !== null && <><th className="num">{t("clientFile.net")}</th><th className="num">{t("return.vat")}</th></>}
            </tr>
          </thead>
          <tbody>
            {check.months.map((m) => (
              <tr key={m.month}>
                <td className="ltr">{m.month === "?" ? t("clientFile.noDate") : m.month}</td>
                <td className="num">{m.rows}</td>
                {check.totalNet !== null && <><td className="num"><Money value={m.net} /></td><td className="num"><Money value={m.vat} /></td></>}
              </tr>
            ))}
          </tbody>
          {check.totalNet !== null && (
            <tfoot>
              <tr><th scope="row">{t("clientFile.total")}</th><td className="num">{check.rowsRead}</td><td className="num"><Money value={check.totalNet} /></td><td className="num"><Money value={check.totalVat} /></td></tr>
            </tfoot>
          )}
        </table>
      </div>
      {check.vatPctOfNet !== null && <p className="muted">{t("clientFile.vatPct", { pct: Number(check.vatPctOfNet).toFixed(2) })}</p>}
      {check.creditNotesFromNegatives > 0 && <p className="muted">{t("clientFile.creditNotes", { count: check.creditNotesFromNegatives })}</p>}
      <h4>{t("clientFile.sampleTitle")}</h4>
      <div className="table-wrap">
        <table>
          <thead><tr><th className="num">{t("data.row")}</th>{shown.map((f) => <th key={f}>{label(f)}</th>)}</tr></thead>
          <tbody>
            {check.sample.map((r) => (
              <tr key={r.row}><td className="num">{r.row}</td>{shown.map((f) => <td key={f} className="ltr">{r.values[f] || "–"}</td>)}</tr>
            ))}
          </tbody>
        </table>
      </div>
      {check.earlier.batches.length > 0 && (
        <div className="alert warn" role="status">
          <p>{t("clientFile.earlier", { count: check.earlier.batches.length, problems: check.earlier.openProblems })}</p>
          {check.earlier.documentsOnlyThere > 0 && (
            <label className="check-row">
              <input type="checkbox" checked={removeEarlier} onChange={(e) => setRemoveEarlier(e.target.checked)} />
              {t("clientFile.removeEarlier", { count: check.earlier.documentsOnlyThere, examples: check.earlier.examples.slice(0, 5).join(", ") })}
            </label>
          )}
          {check.earlier.documentsInLockedPeriods > 0 && <p>{t("clientFile.earlierLocked", { count: check.earlier.documentsInLockedPeriods })}</p>}
        </div>
      )}
    </div>
  );
}
