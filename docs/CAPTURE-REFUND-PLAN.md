# Capture, Auto-Capture, and Refund Non-Transactional Plan (PR 2 — PLAN ONLY)

> **Status:** Design plan only — **no code changes in PR 1**.
> **Scope:** `PaymentApiService.capturePayment`, `PaymentApiService.autoCapturePayment`, `ProcessorEventService` auto-capture trigger, and `PaymentApiService.refundPayment`.
> **Test mode only:** Fake money; never use real card or bank data.

## 1. Current Problem (Why PR 2 Exists)

All three ledger money-movement paths still hold a PostgreSQL connection **and** a `payments` row lock (`SELECT ... FOR UPDATE`) during outbound HTTP calls to LedgerGuard (`connect 2s`, `read 5s`, and refund makes **2 sequential calls** — `reversal-requests` + `approve` — plus paginated fallback scans):

| Path | HTTP Calls Held Inside TX | Max Connection Hold |
| --- | --- | --- |
| `PaymentApiService.capturePayment` | `createAccount` / `findAccountByCode` (lazy merchant account) + `POST /api/v1/journals` | Up to multiple `5s` timeouts |
| `PaymentApiService.autoCapturePayment` | Same as manual capture (`REQUIRES_NEW` after commit of callback) | Same |
| `PaymentApiService.refundPayment` | `POST /api/v1/journals/{id}/reversal-requests` + `POST /api/v1/reversal-requests/{reqId}/approve` (+ paginated `GET` fallbacks on `409`) | Multiple `5s` timeouts |

With default pool size `16`, a slow or stalled LedgerGuard stalls every unrelated API request.

## 2. Verified LedgerGuard Facts (Checked Against `Yuvaraj-ui132/Ledgerguard`)

Inspected directly in LedgerGuard source:
- **`idempotency_keys` has NO expiry and NO cleanup job** (`src/main/java/com/ledgerguard/ingestion/IdempotencyKeyEntity.java`, `IdempotencyKeyRepository.java`, `V1__init_double_entry_ledger.sql`): columns are `(idempotency_key PK, request_hash, response_status, response_body, created_at)` only. `ADR-0002` explicitly notes rows are permanent until manual archival.
- **Canonical payload check** (`IdempotentIngestionService.java`): `INSERT ... ON CONFLICT DO NOTHING` + `SELECT ... FOR UPDATE` + SHA-256 hash check. Same key + same payload replays stored `201` + `journalEntryId`. Same key + different payload returns `409 Conflict`.
- **Permanent journal uniqueness** (`V1__init_double_entry_ledger.sql`): `journal_entries.reference_id` is `UNIQUE`. Rays sets `referenceId = "capture:" + paymentId`.
- **Two-step reversal uniqueness** (`V15__add_journal_reversal_requests.sql`, `LedgerService.java`):
  - Partial unique index `uq_journal_reversal_requests_pending_journal` allows **at most one `PENDING` reversal request** per `journal_entry_id`.
  - `approveReversal` builds a deterministic reversal `reference_id` from `(originalJournalId, idempotencyKey)` where Rays uses `idempotencyKey = "refund:" + paymentId`.
  - `POST /api/v1/reversal-requests/{requestId}/approve` passes `Map.of("requestId", requestId)` as its idempotency payload — so reusing the same `requestId` is critical on retry.
- **Gaps / risks to address before or alongside PR 2:**
  1. `JournalController` only exposes paginated `GET /api/v1/journals?page=&size=` (no direct lookup by `referenceId`). If LedgerGuard's `idempotency_keys` were **ever manually purged/archived**, re-sending `POST /api/v1/journals` with `capture:<paymentId>` would return `409 Conflict` instead of replaying `201`, and `LedgerClient.postCaptureJournal` currently maps `409` to `502 PAYMENT_LEDGER_REJECTED` without recovering the existing journal ID.
  2. `LedgerClient.findReversalRequestByJournal` and `findAccountByCode` cap pagination at `100` pages (`10,000` rows). Past that, recovery scans miss older rows.
  3. **Recommended small LedgerGuard prerequisite:** add `GET /api/v1/journals/by-reference/{referenceId}` and `GET /api/v1/journals/{journalId}/reversal-requests` so Rays recovery is `O(1)` even after manual `idempotency_keys` archival.

## 3. Proposed State & Table Design (PR 2 Migration)

Add two transitional states **or** separate durable operation columns on `payments` (keeping `payments.status` strictly in the 5 public states `created`, `authorized`, `captured`, `failed`, `refunded` avoids breaking external clients, Flyway `V1` CHECK triggers, and Hookmend event schemas!):

**Recommended:** Keep the 5 public `payments.status` values unchanged and add a dedicated `ledger_ops` table (one active op per `(payment_id, op_type)`):

