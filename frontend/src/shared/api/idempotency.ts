import type { AxiosRequestConfig, AxiosResponse } from "axios";
import { apiClient, randomHex } from "./client";

/** How long a submission that has not succeeded keeps its key. The server remembers keys for 24 hours. */
const RETRY_WINDOW_MS = 10 * 60 * 1000;

const pending = new Map<string, { key: string; since: number }>();

/** Drops every remembered key (tests). */
export function forgetPendingKeys(): void {
  pending.clear();
}

/**
 * POSTs a creation request with an `Idempotency-Key` (docs/API.md), so that a double click or a retry after a lost
 * answer cannot create the entry twice. The key belongs to the entry, not to the HTTP call: it is reused while the same
 * entry has not succeeded, and replaced afterwards so that deliberately adding an identical entry still works.
 *
 * @param identity distinguishes entries whose body cannot be serialised (an uploaded file)
 */
export async function postOnce<T>(
  url: string,
  body: unknown,
  config: AxiosRequestConfig = {},
  identity: string = JSON.stringify(body),
): Promise<AxiosResponse<T>> {
  const signature = `${url}\n${identity}`;
  let entry = pending.get(signature);
  if (!entry || Date.now() - entry.since > RETRY_WINDOW_MS) {
    entry = { key: randomHex(16), since: Date.now() };
    pending.set(signature, entry);
  }
  const response = await apiClient.post<T>(url, body, {
    ...config,
    headers: { ...config.headers, "Idempotency-Key": entry.key },
  });
  pending.delete(signature);
  return response;
}
