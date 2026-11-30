import { defineConfig, devices } from "@playwright/test";

/**
 * End-to-end tests against a running stack (docs/TESTING.md): by default the local staging stack started with
 * scripts/staging-up, which only ever holds synthetic data. Point E2E_BASE_URL elsewhere to use another one.
 */
export default defineConfig({
  testDir: "./e2e",
  fullyParallel: false,
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  forbidOnly: !!process.env.CI,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : [["list"]],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? "http://localhost:14173",
    trace: "retain-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
