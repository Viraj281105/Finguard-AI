import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const statement = path.resolve(here, "../../backend/src/test/resources/fixtures/statements/hdfc.csv");

// Synthetic account, new on every run.
const email = `e2e-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
const password = "e2e-synthetic-password";

/**
 * The bar (KI-068): no serious or critical accessibility violations. Findings are collected and asserted by the last
 * test, so that one run reports every page. Each names the element and the reason (for contrast, colours and ratio).
 */
const findings: string[] = [];

async function checkAccessibility(page: Page, name: string) {
  await page.waitForLoadState("networkidle");
  // Judge the finished colours, not a frame halfway through a transition.
  await page.addStyleTag({ content: "*, *::before, *::after { transition: none !important; animation: none !important; }" });
  const { violations } = await new AxeBuilder({ page }).analyze();
  for (const v of violations.filter((x) => x.impact === "serious" || x.impact === "critical")) {
    for (const node of v.nodes) {
      const reason = (node.any[0]?.message ?? v.help).replace(/\s+/g, " ");
      findings.push(`${name} | ${v.id} | ${node.target.join(" ")} | ${reason}`);
    }
  }
}

test.describe.configure({ mode: "serial" });

test.describe("main workflow", () => {
  let page: Page;
  const errors: string[] = [];

  test.beforeAll(async ({ browser }) => {
    // axe needs a page created from an explicit context.
    page = await (await browser.newContext()).newPage();
    page.on("pageerror", (error) => errors.push(error.message));
  });

  test.afterAll(async () => {
    await page.context().close();
  });

  test("a new user can register", async () => {
    await page.goto("/login");
    await checkAccessibility(page, "login");
    await page.goto("/register");
    await checkAccessibility(page, "register");

    await page.getByLabel(/full name/i).fill("E2E User");
    await page.getByLabel(/email/i).fill(email);
    await page.getByLabel(/password/i).fill(password);
    await page.getByRole("button", { name: /create account/i }).click();

    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByLabel("Bank statement CSV")).toBeAttached();
  });

  test("importing a statement fills the dashboard", async () => {
    await page.getByLabel("Bank statement CSV").setInputFiles(statement);

    await expect(page.getByText(/3 transactions imported/i).first()).toBeVisible({ timeout: 45_000 });
    await expect(page.getByRole("region", { name: "Recommendations" })).toBeVisible();
    await checkAccessibility(page, "dashboard");
  });

  test("a transaction added twice in a hurry is stored once", async () => {
    await page.goto("/transactions");
    await expect(page.getByText("UPI-SWIGGY-swiggy@icici")).toBeVisible();

    await page.getByRole("button", { name: "+ Add", exact: true }).click();
    await checkAccessibility(page, "add transaction dialog");
    await page.getByLabel("Title").fill("E2E coffee");
    await page.getByLabel(/amount/i).fill("123.45");
    await page.getByRole("button", { name: "Add Transaction" }).dblclick();

    await expect(page.getByText("E2E coffee")).toHaveCount(1);
    await page.reload();
    await expect(page.getByText("E2E coffee")).toHaveCount(1);
    await checkAccessibility(page, "transactions");
  });

  test("a budget and a savings goal can be created", async () => {
    await page.goto("/budgets");
    await page.getByRole("button", { name: /\+ (add category budget|set first category budget)/i }).first().click();
    await checkAccessibility(page, "budget dialog");
    await page.getByPlaceholder("e.g. 15000").fill("15000");
    await page.getByRole("button", { name: "Set Budget" }).click();
    await expect(page.getByPlaceholder("e.g. 15000")).toBeHidden();

    await page.getByRole("button", { name: "Financial Goals" }).click();
    await page.getByRole("button", { name: /\+ (new financial goal|create your first goal)/i }).first().click();
    await checkAccessibility(page, "goal dialog");
    await page.getByPlaceholder(/emergency fund/i).fill("E2E emergency fund");
    await page.getByPlaceholder("e.g. 100000").fill("100000");
    await page.getByRole("button", { name: "Create Goal" }).click();
    await expect(page.getByText("E2E emergency fund").first()).toBeVisible();
    await checkAccessibility(page, "budgets and goals");
  });

  test("savings can be recorded and their history opened", async () => {
    await page.getByRole("button", { name: "+ Record Savings" }).first().click();
    await checkAccessibility(page, "contribution dialog");
    await page.getByLabel(/contribution amount/i).fill("2500");
    await page.getByRole("button", { name: "Record Contribution" }).click();
    await expect(page.getByLabel(/contribution amount/i)).toBeHidden();

    await page.getByRole("button", { name: "1 Contribution" }).click();
    await expect(page.getByRole("heading", { name: "Savings Contribution History" })).toBeVisible();
    await checkAccessibility(page, "contribution history dialog");
    await page.getByRole("button", { name: "Close", exact: true }).click();
    await checkAccessibility(page, "goals with savings");
  });

  test("an investment and a loan can be added", async () => {
    await page.goto("/investments");
    await page.getByRole("button", { name: "+ Add", exact: true }).click();
    await checkAccessibility(page, "investment dialog");
    await page.getByLabel("Name").fill("E2E index fund");
    await page.getByLabel(/amount invested/i).fill("10000");
    await page.getByLabel(/current value/i).fill("9500");
    await page.getByRole("button", { name: "Add Investment" }).click();
    await expect(page.getByText("E2E index fund").first()).toBeVisible();
    await checkAccessibility(page, "investments with data");

    await page.goto("/loans");
    await page.getByRole("button", { name: "+ Add", exact: true }).click();
    await checkAccessibility(page, "loan dialog");
    await page.getByLabel("Loan Name").fill("E2E car loan");
    await page.getByLabel(/principal/i).fill("500000");
    await page.getByLabel(/emi/i).fill("11000");
    await page.getByLabel(/interest rate/i).fill("9.5");
    await page.getByLabel("Start Date").fill("2026-01-01");
    await page.getByLabel("End Date").fill("2030-12-31");
    await page.getByRole("button", { name: "Add Loan" }).click();
    await expect(page.getByText("E2E car loan").first()).toBeVisible();
    await checkAccessibility(page, "loans with data");
  });

  test("the remaining pages load and are accessible", async () => {
    for (const [url, heading] of [
      ["/forecasting", /forecast/i],
      ["/investments", /investment/i],
      ["/loans", /loan/i],
    ] as const) {
      await page.goto(url);
      await expect(page.getByRole("heading", { name: heading }).first()).toBeVisible();
      await checkAccessibility(page, url);
    }
  });

  test("forecast tabs, the category editor and a refused sign-in are accessible", async () => {
    await page.goto("/forecasting");
    const tabs = page.getByRole("tab");
    await expect(tabs.first()).toBeVisible();
    for (let i = 0; i < (await tabs.count()); i++) {
      await tabs.nth(i).click();
      await checkAccessibility(page, `forecast tab ${i + 1}`);
    }

    await page.goto("/transactions");
    await page.getByRole("button", { name: /change category for E2E coffee/i }).click();
    await checkAccessibility(page, "category editor");
  });

  test("signing out ends the session", async () => {
    await page.goto("/dashboard");
    await page.getByRole("button", { name: /sign out/i }).click();
    await expect(page).toHaveURL(/\/login$/);

    await page.goto("/transactions");
    await expect(page).toHaveURL(/\/login$/);

    await page.getByLabel(/email/i).fill(email);
    await page.getByLabel(/password/i).fill("not-the-e2e-password");
    await page.getByRole("button", { name: /sign in|log in/i }).click();
    await expect(page.getByRole("alert")).toBeVisible();
    await checkAccessibility(page, "refused sign-in");
    expect(errors, "uncaught errors in the page").toEqual([]);
  });

  test("no page or dialog had a serious accessibility violation", () => {
    expect(findings).toEqual([]);
  });
});
