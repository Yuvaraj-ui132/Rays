package com.rays.payments.auth;

import com.rays.payments.common.ApiException;
import com.rays.payments.common.PaymentsProperties;
import com.rays.payments.merchant.AdminAuditLogService;
import com.rays.payments.merchant.MerchantEntity;
import com.rays.payments.merchant.MerchantRepository;
import com.rays.payments.merchant.MerchantSessionEntity;
import com.rays.payments.merchant.MerchantSessionRepository;
import com.rays.payments.merchant.MerchantUserEntity;
import com.rays.payments.merchant.MerchantUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Merchant account signup, login (bcrypt + dummy hash on missing account), and revocable hashed
 * session tokens ({@code rs_test_...}). All bcrypt hashing and verification run strictly outside
 * database transactions; write steps execute atomically in short {@link TransactionTemplate} blocks.
 * Never logs passwords, emails, or session tokens.
 */
@Service
public class MerchantSessionService {

    private static final Logger log = LoggerFactory.getLogger(MerchantSessionService.class);
    private static final String INVALID_CREDENTIALS_MESSAGE = "Invalid email or password";
    public static final int MIN_PASSWORD_BYTES = 10;
    public static final int MAX_PASSWORD_BYTES = 72;

    private final MerchantRepository merchantRepository;
    private final MerchantUserRepository userRepository;
    private final MerchantSessionRepository sessionRepository;
    private final SessionTokenGenerator tokenGenerator;
    private final AdminAuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PasswordEncoder passwordEncoder;
    private final String dummyHash;
    private final Duration sessionTtl;
    private final boolean signupEnabled;
    private final Clock clock = Clock.systemUTC();

    public MerchantSessionService(
            MerchantRepository merchantRepository,
            MerchantUserRepository userRepository,
            MerchantSessionRepository sessionRepository,
            SessionTokenGenerator tokenGenerator,
            AdminAuditLogService auditLogService,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            PasswordEncoder passwordEncoder,
            PaymentsProperties properties) {
        long ttlHours = properties.getAuth().getSessionTtlHours();
        if (ttlHours < 1) {
            throw new IllegalArgumentException("payments.auth.session-ttl-hours must be >= 1");
        }
        this.merchantRepository = merchantRepository;
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.tokenGenerator = tokenGenerator;
        this.auditLogService = auditLogService;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.passwordEncoder = passwordEncoder;
        this.dummyHash = this.passwordEncoder.encode(UUID.randomUUID().toString());
        this.sessionTtl = Duration.ofHours(ttlHours);
        this.signupEnabled = properties.getAuth().isSignupEnabled();
    }

    public boolean isSignupEnabled() {
        return signupEnabled;
    }

    public static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Deliberately NOT {@code @Transactional}: bcrypt encoding runs outside any DB connection/transaction.
     * Persistence of merchant, user, session, and audit row commits atomically in a short transaction.
     */
    public AuthSessionResponse signup(String businessName, String email, String password) {
        if (!signupEnabled) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SIGNUP_DISABLED", "Public merchant signup is disabled");
        }
        String trimmedName = businessName.trim();
        String trimmedEmail = email.trim();
        String emailNorm = normalizeEmail(trimmedEmail);

