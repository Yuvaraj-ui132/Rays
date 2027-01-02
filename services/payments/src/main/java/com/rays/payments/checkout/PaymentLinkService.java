package com.rays.payments.checkout;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.ledger.FeeCalculator;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentLinkService {

    public static final Duration DEFAULT_EXPIRY = Duration.ofDays(7);
    public static final Duration MAX_EXPIRY = Duration.ofDays(365);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PaymentLinkRepository linkRepository;
    private final String checkoutBaseUrl;
    private final int sessionTtlMinutes;
    private final Clock clock = Clock.systemUTC();

    public PaymentLinkService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            PaymentLinkRepository linkRepository,
            PaymentsProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.linkRepository = linkRepository;
        String rawBase = properties.getCheckout().getBaseUrl();
        this.checkoutBaseUrl = (rawBase == null || rawBase.isBlank() ? "http://127.0.0.1:3002" : rawBase.trim())
                .replaceAll("/+$", "");
        this.sessionTtlMinutes = Math.max(1, properties.getCheckout().getSessionTtlMinutes());
    }

    @Transactional
    public PaymentLinkResponse createLink(UUID merchantId, CreateLinkInput input) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = input.expiresAt() != null
                ? input.expiresAt().truncatedTo(ChronoUnit.MICROS)
                : now.plus(DEFAULT_EXPIRY);
        if (!expiresAt.isAfter(now)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "expires_at must be in the future");
        }
        if (expiresAt.isAfter(now.plus(MAX_EXPIRY))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "expires_at cannot be more than 365 days in the future");
        }

        UUID id = UUID.randomUUID();
        String publicId = PaymentLinkPublicIdGenerator.generate();

        jdbcTemplate.update(
                """
                INSERT INTO payment_links (
                    id, merchant_id, public_id, amount_paise, currency, description,
                    fee_payer, status, expires_at, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)
                """,
                id,
                merchantId,
                publicId,
                input.amountPaise(),
                input.currency(),
                input.description(),
                input.feePayer(),
                Timestamp.from(expiresAt),
                Timestamp.from(now),
                Timestamp.from(now)
        );

        return new PaymentLinkResponse(
                id,
                publicId,
                checkoutBaseUrl + "/p/" + publicId,
                input.amountPaise(),
                input.currency(),
                input.description(),
                input.feePayer(),
                "active",
                expiresAt,
                null,
                null,
                now
        );
    }

    @Transactional(readOnly = true)
    public List<PaymentLinkResponse> listLinks(UUID merchantId, int limit) {
        Instant now = Instant.now(clock);
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        return jdbcTemplate.query(
                """
                SELECT pl.id, pl.public_id, pl.amount_paise, pl.currency, pl.description,
                       pl.fee_payer, pl.status, pl.expires_at, pl.deactivated_at,
                       pl.active_checkout_session_id, pl.paid_payment_id, pl.created_at,
                       acs.expires_at AS active_session_expires_at,
                       acs.payment_id AS active_session_payment_id,
                       ap.status AS active_payment_status,
                       (
                           SELECT p2.id
                           FROM checkout_sessions cs2
                           JOIN payments p2 ON p2.id = cs2.payment_id
                           WHERE cs2.payment_link_id = pl.id
                             AND p2.status IN ('authorized', 'captured', 'refunded')
                           ORDER BY p2.created_at DESC
                           LIMIT 1
                       ) AS derived_paid_payment_id
                FROM payment_links pl
                LEFT JOIN checkout_sessions acs ON acs.id = pl.active_checkout_session_id
                LEFT JOIN payments ap ON ap.id = acs.payment_id
                WHERE pl.merchant_id = ?
                ORDER BY pl.created_at DESC, pl.id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> mapMerchantRow(rs, now),
                merchantId,
                safeLimit
        );
    }

    @Transactional(readOnly = true)
    public PaymentLinkResponse getLink(UUID merchantId, UUID linkId) {
        Instant now = Instant.now(clock);
        List<PaymentLinkResponse> rows = jdbcTemplate.query(
                """
                SELECT pl.id, pl.public_id, pl.amount_paise, pl.currency, pl.description,
                       pl.fee_payer, pl.status, pl.expires_at, pl.deactivated_at,
                       pl.active_checkout_session_id, pl.paid_payment_id, pl.created_at,
                       acs.expires_at AS active_session_expires_at,
                       acs.payment_id AS active_session_payment_id,
                       ap.status AS active_payment_status,
                       (
                           SELECT p2.id
                           FROM checkout_sessions cs2
                           JOIN payments p2 ON p2.id = cs2.payment_id
                           WHERE cs2.payment_link_id = pl.id
                             AND p2.status IN ('authorized', 'captured', 'refunded')
                           ORDER BY p2.created_at DESC
                           LIMIT 1
                       ) AS derived_paid_payment_id
                FROM payment_links pl
                LEFT JOIN checkout_sessions acs ON acs.id = pl.active_checkout_session_id
                LEFT JOIN payments ap ON ap.id = acs.payment_id
                WHERE pl.id = ? AND pl.merchant_id = ?
                """,
                (rs, rowNum) -> mapMerchantRow(rs, now),
                linkId,
                merchantId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }
        return rows.getFirst();
    }

    public PaymentLinkResponse deactivateLink(UUID merchantId, UUID linkId) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        DeactivateOutcome outcome = transactionTemplate.execute(status -> {
            PaymentLinkEntity link = linkRepository.findByIdAndMerchantIdForUpdate(linkId, merchantId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found"));

            UUID paidId = findPaidPaymentId(link.getId(), link.getPaidPaymentId());
            if (paidId != null || "paid".equals(link.getStatus())) {
                if (!"paid".equals(link.getStatus()) || link.getPaidPaymentId() == null) {
                    link.setStatus("paid");
                    link.setPaidPaymentId(paidId);
                    link.setUpdatedAt(now);
                    linkRepository.save(link);
                }
                return new DeactivateOutcome(true, null);
            }

            if (!"deactivated".equals(link.getStatus())) {
                link.setStatus("deactivated");
                link.setDeactivatedAt(now);
                link.setUpdatedAt(now);
                linkRepository.save(link);
            }
            return new DeactivateOutcome(false, link.getId());
        });

        if (outcome != null && outcome.alreadyPaid()) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_LINK_ALREADY_PAID",
                    "Cannot deactivate a payment link that has already been paid");
        }
        return getLink(merchantId, linkId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> lookupPublic(String publicId) {
        if (!PaymentLinkPublicIdGenerator.isValidFormat(publicId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }
        Instant now = Instant.now(clock);
        List<PublicLookupRow> rows = jdbcTemplate.query(
                """
                SELECT pl.id, pl.amount_paise, pl.currency, pl.description, pl.fee_payer,
                       pl.status, pl.expires_at, pl.deactivated_at, pl.active_checkout_session_id,
                       pl.paid_payment_id,
                       COALESCE(NULLIF(TRIM(m.display_name), ''), m.name) AS merchant_display_name,
                       m.disabled_at AS merchant_disabled_at,
                       acs.expires_at AS active_session_expires_at,
                       acs.payment_id AS active_session_payment_id,
                       ap.status AS active_payment_status,
                       (
                           SELECT p2.id
                           FROM checkout_sessions cs2
                           JOIN payments p2 ON p2.id = cs2.payment_id
                           WHERE cs2.payment_link_id = pl.id
                             AND p2.status IN ('authorized', 'captured', 'refunded')
                           ORDER BY p2.created_at DESC
                           LIMIT 1
                       ) AS derived_paid_payment_id
                FROM payment_links pl
                JOIN merchants m ON m.id = pl.merchant_id
                LEFT JOIN checkout_sessions acs ON acs.id = pl.active_checkout_session_id
                LEFT JOIN payments ap ON ap.id = acs.payment_id
                WHERE pl.public_id = ?
                """,
                (rs, rowNum) -> {
                    Timestamp disabledTs = rs.getTimestamp("merchant_disabled_at");
                    Timestamp deactivatedTs = rs.getTimestamp("deactivated_at");
                    Timestamp activeExpTs = rs.getTimestamp("active_session_expires_at");
                    return new PublicLookupRow(
                            rs.getLong("amount_paise"),
                            rs.getString("currency").trim(),
                            rs.getString("description"),
                            rs.getString("fee_payer"),
                            rs.getString("status"),
                            rs.getTimestamp("expires_at").toInstant(),
                            deactivatedTs != null,
                            rs.getObject("active_checkout_session_id", UUID.class),
                            rs.getObject("paid_payment_id", UUID.class),
                            rs.getString("merchant_display_name"),
                            disabledTs != null,
                            activeExpTs != null ? activeExpTs.toInstant() : null,
                            rs.getObject("active_session_payment_id", UUID.class),
                            rs.getString("active_payment_status"),
                            rs.getObject("derived_paid_payment_id", UUID.class)
                    );
                },
                publicId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }
        PublicLookupRow row = rows.getFirst();
        if (row.merchantDisabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }

        UUID paidId = row.paidPaymentId() != null ? row.paidPaymentId() : row.derivedPaidPaymentId();
        String effectiveStatus = computeEffectiveStatus(
                row.status(),
                paidId,
                row.deactivated(),
                row.expiresAt(),
                row.activeCheckoutSessionId(),
                row.activeSessionExpiresAt(),
                row.activeSessionPaymentId(),
                row.activePaymentStatus(),
                now
        );

        FeeCalculator.FeeBreakdown breakdown = FeeCalculator.calculateBreakdown(row.amountPaise(), row.feePayer());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", effectiveStatus);
        result.put("amount", breakdown.amountPaise());
        result.put("fee", breakdown.customerFeePaise());
        result.put("total", breakdown.totalPaise());
        result.put("feePayer", breakdown.feePayer());
        result.put("currency", row.currency());
        result.put("description", row.description());
        result.put("merchantDisplayName", row.merchantDisplayName());
        result.put("expiresAt", row.expiresAt());
        return result;
    }

    /**
     * Atomically starts a checkout session linked to this payment link under {@code FOR UPDATE}.
     * Guarantees at most one active/unresolved attempt and at most one successful payment per link.
     * Retries are allowed only after a real failure ({@code payment.status = 'failed'}) or an
     * abandoned expired checkout session with no payment row.
     */
    public Map<String, Object> startCheckoutSessionForLink(String publicId) {
        if (!PaymentLinkPublicIdGenerator.isValidFormat(publicId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
        }
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

        StartOutcome outcome = transactionTemplate.execute(status -> {
            PaymentLinkEntity link = linkRepository.findByPublicIdForUpdate(publicId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found"));

            // Lock order: payment_links (FOR UPDATE) -> checkout_sessions (FOR UPDATE) -> merchants (FOR SHARE)
            UUID paidId = findPaidPaymentId(link.getId(), link.getPaidPaymentId());
            if (paidId != null || "paid".equals(link.getStatus())) {
                if (!"paid".equals(link.getStatus()) || link.getPaidPaymentId() == null) {
                    link.setStatus("paid");
                    link.setPaidPaymentId(paidId);
                    link.setUpdatedAt(now);
                    linkRepository.save(link);
                }
                return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_ALREADY_PAID",
                        "This payment link has already been paid");
            }

            if ("deactivated".equals(link.getStatus()) || link.getDeactivatedAt() != null) {
                return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_DEACTIVATED",
                        "This payment link has been deactivated");
            }

            if (!link.getExpiresAt().isAfter(now)) {
                return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_EXPIRED",
                        "This payment link has expired");
            }

            List<Timestamp> disabledRows = jdbcTemplate.query(
                    "SELECT disabled_at FROM merchants WHERE id = ? FOR SHARE",
                    (rs, rowNum) -> rs.getTimestamp("disabled_at"),
                    link.getMerchantId()
            );
            if (disabledRows.isEmpty() || disabledRows.getFirst() != null) {
                return StartOutcome.error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment link not found");
            }

            UUID activeSessionId = link.getActiveCheckoutSessionId();
            if (activeSessionId != null) {
                List<ActiveSessionState> activeRows = jdbcTemplate.query(
                        """
                        SELECT s.id, s.status, s.expires_at, s.payment_id, p.status AS payment_status
                        FROM checkout_sessions s
                        LEFT JOIN payments p ON p.id = s.payment_id
                        WHERE s.id = ?
                        FOR UPDATE OF s
                        """,
                        (rs, rowNum) -> new ActiveSessionState(
                                rs.getObject("id", UUID.class),
                                rs.getString("status"),
                                rs.getTimestamp("expires_at").toInstant(),
                                rs.getObject("payment_id", UUID.class),
                                rs.getString("payment_status")
                        ),
                        activeSessionId
                );
                if (!activeRows.isEmpty()) {
                    ActiveSessionState active = activeRows.getFirst();
                    String pStatus = active.paymentStatus();
                    if (active.paymentId() != null) {
                        if ("authorized".equals(pStatus) || "captured".equals(pStatus) || "refunded".equals(pStatus)) {
                            link.setStatus("paid");
                            link.setPaidPaymentId(active.paymentId());
                            link.setUpdatedAt(now);
                            linkRepository.save(link);
                            return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_ALREADY_PAID",
                                    "This payment link has already been paid");
                        }
                        if (!"failed".equals(pStatus)) {
                            // Payment exists and is still created / unresolved / needs_review: block new attempt.
                            return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_ATTEMPT_IN_PROGRESS",
                                    "A payment attempt is already in progress for this link");
                        }
                        // Real failure: allow retry below by creating a fresh checkout session.
                    } else {
                        if ("open".equals(active.status()) && active.expiresAt().isAfter(now)) {
                            return StartOutcome.error(HttpStatus.CONFLICT, "PAYMENT_LINK_ATTEMPT_IN_PROGRESS",
                                    "A checkout session is already open for this link");
                        }
                        if ("open".equals(active.status()) && !active.expiresAt().isAfter(now)) {
                            jdbcTemplate.update(
                                    "UPDATE checkout_sessions SET status = 'expired', updated_at = ? WHERE id = ?",
                                    Timestamp.from(now), active.id()
                            );
                        }
                    }
                }
            }

            UUID sessionId = UUID.randomUUID();
            String token = CheckoutTokenGenerator.generateToken();
            String tokenHash = CheckoutTokenGenerator.hashToken(token);
            Instant sessionExpiresAt = now.plusSeconds(sessionTtlMinutes * 60L);
            if (sessionExpiresAt.isAfter(link.getExpiresAt())) {
                sessionExpiresAt = link.getExpiresAt();
            }

            jdbcTemplate.update(
                    """
                    INSERT INTO checkout_sessions (
                        id, merchant_id, payment_link_id, amount_paise, currency, status, token_hash,
                        expires_at, fee_payer, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, 'open', ?, ?, ?, ?, ?)
                    """,
                    sessionId,
                    link.getMerchantId(),
                    link.getId(),
                    link.getAmountPaise(),
                    link.getCurrency().trim(),
                    tokenHash,
                    Timestamp.from(sessionExpiresAt),
                    link.getFeePayer(),
                    Timestamp.from(now),
                    Timestamp.from(now)
            );

            link.setActiveCheckoutSessionId(sessionId);
            link.setUpdatedAt(now);
            linkRepository.save(link);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("token", token);
            result.put("url", checkoutBaseUrl + "/c/" + token);
            result.put("expiresAt", sessionExpiresAt);
            return StartOutcome.success(result);
        });

        if (outcome == null) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                    "Could not start payment link checkout");
        }
        if (outcome.errorStatus() != null) {
            throw new ApiException(outcome.errorStatus(), outcome.errorCode(), outcome.errorMessage());
        }
        return outcome.payload();
    }

    private UUID findPaidPaymentId(UUID linkId, UUID existingPaidId) {
        if (existingPaidId != null) {
            return existingPaidId;
        }
        List<UUID> paid = jdbcTemplate.query(
                """
                SELECT p.id
                FROM checkout_sessions cs
                JOIN payments p ON p.id = cs.payment_id
                WHERE cs.payment_link_id = ?
                  AND p.status IN ('authorized', 'captured', 'refunded')
                ORDER BY p.created_at DESC
                LIMIT 1
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                linkId
        );
        return paid.isEmpty() ? null : paid.getFirst();
    }

    private PaymentLinkResponse mapMerchantRow(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Timestamp deactivatedTs = rs.getTimestamp("deactivated_at");
        Timestamp activeExpTs = rs.getTimestamp("active_session_expires_at");
        UUID paidId = rs.getObject("paid_payment_id", UUID.class);
        UUID derivedPaidId = rs.getObject("derived_paid_payment_id", UUID.class);
        UUID effectivePaidId = paidId != null ? paidId : derivedPaidId;
        Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
        String publicId = rs.getString("public_id");
        String effectiveStatus = computeEffectiveStatus(
                rs.getString("status"),
                effectivePaidId,
                deactivatedTs != null,
                expiresAt,
                rs.getObject("active_checkout_session_id", UUID.class),
                activeExpTs != null ? activeExpTs.toInstant() : null,
                rs.getObject("active_session_payment_id", UUID.class),
                rs.getString("active_payment_status"),
                now
        );
        return new PaymentLinkResponse(
                rs.getObject("id", UUID.class),
                publicId,
                checkoutBaseUrl + "/p/" + publicId,
                rs.getLong("amount_paise"),
                rs.getString("currency").trim(),
                rs.getString("description"),
                rs.getString("fee_payer"),
                effectiveStatus,
                expiresAt,
                deactivatedTs != null ? deactivatedTs.toInstant() : null,
                effectivePaidId,
                rs.getTimestamp("created_at").toInstant()
        );
    }

    static String computeEffectiveStatus(
            String storedStatus,
            UUID paidPaymentId,
            boolean deactivated,
            Instant expiresAt,
            UUID activeSessionId,
            Instant activeSessionExpiresAt,
            UUID activeSessionPaymentId,
            String activePaymentStatus,
            Instant now) {
        if ("paid".equals(storedStatus) || paidPaymentId != null) {
            return "paid";
        }
        if ("deactivated".equals(storedStatus) || deactivated) {
            return "deactivated";
        }
        if (!expiresAt.isAfter(now)) {
            return "expired";
        }
        if (activeSessionId != null) {
            if (activeSessionPaymentId != null) {
                if ("authorized".equals(activePaymentStatus)
                        || "captured".equals(activePaymentStatus)
                        || "refunded".equals(activePaymentStatus)) {
                    return "paid";
                }
                if (!"failed".equals(activePaymentStatus)) {
                    return "payment_pending";
                }
                return "active";
            }
            if (activeSessionExpiresAt != null && activeSessionExpiresAt.isAfter(now)) {
                return "payment_pending";
            }
        }
        return "active";
    }

    public record CreateLinkInput(
            long amountPaise,
            String currency,
            String description,
            String feePayer,
            Instant expiresAt
    ) {
    }

    public record PaymentLinkResponse(
            UUID id,
            String public_id,
            String url,
            long amount,
            String currency,
            String description,
            String fee_payer,
            String status,
            Instant expires_at,
            Instant deactivated_at,
            UUID paid_payment_id,
            Instant created_at
    ) {
    }

    private record DeactivateOutcome(boolean alreadyPaid, UUID id) {
    }

    private record ActiveSessionState(
            UUID id,
            String status,
            Instant expiresAt,
            UUID paymentId,
            String paymentStatus
    ) {
    }

    private record PublicLookupRow(
            long amountPaise,
            String currency,
            String description,
            String feePayer,
            String status,
            Instant expiresAt,
            boolean deactivated,
            UUID activeCheckoutSessionId,
            UUID paidPaymentId,
            String merchantDisplayName,
            boolean merchantDisabled,
            Instant activeSessionExpiresAt,
            UUID activeSessionPaymentId,
            String activePaymentStatus,
            UUID derivedPaidPaymentId
    ) {
    }

    private record StartOutcome(
            Map<String, Object> payload,
            HttpStatus errorStatus,
            String errorCode,
            String errorMessage
    ) {
        static StartOutcome success(Map<String, Object> payload) {
            return new StartOutcome(payload, null, null, null);
        }

        static StartOutcome error(HttpStatus status, String code, String message) {
            return new StartOutcome(null, status, code, message);
        }
    }
}
