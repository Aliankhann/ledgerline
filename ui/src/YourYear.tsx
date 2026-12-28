import type { YearView } from "./api";
import { formatMoney, formatShares, plus } from "./money";

const NOT_INCLUDED = [
  "Other income: dividends, interest, return of capital income, fees, T-slip boxes",
  "T5008 or any broker slip reconciliation",
  "Foreign property reporting (T1135) and foreign-currency gain or loss on cash",
  "Registered accounts (TFSA, RRSP): their dispositions are not reported",
  "Carry-forward or carry-back of net capital losses, reserves, lifetime exemption, tax payable",
];

function Card({ label, value, tone }: { label: string; value: string; tone?: "pos" | "neg" }) {
  return (
    <div className="stat">
      <small>{label}</small>
      <div className={tone}>{value}</div>
    </div>
  );
}

function tone(cents: number): "pos" | "neg" | undefined {
  return cents > 0 ? "pos" : cents < 0 ? "neg" : undefined;
}

type Props = {
  taxpayer: string;
  years: number[];
  year: number | null;
  view: YearView | null;
  error: string | null;
  onYear: (year: number) => void;
};

export function YourYear({ taxpayer, years, year, view, error, onYear }: Props) {
  const base = `/api/v1/tax-year/${encodeURIComponent(taxpayer)}`;

  return (
    <section>
      <h2>Your year</h2>
      {error && (
        <p role="alert" className="notice error">
          Could not load: {error}
        </p>
      )}
      {year !== null && (
        <p className="toolbar">
          <label>
            Tax year{" "}
            <select value={year} onChange={(e) => onYear(Number(e.target.value))}>
              {years.map((y) => (
                <option key={y} value={y}>
                  {y}
                </option>
              ))}
            </select>
          </label>
          <a href={`${base}/${year}.csv`}>Download CSV</a>
        </p>
      )}
      {year === null && !error && <p>No tax years for {taxpayer} yet. Upload activities first.</p>}
      {view && (
        <>
          <div className="stats">
            <Card label="Total gains" value={plus(view.totals.gainsCents) + formatMoney(view.totals.gainsCents)} tone={tone(view.totals.gainsCents)} />
            <Card label="Total losses" value={formatMoney(view.totals.lossesCents)} tone={tone(view.totals.lossesCents)} />
            <Card label="Net" value={plus(view.totals.netCents) + formatMoney(view.totals.netCents)} tone={tone(view.totals.netCents)} />
            <Card label="Taxable capital gain" value={formatMoney(view.totals.taxableCapitalGainCents)} />
            <Card label="Superficial losses denied" value={formatMoney(view.totals.superficialLossesDeniedCents)} />
          </div>
          {view.rows.length === 0 && <p>No sales in {view.year}.</p>}
          {view.rows.length > 0 && (
            <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Tax date</th>
                  <th>Security</th>
                  <th className="num">Shares</th>
                  <th className="num">Proceeds</th>
                  <th className="num">ACB sold</th>
                  <th className="num">Outlays</th>
                  <th className="num">Gain or loss</th>
                  <th className="num">Superficial loss denied</th>
                  <th>Notes</th>
                </tr>
              </thead>
              <tbody>
                {view.rows.map((r) => (
                  <tr key={r.activityId}>
                    <td>{r.taxDate}</td>
                    <td>
                      {r.securityId}
                      {r.currency && r.currency !== "CAD" ? ` (${r.currency}, not converted; not in totals)` : ""}
                    </td>
                    <td className="num">{formatShares(r.sharesUnits)}</td>
                    <td className="num">{formatMoney(r.proceedsCents)}</td>
                    <td className="num">{formatMoney(r.acbSoldCents)}</td>
                    <td className="num">{formatMoney(r.outlaysCents)}</td>
                    <td className={`num ${tone(r.gainCents) ?? ""}`}>{plus(r.gainCents)}{formatMoney(r.gainCents)}</td>
                    <td className="num">{formatMoney(r.superficialLossDeniedCents)}</td>
                    <td>{r.notes.join("; ")}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            </div>
          )}
          {view.warnings.length > 0 && (
            <div className="notice">
              <h3>Data gaps</h3>
              <ul>
                {view.warnings.map((w) => (
                  <li key={w.ruleId}>
                    <small>{w.ruleId}</small> {w.text} (entries {w.entryIds.join(", ")})
                  </li>
                ))}
              </ul>
            </div>
          )}
        </>
      )}
      <div>
        <h3>Not included</h3>
        <ul>
          {NOT_INCLUDED.map((t) => (
            <li key={t}>{t}</li>
          ))}
        </ul>
      </div>
    </section>
  );
}
