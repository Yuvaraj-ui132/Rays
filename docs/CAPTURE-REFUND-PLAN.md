# Capture, Auto-Capture, and Refund Non-Transactional Plan (PR 2)

> **Status:** Implementing in PR 2 (updated before coding).
> **Scope:** `PaymentApiService.capturePayment`, `PaymentApiService.autoCapturePayment`, `ProcessorEventService` auto-capture enqueue, `PaymentApiService.refundPayment`, `LedgerOpService`, `LedgerOpWorker`, `AdminLedgerOpController`, and Flyway `V9__ledger_ops.sql`.
> **No LedgerGuard changes:** Does **not** add or call any `by-reference` lookup endpoints.
> **Test mode only:** Fake money; never use real card or bank data.

## 1. Goal

Move all LedgerGuard HTTP calls for capture, auto-capture, and refund strictly **outside** database transactions so slow or stalled LedgerGuard requests never hold PostgreSQL connections or row locks `idle in transaction`, while guaranteeing **at most one journal per capture and per refund**.

## 2. Verified LedgerGuard Facts (Unchanged)

- `idempotency_keys` in LedgerGuard has **no automatic expiry / TTL** (`IdempotencyKeyEntity.java`, `V1__init_double_entry_ledger.sql`, `ADR-0002`); rows persist until manual archival.
- `journal_entries.reference_id` is permanently `UNIQUE` (`capture:<paymentId>`).
- `journal_reversal_requests` enforces at most one `PENDING` request per `journal_entry_id` (`V15`).
- `POST /api/v1/reversal-requests/{requestId}/approve` hashes `Map.of("requestId", requestId)` as its idempotency payload — checkpointing `reversal_request_id` guarantees every retry approves the exact same request.
- No `by-reference` lookup endpoints are added in LedgerGuard or called by Rays.

## 3. Schema (`V9__ledger_ops.sql`)

Keeps the 5 public `payments.status` values (`created`, `authorized`, `captured`, `failed`, `refunded`) unchanged. Adds `ledger_ops`:

| Column | Type | Purpose |
| --- | --- | --- |
| `id` | `UUID PK` | Operation ID |
| `payment_id` | `UUID NOT NULL REFERENCES payments(id)` | Target payment |
| `idempotency_key_row_id` | `UUID` | Optional link to `idempotency_keys.id` (null for auto-capture); enables PR #17 `in_progress_until` crash-window resume |
| `op_type` | `VARCHAR(16)` | `'CAPTURE'` or `'REFUND'` |
| `status` | `VARCHAR(20)` | `'PENDING'`, `'COMPLETED'`, `'FAILED'`, `'NEEDS_REVIEW'`, or `'CLOSED'` (`V10`) |
| `actor`, `reason` | `VARCHAR(128)`, `VARCHAR(500)` | Saved at claim time |
| `ledger_idempotency_key` | `VARCHAR(128) NOT NULL` | `capture:<paymentId>` or `refund:<paymentId>`, saved at claim time |
| `amount_paise`, `fee_paise`, `total_paise`, `net_to_merchant_paise` | `BIGINT NOT NULL` | Snapshot saved at claim time — retries **always** send these exact saved values even if fee rules change |
| `fee_payer`, `currency` | `VARCHAR(16)`, `CHAR(3)` | Snapshot saved at claim time |
| `clearing_account_id`, `merchant_account_id`, `fees_account_id` | `UUID` | Saved before posting capture journal (null for refund) |
| `capture_journal_id` | `UUID` | Saved at claim time for refund |
| `reversal_request_id` | `UUID` | Checkpointed immediately after LedgerGuard step 1 returns `201` (or recovered `409 PENDING`) |
| `ledger_journal_id` | `UUID` | Saved after LedgerGuard commits |
| `retry_count`, `max_attempts` | `INT` | Attempt counter and max attempts before `NEEDS_REVIEW` |
| `next_attempt_at` | `TIMESTAMPTZ` | Honours `Retry-After` (integer seconds or HTTP-date) when present, else exponential backoff with jitter |
| `locked_by`, `locked_until` | `VARCHAR(128)`, `TIMESTAMPTZ` | Lease owner & expiry with linearizable renewal before each remaining batch item |
| `last_error` | `VARCHAR(255)` | Sanitized error code (never tokens or bodies) |
| `created_at`, `updated_at` | `TIMESTAMPTZ` | Audit timestamps |

Partial unique index:
- `uq_ledger_ops_payment_blocking ON ledger_ops (payment_id) WHERE status IN ('PENDING', 'NEEDS_REVIEW')`
  — ensures at most one active or unresolved operation per payment. **`NEEDS_REVIEW` blocks any new capture/refund operation on that payment.**

## 4. State Transitions & Error Policy

