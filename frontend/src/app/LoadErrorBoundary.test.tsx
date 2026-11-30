import { render, screen } from "@testing-library/react";
import { lazy, Suspense } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";
import LoadErrorBoundary from "./LoadErrorBoundary";

describe("LoadErrorBoundary", () => {
  afterEach(() => vi.restoreAllMocks());

  it("offers a reload when a route chunk cannot be downloaded, instead of a blank page", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const Missing = lazy(() => Promise.reject(new TypeError("Failed to fetch dynamically imported module")));

    render(
      <LoadErrorBoundary>
        <Suspense fallback={<p>Loading</p>}>
          <Missing />
        </Suspense>
      </LoadErrorBoundary>,
    );

    expect(await screen.findByRole("alert")).toHaveTextContent(/could not be loaded/i);
    expect(screen.getByRole("button", { name: /reload/i })).toBeInTheDocument();
  });

  it("renders its children when nothing fails", () => {
    render(
      <LoadErrorBoundary>
        <p>content</p>
      </LoadErrorBoundary>,
    );

    expect(screen.getByText("content")).toBeInTheDocument();
  });
});
