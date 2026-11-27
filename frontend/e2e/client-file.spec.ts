import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Locator } from "@playwright/test";
import { as, section } from "./helpers";

const CUSTOMER = "100000000000901";

/** Only a preparer sees this card, so the screen audit, which signs in as the admin, never reaches it. */
async function audit(card: Locator, name: string) {
  const results = await new AxeBuilder({ page: card.page() }).include("#client-file").withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
  const problems = results.violations.map((v) => `${name}: ${v.id} (${v.impact}) ${v.nodes.length} element(s), e.g. ${v.nodes[0]?.html?.slice(0, 140)}`);
  expect(problems, problems.join("\n")).toEqual([]);
}

/**
 * A sales register as a client's own system exports it. It has a title, the column names in row 3, semicolons,
 * day-first dates, amounts written 1.000,00, and a totals line, none of which the upload template accepts.
 */
function register(period: string, extraTitle: boolean, rows: string[][]) {
  const lines = ["Gulf Furnishings LLC - sales register", `Period: ${period}`];
  if (extraTitle) lines.push("Printed by the accounts team");
  lines.push("Invoice No;Invoice Date;Customer TRN;Taxable Amount;VAT;Branch;Tax Code");
  rows.forEach((r) => lines.push(r.join(";")));
  lines.push(";;;Total;;;");
  return { name: "", mimeType: "text/csv", buffer: Buffer.from(lines.join("\n") + "\n") };
}

test("a client's own export is mapped once and next month's loads in one step", async ({ browser }) => {
  test.setTimeout(240_000);
  const stamp = String(Date.now()).slice(-11);
  const name = `Own File Trading ${stamp}`;

  const admin = await as(browser, "admin", "/entities/new");
  await admin.getByLabel("Legal name", { exact: true }).fill(name);
  await admin.getByLabel(/Tax Registration Number/).fill(`1007${stamp}`);
  await admin.getByLabel(/First tax period starts/).fill("2027-01-01");
  await admin.getByLabel(/E-invoicing go-live/).fill("");
  await admin.getByRole("button", { name: "Add client" }).click();
  await expect(admin.getByRole("heading", { name })).toBeVisible();
  const clientUrl = admin.url();
  const establishments = section(admin, "Establishments");
  await establishments.getByLabel("Code").fill("DXB-1");
  await establishments.getByLabel("Name", { exact: true }).fill("Dubai office");
  await establishments.getByLabel("Emirate").selectOption({ label: "Dubai" });
  await establishments.getByRole("button", { name: "Add establishment" }).click();
  await expect(establishments.getByRole("cell", { name: "Dubai office" })).toBeVisible();
  const mapping = section(admin, "Tax code mapping");
  await mapping.getByLabel("Effective from").fill("2018-01-01");
  await mapping.getByLabel("Code in the ERP").fill("S5");
  await mapping.getByRole("button", { name: "Publish" }).click();
  await expect(mapping.getByText("Version 1")).toBeVisible();
  const periods = section(admin, "Tax periods");
  await periods.getByRole("button", { name: "Add periods" }).click();
  const href = await periods.getByRole("link", { name: /2027-01-01/ }).getAttribute("href");

  // --- The first file: read it, check the suggested mapping, then save the layout and load ---
  const preparer = await as(browser, "preparer", `${href}/data`);
  const card = section(preparer, "A client's own file");
  const january = register("January 2027", false, [
    ["INV-101", "05/01/2027", CUSTOMER, "1.000,00", "50,00", "DXB-1", "S5"],
    ["INV-102", "13/01/2027", CUSTOMER, "2.000,00", "100,00", "DXB-1", "S5"],
  ]);
  await card.getByLabel("What the file holds").selectOption({ label: "Sales (AR)" });
  await card.getByLabel("The client's file").setInputFiles({ ...january, name: `register-jan-${stamp}.csv` });
  await card.getByRole("button", { name: "Read the file" }).click();
  await expect(card.getByRole("heading", { name: "Where each field comes from" })).toBeVisible();
  await expect(card.getByLabel("Where Document number comes from")).toHaveValue("Invoice No");
  await expect(card.getByLabel("Where Net amount comes from")).toHaveValue("Taxable Amount");
  await expect(card.getByLabel("Amounts are written as")).toHaveValue("1.234,56");
  await expect(card.getByLabel("Column names are in")).toHaveValue("3");
  await audit(card, "mapping");

  await card.getByRole("button", { name: "Check", exact: true }).click();
  const report = card.locator(".check-report");
  await expect(report.getByRole("heading", { name: "What loading would do" })).toBeVisible();
  await expect(report).toContainText("3,000.00");
  await expect(report).toContainText("VAT is 5.00% of net.");
  await expect(report).toContainText("Rows with nothing in the skip column are skipped: 1");
  await expect(report.getByRole("cell", { name: "2027-01-13" })).toBeVisible();
  await audit(card, "check");

  await card.getByLabel("Layout name").fill("Gulf sales register");
  await card.getByRole("button", { name: "Save the layout and load" }).click();
  const loaded = card.getByRole("status").filter({ hasText: `register-jan-${stamp}.csv` });
  await expect(loaded).toContainText("2 loaded");
  await expect(loaded).toContainText("Saved as version 1 of the layout Gulf sales register.");

  // --- Next month: the saved layout is recognised, even with an extra title line, and loads in one step ---
  const february = register("February 2027", true, [
    ["INV-201", "03/02/2027", CUSTOMER, "800,00", "40,00", "DXB-1", "S5"],
    ["INV-202", "17/02/2027", CUSTOMER, "1.200,00", "60,00", "DXB-1", "S5"],
  ]);
  await card.getByLabel("The client's file").setInputFiles({ ...february, name: `register-feb-${stamp}.csv` });
  await card.getByRole("button", { name: "Read the file" }).click();
  await expect(card.getByText("This file fits the saved layout Gulf sales register (version 1).")).toBeVisible();
  await audit(card, "saved layout");
  await card.getByRole("button", { name: "Load", exact: true }).click();
  const second = card.getByRole("status").filter({ hasText: `register-feb-${stamp}.csv` });
  await expect(second).toContainText("2 loaded");
  await expect(second).toContainText("Read through version 1 of the layout Gulf sales register.");
  await expect(section(preparer, "Data loads").getByRole("row").filter({ hasText: `register-feb-${stamp}.csv` }))
    .toContainText("through Gulf sales register v1");

  // --- The client page lists the layout and how often it has been used ---
  await admin.goto(clientUrl);
  const layouts = section(admin, "File layouts");
  const row = layouts.getByRole("row").filter({ hasText: "Gulf sales register" });
  await expect(row).toContainText("Invoice No");
  await expect(row.getByRole("cell").nth(5)).toHaveText("2");
  await row.getByRole("button", { name: "History" }).click();
  await expect(layouts.getByText("Version 1,")).toBeVisible();
});
