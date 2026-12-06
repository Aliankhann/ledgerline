/**
 * F-05 browser smoke test of the dashboard (L-23). Runs against the real compose stack AFTER scripts/demo.sh:
 * taxpayer TP-0098 has the demo data (SYN-DEMO etc.) and docs/demo/sample-trades.csv was already confirmed once.
 * Labels and roles come from ui/src (App.tsx, SummaryBar.tsx, Upload.tsx, AcbVsBook.tsx, ExplainPanel.tsx,
 * DataChecks.tsx). Environment: UI_URL (default http://localhost:5173), SCREENSHOT_DIR (default ./screens).
 * Tests run serially in file order; the last one posts one new row to TP-0098 (a fresh SYN-E2E-* security per run).
 */
import { expect, test as base } from "@playwright/test";
import type { Locator, Page } from "@playwright/test";
import { mkdirSync, readFileSync } from "node:fs";
import path from "node:path";

const TAXPAYER = "TP-0098";
const SAMPLE = path.resolve(__dirname, "../../docs/demo/sample-trades.csv");
const SHOTS = path.resolve(process.env.SCREENSHOT_DIR ?? path.join(process.cwd(), "screens"));
const TABS = [
  { slug: "upload", label: "Upload", heading: "Upload" },
  { slug: "your-year", label: "Your year", heading: "Your year" },
  { slug: "holdings", label: "Holdings", heading: "Book value vs. ACB" },
  { slug: "data-checks", label: "Data checks", heading: null },
] as const;

/** Every test fails if the page logged a console error, threw, or any /api request failed (422 is a documented answer). */
const test = base.extend<{ problems: string[] }>({
  problems: [
    async ({ page }, use) => {
      const problems: string[] = [];
      page.on("console", (m) => {
        if (m.type() === "error" && !/status of 422/.test(m.text())) problems.push(`console: ${m.text()}`);
      });
      page.on("pageerror", (e) => problems.push(`pageerror: ${e.message}`));
      page.on("requestfailed", (r) => {
        if (r.url().includes("/api/") && !/ERR_ABORTED/.test(r.failure()?.errorText ?? "")) {
          problems.push(`requestfailed: ${r.method()} ${r.url()} ${r.failure()?.errorText}`);
        }
      });
      page.on("response", (r) => {
        if (r.url().includes("/api/") && r.status() >= 400 && r.status() !== 422) {
          problems.push(`http ${r.status()}: ${r.request().method()} ${r.url()}`);
        }
      });
      await use(problems);
      expect(problems, "console errors and failed /api requests").toEqual([]);
    },
    { auto: true },
  ],
});
test.describe.configure({ mode: "serial" });

const tab = (page: Page, label: string): Locator => page.getByRole("tab", { name: new RegExp(`^${label}( \\(\\d+\\))?$`) });
const taxpayerInput = (page: Page): Locator => page.getByLabel("Taxpayer", { exact: true });
const summary = (page: Page, label: string): Locator =>
  page.locator(".field").filter({ has: page.locator("small", { hasText: new RegExp(`^${label}$`) }) }).locator(".value");
const card = (page: Page, label: string): Locator =>
  page.locator("small", { hasText: new RegExp(`^${label}$`) }).locator("xpath=following-sibling::div");
const hash = (page: Page): Promise<string> => page.evaluate(() => window.location.hash);

async function shot(page: Page, name: string): Promise<void> {
  mkdirSync(SHOTS, { recursive: true });
  await page.screenshot({ path: path.join(SHOTS, `${name}.png`), fullPage: true });
}

/** Open the dashboard at a hash and switch the shared taxpayer to TP-0098; returns its holdings count from the API. */
async function openAsDemo(page: Page, slug = ""): Promise<number> {
  await page.goto(slug ? `/#${slug}` : "/");
  await expect(page.getByRole("heading", { name: "Ledgerline" })).toBeVisible();
  const loaded = page.waitForResponse(
    (r) => r.request().method() === "GET" && r.url().includes(`/api/v1/holdings/${TAXPAYER}/acb-vs-book`),
    { timeout: 15_000 },
  );
  await taxpayerInput(page).fill(TAXPAYER);
  const count = ((await (await loaded).json()) as { holdings: unknown[] }).holdings.length;
  await expect(summary(page, "Holdings")).toHaveText(String(count));
  await expect(summary(page, "Health")).toHaveText(/^(?!checking|unreachable).+/);
  return count;
}