- `id UUID PRIMARY KEY`
- `payment_id UUID NOT NULL REFERENCES payments(id)`
- `op_type VARCHAR(16) NOT NULL CHECK (op_type IN ('CAPTURE', 'REFUND'))`
- `status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED'))`
- `actor VARCHAR(128) NOT NULL`
- `reason VARCHAR(500) NOT NULL`
- `merchant_account_id UUID` (saved before posting capture journal)
- `reversal_request_id UUID` (saved immediately after LedgerGuard step 1 returns `201`, so retries skip step 1 and approve the exact same `requestId`)
- `ledger_journal_id UUID` (saved immediately after LedgerGuard commits!)
- `retry_count INT NOT NULL DEFAULT 0`
- `next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `locked_by VARCHAR(128)`, `locked_until TIMESTAMPTZ`
- `last_error VARCHAR(255)`
- `created_at`, `updated_at`
- Partial unique index: `UNIQUE (payment_id) WHERE status = 'PENDING'` (**at most one in-flight ledger operation per payment!**)

Also ensure `merchants.ledger_account_id` is persisted in its own short TX **before** posting the capture journal so account creation never runs inside the journal-posting TX.

## 4. Phase-by-Phase Flow

### A. Capture (`POST /v1/payments/{id}/capture`)
1. **Short TX 1 (reserve + claim, zero HTTP):**
   - `IdempotencyHelper.reserveOrReplay` (if completed replay -> return stored `200`).
   - Lock `payments` row (`FOR UPDATE`).
   - Verify `status == AUTHORIZED` (else `409 INVALID_PAYMENT_STATE`).
   - Check `ledger_ops` for `payment_id`:
     - If a `PENDING` `CAPTURE` op exists with an active lease -> return `409 CAPTURE_IN_PROGRESS` with `Retry-After: 1` (and delete uncommitted idempotency key for a *different* key; keep original key in-progress).
     - If a `PENDING` `CAPTURE` op exists with expired lease -> reclaim with new `leaseOwner`.
     - Otherwise insert `PENDING` `CAPTURE` op with `leaseOwner` and `locked_until = now + leaseMs`.
   - Commit TX 1!
2. **Outside TX (zero DB connection held):**
   - Ensure global and merchant ledger accounts (save `merchants.ledger_account_id` in a tiny TX if newly created).
   - Call `POST /api/v1/journals` with `Idempotency-Key: capture:<paymentId>` and `referenceId: capture:<paymentId>`.
   - **If `201`:** proceed to TX 2 with returned `captureJournalId`.
   - **If `409` (e.g., manual key archival in LedgerGuard):** call `GET /api/v1/journals/by-reference/capture:<paymentId>` (PR 2 prerequisite) to recover the committed `journalEntryId` and proceed to TX 2!
   - **If timeout / IO / `5xx`:** do **not** assume failure! Leave `ledger_ops` `PENDING` with lease released + backoff so `LedgerOpReconciler` replays the exact same `capture:<paymentId>` key (LedgerGuard returns the exact same journal if it committed, or posts it once if it did not). Return `503` (or `202` if async UX is preferred — keeping `503` preserves current API contract).
   - **If permanent `4xx` (non-`409`):** mark `ledger_ops` `FAILED`, delete uncommitted `idempotency_keys` row, return `502 PAYMENT_LEDGER_REJECTED`.
3. **Short TX 2 (finalize, fenced by `locked_by`):**
   - Lock `payments` row (`FOR UPDATE`).
   - Verify `ledger_ops.locked_by == leaseOwner`.
   - Set `ledger_capture_journal_id = captureJournalId`, transition `authorized -> captured` via `PaymentStateMachine`, close linked open `checkout_sessions`, emit `payment.captured` outbox row, mark `ledger_ops` `COMPLETED`, store `200 CaptureResponse` in `idempotency_keys`.

### B. Auto-Capture (`ProcessorEventService` -> `autoCapturePayment`)
- Keep `ProcessorEventService.handleEvent` committing `authorized` + `processor_events` + `outbox_events` **first**.
- **Important improvement over current synchronous `afterCommit`:** instead of invoking HTTP directly on the simulator callback thread in `afterCommit`, insert the `PENDING CAPTURE` row in `ledger_ops` inside the **same** transaction that transitions the payment to `authorized`!
- A background `LedgerOpWorker` (lease-based, same pattern as `OutboxRelay` and `AuthDispatchWorker`) picks up `PENDING CAPTURE` rows and runs Phases 2–3 outside any DB transaction!
- **Benefit:** simulator callbacks return in ~2 ms with zero HTTP coupling; crashes right after `authorized` commits **never** lose auto-capture!

### C. Refund (`POST /v1/payments/{id}/refunds`)
1. **Short TX 1 (reserve + claim, zero HTTP):**
   - `IdempotencyHelper.reserveOrReplay`.
   - Lock `payments` row (`FOR UPDATE`).
   - Verify `status == CAPTURED` and `ledger_capture_journal_id != null` (else `409 INVALID_PAYMENT_STATE`).
   - Insert/reclaim `PENDING REFUND` op in `ledger_ops` (enforced by partial unique index `WHERE status = 'PENDING'`).
   - Commit TX 1!
2. **Outside TX (two checkpointed steps):**
   - **Step 2a (Request Reversal):** if `op.reversal_request_id == null`, call `POST /api/v1/journals/{captureJournalId}/reversal-requests` (`reason: refund:<paymentId>`). Recover `PENDING`/`APPROVED` on `409`. **Checkpoint `reversal_request_id` in a tiny TX immediately** so retries never skip or change `requestId`.
   - **Step 2b (Approve Reversal):** call `POST /api/v1/reversal-requests/{reversalRequestId}/approve` with `Idempotency-Key: refund:<paymentId>`. Recover existing `APPROVED` reversal journal on `409`.
   - On timeout / IO / `5xx`: release lease + schedule backoff for `LedgerOpReconciler` (exact same `reversalRequestId` and `refund:<paymentId>` key!).
3. **Short TX 2 (finalize, fenced by `locked_by`):**
   - Lock `payments` row (`FOR UPDATE`), verify `ledger_ops.locked_by == leaseOwner`.
   - Set `ledger_refund_journal_id`, transition `captured -> refunded`, emit `payment.refunded` outbox row, mark `ledger_ops` `COMPLETED`, store `201 RefundResponse` in `idempotency_keys`.

## 5. Edge-Case Matrix

| Scenario | Behavior |
| --- | --- |
| **Concurrent `capture` requests (different keys)** | Partial unique index `ledger_ops(payment_id) WHERE status = 'PENDING'` lets only one win TX 1; the loser gets `409 CAPTURE_IN_PROGRESS` (before commit) or `409 INVALID_PAYMENT_STATE` (after commit). LedgerGuard receives at most one posting (`capture:<paymentId>`). |
| **Idempotency key replay while HTTP is in progress** | `idempotency_keys` row exists with `response_status IS NULL` → returns `409 IDEMPOTENCY_IN_PROGRESS` with `Retry-After: 1`. (If the original worker crashes, the lease expires, `LedgerOpReconciler` completes the op and populates `idempotency_keys` if linked, so the next retry replays `200`/`201`.) |
| **Crash BEFORE LedgerGuard posts** | `ledger_ops` stays `PENDING`, lease expires, `LedgerOpReconciler` claims it and posts `capture:<paymentId>` / `refund:<paymentId>` once. Payment never gets stuck in `authorized` or half-refunded. |
| **Crash AFTER LedgerGuard posts, BEFORE Rays TX 2 commits** | `ledger_ops` stays `PENDING`, lease expires, `LedgerOpReconciler` replays exact same `Idempotency-Key` (`capture:<paymentId>` or `refund:<paymentId>`). LedgerGuard replays the stored `201` + existing `journalEntryId`; TX 2 commits Rays state with **zero double posting**. |
| **LedgerGuard idempotency key expiry / manual archival** | LedgerGuard has **no automatic expiry** today (`V1` has no `expires_at`). If keys are ever manually archived, `journal_entries.reference_id` uniqueness returns `409`; PR 2 recovers via `GET /api/v1/journals/by-reference/{ref}` (capture) or `GET /api/v1/journals/{id}/reversal-requests` (refund). |
| **Capture racing refund** | Refund requires `payments.status == 'captured'`, which only becomes true in Capture's TX 2 (after LedgerGuard posted capture). While capture is `PENDING`, refund fails `409 INVALID_PAYMENT_STATE` (and cannot even acquire `ledger_ops`'s unique `PENDING` slot). Once Capture commits `captured`, Refund proceeds cleanly. Reverse order is impossible (`captured -> refunded` is enforced by both `PaymentStateMachine` and `trg_enforce_payment_status_transition`). |
| **Stale lease owner finishing late** | TX 2 checks `WHERE id = ? AND status = 'PENDING' AND locked_by = ?` — updates `0` rows and aborts without overwriting the newer owner's result. |

## 6. Verification Plan for PR 2 (Tests to Add Before Merging)

1. Pool-size `2` + slow LedgerGuard stub (`2.2s`): `pg_stat_activity` reports `0` `idle in transaction` during capture, auto-capture, and refund; unrelated `GET /v1/payments` returns `200`.
2. Concurrent captures (8 threads, different keys): exactly 1 LedgerGuard journal posted, 1 winner `200`, 7 get `409`.
3. Same `Idempotency-Key` replay while LedgerGuard call is paused: returns `409 IDEMPOTENCY_IN_PROGRESS`; after completion, replays stored `200`/`201`.
4. Crash-after-ledger-commit (simulated trigger throwing in TX 2): lease expiry -> reconciler replays same key -> LedgerGuard returns original journal -> single posting, final state `captured`/`refunded`.
5. Crash between refund Step 2a and Step 2b: reconciler reuses checkpointed `reversal_request_id` without creating a second reversal request.
6. Capture racing refund: refund before Capture TX 2 returns `409`, never calls LedgerGuard reversal, never corrupts state.
7. Manual-archive simulation (`409` on `POST /api/v1/journals` with existing `referenceId`): recovers existing journal ID via lookup endpoint.
