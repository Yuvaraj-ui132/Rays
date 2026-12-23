package com.rayspay.payments.processor;

import com.rayspay.payments.api.PaymentApiService;
import com.rayspay.payments.common.ApiException;
import com.rayspay.payments.domain.PaymentEntity;
import com.rayspay.payments.domain.PaymentRepository;
import com.rayspay.payments.domain.PaymentStateMachine;
import com.rayspay.payments.domain.PaymentStatus;
import com.rayspay.payments.ledger.FeeCalculator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Applies deduplicated processor authorization callbacks to payments inside one transaction.
 */
@Service
public class ProcessorEventService {

    private static final Logger log = LoggerFactory.getLogger(ProcessorEventService.class);

    private final JdbcTemplate jdbcTemplate;
    private final PaymentRepository paymentRepository;
    private final PaymentStateMachine paymentStateMachine;
    private final PaymentApiService paymentApiService;
    private final ObjectMapper objectMapper;
    private final Clock clock = Clock.systemUTC();

    public ProcessorEventService(
            JdbcTemplate jdbcTemplate,
            PaymentRepository paymentRepository,
            PaymentStateMachine paymentStateMachine,
            PaymentApiService paymentApiService,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.paymentRepository = paymentRepository;
        this.paymentStateMachine = paymentStateMachine;
        this.paymentApiService = paymentApiService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public ProcessorEventResult handleEvent(ProcessorEventInput input) {
        // Check for existing processed event first (and serialize duplicate deliveries).
        List<StoredEvent> existing = jdbcTemplate.query(
                """
                SELECT response_status, response_body::text AS response_body_text
                FROM processor_events
                WHERE event_id = ?
                """,
                (rs, rowNum) -> new StoredEvent(
                        rs.getInt("response_status"),
                        rs.getString("response_body_text")
                ),
                input.eventId()
        );
        if (!existing.isEmpty()) {
            return new ProcessorEventResult(existing.getFirst().status(), existing.getFirst().bodyJson(), true);
        }

        // Lock payment row consistently before recording processor_events to prevent deadlocks
        // and ensure unknown payment IDs return 404 without inserting orphan dedup rows.
        PaymentEntity payment = paymentRepository.findByIdForUpdate(input.paymentId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Payment not found"));

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        String resultLabel;
        String responseJson;
        if (payment.getStatus() != PaymentStatus.CREATED) {
            resultLabel = "ignored";
            responseJson = objectMapper.writeValueAsString(Map.of("result", resultLabel));
        } else {
            boolean succeeded = "authorization_succeeded".equals(input.type());
            PaymentStatus targetStatus = succeeded ? PaymentStatus.AUTHORIZED : PaymentStatus.FAILED;
            String outboxEventType = succeeded ? "payment.authorized" : "payment.failed";
            String transitionReason = input.reason() != null && !input.reason().isBlank()
                    ? input.reason()
                    : (succeeded ? "Authorization succeeded" : "Authorization failed");

            paymentStateMachine.transition(payment, targetStatus, "processor", transitionReason);

            if (!succeeded) {
                jdbcTemplate.update(
                        """
                        UPDATE checkout_sessions
                        SET status = 'completed', updated_at = ?
                        WHERE payment_id = ? AND status = 'open'
                        """,
                        Timestamp.from(now),
                        payment.getId()
                );
            }

            FeeCalculator.FeeBreakdown breakdown =
                    FeeCalculator.calculateBreakdown(payment.getAmountPaise(), payment.getFeePayer());
            UUID outboxEventId = UUID.randomUUID();
            Map<String, Object> outboxPayload = new LinkedHashMap<>();
            outboxPayload.put("eventId", outboxEventId);
            outboxPayload.put("processorEventId", input.eventId());
            outboxPayload.put("paymentId", payment.getId());
            outboxPayload.put("merchantId", payment.getMerchantId());
            outboxPayload.put("amountPaise", breakdown.amountPaise());
            outboxPayload.put("feePaise", breakdown.feePaise());
            outboxPayload.put("totalPaise", breakdown.totalPaise());
            outboxPayload.put("netToMerchantPaise", breakdown.netToMerchantPaise());
            outboxPayload.put("feePayer", breakdown.feePayer());
            outboxPayload.put("currency", payment.getCurrency().trim());
            outboxPayload.put("status", targetStatus.dbValue());
            if (!succeeded && input.reason() != null && !input.reason().isBlank()) {
                outboxPayload.put("reason", input.reason());
            }
            outboxPayload.put("occurredAt", now);
            outboxPayload.put("createdAt", now);
            String outboxJson = objectMapper.writeValueAsString(outboxPayload);

            jdbcTemplate.update(
                    """
                    INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, next_attempt_at, created_at)
                    VALUES (?, 'PAYMENT', ?, ?, ?::jsonb, 'PENDING', 0, ?, ?)
                    """,
                    outboxEventId,
                    payment.getId(),
                    outboxEventType,
                    outboxJson,
                    Timestamp.from(now),
                    Timestamp.from(now)
            );

            resultLabel = "processed";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("result", resultLabel);
            body.put("paymentId", payment.getId());
            body.put("status", targetStatus.dbValue());
            responseJson = objectMapper.writeValueAsString(body);
        }

        int inserted = jdbcTemplate.update(
                """
                INSERT INTO processor_events (event_id, payment_id, event_type, result, response_status, response_body, created_at)
                VALUES (?, ?, ?, ?, 200, ?::jsonb, ?)
                ON CONFLICT (event_id) DO NOTHING
                """,
                input.eventId(),
                payment.getId(),
                input.type(),
                resultLabel,
                responseJson,
                Timestamp.from(now)
        );
        if (inserted == 0) {
            StoredEvent raced = jdbcTemplate.queryForObject(
                    """
                    SELECT response_status, response_body::text AS response_body_text
                    FROM processor_events
                    WHERE event_id = ?
                    """,
                    (rs, rowNum) -> new StoredEvent(
                            rs.getInt("response_status"),
                            rs.getString("response_body_text")
                    ),
                    input.eventId()
            );
            return new ProcessorEventResult(raced.status(), raced.bodyJson(), true);
        }

        if ("processed".equals(resultLabel)
                && "authorization_succeeded".equals(input.type())
                && "automatic".equals(payment.getCaptureMode())) {
            UUID paymentIdToCapture = payment.getId();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        attemptAutoCapture(paymentIdToCapture);
                    }
                });
            }
        }

        return new ProcessorEventResult(200, responseJson, false);
    }

    private void attemptAutoCapture(UUID paymentId) {
        try {
            paymentApiService.autoCapturePayment(paymentId);
        } catch (RuntimeException ex) {
            log.warn("Auto-capture failed count=1 type={}", ex.getClass().getSimpleName());
        }
    }

    public record ProcessorEventInput(UUID eventId, UUID paymentId, String type, String reason) {
    }

    public record ProcessorEventResult(int status, String bodyJson, boolean replayed) {
    }

    private record StoredEvent(int status, String bodyJson) {
    }
}
