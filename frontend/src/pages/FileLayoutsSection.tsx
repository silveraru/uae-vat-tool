import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { api } from "../api/client";
import type { FieldSource, FileLayoutHistory, FileLayoutView } from "../api/types";
import { Query } from "../components/Query";
import { formatDate } from "../i18n";

/**
 * How this client's own files are read: one saved layout per export the client sends, each change a new version.
 * A layout is made and changed on a period's Data tab, where there is a file to map. This list is for reading.
 */
export function FileLayoutsSection({ entityId }: { entityId: string }) {
  const { t } = useTranslation();
  const q = useQuery({ queryKey: ["file-layouts", entityId], queryFn: () => api.get<FileLayoutView[]>(`/entities/${entityId}/client-files/layouts`) });
  const [open, setOpen] = useState<string | null>(null);
  return (
    <section className="card" aria-labelledby="file-layouts-title">
      <h2 id="file-layouts-title">{t("clientFile.layoutsTitle")}</h2>
      <p className="muted">{t("clientFile.layoutsExplain")}</p>
      <Query query={q}>
        {(rows) => rows.length === 0 ? <p className="muted">{t("clientFile.noLayouts")}</p> : (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{t("clientFile.name")}</th><th>{t("data.kind")}</th><th className="num">{t("clientFile.version")}</th>
                  <th>{t("clientFile.columns")}</th><th>{t("clientFile.saved")}</th><th className="num">{t("clientFile.loads")}</th><th>{t("common.actions")}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((l) => (
                  <tr key={l.id}>
                    <td>{l.name}</td>
                    <td>{t(`kind.${l.kind}`)}</td>
                    <td className="num">{l.versionNo}</td>
                    <td className="ltr"><small>{l.columns.join(", ")}</small></td>
                    <td><small>{formatDate(l.savedAt)} · <span className="ltr">{l.savedBy}</span></small></td>
                    <td className="num">{l.loads}</td>
                    <td>
                      <button type="button" aria-expanded={open === l.id} aria-label={t("clientFile.historyFor", { name: l.name })}
                        onClick={() => setOpen(open === l.id ? null : l.id)}>
                        {t("clientFile.history")}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Query>
      {open && <LayoutHistory entityId={entityId} layoutId={open} />}
    </section>
  );
}

function LayoutHistory({ entityId, layoutId }: { entityId: string; layoutId: string }) {
  const { t } = useTranslation();
  const q = useQuery({
    queryKey: ["file-layout", layoutId],
    queryFn: () => api.get<FileLayoutHistory>(`/entities/${entityId}/client-files/layouts/${layoutId}`),
  });
  const label = (f: string) => t(`clientFile.field.${f}`, { defaultValue: f });
  const describe = (s: FieldSource) => {
    const parts = [s.column ?? ""];
    if (s.grossLessVat) parts.push(t("clientFile.lessVat"));
    const translations = Object.entries(s.translate ?? {});
    if (translations.length > 0) parts.push(`(${translations.map(([from, to]) => `${from} → ${to}`).join(", ")})`);
    return parts.join(" ");
  };
  return (
    <Query query={q}>
      {(h) => (
        <div>
          <h3>{t("clientFile.historyOf", { name: h.layout.name })}</h3>
          {h.versions.map((v) => (
            <details key={v.id} open={v.versionNo === h.layout.versionNo}>
              <summary>
                {t("clientFile.versionLine", { version: v.versionNo, date: formatDate(v.createdAt), by: v.createdBy })}
                {v.note && <> · {v.note}</>}
              </summary>
              <p className="muted">
                {t("clientFile.formatsLine", { date: v.spec.dateFormat ?? "–", number: v.spec.numberFormat ?? "–", skip: v.spec.skipWhenBlank ?? "–" })}
                {v.spec.negativeIsCreditNote && <> · {t("clientFile.negativeIsCreditNote")}</>}
                {v.spec.roundToFils && <> · {t("clientFile.roundToFils")}</>}
              </p>
              <div className="table-wrap">
                <table>
                  <thead><tr><th>{t("clientFile.fieldHeader")}</th><th>{t("clientFile.from")}</th></tr></thead>
                  <tbody>
                    {Object.entries(v.spec.fields).map(([field, s]) => (
                      <tr key={field}>
                        <td>{label(field)}</td>
                        <td className="ltr">{s.column ? describe(s) : t("clientFile.fixedIs", { value: s.fixed ?? "" })}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </details>
          ))}
        </div>
      )}
    </Query>
  );
}
