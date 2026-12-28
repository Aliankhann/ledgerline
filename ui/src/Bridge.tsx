import { formatSigned, formatMoney } from "./money";

export type BridgeReason = { ruleId: string; amountMinor: number };

/** Plain-language names and one-sentence reasons, keyed by rule id. */
export const REASON_COPY: Record<string, { label: string; why: string }> = {
  "FX-HISTORICAL": {
    label: "Foreign exchange",
    why: "Your broker restates a foreign purchase at today's rate. The cost base keeps the rate on the day you bought.",
  },
  "SL-ADDBACK-TARGET": {
    label: "Superficial-loss add-back",
    why: "A loss was denied because you bought the same security within 30 days. The denied loss is added to the cost of the shares you kept.",
  },
  "COMMISSION-NOT-IN-BOOK": {
    label: "Commission",
    why: "Fees paid to buy count towards your cost base. The broker's book value leaves them out.",
  },
  "COST-BUY-COMMISSION": {
    label: "Acquisition commission included in ACB",
    why: "Fees paid to buy count towards your cost base.",
  },
  "ROC-REDUCES-ACB": {
    label: "Return of capital reduced ACB",
    why: "Money returned to you as capital lowers what you are treated as having paid.",
  },
};

type Step = { key: string; label: string; from: number; to: number; kind: "total" | "up" | "down" | "gap"; value: number };

function pct(v: number, base: number, max: number): number {
  return max <= base ? 0 : (Math.max(0, v - base) * 100) / (max - base);
}

/** Waterfall from broker book value to calculated ACB: one bar per reason, drawn with plain CSS. */
export function Bridge(p: {
  book: number;
  acb: number;
  difference: number;
  reasons: BridgeReason[];
  unexplained: number;
}) {
  // Reasons sum to the difference; direction is whichever way makes book + difference land on the ACB.
  const dir = p.book + p.difference === p.acb ? 1 : -1;
  const steps: Step[] = [{ key: "start", label: "Broker book value", from: 0, to: p.book, kind: "total", value: p.book }];
  let level = p.book;
  for (const r of p.reasons) {
    const delta = dir * r.amountMinor;
    steps.push({
      key: r.ruleId,
      label: REASON_COPY[r.ruleId]?.label ?? r.ruleId,
      from: level,
      to: level + delta,
      kind: delta < 0 ? "down" : "up",
      value: delta,
    });
    level = level + delta;
  }
  if (p.unexplained !== 0) {
    const delta = dir * p.unexplained;
    steps.push({ key: "gap", label: "Unexplained", from: level, to: level + delta, kind: "gap", value: delta });
  }
  steps.push({ key: "end", label: "Calculated ACB", from: 0, to: p.acb, kind: "total", value: p.acb });

  let max = 0;
  let min = p.book;
  for (const s of steps) {
    max = Math.max(max, s.from, s.to);
    if (s.kind !== "total") min = Math.min(min, s.from, s.to);
  }
  // Truncated axis: starting at zero would shrink a few-dollar adjustment to a sliver.
  const base = Math.max(0, min - (max - min));

  return (
    <figure className="bridge" aria-label="Book value to ACB breakdown">
      {steps.map((s) => {
        const lo = Math.min(s.from, s.to);
        const hi = Math.max(s.from, s.to);
        return (
          <div className="bridge-row" key={s.key}>
            <span className="bridge-label">{s.label}</span>
            <span className="bridge-track" aria-hidden="true">
              <span
                className={`bridge-bar ${s.kind === "total" ? "" : s.kind}`}
                style={{ left: `${pct(lo, base, max)}%`, width: `${Math.max(pct(hi, base, max) - pct(lo, base, max), s.kind === "total" ? 0 : 0.8)}%` }}
              />
            </span>
            <span className="bridge-val">{s.kind === "total" ? formatMoney(s.value) : formatSigned(s.value)}</span>
          </div>
        );
      })}
      <figcaption className="muted">
        <small>Bars start at {formatMoney(base)} so small adjustments stay visible.</small>
      </figcaption>
    </figure>
  );
}
