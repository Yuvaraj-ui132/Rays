// @vitest-environment jsdom
import React from "react";
import { describe, it, expect, vi, afterEach } from "vitest";
import { render, screen, fireEvent, waitFor, cleanup } from "@testing-library/react";
import App, { mapStatusLabel, formatRs } from "../src/App.jsx";

const TOKEN = "a".repeat(43);

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe("Checkout React client", () => {
  it("formats INR paise and maps statuses cleanly", () => {
    expect(formatRs(10200)).toBe("Rs 102.00");
    expect(mapStatusLabel("processing", "created")).toMatch(/Waiting/);
    expect(mapStatusLabel("processing", "authorized")).toMatch(/capturing/);
    expect(mapStatusLabel("completed", "captured")).toBe("Payment completed");
    expect(mapStatusLabel("failed", "failed")).toBe("Payment failed");
    expect(mapStatusLabel("expired", null)).toBe("Checkout session expired");
  });

  it("renders banner, fee breakdown, method tabs with zero card inputs, zero inline styles, and zero upi: links", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({
            status: "open",
            amount: 10000,
            fee: 200,
            total: 10200,
            feePayer: "customer",
            currency: "INR",
            merchantDisplayName: "Shop One",
            allowedMethods: ["card", "upi", "netbanking"],
            qrDataUrl: "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=",
            successUrl: "https://merchant.example/ok"
          }),
          { status: 200 }
        )
      )
    );

    const { container } = render(<App initialPath={`/c/${TOKEN}`} />);

    await waitFor(() => expect(screen.getByText("Shop One")).toBeTruthy());
    expect(screen.getByText(/TEST MODE - fake money/i)).toBeTruthy();
    expect(screen.getByText("Convenience fee (2%)")).toBeTruthy();
    expect(screen.getByText("Rs 102.00")).toBeTruthy();

    // No card text/number/tel inputs anywhere
    expect(container.querySelectorAll('input[type="text"], input[type="number"], input[type="tel"]').length).toBe(0);
    // No inline style attributes anywhere
    expect(container.querySelectorAll("[style]").length).toBe(0);

    // Switch to UPI tab
    fireEvent.click(screen.getByRole("tab", { name: "UPI" }));
    expect(screen.getByText("test@rayspay")).toBeTruthy();
    const upiLinks = [...container.querySelectorAll("a[href]")].filter((a) =>
      a.getAttribute("href").toLowerCase().startsWith("upi:")
    );
    expect(upiLinks.length).toBe(0);

    // Switch to Netbanking tab
    fireEvent.click(screen.getByRole("tab", { name: "Netbanking" }));
    expect(screen.getByText("Demo Bank A")).toBeTruthy();
  });

  it("renders sandbox approval page with Approve, Decline, and Timeout buttons", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({
            status: "open",
            amount: 5000,
            fee: 0,
            total: 5000,
            feePayer: "merchant",
            currency: "INR",
            merchantDisplayName: "Sandbox Shop"
          }),
          { status: 200 }
        )
      )
    );

    render(<App initialPath={`/c/${TOKEN}/sandbox`} />);
    await waitFor(() => expect(screen.getByText("Sandbox Bank Approval")).toBeTruthy());
    expect(screen.getByRole("button", { name: "Approve" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Decline" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Timeout" })).toBeTruthy();
  });

  it("renders payment link landing page for active and blocked states with zero inline styles", async () => {
    const PUBLIC_ID = `pl_${"z".repeat(43)}`;
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({
            status: "active",
            amount: 10000,
            fee: 200,
            total: 10200,
            feePayer: "customer",
            currency: "INR",
            description: "Workshop Ticket",
            merchantDisplayName: "Acme Academy",
            expiresAt: "2027-02-01T00:00:00Z"
          }),
          { status: 200 }
        )
      )
    );

    const { container } = render(<App initialPath={`/p/${PUBLIC_ID}`} />);
    await waitFor(() => expect(screen.getByRole("heading", { name: "Workshop Ticket" })).toBeTruthy());
    expect(screen.getByText("Acme Academy")).toBeTruthy();
    expect(screen.getByRole("button", { name: /Continue to payment \(Rs 102.00\)/i })).toBeTruthy();
    expect(container.querySelectorAll("[style]").length).toBe(0);

    cleanup();
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({
            status: "paid",
            amount: 10000,
            fee: 0,
            total: 10000,
            feePayer: "merchant",
            currency: "INR",
            description: "Workshop Ticket",
            merchantDisplayName: "Acme Academy"
          }),
          { status: 200 }
        )
      )
    );
    render(<App initialPath={`/p/${PUBLIC_ID}`} />);
    await waitFor(() => expect(screen.getByText("This payment link has already been paid.")).toBeTruthy());
    expect(screen.queryByRole("button", { name: /Continue to payment/i })).toBeNull();
  });
});
