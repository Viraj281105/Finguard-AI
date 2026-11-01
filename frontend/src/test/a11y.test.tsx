import { render, screen } from "@testing-library/react";
import { BrowserRouter } from "react-router-dom";
import { describe, expect, it } from "vitest";
import LoginPage from "../features/auth/LoginPage";
import RegisterPage from "../features/auth/RegisterPage";
import ErrorBanner from "../shared/components/ErrorBanner";
import PageNav from "../shared/components/PageNav";
import { ModalShell } from "../shared/components/Modal";

describe("S1-08 Accessibility (a11y) & Semantic Markup Verification", () => {
  it("LoginPage provides accessible form inputs, labels, and submit button", () => {
    render(
      <BrowserRouter>
        <LoginPage />
      </BrowserRouter>
    );

    const emailInput = screen.getByLabelText(/email/i);
    expect(emailInput).toBeInTheDocument();
    expect(emailInput).toHaveAttribute("type", "email");

    const passwordInput = screen.getByLabelText(/password/i);
    expect(passwordInput).toBeInTheDocument();
    expect(passwordInput).toHaveAttribute("type", "password");

    const submitButton = screen.getByRole("button", { name: /sign in/i });
    expect(submitButton).toBeInTheDocument();
  });

  it("RegisterPage provides accessible form fields and guidance", () => {
    render(
      <BrowserRouter>
        <RegisterPage />
      </BrowserRouter>
    );

    expect(screen.getByLabelText(/full name/i)).toBeInTheDocument();
    expect(screen.getByLabelText(/email/i)).toBeInTheDocument();
    expect(screen.getByLabelText(/password/i)).toBeInTheDocument();

    const submitButton = screen.getByRole("button", { name: /create account/i });
    expect(submitButton).toBeInTheDocument();
  });

  it("PageNav provides proper semantic navigation and accessible controls", () => {
    render(
      <BrowserRouter>
        <PageNav accent="cyan" onAdd={() => {}} />
      </BrowserRouter>
    );

    const nav = screen.getByRole("navigation");
    expect(nav).toBeInTheDocument();

    expect(screen.getByRole("button", { name: /dashboard/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /\+ add/i })).toBeInTheDocument();
  });

  it("ErrorBanner has role='alert' for assistive technology announcement", () => {
    render(<ErrorBanner message="Network connection lost" />);

    const alert = screen.getByRole("alert");
    expect(alert).toBeInTheDocument();
    expect(alert).toHaveTextContent("Network connection lost");
  });

  it("ModalShell renders accessible dialog semantics and accessible title", () => {
    render(
      <ModalShell title="Add Transaction" onClose={() => {}}>
        <p>Modal content</p>
      </ModalShell>
    );

    const dialog = screen.getByRole("dialog");
    expect(dialog).toBeInTheDocument();
    expect(dialog).toHaveAttribute("aria-label", "Add Transaction");
    expect(screen.getByRole("heading", { name: "Add Transaction" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /close/i })).toBeInTheDocument();
  });
});
