import { useEffect, useState } from "react";
import { formatMoney } from "./money";

/** The ruleId of the preview warning for rows that are identical in content (L-29 AC15). */
export const IDENTICAL_RULE = "IDENTICAL-ROWS-TREATED-AS-SEPARATE";

export type IdenticalOutcome = { sharesUnits: number; costMinor: number; costCadCents: number; acbCents: number };
export type IdenticalGroup = {
  lines: number[];
  entryIds: number[];
  count: number;
  tradeCurrency: string;
  extraCostMinor: number;
};
/** The `identicalRows` block of /explain; every figure comes from the engine, the UI only formats. */
export type IdenticalRows = { groups: IdenticalGroup[]; used: IdenticalOutcome; alternative: IdenticalOutcome };

/** An amount always carries its currency code: "1,692.50 USD". Integer math only. */
export function formatWithCode(minor: number, currency: string): string {
  return `${formatMoney(minor)} ${currency}`;
}

/** "15 and 16", "1, 2 and 3". */
export function joinLines(lines: number[]): string {
  if (lines.length < 2) return lines.join("");
  return `${lines.slice(0, -1).join(", ")} and ${lines[lines.length - 1]}`;
}

/** Shares in 10^-6 units without trailing zeros: 35000000 -> "35", 35500000 -> "35.5". */
export function formatSharesShort(units: number): string {
  const whole = Math.trunc(Math.abs(units) / 1000000);
  const frac = String(Math.abs(units) - whole * 1000000).padStart(6, "0").replace(/0+$/, "");
  return `${units < 0 ? "-" : ""}${whole}${frac === "" ? "" : `.${frac}`}`;
}

/** One read of the taxpayer's identical-rows list (always 200); keyed by security. */
export function useIdenticalRows(taxpayer: string, reloadKey: number): Record<string, IdenticalRows> {
  const [found, setFound] = useState<Record<string, IdenticalRows>>({});

  useEffect(() => {
    let live = true;
    if (taxpayer.trim() === "") {
      setFound({});
      return;
    }
    fetch(`/api/v1/taxpayers/${encodeURIComponent(taxpayer)}/identical-rows`)
      .then((r) => (r.ok ? r.json() : Promise.reject(new Error(`HTTP ${r.status}`))))
      .then((d: { items: { securityId: string; identicalRows: IdenticalRows }[] }) => {
        if (live) setFound(Object.fromEntries(d.items.map((i) => [i.securityId, i.identicalRows])));
      })
      .catch(() => undefined);
    return () => {
      live = false;
    };
  }, [taxpayer, reloadKey]);

  return found;
}
