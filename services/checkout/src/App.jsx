import React, { useEffect, useState, useCallback } from "react";

const TEST_CARDS = [
  { id: "visa-test", label: "Test Visa (simulated)" },
  { id: "mc-test", label: "Test Mastercard (simulated)" }
];

const TEST_BANKS = [
  { id: "bank-a", label: "Demo Bank A" },
  { id: "bank-b", label: "Demo Bank B" },
  { id: "bank-c", label: "Demo Bank C" }
];

const TOKEN_RE = /^[A-Za-z0-9_-]{43}$/;
const PUBLIC_ID_RE = /^pl_[A-Za-z0-9_-]{43}$/;

export function formatRs(paise) {
  const n = Number(paise || 0);
  return `Rs ${(n / 100).toFixed(2)}`;
}

export function parseRoute(pathname) {
  const parts = String(pathname || "").split("/").filter(Boolean);
  if (parts[0] === "p" && parts.length === 2 && parts[1] && PUBLIC_ID_RE.test(parts[1])) {
    return { view: "payment_link", token: null, publicId: parts[1] };
  }
  if (parts[0] !== "c" || !parts[1] || !TOKEN_RE.test(parts[1])) {
    return { view: "not_found", token: null, publicId: null };
  }
  if (parts.length === 2) {
    return { view: "checkout", token: parts[1], publicId: null };
  }
  if (parts.length === 3 && parts[2] === "sandbox") {
    return { view: "sandbox", token: parts[1], publicId: null };
  }
  return { view: "not_found", token: null, publicId: null };
}

export function mapLinkStatusLabel(status) {
  if (status === "paid") return "This payment link has already been paid.";
  if (status === "deactivated") return "This payment link has been deactivated.";
  if (status === "expired") return "This payment link has expired.";
  if (status === "payment_pending") return "A payment attempt is currently in progress for this link.";
  return "Ready to pay";
}

export function mapStatusLabel(status, paymentStatus) {
  if (status === "completed") return "Payment completed";
  if (status === "failed") return "Payment failed";
  if (status === "expired") return "Checkout session expired";
  if (status === "cancelled") return "Checkout session cancelled";
  if (status === "processing") {
    if (paymentStatus === "authorized") return "Authorized — capturing payment...";
    return "Waiting for bank simulator response...";
  }
  return "Ready to pay";
}

function getInitialTheme() {
  try {
    const saved = window.localStorage.getItem("rays-checkout-theme");
    if (saved === "dark" || saved === "light") return saved;
  } catch {
    // ignore storage errors
  }
  if (typeof window !== "undefined" && window.matchMedia?.("(prefers-color-scheme: dark)").matches) {
    return "dark";
  }
  return "light";
}

