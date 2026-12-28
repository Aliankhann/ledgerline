/** Minor units (cents) to "-1,234.05" with integer math only. */
export function formatMoney(cents: number): string {
  const sign = cents < 0 ? "-" : "";
  const abs = Math.abs(cents);
  const dollars = Math.trunc(abs / 100);
  const rest = abs - dollars * 100;
  const grouped = String(dollars).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  return `${sign}${grouped}.${rest < 10 ? "0" : ""}${rest}`;
}

/** Same, with an explicit "+" on gains so direction never relies on colour alone. */
export function formatSigned(cents: number): string {
  return `${cents > 0 ? "+" : ""}${formatMoney(cents)}`;
}

/** "+" for gains, empty otherwise; pair with formatMoney so the sign is visible without colour. */
export function plus(cents: number): string {
  return cents > 0 ? "+" : "";
}

/** Shares are in 10^-6 units; shown with integer math only. */
export function formatShares(units: number): string {
  const sign = units < 0 ? "-" : "";
  const abs = Math.abs(units);
  const whole = Math.trunc(abs / 1000000);
  const frac = String(abs - whole * 1000000).padStart(6, "0");
  return `${sign}${whole}.${frac}`;
}