        byte[] passwordBytes = password.getBytes(StandardCharsets.UTF_8);
        if (passwordBytes.length < MIN_PASSWORD_BYTES || passwordBytes.length > MAX_PASSWORD_BYTES) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "password must be between 10 and 72 UTF-8 bytes"
            );
        }

        // Fast non-locking pre-check so obvious duplicates avoid unnecessary bcrypt CPU work.
        if (userRepository.existsByEmailNorm(emailNorm)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "An account with this email already exists");
        }

        // Hash strictly outside any database transaction.
        String passwordHash = passwordEncoder.encode(password);
        SessionTokenGenerator.GeneratedSessionToken generated = tokenGenerator.generate();

        try {
            return transactionTemplate.execute(status -> {
                Instant now = Instant.now(clock);
                MerchantEntity merchant = new MerchantEntity(trimmedName, now);
                merchant.setDisplayName(trimmedName);
                merchant = merchantRepository.save(merchant);

                MerchantUserEntity user = userRepository.saveAndFlush(new MerchantUserEntity(
                        merchant.getId(),
                        trimmedEmail,
                        emailNorm,
                        passwordHash,
                        now
                ));

                Instant expiresAt = now.plus(sessionTtl);
                sessionRepository.save(new MerchantSessionEntity(
                        merchant.getId(),
                        user.getId(),
                        generated.tokenPrefix(),
                        generated.tokenHash(),
                        now,
                        expiresAt
                ));

                // Do not include email, password, or session token in audit details or logs.
                auditLogService.record(
                        "merchant:" + merchant.getId(),
                        "merchant.signed_up",
                        "merchant",
                        merchant.getId().toString(),
                        Map.of("name", merchant.getName(), "source", "signup")
                );

                log.info("Merchant signed up merchantId={} userId={}", merchant.getId(), user.getId());

                return new AuthSessionResponse(
                        merchant.getId(),
                        merchant.getName(),
                        user.getEmail(),
                        generated.plaintextToken(),
                        expiresAt,
                        merchant.getCreatedAt()
                );
            });
        } catch (DataIntegrityViolationException ex) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "An account with this email already exists");
        }
    }

    /**
     * Deliberately NOT {@code @Transactional}: bcrypt verification runs outside any DB connection/transaction.
     * Re-checks merchant active state inside the short session-creation transaction.
     */
    public AuthSessionResponse login(String email, String password) {
        String emailNorm = normalizeEmail(email);

        // Short standalone read; connection returns to the pool immediately before bcrypt runs.
        Optional<MerchantUserEntity> userOpt = userRepository.findByEmailNorm(emailNorm);
        if (userOpt.isEmpty()) {
            // Equalize timing against missing emails so responses cannot distinguish unknown email vs wrong password.
            passwordEncoder.matches(password, dummyHash);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", INVALID_CREDENTIALS_MESSAGE);
        }

        MerchantUserEntity user = userOpt.get();
        boolean passwordMatches = passwordEncoder.matches(password, user.getPasswordHash());
        if (!passwordMatches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", INVALID_CREDENTIALS_MESSAGE);
        }

        SessionTokenGenerator.GeneratedSessionToken generated = tokenGenerator.generate();

        return transactionTemplate.execute(status -> {
            Optional<MerchantEntity> merchantOpt = merchantRepository.findById(user.getMerchantId());
            if (merchantOpt.isEmpty() || merchantOpt.get().getDisabledAt() != null) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", INVALID_CREDENTIALS_MESSAGE);
            }

            MerchantEntity merchant = merchantOpt.get();
            Instant now = Instant.now(clock);
            Instant expiresAt = now.plus(sessionTtl);
            sessionRepository.save(new MerchantSessionEntity(
                    merchant.getId(),
                    user.getId(),
                    generated.tokenPrefix(),
                    generated.tokenHash(),
                    now,
                    expiresAt
            ));

            log.info("Merchant logged in merchantId={} userId={}", merchant.getId(), user.getId());

            return new AuthSessionResponse(
                    merchant.getId(),
                    merchant.getDisplayName() != null && !merchant.getDisplayName().isBlank()
                            ? merchant.getDisplayName()
                            : merchant.getName(),
                    user.getEmail(),
                    generated.plaintextToken(),
                    expiresAt,
                    null
            );
        });
    }

    @Transactional(readOnly = true)
    public Optional<AuthenticatedSession> authenticate(String presentedToken) {
        if (!SessionTokenGenerator.hasValidFormat(presentedToken)) {
            return Optional.empty();
        }
        String prefix = SessionTokenGenerator.extractLookupPrefix(presentedToken);
        if (prefix == null) {
            return Optional.empty();
        }

        Optional<MerchantSessionEntity> sessionOpt = sessionRepository.findByTokenPrefix(prefix);
        if (sessionOpt.isEmpty()) {
            return Optional.empty();
        }

        MerchantSessionEntity session = sessionOpt.get();
        byte[] presentedDigest = SessionTokenGenerator.sha256Bytes(presentedToken);
        byte[] storedDigest = HexFormat.of().parseHex(session.getTokenHash().trim());
        boolean hashMatches = MessageDigest.isEqual(presentedDigest, storedDigest);
        Instant now = Instant.now(clock);
        if (!hashMatches || session.getRevokedAt() != null || !session.getExpiresAt().isAfter(now)) {
            return Optional.empty();
        }

        Optional<MerchantEntity> merchantOpt = merchantRepository.findById(session.getMerchantId());
        if (merchantOpt.isEmpty() || merchantOpt.get().getDisabledAt() != null) {
            return Optional.empty();
        }

        return Optional.of(new AuthenticatedSession(
                session.getId(),
                session.getMerchantId(),
                session.getUserId(),
                session.getTokenPrefix(),
                session.getExpiresAt()
        ));
    }

    @Transactional
    public void logout(UUID sessionId) {
        Instant now = Instant.now(clock);
        jdbcTemplate.update(
                "UPDATE merchant_sessions SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL",
                Timestamp.from(now),
                sessionId
        );
    }

    @Transactional
    public int revokeAllForMerchant(UUID merchantId, Instant revokedAt) {
        return jdbcTemplate.update(
                "UPDATE merchant_sessions SET revoked_at = ? WHERE merchant_id = ? AND revoked_at IS NULL",
                Timestamp.from(revokedAt),
                merchantId
        );
    }

    @Transactional(readOnly = true)
    public CurrentMerchantResponse getCurrentMerchant(UUID merchantId, String authType, Instant sessionExpiresAt) {
        MerchantEntity merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing credentials"));
        if (merchant.getDisabledAt() != null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or missing credentials");
        }
        String email = userRepository.findByMerchantId(merchantId)
                .map(MerchantUserEntity::getEmail)
                .orElse(null);
        String resolvedDisplay = merchant.getDisplayName() != null && !merchant.getDisplayName().isBlank()
                ? merchant.getDisplayName()
                : merchant.getName();
        return new CurrentMerchantResponse(
                merchant.getId(),
                merchant.getName(),
                resolvedDisplay,
                email,
                authType,
                "active",
                merchant.getCreatedAt(),
                sessionExpiresAt
        );
    }

    public record AuthenticatedSession(
            UUID sessionId,
            UUID merchantId,
            UUID userId,
            String tokenPrefix,
            Instant expiresAt
    ) {
    }

    public record AuthSessionResponse(
            UUID merchantId,
            String businessName,
            String email,
            String sessionToken,
            Instant expiresAt,
            Instant createdAt
    ) {
    }

    public record CurrentMerchantResponse(
            UUID merchantId,
            String name,
            String displayName,
            String email,
            String authType,
            String status,
            Instant createdAt,
            Instant expiresAt
    ) {
    }
}
