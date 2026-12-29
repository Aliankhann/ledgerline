import { useRef, useState } from "react";
import type { ChangeEvent } from "react";
import { IDENTICAL_RULE } from "./identical";
import { IdenticalCard, identicalAmount } from "./IdenticalCard";
import { formatMoney } from "./money";

type Status = "NEW" | "DUPLICATE" | "CONFLICT" | "REJECTED";
type Row = {
  line: number;
  key: string | null;
  type: string | null;
  date: string | null;
  status: Status;
  code: string | null;
  field: string | null;
  message: string | null;
};
type Warning = {
  ruleId: string;
  securityId: string;
  text: string;
  lines: number[];
  amountMinor: number;
  /** Currency of amountMinor when it is not CAD. */
  amountCurrency?: string;
};
type FileError = { code: string; message: string; column: string | null };
export type Report = {
  fileSha256: string;
  rowsRead: number;
  new: number;
  duplicates: number;
  conflicts: number;
  rejected: number;
  rows: Row[];
  warnings: Warning[];
  fileErrors: FileError[];
  format: "CANONICAL" | "BROKER_B" | null;
};
type ConfirmResult = Report & {
  posted: number;
  changedSincePreview: boolean;
  changedRows: { line: number; previewStatus: Status; status: Status }[];
};

// Rejected and conflicting rows first, then the rest by line; nothing is dropped.
const URGENCY: Record<Status, number> = {
  REJECTED: 0,
  CONFLICT: 1,
  NEW: 2,
  DUPLICATE: 3,
};

function Card({ label, value, tone }: { label: string; value: number; tone?: string }) {
  return (
    <div className={`stat ${tone ?? ""} ${tone && value > 0 ? "attn" : ""}`}>
      <small>{label}</small>
      <div>{String(value)}</div>
    </div>
  );
}

function Cards({ r }: { r: Report }) {
  return (
    <div className="stats">
      <Card label="Rows read" value={r.rowsRead} />
      <Card label="New" value={r.new} tone="new" />
      <Card label="Duplicates skipped" value={r.duplicates} />
      <Card label="Conflicts" value={r.conflicts} tone="conflict" />
      <Card label="Rejected" value={r.rejected} tone="rejected" />
    </div>
  );
}

const STATUS_COPY: Record<Status, { icon: string; cls: string; hint: string }> = {
  NEW: { icon: "+", cls: "badge ok-b", hint: "will be added" },
  DUPLICATE: { icon: "=", cls: "badge", hint: "already imported, skipped" },
  CONFLICT: { icon: "!", cls: "badge warn-b", hint: "same key, different details" },
  REJECTED: { icon: "x", cls: "badge bad-b", hint: "cannot be imported" },
};

/** A request failure in plain words; the raw message stays in the text for support. */
function friendly(message: string): string {
  if (message.includes("HTTP 413")) return "That file is too large to import.";
  if (message.includes("HTTP 400") || message.includes("HTTP 422")) return "We could not read that file. Check that it is a CSV with the expected columns.";
  if (message.includes("HTTP 5")) return "The service had a problem. Nothing was imported. Please try again.";
  return "We could not reach the service. Check your connection and try again.";
}

const ACCOUNT_TYPES = ["NON_REGISTERED", "TFSA", "RRSP"];

function asJson<T>(r: Response): Promise<T> {
  return r.ok ? (r.json() as Promise<T>) : Promise.reject(new Error(`HTTP ${r.status}`));
}

type UploadProps = {
  report: Report | null;
  setReport: (r: Report | null) => void;
  taxpayer: string;
  onImported: () => void;
};

