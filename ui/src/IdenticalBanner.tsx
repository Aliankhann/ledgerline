import { formatSharesShort, formatWithCode } from "./identical";
import type { IdenticalOutcome, IdenticalRows } from "./identical";

/** Two columns, same rows: what the ledger holds today and the what-if (docs/ui-identical-rows.md section 2). */
export function IdenticalBanner({ block }: { block: IdenticalRows }) {
  const currencies = new Set(block.groups.map((g) => g.tradeCurrency));
  const currency = currencies.size === 1 ? [...currencies][0] : null;
  const rows: { label: string; pick: (o: IdenticalOutcome) => string }[] = [
    { label: "Shares in the holding", pick: (o) => formatSharesShort(o.sharesUnits) },
    {
      label: "Cost of the identical fills, trade currency",
      pick: (o) => (currency ? formatWithCode(o.costMinor, currency) : "mixed currencies"),
    },
    { label: "Cost of the identical fills, CAD", pick: (o) => formatWithCode(o.costCadCents, "CAD") },
    { label: "ACB of the holding, CAD", pick: (o) => formatWithCode(o.acbCents, "CAD") },
  ];
  return (
    <div className="identical-banner" role="group" aria-label="Both outcomes for identical rows">
      <table>
        <thead>
          <tr>
            <th>Row</th>
            <th>Both fills counted (used)</th>
            <th>One fill (if the rows were a duplicate)</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => (
            <tr key={r.label}>
              <td>{r.label}</td>
              <td className="num">{r.pick(block.used)}</td>
              <td className="num">{r.pick(block.alternative)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className="muted">
        Both columns are computed from your file. Ledgerline cannot tell which is right; check your broker statement.
      </p>
    </div>
  );
}
