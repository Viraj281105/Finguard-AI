import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const statement = path.resolve(here, "../../backend/src/test/resources/fixtures/statements/hdfc.csv");

// Synthetic account, new on every run.
const email = `e2e-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
const password = "e2e-synthetic-password";

/** The acceptance bar (roadmap S1-08): no critical accessibility violations. Serious ones are printed, not hidden. */
async function expectNoCriticalViolations(page: Page, name: string) {
  const { violations } = await new AxeBuilder({ page }).analyze();
  for (const v of violations.filter((x) => x.impact === "serious")) {
    console.log(`[a11y serious] ${name}: ${v.id} (${v.nodes.length}) ${v.help}`);
  }
  const critical = violations
    .filter((x) => x.impact === "critical")
    .map((v) => `${v.id}: ${v.help} -> ${v.nodes.map((n) => n.target.join(" ")).join(" | ")}`);
  expect(critical, `critical accessibility violations on ${name}`).toEqual([]);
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
    await expectNoCriticalViolations(page, "login");
    await page.goto("/register");
    await expectNoCriticalViolations(page, "register");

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
    await expectNoCriticalViolations(page, "dashboard");
  });

  test("a transaction added twice in a hurry is stored once", async () => {
    await page.goto("/transactions");
    await expect(page.getByText("UPI-SWIGGY-swiggy@icici")).toBeVisible();

    await page.getByRole("button", { name: "+ Add", exact: true }).click();
    await expectNoCriticalViolations(page, "add transaction dialog");
    await page.getByLabel("Title").fill("E2E coffee");
    await page.getByLabel(/amount/i).fill("123.45");
    await page.getByRole("button", { name: "Add Transaction" }).dblclick();

    await expect(page.getByText("E2E coffee")).toHaveCount(1);
    await page.reload();
    await expect(page.getByText("E2E coffee")).toHaveCount(1);
    await expectNoCriticalViolations(page, "transactions");
  });

  test("a budget and a savings goal can be created", async () => {
    await page.goto("/budgets");
    await page.getByRole("button", { name: /\+ (add category budget|set first category budget)/i }).first().click();
    await expectNoCriticalViolations(page, "budget dialog");
    await page.getByPlaceholder("e.g. 15000").fill("15000");
    await page.getByRole("button", { name: "Set Budget" }).click();
    await expect(page.getByPlaceholder("e.g. 15000")).toBeHidden();

    await page.getByRole("button", { name: "Financial Goals" }).click();
    await page.getByRole("button", { name: /\+ (new financial goal|create your first goal)/i }).first().click();
    await expectNoCriticalViolations(page, "goal dialog");
    await page.getByPlaceholder(/emergency fund/i).fill("E2E emergency fund");
    await page.getByPlaceholder("e.g. 100000").fill("100000");
    await page.getByRole("button", { name: "Create Goal" }).click();
    await expect(page.getByText("E2E emergency fund").first()).toBeVisible();
    await expectNoCriticalViolations(page, "budgets and goals");
  });

  test("the remaining pages load and are accessible", async () => {
    for (const [url, heading] of [
      ["/forecasting", /forecast/i],
      ["/investments", /investment/i],
      ["/loans", /loan/i],
    ] as const) {
      await page.goto(url);
      await expect(page.getByRole("heading", { name: heading }).first()).toBeVisible();
      await page.waitForLoadState("networkidle");
      await expectNoCriticalViolations(page, url);
    }
  });

  test("signing out ends the session", async () => {
    await page.goto("/dashboard");
    await page.getByRole("button", { name: /sign out/i }).click();
    await expect(page).toHaveURL(/\/login$/);

    await page.goto("/transactions");
    await expect(page).toHaveURL(/\/login$/);
    expect(errors, "uncaught errors in the page").toEqual([]);
  });
});
