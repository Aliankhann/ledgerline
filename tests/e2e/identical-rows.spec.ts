/**
 * Identical-rows display in the browser (docs/ui-identical-rows.md sections 1 and 2; L-29 AC15, AC16, AC19).
 * Runs against the real compose stack with the UI built. Environment: UI_URL (default http://localhost:5173),
 * SCREENSHOT_DIR (default ./screens), E2E_WS_TAXPAYER (default TP-0029).
 * WS-style keys are content hashes, so the demo file posts only once per taxpayer: use a fresh taxpayer per stack, or
 * set E2E_WS_TAXPAYER. If the file was already posted, test 1 skips the confirm (all duplicates) and says so.
 * Source of every number: file arithmetic (NVDA lines 15 and 16: 10 shares at 169.25 USD, twice): 3,385.00 USD used,
 * 1,692.50 USD alternative, 35 and 25 shares. The CAD cost and the ACB are not asserted (they come from the engine).
 * The amber tone has no selector in the spec, so only the title and body text are asserted.
 * Tests run serially in file order.
 *
 * Tolerated 404s (L-18, docs/api.md "GET /v1/tax-year/{taxpayer}"): a taxpayer with no activities answers 404 on
 * /api/v1/tax-year/{tp} and /api/v1/tax-year/{tp}/{year}, and the existing UI hook useTaxpayerData calls them on every
 * taxpayer change. Only those two URLs for E2E_WS_TAXPAYER, and their matching console line "Failed to load resource ...
 * 404", are tolerated, and only until the demo is confirmed (`posted`). Any other console error or failed /api request
 * still fails, in particular a 404 on /explain or /identical-rows (the latter is always 200, docs/api.md).
 */
import { expect, test as base } from "@playwright/test";
import type { Locator, Page } from "@playwright/test";
import { mkdirSync } from "node:fs";
import path from "node:path";

const TAXPAYER = process.env.E2E_WS_TAXPAYER ?? "TP-0029";
const DEMO = path.resolve(__dirname, "../fixtures/ws_style/activities_demo.csv");
const SHOTS = path.resolve(process.env.SCREENSHOT_DIR ?? path.join(process.cwd(), "screens"));
const TITLE = "Identical rows counted as separate fills";
const LINK = "See both outcomes";
const USED = "(used)";
const ALT = "if the rows were a duplicate";
const UNSURE = "Ledgerline cannot tell which is right";
const OUTBOX_LAG = 30_000;
// Every USD figure of the demo, as the UI may print it: formatted, or as raw minor units.
const USD_FIGURES = /(3,385\.00|1,692\.50|338500|169250)(?!\s*USD)/g;

// Set once the demo has been posted (or found already posted): from then on a tax-year 404 is a real failure.
let posted = false;

/** True for the documented L-18 404 of a taxpayer without activities, before anything is posted. */
function isExpectedTaxYear404(url: string): boolean {
  if (posted) return false;
  if (url === "") return false;
  const { pathname } = new URL(url);
  const base = `/api/v1/tax-year/${encodeURIComponent(TAXPAYER)}`;
  return pathname === base || (pathname.startsWith(`${base}/`) && /^\d{4}$/.test(pathname.slice(base.length + 1)));
}