export default function App({ initialPath }) {
  const route = parseRoute(initialPath ?? (typeof window !== "undefined" ? window.location.pathname : "/"));
  const [theme, setTheme] = useState(getInitialTheme);
  const [session, setSession] = useState(null);
  const [paymentLink, setPaymentLink] = useState(null);
  const [loading, setLoading] = useState(route.view !== "not_found");
  const [error, setError] = useState("");
  const [method, setMethod] = useState("card");
  const [selectedCard, setSelectedCard] = useState(TEST_CARDS[0].id);
  const [selectedBank, setSelectedBank] = useState(TEST_BANKS[0].id);
  const [outcome, setOutcome] = useState("approve");
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    document.documentElement.setAttribute("data-theme", theme);
    try {
      window.localStorage.setItem("rays-checkout-theme", theme);
    } catch {
      // ignore storage errors
    }
  }, [theme]);

  const fetchSession = useCallback(async () => {
    if (!route.token) return;
    setLoading(true);
    setError("");
    try {
      const res = await fetch(`/api/session?token=${encodeURIComponent(route.token)}`);
      const data = await res.json().catch(() => null);
      if (!res.ok) {
        setError(data?.message || "Could not load checkout session");
        setLoading(false);
        return;
      }
      setSession(data);
    } catch {
      setError("Could not reach checkout service");
    } finally {
      setLoading(false);
    }
  }, [route.token]);

  const fetchPaymentLink = useCallback(async () => {
    if (!route.publicId) return;
    setLoading(true);
    setError("");
    try {
      const res = await fetch(`/api/link?publicId=${encodeURIComponent(route.publicId)}`);
      const data = await res.json().catch(() => null);
      if (!res.ok) {
        setError(data?.message || "Could not load payment link");
        setLoading(false);
        return;
      }
      setPaymentLink(data);
    } catch {
      setError("Could not reach checkout service");
    } finally {
      setLoading(false);
    }
  }, [route.publicId]);

  useEffect(() => {
    if (route.view === "payment_link") {
      fetchPaymentLink();
    } else if (route.view !== "not_found") {
      fetchSession();
    }
  }, [route.view, fetchSession, fetchPaymentLink]);

  async function startPaymentLink() {
    if (!route.publicId) return;
    setSubmitting(true);
    setError("");
    try {
      const res = await fetch("/api/link/start", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ publicId: route.publicId })
      });
      const data = await res.json().catch(() => null);
      if (!res.ok) {
        setError(data?.message || "Could not start payment");
        await fetchPaymentLink();
        return;
      }
      if (typeof data?.redirectPath === "string" && data.redirectPath.startsWith("/c/")) {
        window.location.assign(data.redirectPath);
        return;
      }
      setError("Invalid checkout redirect received");
    } catch {
      setError("Could not reach checkout service");
    } finally {
      setSubmitting(false);
    }
  }

  // Poll status while session is open (waiting for phone QR action) or processing.
  // Use slower polling while idle so open pages do not exhaust rate limits, and back off on 429.
  useEffect(() => {
    if (!route.token || !session) return;
    if (session.status !== "open" && session.status !== "processing") return;
    if (route.view === "sandbox") return;

    let cancelled = false;
    let timerId = null;
    const baseDelayMs = session.status === "processing" ? 1500 : 2500;

    async function pollOnce() {
      if (cancelled) return;
      let nextDelayMs = baseDelayMs;
      try {
        const res = await fetch(`/api/status?token=${encodeURIComponent(route.token)}`);
        if (res.status === 429) {
          const retryAfter = Number(res.headers?.get("retry-after"));
          nextDelayMs = Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter * 1000 : 5000;
        } else if (res.ok) {
          const data = await res.json().catch(() => null);
          if (data && !cancelled) {
            setSession((prev) => (prev ? { ...prev, ...data } : data));
          }
        }
      } catch {
        nextDelayMs = Math.max(baseDelayMs, 3000);
      }
      if (!cancelled) {
        timerId = setTimeout(pollOnce, nextDelayMs);
      }
    }

    timerId = setTimeout(pollOnce, baseDelayMs);
    return () => {
      cancelled = true;
      if (timerId !== null) clearTimeout(timerId);
    };
  }, [route.token, route.view, session?.status]);

  async function submitPay(chosenMethod, chosenOutcome) {
    if (!route.token || submitting) return;
    setSubmitting(true);
    setError("");
    try {
      const res = await fetch("/api/pay", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
          token: route.token,
          method: chosenMethod,
          outcome: chosenOutcome
        })
      });
      const data = await res.json().catch(() => null);
      if (!res.ok) {
        setError(data?.message || "Payment request failed");
        return;
      }
      setSession((prev) =>
        prev
          ? {
              ...prev,
              status: data?.status || "processing",
              paymentStatus: data?.paymentStatus || "created"
            }
          : prev
      );
    } catch {
      setError("Could not submit payment request");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="page">
      <div className="banner" role="alert">
        TEST MODE - fake money. Never enter real card or bank details.
      </div>
      <header className="topbar">
        <span className="brand">Rays Checkout</span>
        <button
          type="button"
          className="theme-btn"
          onClick={() => setTheme((t) => (t === "dark" ? "light" : "dark"))}
        >
          {theme === "dark" ? "Light mode" : "Dark mode"}
        </button>
      </header>

      <main className="card-shell">
        {route.view === "not_found" && (
          <div className="status-box status-err">
            <h1>Checkout session not found</h1>
            <p>This checkout link is invalid.</p>
          </div>
        )}

        {route.view !== "not_found" && loading && (
          <div className="status-box" aria-live="polite">
            <div className="spinner" aria-hidden="true" />
            <p>Loading checkout session...</p>
          </div>
        )}

        {route.view !== "not_found" && !loading && error && !session && !paymentLink && (
          <div className="status-box status-err" role="alert">
            <h1>{route.view === "payment_link" ? "Unable to load payment link" : "Unable to load session"}</h1>
            <p>{error}</p>
          </div>
        )}

        {route.view === "payment_link" && paymentLink && (
          <section aria-label="Payment link">
            <p className="muted">{paymentLink.merchantDisplayName}</p>
            <h1>{paymentLink.description}</h1>
            <div className="row">
              <span>Amount</span>
              <span>{formatRs(paymentLink.amount)}</span>
            </div>
            {paymentLink.fee > 0 && (
              <div className="row">
                <span>Service fee</span>
                <span>{formatRs(paymentLink.fee)}</span>
              </div>
            )}
            <div className="row row-total">
              <span>Total</span>
              <span>{formatRs(paymentLink.total)}</span>
            </div>
            {paymentLink.expiresAt && (
              <p className="muted">Expires: {new Date(paymentLink.expiresAt).toLocaleString()}</p>
            )}
            {paymentLink.status === "active" ? (
              <button
                type="button"
                className="btn-primary"
                disabled={submitting}
                onClick={startPaymentLink}
              >
                {submitting ? "Starting checkout..." : `Continue to payment (${formatRs(paymentLink.total)})`}
              </button>
            ) : (
              <div className="status-box" role="status">
                <p>{mapLinkStatusLabel(paymentLink.status)}</p>
              </div>
            )}
            {error && (
              <div className="status-box status-err" role="alert">
                <p>{error}</p>
              </div>
            )}
          </section>
        )}

        {route.view === "sandbox" && session && (
          <section aria-label="Sandbox bank page">
            <h1>Sandbox Bank Approval</h1>
            <p className="muted">{session.merchantDisplayName}</p>
            <div className="row row-total">
              <span>Total</span>
              <span>{formatRs(session.total)}</span>
            </div>
            {session.status === "open" ? (
              <div className="btn-row">
                <button
                  type="button"
                  className="btn-primary"
                  disabled={submitting}
                  onClick={() => submitPay("upi", "approve")}
                >
                  Approve
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={submitting}
                  onClick={() => submitPay("upi", "decline")}
                >
                  Decline
                </button>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={submitting}
                  onClick={() => submitPay("upi", "timeout")}
                >
                  Timeout
                </button>
              </div>
            ) : (
              <div className="status-box" aria-live="polite">
                <p>{mapStatusLabel(session.status, session.paymentStatus)}</p>
              </div>
            )}
            {error && (
              <p className="muted" role="alert">
                {error}
              </p>
            )}
          </section>
        )}

        {route.view === "checkout" && session && (
          <div className="grid">
            <section className="summary" aria-label="Order summary">
              <h1 className="merchant-name">{session.merchantDisplayName}</h1>
              {session.clientReference && (
                <p className="muted">Ref: {session.clientReference}</p>
              )}
              <div className="row">
                <span>Amount</span>
                <span>{formatRs(session.amount)}</span>
              </div>
              {session.feePayer === "customer" && (
                <div className="row">
                  <span>Convenience fee (2%)</span>
                  <span>{formatRs(session.fee)}</span>
                </div>
              )}
              <div className="row row-total">
                <span>Total</span>
                <span>{formatRs(session.total)}</span>
              </div>
              <p className="muted">Currency: {session.currency}</p>
            </section>

            <section aria-label="Payment form">
              {session.status === "open" && (
                <>
                  <div className="tabs" role="tablist" aria-label="Payment method">
                    {["card", "upi", "netbanking"].map((m) => (
                      <button
                        key={m}
                        type="button"
                        role="tab"
                        aria-selected={method === m}
                        className={`tab ${method === m ? "tab-active" : ""}`}
                        onClick={() => setMethod(m)}
                      >
                        {m === "card" ? "Card" : m === "upi" ? "UPI" : "Netbanking"}
                      </button>
                    ))}
                  </div>

                  <div className="panel">
                    {method === "card" && (
                      <div className="choice-list" role="radiogroup" aria-label="Test card">
                        <p className="muted">No card numbers needed. Choose a simulated test card:</p>
                        {TEST_CARDS.map((card) => (
                          <label key={card.id} className="choice">
                            <input
                              type="radio"
                              name="test-card"
                              value={card.id}
                              checked={selectedCard === card.id}
                              onChange={() => setSelectedCard(card.id)}
                            />
                            <span>{card.label}</span>
                          </label>
                        ))}
                      </div>
                    )}

                    {method === "upi" && (
                      <div className="qr-wrap">
                        {session.qrDataUrl && (
                          <img
                            className="qr-img"
                            src={session.qrDataUrl}
                            alt="Sandbox bank approval QR code"
                          />
                        )}
                        <p className="muted">Scan with a phone to open the sandbox approval page.</p>
                        <p>
                          Fake UPI handle: <span className="handle">test@rayspay</span>
                        </p>
                      </div>
                    )}

                    {method === "netbanking" && (
                      <div className="choice-list" role="radiogroup" aria-label="Test bank">
                        <p className="muted">Choose a fake bank:</p>
                        {TEST_BANKS.map((bank) => (
                          <label key={bank.id} className="choice">
                            <input
                              type="radio"
                              name="test-bank"
                              value={bank.id}
                              checked={selectedBank === bank.id}
                              onChange={() => setSelectedBank(bank.id)}
                            />
                            <span>{bank.label}</span>
                          </label>
                        ))}
                      </div>
                    )}
                  </div>

                  <div className="select-group">
                    <label htmlFor="sandbox-outcome" className="select-label">
                      Sandbox: choose the test outcome
                    </label>
                    <select
                      id="sandbox-outcome"
                      className="select"
                      value={outcome}
                      onChange={(e) => setOutcome(e.target.value)}
                    >
                      <option value="approve">Approve</option>
                      <option value="decline">Decline</option>
                      <option value="timeout">Timeout</option>
                    </select>
                  </div>

                  {error && (
                    <p className="muted" role="alert">
                      {error}
                    </p>
                  )}

                  <button
                    type="button"
                    className="btn-primary"
                    disabled={submitting}
                    onClick={() => submitPay(method, outcome)}
                  >
                    {submitting ? "Starting payment..." : `Pay ${formatRs(session.total)}`}
                  </button>
                </>
              )}

              {session.status === "processing" && (
                <div className="status-box" aria-live="polite">
                  <div className="spinner" aria-hidden="true" />
                  <h2>{mapStatusLabel(session.status, session.paymentStatus)}</h2>
                  <p className="muted">Payment status: {session.paymentStatus || "created"}</p>
                </div>
              )}

              {session.status === "completed" && (
                <div className="status-box status-ok" aria-live="polite">
                  <h2>Payment completed</h2>
                  <p>Fake payment of {formatRs(session.total)} succeeded.</p>
                  {session.successUrl && (
                    <a className="btn-secondary" href={session.successUrl}>
                      Return to merchant
                    </a>
                  )}
                </div>
              )}

              {(session.status === "failed" || session.status === "expired" || session.status === "cancelled") && (
                <div className="status-box status-err" aria-live="polite">
                  <h2>{mapStatusLabel(session.status, session.paymentStatus)}</h2>
                  {session.failureReason && <p>{session.failureReason}</p>}
                  {session.cancelUrl && (
                    <a className="btn-secondary" href={session.cancelUrl}>
                      Return to merchant
                    </a>
                  )}
                </div>
              )}
            </section>
          </div>
        )}
      </main>
    </div>
  );
}
