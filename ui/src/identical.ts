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

/** Reads /explain for each security and keeps the ones that have an identical-rows block. */
export function useIdenticalRows(taxpayer: string, securities: string[], reloadKey: number): Record<string, IdenticalRows> {
  const [found, setFound] = useState<Record<string, IdenticalRows>>({});
  const list = securities.join(",");

  useEffect(() => {
    setFound({});
  }, [taxpayer]);

  useEffect(() => {
    let live = true;
    if (taxpayer.trim() === "" || list === "") return;
    for (const security of list.split(",")) {
      fetch(`/api/v1/holdings/${encodeURIComponent(taxpayer)}/${encodeURIComponent(security)}/explain`)
        .then((r) => (r.ok ? r.json() : Promise.reject(new Error(`HTTP ${r.status}`))))
        .then((d: { identicalRows?: IdenticalRows | null }) => {
          if (!live) return;
          const block = d.identicalRows ?? null;
          setFound((prev) => {
            const next = { ...prev };
            if (block) next[security] = block;
            else delete next[security];
            return next;
          });
        })
        .catch(() => undefined);
    }
    return () => {
      live = false;
    };
  }, [taxpayer, list, reloadKey]);

  return found;
}
