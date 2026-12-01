#!/usr/bin/env node
/**
 * Reconciliation drill (S2-02) against the local or CI staging stack, synthetic data only.
 *
 * Seeds a ledger directly (1,000 users x 24 months by default), has the BACKEND build analytics.monthly_summary from it,
 * and expects the independent reconciler to find no difference. Then alters one stored figure by 0.01, expects it to be
 * named, rebuilds, and expects a clean run again.
 *
 * Needs scripts/staging-up first. Runs the reconciler image named in RECONCILER_IMAGE, or builds the binary with Go.
 * Never point it at a database holding real data: it writes to the ledger and sets the reconciler role's password.
 */
import { execFileSync, spawnSync } from "node:child_process";
import { randomBytes } from "node:crypto";
import { mkdirSync, readFileSync, rmSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const USERS = Number(process.env.DRILL_USERS ?? 1000);
const MONTHS = Number(process.env.DRILL_MONTHS ?? 24);
const ROWS_PER_MONTH = 8;
const POSTGRES = "finguard-staging-postgres";
const BACKEND = "finguard-staging-backend";
const OUT = join(ROOT, ".staging", "reconcile");
const IMAGE = process.env.RECONCILER_IMAGE;

const env = Object.fromEntries(
  readFileSync(join(ROOT, ".staging", "staging.env"), "utf8")
    .split(/\r?\n/)
    .filter((line) => line.includes("="))
    .map((line) => [line.slice(0, line.indexOf("=")), line.slice(line.indexOf("=") + 1)]),
);

function assert(condition, message) {
  if (!condition) throw new Error(`Reconciliation drill failed: ${message}`);
}

/** SQL goes through standard input, so that nothing in it appears in a process list. */
function sql(statements) {
  return execFileSync(
    "docker",
    ["exec", "-i", POSTGRES, "psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", env.POSTGRES_USER, "-d", env.POSTGRES_DB, "-tA"],
    { input: statements, encoding: "utf8" },
  ).trim();
}

function seed() {
  assert(Number.isInteger(USERS) && USERS >= 500 && Number.isInteger(MONTHS) && MONTHS >= 6 && MONTHS <= 24,
    "DRILL_USERS must be at least 500 and DRILL_MONTHS between 6 and 24");
  // Deterministic: every figure follows from the row's position. Twelve shapes cover each way a category counts.
  sql(`
    BEGIN;
    DELETE FROM transactions WHERE user_id LIKE 'drill-u-%';
    DELETE FROM users WHERE id LIKE 'drill-u-%';
    INSERT INTO users (id, name, email, password, created_at)
      SELECT 'drill-u-' || u, 'Drill user', 'drill-u-' || u || '@drill.invalid', 'not-a-login', now()
      FROM generate_series(1, ${USERS}) u;
    WITH shapes (n, direction, category) AS (VALUES
      (0, 'INCOME', 'INCOME'), (1, 'EXPENSE', 'GROCERIES'), (2, 'EXPENSE', 'HOUSING'), (3, 'EXPENSE', 'DINING'),
      (4, 'INCOME', 'REFUNDS'), (5, 'EXPENSE', 'TRANSFERS'), (6, 'INCOME', 'TRANSFERS'), (7, 'EXPENSE', 'CARD_PAYMENTS'),
      (8, 'EXPENSE', 'INVESTMENTS'), (9, 'INCOME', NULL), (10, 'EXPENSE', NULL), (11, 'EXPENSE', 'UNCATEGORIZED'))
    INSERT INTO transactions (id, user_id, title, amount, type, source, txn_date, category, category_source,
                              category_needs_review, created_at)
      SELECT format('drill-%s-%s-%s', u, m, k), 'drill-u-' || u, 'synthetic',
             ((u * 7919 + m * 104729 + k * 1299709) % 9999999 + 1)::numeric / 100, s.direction, 'IMPORT',
             (date '2024-01-01' + make_interval(months => m))::date + (u + k) % 28,
             s.category, CASE WHEN s.category IS NULL THEN 'NONE' ELSE 'RULE' END, (u + m + k) % 11 = 0, now()
      FROM generate_series(1, ${USERS}) u
      CROSS JOIN generate_series(0, ${MONTHS - 1}) m
      CROSS JOIN generate_series(0, ${ROWS_PER_MONTH - 1}) k
      JOIN shapes s ON s.n = (u + m * 3 + k) % 12;
    COMMIT;
  `);
}

function recreateBackend(rebuild) {
  execFileSync(
    "docker",
    ["compose", "-p", "finguard-staging", "--profile", "full", "--env-file", join(".staging", "staging.env"),
      "-f", "docker-compose.yml", "-f", "docker-compose.staging.yml",
      "up", "-d", "--wait", "--no-deps", "--force-recreate", "backend"],
    { cwd: ROOT, stdio: "pipe", env: { ...process.env, ANALYTICS_REFRESH_REBUILD_ON_START: String(rebuild) } },
  );
}

/** Has the backend recompute the whole summary from the ledger, and waits until it says it is done. */
async function rebuildSummary() {
  recreateBackend(true);
  const deadline = Date.now() + 15 * 60_000;
  while (Date.now() < deadline) {
    const logs = spawnSync("docker", ["logs", BACKEND], { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
    const done = /Rebuilt analytics\.monthly_summary: (\d+) user-months recomputed/.exec(logs.stdout);
    if (done) return Number(done[1]);
    const state = execFileSync("docker", ["inspect", "-f", "{{.State.Running}}", BACKEND], { encoding: "utf8" });
    assert(state.trim() === "true", "the backend stopped during the rebuild");
    await new Promise((wake) => setTimeout(wake, 5000));
  }
  throw new Error("Reconciliation drill failed: the rebuild did not finish within 15 minutes");
}

function reconciler(password) {
  const dsn = (host) =>
    `postgres://finguard_reconciler:${password}@${host}/${env.POSTGRES_DB}?sslmode=disable`;
  let command, baseArgs, host, outDir;
  if (IMAGE) {
    command = "docker";
    // The password is handed over by variable name, never as an argument.
    baseArgs = ["run", "--rm", "--network", "finguard-staging_default", "-e", "FINGUARD_RECONCILER_DSN",
      ...(process.getuid ? ["--user", `${process.getuid()}:${process.getgid()}`] : []),
      "-v", `${OUT}:/out`, IMAGE];
    host = "postgres:5432";
    outDir = "/out";
  } else {
    command = join(OUT, process.platform === "win32" ? "reconciler.exe" : "reconciler");
    execFileSync("go", ["build", "-o", command, "./cmd/reconciler"],
      { cwd: join(ROOT, "reconciler"), stdio: "inherit" });
    baseArgs = [];
    host = `127.0.0.1:${env.STAGING_PG_PORT}`;
    outDir = OUT;
  }
  return () => {
    const started = Date.now();
    const run = spawnSync(command,
      [...baseArgs, "-report", `${outDir}/report.json`, "-metrics", `${outDir}/reconcile.prom`],
      { env: { ...process.env, FINGUARD_RECONCILER_DSN: dsn(host) }, encoding: "utf8" });
    assert(run.status === 0 || run.status === 1, `the reconciler could not run (exit ${run.status}): ${run.stderr}`);
    const report = JSON.parse(readFileSync(join(OUT, "report.json"), "utf8"));
    return { code: run.status, report, seconds: (Date.now() - started) / 1000, output: run.stderr };
  };
}

function expectClean(result, when) {
  assert(result.code === 0 && result.report.status === "pass", `${when}: expected a clean run\n${result.output}`);
  assert(result.report.monthsCompared >= USERS * MONTHS,
    `${when}: only ${result.report.monthsCompared} user-months compared, expected at least ${USERS * MONTHS}`);
  assert(result.report.monthsDeferred === 0, `${when}: ${result.report.monthsDeferred} user-months deferred`);
}

async function main() {
  rmSync(OUT, { recursive: true, force: true });
  mkdirSync(OUT, { recursive: true });

  console.log(`[1/5] Seeding ${USERS} users x ${MONTHS} months (${USERS * MONTHS * ROWS_PER_MONTH} synthetic rows)...`);
  seed();

  console.log("[2/5] Backend rebuilds the monthly summary from the ledger...");
  console.log(`      ${await rebuildSummary()} user-months recomputed by the backend`);

  const password = randomBytes(24).toString("hex");
  sql(`ALTER ROLE finguard_reconciler LOGIN PASSWORD '${password}';`);
  const reconcile = reconciler(password);

  console.log("[3/5] Reconciling: expecting no difference...");
  const clean = reconcile();
  expectClean(clean, "after the rebuild");
  console.log(`      ${clean.report.monthsCompared} user-months equal, in ${clean.seconds.toFixed(1)} s`);

  console.log("[4/5] Altering one stored figure by 0.01: expecting it to be named...");
  const user = `drill-u-${Math.floor(USERS / 2)}`;
  const month = "2024-06";
  assert(sql(`UPDATE analytics.monthly_summary SET income = income + 0.01
              WHERE user_id = '${user}' AND month = '${month}' RETURNING 1;`) === "1", "no summary row to alter");
  const faulty = reconcile();
  const failed = faulty.report.checks.filter((check) => check.status === "fail");
  assert(faulty.code === 1 && failed.length === 1 && failed[0].check === "monthly_summary" && failed[0].violations === 1,
    `expected exactly one monthly_summary difference\n${faulty.output}`);
  const [sample] = failed[0].samples;
  assert(sample.user === user && sample.month === month && sample.field === "income" && sample.delta === "0.01",
    `the difference was misreported: ${JSON.stringify(sample)}`);
  console.log(`      reported: ${sample.user} ${sample.month} ${sample.field} delta ${sample.delta}`);

  console.log("[5/5] Rebuilding: expecting a clean run again...");
  await rebuildSummary();
  expectClean(reconcile(), "after the repair");
  recreateBackend(false);

  console.log("Reconciliation drill passed.");
}

main().catch((error) => {
  console.error(error.message);
  process.exit(1);
});