export function Upload({ report, setReport, taxpayer, onImported }: UploadProps) {
  const [text, setText] = useState<string | null>(null);
  const [result, setResult] = useState<ConfirmResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [over, setOver] = useState(false);
  const [accountType, setAccountType] = useState("NON_REGISTERED");
  const [applied, setApplied] = useState("");
  const inFlight = useRef(false);
  const choice = useRef(0);

  function query(): string {
    return `taxpayer=${encodeURIComponent(taxpayer.trim())}&accountType=${encodeURIComponent(accountType)}`;
  }

  function runPreview(body: string, mine: number, q: string) {
    setBusy(true);
    fetch(`/api/v1/imports/preview${q ? `?${q}` : ""}`, {
      method: "POST",
      headers: { "Content-Type": "text/csv" },
      body,
    })
      .then((r) => asJson<Report>(r))
      .then((rep) => {
        if (mine !== choice.current) return;
        setText(body);
        setApplied(q);
        setReport(rep);
      })
      .catch((err: unknown) => {
        if (mine === choice.current) setError(err instanceof Error ? err.message : String(err));
      })
      .finally(() => {
        if (mine === choice.current) setBusy(false);
      });
  }

  function onFile(e: ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = ""; // so choosing the same file again fires onChange again
    const mine = ++choice.current;
    setReport(null);
    setResult(null);
    setError(null);
    setText(null);
    if (!file) return;
    setBusy(true);
    file
      .text()
      .then((body) => runPreview(body, mine, firstQuery(body)))
      .catch((err: unknown) => {
        if (mine === choice.current) {
          setError(err instanceof Error ? err.message : String(err));
          setBusy(false);
        }
      });
  }

  // A Wealthsimple-style file needs only the taxpayer (its account type is in the file): send it on the first preview.
  function firstQuery(body: string): string {
    const header = body.replace(/^\uFEFF/, "").split(/\r?\n/, 1)[0] ?? "";
    const wsStyle = header.includes("activity_sub_type") && header.includes("net_cash_amount");
    return wsStyle && taxpayer.trim() !== "" ? `taxpayer=${encodeURIComponent(taxpayer.trim())}` : "";
  }

  function previewAgain() {
    if (text === null) return;
    setError(null);
    runPreview(text, ++choice.current, query());
  }

  function confirm() {
    if (!report || text === null || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    const q = applied;
    const newLines: number[] = [];
    for (const row of report.rows) {
      if (row.status === "NEW") newLines.push(row.line);
    }
    fetch(
      `/api/v1/imports/confirm?fileSha256=${report.fileSha256}&previewNew=${newLines.join(",")}${q ? `&${q}` : ""}`,
      {
        method: "POST",
        headers: { "Content-Type": "text/csv" },
        body: text,
      },
    )
      .then((r) => asJson<ConfirmResult>(r))
      .then((res) => {
        setResult(res);
        setReport(null);
        onImported();
      })
      .catch((err: unknown) => setError(err instanceof Error ? err.message : String(err)))
      .finally(() => {
        inFlight.current = false;
        setBusy(false);
      });
  }

  const rows = report ? [...report.rows].sort((a, b) => URGENCY[a.status] - URGENCY[b.status] || a.line - b.line) : [];

  return (
    <section>
      <h2>Upload</h2>
      <p>Choose an activity CSV. Nothing is posted until you confirm.</p>
      <label
        className={over ? "dropzone over" : "dropzone"}
        onDragEnter={() => setOver(true)}
        onDragLeave={() => setOver(false)}
        onDrop={() => setOver(false)}
      >
        <strong>Drop a CSV here, or click to choose one</strong>
        <span className="muted">We show a preview first: new, duplicate, conflicting and rejected rows.</span>
        <input type="file" accept=".csv,text/csv" onChange={onFile} aria-label="Activity CSV file" />
      </label>
      {busy && <p className="notice info">Working…</p>}
      {error && (
        <p role="alert" className="notice error">
          {friendly(error)} <small className="muted">Request failed: {error}</small>
        </p>
      )}
      {report && (
        <div>
          <p className="notice info">Detected format: {report.format ?? "unknown"}</p>
          {report.format === "BROKER_B" && (
            <div className="toolbar">
              <span>Taxpayer: {taxpayer}</span>
              <label>
                Account type{" "}
                <select
                  aria-label="Account type for this taxpayer"
                  value={accountType}
                  onChange={(e) => setAccountType(e.target.value)}
                >
                  {ACCOUNT_TYPES.map((t) => (
                    <option key={t} value={t}>
                      {t}
                    </option>
                  ))}
                </select>
              </label>
              <button
                type="button"
                className="btn secondary"
                disabled={busy || taxpayer.trim() === "" || accountType === ""}
                onClick={previewAgain}
              >
                Preview with these answers
              </button>
            </div>
          )}
          <Cards r={report} />
          {report.fileErrors.map((f) => (
            <p key={f.code + String(f.column)} role="alert" className="notice error">
              {f.code}: {f.message}
            </p>
          ))}
          <h3>Rows</h3>
          <ul className="legend">
            <li>+ new: will be added</li>
            <li>= duplicate: already imported</li>
            <li>! conflict: same key, different details</li>
            <li>x rejected: cannot be imported</li>
          </ul>
          <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Line</th>
                <th>Key</th>
                <th>Type</th>
                <th>Date</th>
                <th>Status</th>
                <th>Reason</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr
                  key={r.line}
                  data-status={r.status}
                  data-line={r.line}
                >
                  <td>{r.line}</td>
                  <td>{r.key ?? ""}</td>
                  <td>{r.type ?? ""}</td>
                  <td>{r.date ?? ""}</td>
                  <td>
                    <span className={STATUS_COPY[r.status].cls} title={STATUS_COPY[r.status].hint}>
                      <span aria-hidden="true">{STATUS_COPY[r.status].icon} </span>
                      {r.status}
                    </span>
                  </td>
                  <td>{r.code ? `${r.code}${r.field ? ` (${r.field})` : ""}: ${r.message ?? ""}` : ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
          </div>
          <h3>Warnings</h3>
          {report.warnings.length === 0 && <p>None.</p>}
          <ul>
            {report.warnings.map((w) => (
              <li key={w.ruleId + w.securityId + w.lines.join("-")}>
                {w.ruleId === IDENTICAL_RULE ? (
                  <IdenticalCard
                    info={{
                      securityId: w.securityId,
                      lines: w.lines,
                      count: w.lines.length,
                      amount: identicalAmount(w.amountMinor, w.amountCurrency),
                      canOpen: false,
                    }}
                  />
                ) : (
                  <>
                    {w.ruleId} on {w.securityId}, line {w.lines.join(", ")}: {w.text} (amount{" "}
                    {formatMoney(w.amountMinor)}
                    {w.amountCurrency ? ` ${w.amountCurrency}` : ""})
                  </>
                )}
              </li>
            ))}
          </ul>
        </div>
      )}
      {(report || result) && (
        <button
          type="button"
          className="btn"
          disabled={busy || !report || report.new === 0 || report.fileErrors.length > 0}
          onClick={confirm}
        >
          Confirm import
        </button>
      )}
      {result && (
        <div className="notice success">
          <h3>Import result</h3>
          <p>
            Posted {result.posted}, duplicates {result.duplicates}, conflicts {result.conflicts}, rejected{" "}
            {result.rejected}.{result.changedSincePreview && " The ledger changed since the preview; some rows moved."}
          </p>
          <Cards r={result} />
        </div>
      )}
    </section>
  );
}
