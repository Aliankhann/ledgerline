import { formatWithCode, joinLines } from "./identical";

export type IdenticalInfo = {
  securityId: string;
  /** Physical file lines (preview) or null when only the ledger is known. */
  lines: number[] | null;
  count: number;
  /** "1,692.50 USD": the extra cost counted, with its currency. */
  amount: string;
  /** True once the rows are posted, so the holding explanation can be opened. */
  canOpen: boolean;
};

export function identicalAmount(minor: number, currency: string | undefined): string {
  return formatWithCode(minor, currency ?? "CAD");
}

export const IDENTICAL_TITLE = "Identical rows counted as separate fills";

/** Amber warning card for one group of identical rows (docs/ui-identical-rows.md section 1). */
export function IdenticalCard({ info, onOpen }: { info: IdenticalInfo; onOpen?: (security: string) => void }) {
  const which = info.lines
    ? `Lines ${joinLines(info.lines)} of ${info.securityId} are identical.`
    : `${info.count} identical rows of ${info.securityId} were found in the ledger.`;
  return (
    <div className="identical-card">
      <span className="sev">Warning: please review</span>
      <strong>{IDENTICAL_TITLE}</strong>
      <p>
        {which} They were counted as {info.count} separate fills (extra cost counted: {info.amount}). If they are
        really one fill, your cost and share count are too high.
      </p>
      {onOpen && info.canOpen && (
        <button type="button" className="chip" onClick={() => onOpen(info.securityId)}>
          See both outcomes
        </button>
      )}
      {!info.canOpen && <p className="muted">Both outcomes are shown here once the rows are posted.</p>}
    </div>
  );
}
