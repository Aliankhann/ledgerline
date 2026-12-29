import { useEffect, useState } from "react";
import { AcbVsBook } from "./AcbVsBook";
import { buildChecks } from "./checks";
import { DataChecks } from "./DataChecks";
import { useIdenticalRows } from "./identical";
import { SummaryBar } from "./SummaryBar";
import { Upload } from "./Upload";
import type { Report } from "./Upload";
import { useTaxpayerData } from "./useTaxpayerData";
import { YourYear } from "./YourYear";

type Health = { status: string; modules: string[] };
type Tab = "upload" | "your-year" | "holdings" | "data-checks";

const TABS: { slug: Tab; label: string }[] = [
  { slug: "upload", label: "Upload" },
  { slug: "your-year", label: "Your year" },
  { slug: "holdings", label: "Holdings" },
  { slug: "data-checks", label: "Data checks" },
];

type Theme = "light" | "dark";
const THEME_KEY = "ledgerline-theme";

function systemTheme(): Theme {
  return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
}

function storedTheme(): Theme | null {
  try {
    const v = window.localStorage.getItem(THEME_KEY);
    return v === "light" || v === "dark" ? v : null;
  } catch {
    return null; // storage can be blocked; the system theme still applies
  }
}

function tabFromHash(): Tab | null {
  const slug = window.location.hash.replace("#", "");
  for (const t of TABS) {
    if (t.slug === slug) return t.slug;
  }
  return null;
}

export function App() {
  const [taxpayer, setTaxpayer] = useState("TP-0001");
  const [explicit, setExplicit] = useState<Tab | null>(tabFromHash);
  const [report, setReport] = useState<Report | null>(null);
  const [open, setOpen] = useState<{ security: string; entryId: number | null } | null>(null);
  const [health, setHealth] = useState<Health | null>(null);
  const [healthError, setHealthError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [watch, setWatch] = useState<number | null>(null); // holdings count at import time while we wait for the consumer
  const [theme, setTheme] = useState<Theme | null>(storedTheme);
  const data = useTaxpayerData(taxpayer, reloadKey);
  // Securities worth probing for identical rows: every holding and every tax-year row (no list of pools exists).
  const securities = [
    ...new Set([...(data.book?.holdings ?? []).map((h) => h.securityId), ...(data.yearView?.rows ?? []).map((r) => r.securityId)]),
  ].sort();
  const holdingCount = data.book ? data.book.holdings.length : null;

  useEffect(() => {
    fetch("/api/health")
      .then((r) => (r.ok ? r.json() : Promise.reject(new Error(`HTTP ${r.status}`))))
      .then((h: Health) => setHealth(h))
      .catch((e: unknown) => setHealthError(e instanceof Error ? e.message : String(e)));
  }, []);

  // The pool consumer is asynchronous: after an import re-read every 2 s (up to 30 s) until the holdings count moves.
  useEffect(() => {
    if (watch === null) return;
    let rounds = 0;
    const id = setInterval(() => {
      rounds += 1;
      if (rounds > 15) setWatch(null);
      else setReloadKey((k) => k + 1);
    }, 2000);
    return () => clearInterval(id);
  }, [watch]);

  useEffect(() => {
    if (watch !== null && holdingCount !== null && holdingCount !== watch) setWatch(null);
  }, [watch, holdingCount]);

  useEffect(() => {
    if (theme === null) document.documentElement.removeAttribute("data-theme");
    else document.documentElement.setAttribute("data-theme", theme);
  }, [theme]);

  function toggleTheme() {
    const next: Theme = (theme ?? systemTheme()) === "dark" ? "light" : "dark";
    setTheme(next);
    try {
      window.localStorage.setItem(THEME_KEY, next);
    } catch {
      // not remembered, still applied for this visit
    }
  }

  function imported() {
    setWatch(holdingCount ?? -1);
    setReloadKey((k) => k + 1);
  }

  useEffect(() => {
    const onHash = () => setExplicit(tabFromHash());
    window.addEventListener("hashchange", onHash);
    return () => window.removeEventListener("hashchange", onHash);
  }, []);

  // An explicit hash always wins; otherwise "Your year" once a tax year exists, else "Upload".
  // OWNER-INPUT: L-23 default tab rule (a taxpayer with holdings but no tax year lands on Upload)
  const tab: Tab = explicit ?? (data.years.length > 0 ? "your-year" : "upload");

  function changeTaxpayer(value: string) {
    setTaxpayer(value);
    setOpen(null);
  }

  function select(slug: Tab) {
    window.location.hash = slug;
  }

  function openIdentical(security: string) {
    setOpen({ security, entryId: null });
    select("holdings");
  }

  function openEntry(security: string, entryId: number) {
    setOpen({ security, entryId });
    select("holdings");
  }

  // One list feeds both the summary bar count and the Data checks tab.
  const identical = useIdenticalRows(taxpayer, securities, reloadKey);
  const checks = buildChecks(data.book, data.yearView, data.refusal, report, identical);

  return (
    <main className="app">
      <header className="topbar">
        <div className="brand">
          <h1>Ledgerline</h1>
          <p className="muted">Book value vs. true adjusted cost base, with a reason for every difference.</p>
        </div>
        <button type="button" className="theme-toggle" onClick={toggleTheme}>
          {(theme ?? systemTheme()) === "dark" ? "Light theme" : "Dark theme"}
        </button>
      </header>
      <SummaryBar
        taxpayer={taxpayer}
        onTaxpayer={changeTaxpayer}
        years={data.years}
        year={data.year}
        onYear={data.setYear}
        netCents={data.yearView ? data.yearView.totals.netCents : null}
        holdingCount={holdingCount}
        checks={checks}
        warningCount={checks.length}
        healthStatus={health ? health.status : null}
        healthError={healthError}
      />
      <div role="tablist" aria-label="Dashboard" className="tabs">
        {TABS.map((t) => (
          <button
            key={t.slug}
            role="tab"
            id={`tab-${t.slug}`}
            aria-selected={tab === t.slug}
            aria-controls="tabpanel"
            className={tab === t.slug ? "tab active" : "tab"}
            onClick={() => select(t.slug)}
          >
            {t.label}
            {t.slug === "data-checks" && checks.length > 0 ? ` (${checks.length})` : ""}
          </button>
        ))}
      </div>
      <div role="tabpanel" id="tabpanel" aria-labelledby={`tab-${tab}`} className="panel">
        {tab === "upload" && <Upload report={report} setReport={setReport} taxpayer={taxpayer} onImported={imported} />}
        {tab === "your-year" && (
          <YourYear
            key={taxpayer}
            taxpayer={taxpayer}
            years={data.years}
            year={data.year}
            view={data.yearView}
            error={data.refusal ? `${data.refusal.error}: ${data.refusal.message}` : data.yearError}
            onYear={data.setYear}
          />
        )}
        {tab === "holdings" && (
          <AcbVsBook
            key={taxpayer}
            taxpayer={taxpayer}
            view={data.book}
            error={data.bookError}
            open={open}
            onOpen={(security) => setOpen({ security, entryId: null })}
          />
        )}
        {tab === "data-checks" && <DataChecks checks={checks} onOpenEntry={openEntry} onOpenIdentical={openIdentical} />}
      </div>
      <p className="disclaimer">Synthetic demo data. Simplified model, not tax advice.</p>
    </main>
  );
}