| Condition | Action | Next `ledger_ops.status` |
| --- | --- | --- |
| `201 Created` (or recovered existing `APPROVED` reversal) | Finalize in fenced TX 2 (`WHERE locked_by = ?`), update `payments`, `outbox_events`, `idempotency_keys` | `COMPLETED` |
| `429`, `408`, `5xx`, timeout, IO error, interrupted (`retry_count < max_attempts`) | Release lease, schedule `next_attempt_at` (honouring `Retry-After` when present, else backoff with jitter), log warning | `PENDING` (API returns `503`; **may complete later**) |
| Unknown outcome (`429`/`408`/`5xx`/timeout/IO) when `retry_count >= max_attempts` | **Never mark `FAILED`.** Log `WARN`, keep blocking new ops on this payment, expose in admin list | `NEEDS_REVIEW` |
| Unexpected `409` (capture `409`, unresolved refund `409`, unresolved account `409`) | Log `WARN`, keep blocking new ops on this payment | `NEEDS_REVIEW` |
| Permanent `4xx` (non-`408`/`429`/`409`) **after** `reversal_request_id` exists | Log `WARN`, keep blocking new ops on this payment | `NEEDS_REVIEW` |
| Non-ledger-call failure (final DB write, account creation, or response parsing) | Count attempt, apply exponential backoff with jitter, release lease; move to `NEEDS_REVIEW` at `max_attempts` (**never `FAILED`**). If the DB itself is unavailable while recording failure, leave the lease so lease expiry recovers the op | `PENDING` or `NEEDS_REVIEW` |
| Permanent `4xx` (non-`408`/`429`/`409`) **before** any journal or reversal request exists | Safe rejection; delete uncommitted `idempotency_keys` row | `FAILED` |

## 5. Admin Inspection & Retry (`X-Admin-Token`, audited)

- `GET /v1/admin/ledger-ops?status=NEEDS_REVIEW&limit=50` — lists ops (default `NEEDS_REVIEW`, safe metadata only; never secrets/tokens).
- `POST /v1/admin/ledger-ops/{id}/retry` — transitions `NEEDS_REVIEW` → `PENDING` (`retry_count = 0`, `next_attempt_at = NOW()`, clears lease) and writes `ledger_op.retried` to `admin_audit_log`.
- `POST /v1/admin/ledger-ops/{id}/close` — body `{ "reason": "..." }` (required, non-blank, max 500 chars). Atomically transitions `NEEDS_REVIEW` → `CLOSED` (recording `closed_at`, `closed_by`, `close_reason` and writing `ledger_op.closed` to `admin_audit_log`). Unblocks `uq_ledger_ops_payment_blocking` without calling LedgerGuard or mutating `payments.status`; operators must verify LedgerGuard state before closing. Replaying the closed op's original `Idempotency-Key` returns `409 LEDGER_OP_CLOSED`.

## 6. Idempotency & Crash-Window Semantics

- Manual `capture` and `refund` reserve `idempotency_keys` with `in_progress_until` (PR #17 logic) and store `idempotency_key_row_id` on `ledger_ops`.
- Different payload hash always returns `422 IDEMPOTENCY_KEY_REUSED` (even while in progress or after lease expiry).
- Same key + same hash while lease is active returns `409 IDEMPOTENCY_IN_PROGRESS`.
- Same key + same hash after lease expiry (`resumed = true`) inspects `ledger_ops WHERE idempotency_key_row_id = ?`: replays `200`/`201` if `COMPLETED`, reclaims expired `PENDING`, returns `409 LEDGER_OP_NEEDS_REVIEW` if `NEEDS_REVIEW`, or returns `409 IDEMPOTENCY_IN_PROGRESS` if still leased.
- Synchronous `capture`/`refund` calls that hit a retryable failure (`429`, `408`, `5xx`, timeout, IO) return **`503 PAYMENT_LEDGER_UNAVAILABLE`**, keep `ledger_ops` `PENDING`, and **may still complete later** via `LedgerOpWorker` (and retrying with the same `Idempotency-Key` completes or replays the same single journal).
- **Auto-capture:** `ProcessorEventService` enqueues a `PENDING CAPTURE` row into `ledger_ops` inside the **same transaction** that commits `authorized` (no synchronous HTTP in `afterCommit`). `LedgerOpWorker` resolves accounts (if needed), saves the immutable snapshot, and posts/finalizes outside any DB TX.

## 7. Verification List

1. Pool size `2` + slow LedgerGuard stub (`2.2s`): `0` `idle in transaction` during capture, auto-capture, and refund; unrelated `GET /v1/payments` returns `200`.
2. Concurrent captures (8 threads, different keys): `1` journal posted, `1` winner `200`, `7` get `409`.
3. Same `Idempotency-Key` replay while LedgerGuard is paused: `409 IDEMPOTENCY_IN_PROGRESS`; after completion, replays `200`/`201`.
4. Idempotency crash-window resume (`in_progress_until` expired): same hash resumes/replays cleanly; different hash returns `422`.
5. Crash at each step: before journal post, after journal post before TX 2 commit, between refund step 1 and step 2 (reuses checkpointed `reversal_request_id`), after refund approval before TX 2 commit.
6. Capture racing refund: refund before capture TX 2 returns `409`, never calls reversal, never corrupts state.
7. `429` with `Retry-After` (seconds and HTTP-date) and `408` retried honouring `Retry-After`.
8. Snapshot immutability: fee/amount rules altered between retries (DB `payments.amount_paise` / `fee_payer` mutated directly after claim) — retry still sends the exact saved `ledger_ops` snapshot!
9. Max attempts exhausted on unknown outcome → `NEEDS_REVIEW` (never `FAILED`), blocks new capture/refund, visible in `GET /v1/admin/ledger-ops`, retryable via `POST /v1/admin/ledger-ops/{id}/retry`.
10. Unexpected `409` on capture and permanent `4xx` after `reversal_request_id` exists → `NEEDS_REVIEW`.
11. Two workers + slow full batch: linearizable lease renewal prevents stolen rows and duplicate calls.
12. Upgrade test from `v0.5.0` schema (`V1`–`V8`) with payments already captured by `v0.5.0`, migrating to `V9` and refunding those existing captured payments cleanly.
13. One journal per capture and one reversal per refund verified directly against LedgerGuard.