test("tabs: four buttons in order; each click switches the panel and the hash", async ({ page }) => {
  await openAsDemo(page);
  const tabs = page.getByRole("tablist", { name: "Dashboard" }).getByRole("tab");
  await expect(tabs).toHaveCount(4);
  for (const [i, t] of TABS.entries()) {
    await expect(tabs.nth(i)).toHaveText(new RegExp(`^${t.label}( \\(\\d+\\))?$`));
  }
  for (const t of TABS) {
    await tab(page, t.label).click();
    await expect.poll(() => hash(page)).toBe(`#${t.slug}`);
    await expect(tab(page, t.label)).toHaveAttribute("aria-selected", "true");
    await expect(page.getByRole("tab", { selected: true })).toHaveCount(1);
    await expect(page.getByRole("tabpanel")).toBeVisible();
    if (t.heading) await expect(page.getByRole("heading", { name: t.heading, level: 2 })).toBeVisible();
    await expect(taxpayerInput(page)).toHaveValue(TAXPAYER); // the shared taxpayer survives every switch
    if (t.slug === "upload" || t.slug === "your-year") await shot(page, t.slug);
  }
});

test("back and forward restore the earlier tab", async ({ page }) => {
  await openAsDemo(page);
  await tab(page, "Upload").click();
  await tab(page, "Holdings").click();
  await tab(page, "Data checks").click();
  await expect.poll(() => hash(page)).toBe("#data-checks");
  await page.goBack();
  await expect.poll(() => hash(page)).toBe("#holdings");
  await expect(tab(page, "Holdings")).toHaveAttribute("aria-selected", "true");
  await expect(page.getByRole("heading", { name: "Book value vs. ACB" })).toBeVisible();
  await page.goBack();
  await expect(tab(page, "Upload")).toHaveAttribute("aria-selected", "true");
  await page.goForward();
  await expect(tab(page, "Holdings")).toHaveAttribute("aria-selected", "true");
  await expect.poll(() => hash(page)).toBe("#holdings");
});

test("loading #holdings opens Holdings directly", async ({ page }) => {
  await page.goto("/#holdings");
  await expect(tab(page, "Holdings")).toHaveAttribute("aria-selected", "true");
  await expect(page.getByRole("heading", { name: "Book value vs. ACB" })).toBeVisible();
  expect(await hash(page)).toBe("#holdings");
});

test("Holdings: SYN-DEMO row opens the timeline with three reasons and the explained footer", async ({ page }) => {
  await openAsDemo(page, "holdings");
  const row = page.getByRole("row").filter({ has: page.getByRole("cell", { name: "SYN-DEMO", exact: true }) });
  await expect(row).toHaveCount(1);
  await row.click();
  await expect(page.getByRole("heading", { name: /^SYN-DEMO/, level: 3 })).toBeVisible();
  await expect(page.getByRole("heading", { name: "ACB timeline" })).toBeVisible();
  const reasons = page
    .getByRole("heading", { name: "Explanation of difference" })
    .locator("xpath=following-sibling::ul[1]/li");
  await expect(reasons).toHaveCount(3);
  // FX-HISTORICAL and COMMISSION-NOT-IN-BOOK render as their rule ids; SL-ADDBACK-TARGET has a friendly label.
  await expect(reasons.filter({ hasText: /FX-HISTORICAL/ })).toHaveCount(1);
  await expect(reasons.filter({ hasText: /SL-ADDBACK-TARGET|Superficial-loss add-back/ })).toHaveCount(1);
  await expect(reasons.filter({ hasText: /COMMISSION-NOT-IN-BOOK/ })).toHaveCount(1);
  await expect(page.getByText("Difference fully explained by 3 adjustments")).toBeVisible();
  await expect(page.locator("tr[data-entry-id]").first()).toBeVisible(); // the timeline has steps
  await shot(page, "holdings");
});