/** Every test fails on a console error, a page error, or a failed /api request (422 is a documented answer). */
const test = base.extend<{ problems: string[] }>({
  problems: [
    async ({ page }, use) => {
      const problems: string[] = [];
      page.on("console", (m) => {
        if (m.type() !== "error" || /status of 422/.test(m.text())) return;
        const is404 = /status of 404/.test(m.text());
        if (is404 && isExpectedTaxYear404(m.location().url)) return;
        problems.push(`console: ${m.text()} (${m.location().url})`);
      });
      page.on("pageerror", (e) => problems.push(`pageerror: ${e.message}`));
      page.on("requestfailed", (r) => {
        if (r.url().includes("/api/") && !/ERR_ABORTED/.test(r.failure()?.errorText ?? "")) {
          problems.push(`requestfailed: ${r.method()} ${r.url()} ${r.failure()?.errorText}`);
        }
      });
      page.on("response", (r) => {
        if (r.url().includes("/api/") && r.status() >= 400 && r.status() !== 422) {
          if (r.status() === 404 && isExpectedTaxYear404(r.url())) return;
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

const tab = (page: Page, label: string): Locator =>
  page.getByRole("tab", { name: new RegExp(`^${label}( \\(\\d+\\))?$`) });

const seeBoth = (page: Page): Locator =>
  page.getByRole("link", { name: LINK }).or(page.getByRole("button", { name: LINK })).first();
const card = (page: Page, label: string): Locator =>
  page.locator("small", { hasText: new RegExp(`^${label}$`) }).locator("xpath=following-sibling::div");

/** The smallest element whose text holds every needle: the warning card or the banner, whatever its markup. */
const smallest = (page: Page, ...needles: string[]): Locator => {
  const has = (n: string): string => `contains(., "${n}")`;
  const all = needles.map(has).join(" and ");
  return page.locator(`xpath=//*[${all} and not(*[${all}])]`);
};

async function shot(page: Page, name: string): Promise<void> {
  mkdirSync(SHOTS, { recursive: true });
  await page.screenshot({ path: path.join(SHOTS, `${name}.png`), fullPage: true });
}

async function openAs(page: Page, slug: string): Promise<void> {
  await page.goto(`/#${slug}`);
  await expect(page.getByRole("heading", { name: "Ledgerline" })).toBeVisible();
  await page.getByLabel("Taxpayer", { exact: true }).fill(TAXPAYER);
}

/** Fails with the offending context when a USD figure is shown without the code USD. */
function expectNoBareUsd(text: string, where: string): void {
  const bare = [...text.matchAll(USD_FIGURES)].map((m) => text.slice(Math.max(0, m.index - 30), m.index + 40));
  expect(bare, `${where}: USD amounts shown without "USD"`).toEqual([]);
}

test("Upload: preview of the demo shows the amber identical-rows card for NVDA lines 15 and 16", async ({ page }) => {
  await openAs(page, "upload");
  await page.locator('input[type="file"]').setInputFiles(DEMO);
  await expect(card(page, "Rows read")).toHaveText("46");
  await expect(card(page, "Rejected")).toHaveText("0");
  await expect(page.getByText(TITLE)).toHaveCount(1);
  const warning = smallest(page, TITLE, "1,692.50");
  await expect(warning).toBeVisible();
  await expect(warning).toContainText("NVDA");
  await expect(warning).toContainText(/Lines? 15 and 16/);
  await expect(warning).toContainText("1,692.50 USD"); // 169250 is USD cents, never CAD
  expectNoBareUsd(await page.locator("body").innerText(), "preview");
  await shot(page, "identical-rows-preview");

  const confirm = page.getByRole("button", { name: "Confirm import" });
  if ((await card(page, "New").innerText()) === "46") {
    await expect(confirm).toBeEnabled();
    await confirm.click();
    await expect(page.getByRole("heading", { name: "Import result" })).toBeVisible();
    await expect(page.getByText(/^Posted 46,/)).toBeVisible();
    posted = true;
  } else {
    posted = true;
    console.log(`taxpayer ${TAXPAYER}: the demo was already posted; every row is a duplicate, confirm skipped`);
    await expect(card(page, "Duplicates skipped")).toHaveText("46");
  }
});

test("Data checks: the card opens both outcomes, NVDA used 35 shares vs 25", async ({ page }) => {
  await openAs(page, "data-checks");
  await expect(tab(page, "Data checks")).toHaveAttribute("aria-selected", "true");
  const warning = smallest(page, TITLE, LINK);
  await expect(warning).toBeVisible({ timeout: OUTBOX_LAG });
  expectNoBareUsd(await warning.innerText(), "data checks card");
  await seeBoth(page).click();

  // The banner container, not the <table>: the sentence sits in a <p> next to the table, so the smallest element
  // holding the column headings and the sentence is the container. It scopes the table, the sentence and the USD check.
  const banner = smallest(page, USED, ALT, UNSURE);
  await expect(banner).toBeVisible({ timeout: OUTBOX_LAG });
  await expect(banner).toHaveCount(1);
  await expect(page.getByText(USED)).toHaveCount(1);
  await expect(page.getByText(ALT)).toHaveCount(1);
  await expect(page.getByText(UNSURE)).toHaveCount(1);
  // Row-scoped: the labels are <td> cells (only the header row uses <th>), so match rows by their label cell.
  const sharesRow = banner.getByRole("row").filter({ has: page.getByRole("cell", { name: "Shares in the holding", exact: true }) });
  await expect(sharesRow.getByRole("cell", { name: "35", exact: true })).toHaveCount(1);
  await expect(sharesRow.getByRole("cell", { name: "25", exact: true })).toHaveCount(1);
  const costRow = banner
    .getByRole("row")
    .filter({ has: page.getByRole("cell", { name: "Cost of the identical fills, trade currency", exact: true }) });
  await expect(costRow.getByRole("cell", { name: "3,385.00 USD", exact: true })).toHaveCount(1);
  await expect(costRow.getByRole("cell", { name: "1,692.50 USD", exact: true })).toHaveCount(1);
  await expect(banner).toContainText(UNSURE);
  expectNoBareUsd(await banner.innerText(), "banner");
  await shot(page, "identical-rows-banner");
});

test("Steps: the two identical fills stay two separate steps, each tagged 'identical to line N'", async ({ page }) => {
  await openAs(page, "data-checks");
  await seeBoth(page).click({ timeout: OUTBOX_LAG });
  await expect(page.getByRole("heading", { name: "ACB timeline" })).toBeVisible({ timeout: OUTBOX_LAG });
  const tagged = page.locator("tr[data-entry-id]").filter({ hasText: /identical to line \d+/ });
  await expect(tagged).toHaveCount(2);
  const ids = await tagged.evaluateAll((rows) => rows.map((r) => r.getAttribute("data-entry-id")));
  expect(new Set(ids).size, "two different entry ids").toBe(2);
});
