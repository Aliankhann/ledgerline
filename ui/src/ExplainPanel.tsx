import { useEffect, useState } from "react";
import { Bridge, REASON_COPY } from "./Bridge";
import { IdenticalBanner } from "./IdenticalBanner";
import type { IdenticalRows } from "./identical";
import { formatMoney, formatShares, formatSigned, plus } from "./money";

type Reason = { ruleId: string; text: string; entryIds: number[]; amountMinor: number };
type SuperficialLoss = {
  saleEntryId: number;
  targetEntryIds: number[];
  lossCents: number;
  deniedCents: number;
  addBackCents: number;
};
type Step = {
  entryId: number;
  idempotencyKey: string;
  taxDate: string;
  type: string;
  ruleIds: string[];
  sharesDeltaUnits: number;
  costDeltaCents: number;
  runningSharesUnits: number;
  runningAcbCents: number;
  superficialLoss: SuperficialLoss | null;
};
type Explanation = {
  securityId: string;
  bookValueCents: number | null;
  acbCents: number;
  differenceCents: number | null;
  status: string;
  fullyExplained: boolean;
  adjustmentCount: number;
  unexplainedCents: number;
  steps: Step[];
  reasons: Reason[];
  identicalRows?: IdenticalRows | null;
};

export const BADGES: Record<string, string> = {
  MATCHES: "Matches",
  EXPLAINED: "Explained",
  DISCREPANCY: "Discrepancy",
  DATA_GAP: "Data gap",
  NO_BOOK_VALUE: "No book value",
};

function formatOptional(cents: number | null): string {
  return cents === null ? "—" : formatMoney(cents);
}

/** "identical to line 15" for a fill that has an identical twin; the number comes from the engine's `lines`. */
function identicalTag(block: IdenticalRows | null | undefined, entryId: number): string | null {
  if (!block) return null;
  for (const g of block.groups) {
    const at = g.entryIds.indexOf(entryId);
    if (at >= 0) return `identical to line ${g.lines.filter((_, i) => i !== at).join(", ")}`;
  }
  return null;
}

export function ExplainPanel({
  taxpayer,
  security,
  focusEntry = null,
}: {
  taxpayer: string;
  security: string;
  focusEntry?: number | null;
}) {
  const [data, setData] = useState<Explanation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [selected, setSelected] = useState<number | null>(null);

  useEffect(() => {
    let live = true;
    setData(null);
    setError(null);
    setSelected(focusEntry);
    fetch(`/api/v1/holdings/${encodeURIComponent(taxpayer)}/${encodeURIComponent(security)}/explain`)
      .then((r) => (r.ok ? r.json() : Promise.reject(new Error(`HTTP ${r.status}`))))
      .then((d: Explanation) => live && setData(d))
      .catch((e: unknown) => live && setError(e instanceof Error ? e.message : String(e)));
    return () => {
      live = false;
    };
  }, [taxpayer, security, focusEntry]);

  if (error) return <p>Could not explain {security}: {error}</p>;
  if (!data) return <p>Loading {security}...</p>;

  return (
    <div className="explain">
      <h3>
        {data.securityId} <span className="badge">{BADGES[data.status] ?? data.status}</span>
      </h3>
      <p className="money">
        Broker book value: {formatOptional(data.bookValueCents)} · Calculated ACB: {formatMoney(data.acbCents)} ·
        Difference: {data.differenceCents === null ? "—" : formatSigned(data.differenceCents)}
      </p>

      {data.identicalRows && <IdenticalBanner block={data.identicalRows} />}

      {data.bookValueCents !== null && data.differenceCents !== null && (
        <Bridge
          book={data.bookValueCents}
          acb={data.acbCents}
          difference={data.differenceCents}
          reasons={data.reasons}
          unexplained={data.fullyExplained ? 0 : data.unexplainedCents}
        />
      )}

      <h4>Explanation of difference</h4>
      {data.reasons.length === 0 ? (
        <p>No reasons to show.</p>
      ) : (
        <ul className="reasons">
          {data.reasons.map((r) => (
            <li key={r.ruleId}>
              <strong>{REASON_COPY[r.ruleId]?.label ?? r.ruleId}</strong> <span className="badge">{r.ruleId}</span>{" "}
              <span className="money">{formatSigned(r.amountMinor)}</span>: {r.text}
              <span className="why">{REASON_COPY[r.ruleId]?.why ?? ""}</span>
              {r.entryIds.map((id) => (
                <button key={id} type="button" className="chip" data-entry-id={id} onClick={() => setSelected(id)}>
                  #{id}
                </button>
              ))}
            </li>
          ))}
        </ul>
      )}
      {data.differenceCents !== null && (
        <p className="verdict">
          {data.fullyExplained
            ? `Difference fully explained by ${data.adjustmentCount} adjustments`
            : `$${formatMoney(data.unexplainedCents)} unexplained`}
        </p>
      )}

      <h4>ACB timeline</h4>
      {data.steps.length === 0 ? (
        <p>No ledger steps for this holding.</p>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Date</th>
                <th>Type</th>
                <th>Entry</th>
                <th>Rules</th>
                <th className="num">Shares</th>
                <th className="num">Cost change</th>
                <th className="num">Running shares</th>
                <th className="num">Running ACB</th>
              </tr>
            </thead>
            <tbody>
              {data.steps.map((s, i) => (
                <tr
                  key={`${s.entryId}-${i}`}
                  data-entry-id={s.entryId}
                  data-highlighted={selected === s.entryId ? "true" : "false"}
                >
                  <td>{s.taxDate}</td>
                  <td>{s.type}</td>
                  <td title={s.idempotencyKey}>
                    #{s.entryId}
                    {identicalTag(data.identicalRows, s.entryId) && (
                      <small className="badge warn-b">{identicalTag(data.identicalRows, s.entryId)}</small>
                    )}
                  </td>
                  <td>{s.ruleIds.join(", ")}</td>
                  <td className="num">{formatShares(s.sharesDeltaUnits)}</td>
                  <td className="num">{plus(s.costDeltaCents)}{formatMoney(s.costDeltaCents)}</td>
                  <td className="num">{formatShares(s.runningSharesUnits)}</td>
                  <td className="num">{formatMoney(s.runningAcbCents)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