test("Data checks lists the transfer-with-no-cost warning for TP-0098", async ({ page }) => {
  await openAsDemo(page, "data-checks");
  const item = page.locator("li.check").filter({ hasText: "DATA-GAP-TRANSFER-NO-COST" });
  await expect(item.first()).toBeVisible();
  await expect(item.first()).toContainText("What to do");
  await expect(tab(page, "Data checks")).toHaveText(/\(\d+\)$/); // the tab and the Warnings field show a count
  await expect(summary(page, "Warnings")).not.toHaveText("0");
  await shot(page, "data-checks");
});

test("Upload: sample preview shows rows read and the rejected bad-date row; re-run is all duplicates", async ({ page }) => {
  await openAsDemo(page, "upload");
  await page.locator('input[type="file"]').setInputFiles(SAMPLE);
  await expect(card(page, "Rows read")).toHaveText("12");
  await expect(card(page, "Rejected")).toHaveText("1");
  await expect(card(page, "Conflicts")).toHaveText("0");
  // scripts/demo.sh already confirmed this file: every valid row is a duplicate, nothing is new, nothing to confirm.
  await expect(card(page, "New")).toHaveText("0");
  await expect(card(page, "Duplicates skipped")).toHaveText("11");
  const bad = page.locator('tr[data-status="REJECTED"]');
  await expect(bad).toHaveCount(1);
  await expect(bad).toHaveAttribute("data-line", "9"); // DEMO-S-0008, header is line 1
  await expect(bad).toContainText("REJECTED");
  await expect(page.getByRole("button", { name: "Confirm import" })).toBeDisabled();
  // The rejected row also reaches the Data checks tab, with its file line.
  await tab(page, "Data checks").click();
  await expect(page.locator("li.check").filter({ hasText: "REJECTED" })).toContainText("file line 9");
  await shot(page, "upload-preview");
});

test("Upload: confirm posts a new row, a re-run is all duplicates, and the summary bar refreshes", async ({ page }) => {
  const sec = `SYN-E2E-${Date.now().toString(36).toUpperCase()}`;
  const key = `E2E-${Date.now()}-0001`;
  const header = readFileSync(SAMPLE, "utf8").split("\n")[0];
  const csv =
    `${header}\n${key},${TAXPAYER},${TAXPAYER}-NR1,NON_REGISTERED,BUY,2025-02-03,2025-02-04,${sec},10,CAD,100.00,0.00,,,e2e smoke row\n`;
  const file = { name: "e2e-one-row.csv", mimeType: "text/csv", buffer: Buffer.from(csv) };

  const before = await openAsDemo(page, "upload");
  await page.locator('input[type="file"]').setInputFiles(file);
  await expect(card(page, "Rows read")).toHaveText("1");
  await expect(card(page, "New")).toHaveText("1");
  const confirm = page.getByRole("button", { name: "Confirm import" });
  await expect(confirm).toBeEnabled();

  const posted = page.waitForResponse((r) => r.url().includes("/api/v1/imports/confirm") && r.request().method() === "POST");
  // The first holdings request after the click can only come from the post-import refresh (Upload is the open tab).
  const refetch = page.waitForRequest(
    (r) => r.method() === "GET" && r.url().includes(`/api/v1/holdings/${TAXPAYER}/acb-vs-book`),
    { timeout: 15_000 },
  );
  await confirm.click();
  const body = (await (await posted).json()) as { posted: number; duplicates: number };
  expect(body.posted).toBe(1);
  await expect(page.getByRole("heading", { name: "Import result" })).toBeVisible();
  await expect(page.getByText(/^Posted 1,/)).toBeVisible();

  // Refresh after import: the bar re-reads its data for the SAME taxpayer, no reload, no retyping.
  await refetch;
  await expect(taxpayerInput(page)).toHaveValue(TAXPAYER);
  // Real stack: the holding appears once the outbox relay and consumer have run, so allow for that lag.
  await expect(summary(page, "Holdings")).toHaveText(String(before + 1), { timeout: 30_000 });
  await expect(taxpayerInput(page)).toHaveValue(TAXPAYER);

  // Idempotent re-run of the same file: all duplicates, nothing new, confirm disabled.
  await page.locator('input[type="file"]').setInputFiles(file);
  await expect(card(page, "New")).toHaveText("0");
  await expect(card(page, "Duplicates skipped")).toHaveText("1");
  await expect(card(page, "Conflicts")).toHaveText("0");
  await expect(page.getByRole("button", { name: "Confirm import" })).toBeDisabled();
});
