import { AxiosError, type AxiosAdapter, type InternalAxiosRequestConfig } from "axios";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { loanAPI } from "../../features/loans/api";
import { uploadAPI } from "../../features/statement-import/api";
import { apiClient } from "./client";
import { forgetPendingKeys, postOnce } from "./idempotency";

describe("postOnce (Idempotency-Key)", () => {
  const originalAdapter = apiClient.defaults.adapter;
  let sent: InternalAxiosRequestConfig[] = [];
  let failNext = 0;

  beforeEach(() => {
    sent = [];
    failNext = 0;
    const adapter: AxiosAdapter = async (config) => {
      sent.push(config);
      if (failNext > 0) {
        failNext -= 1;
        throw new AxiosError("Network Error", "ERR_NETWORK", config);
      }
      return { data: { id: "1" }, status: 201, statusText: "Created", headers: {}, config };
    };
    apiClient.defaults.adapter = adapter;
  });

  afterEach(() => {
    apiClient.defaults.adapter = originalAdapter;
    forgetPendingKeys();
    vi.useRealTimers();
  });

  const keys = () => sent.map((c) => c.headers["Idempotency-Key"] as string);

  it("sends the same key for a double submission of the same entry", async () => {
    await Promise.all([postOnce("/loans", { name: "Car" }), postOnce("/loans", { name: "Car" })]);

    expect(keys()[0]).toMatch(/^[0-9a-f]{32}$/);
    expect(keys()[1]).toBe(keys()[0]);
  });

  it("reuses the key when a failed submission is retried", async () => {
    failNext = 1;
    await expect(postOnce("/loans", { name: "Car" })).rejects.toThrow("Network Error");
    await postOnce("/loans", { name: "Car" });

    expect(keys()[1]).toBe(keys()[0]);
  });

  it("uses a new key for a deliberate repeat after success, and for a different entry or endpoint", async () => {
    await postOnce("/loans", { name: "Car" });
    await postOnce("/loans", { name: "Car" });
    await postOnce("/loans", { name: "Home" });
    await postOnce("/investments", { name: "Home" });

    expect(new Set(keys()).size).toBe(4);
  });

  it("stops reusing the key of a failed submission after ten minutes", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    failNext = 1;
    await expect(postOnce("/loans", { name: "Car" })).rejects.toThrow();
    vi.setSystemTime(Date.now() + 11 * 60 * 1000);
    await postOnce("/loans", { name: "Car" });

    expect(keys()[1]).not.toBe(keys()[0]);
  });

  it("is used by the create calls, including statement upload", async () => {
    await loanAPI.create({ name: "Car" } as Parameters<typeof loanAPI.create>[0]);
    const file = new File(["a,b"], "statement.csv", { type: "text/csv", lastModified: 1 });
    failNext = 1;
    await expect(uploadAPI.uploadCsv(file)).rejects.toThrow();
    await uploadAPI.uploadCsv(file);

    expect(keys()[0]).toBeTruthy();
    expect(keys()[1]).toBeTruthy();
    expect(keys()[2]).toBe(keys()[1]);
  });
});
