package com.rays.payments.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payments")
public class PaymentsProperties {

    private long maxAmountPaise = 10_000_000L;
    private int maxBodyBytes = 16_384;
    private int trustProxyHops = 0;
    private Ledger ledger = new Ledger();
    private Simulator simulator = new Simulator();
    private Checkout checkout = new Checkout();
    private Hookmend hookmend = new Hookmend();
    private Webhooks webhooks = new Webhooks();
    private OutboxRelayProps outboxRelay = new OutboxRelayProps();
    private WebhookSyncProps webhookSync = new WebhookSyncProps();
    private AuthDispatchProps authDispatch = new AuthDispatchProps();
    private LedgerOpsProps ledgerOps = new LedgerOpsProps();
    private RateLimit rateLimit = new RateLimit();
    private Idempotency idempotency = new Idempotency();
    private Auth auth = new Auth();

    public long getMaxAmountPaise() {
        return maxAmountPaise;
    }

    public void setMaxAmountPaise(long maxAmountPaise) {
        this.maxAmountPaise = maxAmountPaise;
    }

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public int getTrustProxyHops() {
        return trustProxyHops;
    }

    public void setTrustProxyHops(int trustProxyHops) {
        this.trustProxyHops = trustProxyHops;
    }

    public Ledger getLedger() {
        return ledger;
    }

    public void setLedger(Ledger ledger) {
        this.ledger = ledger;
    }

    public Simulator getSimulator() {
        return simulator;
    }

    public void setSimulator(Simulator simulator) {
        this.simulator = simulator;
    }

    public Checkout getCheckout() {
        return checkout;
    }

    public void setCheckout(Checkout checkout) {
        this.checkout = checkout;
    }

    public Hookmend getHookmend() {
        return hookmend;
    }

    public void setHookmend(Hookmend hookmend) {
        this.hookmend = hookmend;
    }

    public Webhooks getWebhooks() {
        return webhooks;
    }

    public void setWebhooks(Webhooks webhooks) {
        this.webhooks = webhooks;
    }

    public OutboxRelayProps getOutboxRelay() {
        return outboxRelay;
    }

    public void setOutboxRelay(OutboxRelayProps outboxRelay) {
        this.outboxRelay = outboxRelay;
    }

    public WebhookSyncProps getWebhookSync() {
        return webhookSync;
    }

    public void setWebhookSync(WebhookSyncProps webhookSync) {
        this.webhookSync = webhookSync;
    }

    public AuthDispatchProps getAuthDispatch() {
        return authDispatch;
    }

    public void setAuthDispatch(AuthDispatchProps authDispatch) {
        this.authDispatch = authDispatch;
    }

    public LedgerOpsProps getLedgerOps() {
        return ledgerOps;
    }

    public void setLedgerOps(LedgerOpsProps ledgerOps) {
        this.ledgerOps = ledgerOps;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    public Idempotency getIdempotency() {
        return idempotency;
    }

    public void setIdempotency(Idempotency idempotency) {
        this.idempotency = idempotency;
    }

    public Auth getAuth() {
        return auth;
    }

    public void setAuth(Auth auth) {
        this.auth = auth;
    }

    public static class Ledger {
        private String baseUrl = "http://127.0.0.1:8081";
        private String jwtIssuer = "ledgerguard";
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 5000;
        private boolean bootstrapOnStartup = true;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getJwtIssuer() {
            return jwtIssuer;
        }

        public void setJwtIssuer(String jwtIssuer) {
            this.jwtIssuer = jwtIssuer;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }

        public boolean isBootstrapOnStartup() {
            return bootstrapOnStartup;
        }

        public void setBootstrapOnStartup(boolean bootstrapOnStartup) {
            this.bootstrapOnStartup = bootstrapOnStartup;
        }
    }

    public static class Simulator {
        private String baseUrl = "http://127.0.0.1:8082";
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 5000;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    public static class Checkout {
        private String baseUrl = "http://127.0.0.1:3002";
        private int sessionTtlMinutes = 30;
        private long minAmountPaise = 100L;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public int getSessionTtlMinutes() {
            return sessionTtlMinutes;
        }

        public void setSessionTtlMinutes(int sessionTtlMinutes) {
            this.sessionTtlMinutes = sessionTtlMinutes;
        }

        public long getMinAmountPaise() {
            return minAmountPaise;
        }

        public void setMinAmountPaise(long minAmountPaise) {
            this.minAmountPaise = minAmountPaise;
        }
    }

    public static class Hookmend {
        private String baseUrl = "http://127.0.0.1:3000";
        private String sourceSecretEnvVar = "RAYSPAY_INGEST_SECRET";
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 5000;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getSourceSecretEnvVar() {
            return sourceSecretEnvVar;
        }

        public void setSourceSecretEnvVar(String sourceSecretEnvVar) {
            this.sourceSecretEnvVar = sourceSecretEnvVar;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    public static class Webhooks {
        private boolean allowInsecure = false;

        public boolean isAllowInsecure() {
            return allowInsecure;
        }

        public void setAllowInsecure(boolean allowInsecure) {
            this.allowInsecure = allowInsecure;
        }
    }

    public static class OutboxRelayProps {
        private boolean enabled = true;
        private long intervalMs = 500L;
        private int batchSize = 25;
        private int maxAttempts = 10;
        private long backoffBaseMs = 500L;
        private long backoffMaxMs = 30_000L;
        private long leaseMs = 30_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getBackoffBaseMs() {
            return backoffBaseMs;
        }

        public void setBackoffBaseMs(long backoffBaseMs) {
            this.backoffBaseMs = backoffBaseMs;
        }

        public long getBackoffMaxMs() {
            return backoffMaxMs;
        }

        public void setBackoffMaxMs(long backoffMaxMs) {
            this.backoffMaxMs = backoffMaxMs;
        }

        public long getLeaseMs() {
            return leaseMs;
        }

        public void setLeaseMs(long leaseMs) {
            this.leaseMs = leaseMs;
        }
    }

    public static class WebhookSyncProps {
        private boolean enabled = true;
        private long intervalMs = 1000L;
        private int batchSize = 10;
        private int maxAttempts = 10;
        private long backoffBaseMs = 500L;
        private long backoffMaxMs = 30_000L;
        private long leaseMs = 30_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getBackoffBaseMs() {
            return backoffBaseMs;
        }

        public void setBackoffBaseMs(long backoffBaseMs) {
            this.backoffBaseMs = backoffBaseMs;
        }

        public long getBackoffMaxMs() {
            return backoffMaxMs;
        }

        public void setBackoffMaxMs(long backoffMaxMs) {
            this.backoffMaxMs = backoffMaxMs;
        }

        public long getLeaseMs() {
            return leaseMs;
        }

        public void setLeaseMs(long leaseMs) {
            this.leaseMs = leaseMs;
        }
    }

    public static class AuthDispatchProps {
        private boolean enabled = true;
        private long intervalMs = 1000L;
        private int batchSize = 25;
        private int maxAttempts = 10;
        private long backoffBaseMs = 500L;
        private long backoffMaxMs = 30_000L;
        private long leaseMs = 30_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getBackoffBaseMs() {
            return backoffBaseMs;
        }

        public void setBackoffBaseMs(long backoffBaseMs) {
            this.backoffBaseMs = backoffBaseMs;
        }

        public long getBackoffMaxMs() {
            return backoffMaxMs;
        }

        public void setBackoffMaxMs(long backoffMaxMs) {
            this.backoffMaxMs = backoffMaxMs;
        }

        public long getLeaseMs() {
            return leaseMs;
        }

        public void setLeaseMs(long leaseMs) {
            this.leaseMs = leaseMs;
        }
    }

    public static class LedgerOpsProps {
        private boolean enabled = true;
        private long intervalMs = 1000L;
        private int batchSize = 10;
        private int maxAttempts = 10;
        private long backoffBaseMs = 500L;
        private long backoffMaxMs = 30_000L;
        private long leaseMs = 30_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getBackoffBaseMs() {
            return backoffBaseMs;
        }

        public void setBackoffBaseMs(long backoffBaseMs) {
            this.backoffBaseMs = backoffBaseMs;
        }

        public long getBackoffMaxMs() {
            return backoffMaxMs;
        }

        public void setBackoffMaxMs(long backoffMaxMs) {
            this.backoffMaxMs = backoffMaxMs;
        }

        public long getLeaseMs() {
            return leaseMs;
        }

        public void setLeaseMs(long leaseMs) {
            this.leaseMs = leaseMs;
        }
    }

    public static class RateLimit {
        private int ipPerMinute = 300;
        private int keyPerMinute = 60;
        private int callbackPerMinute = 1200;
        private int maxBuckets = 10_000;

        public int getIpPerMinute() {
            return ipPerMinute;
        }

        public void setIpPerMinute(int ipPerMinute) {
            this.ipPerMinute = ipPerMinute;
        }

        public int getKeyPerMinute() {
            return keyPerMinute;
        }

        public void setKeyPerMinute(int keyPerMinute) {
            this.keyPerMinute = keyPerMinute;
        }

        public int getCallbackPerMinute() {
            return callbackPerMinute;
        }

        public void setCallbackPerMinute(int callbackPerMinute) {
            this.callbackPerMinute = callbackPerMinute;
        }

        public int getMaxBuckets() {
            return maxBuckets;
        }

        public void setMaxBuckets(int maxBuckets) {
            this.maxBuckets = maxBuckets;
        }
    }

    public static class Idempotency {
        private long ttlHours = 24;
        private boolean cleanupEnabled = true;
        private int cleanupBatchSize = 500;
        private long cleanupIntervalMs = 300_000L;

        public long getTtlHours() {
            return ttlHours;
        }

        public void setTtlHours(long ttlHours) {
            this.ttlHours = ttlHours;
        }

        public boolean isCleanupEnabled() {
            return cleanupEnabled;
        }

        public void setCleanupEnabled(boolean cleanupEnabled) {
            this.cleanupEnabled = cleanupEnabled;
        }

        public int getCleanupBatchSize() {
            return cleanupBatchSize;
        }

        public void setCleanupBatchSize(int cleanupBatchSize) {
            this.cleanupBatchSize = cleanupBatchSize;
        }

        public long getCleanupIntervalMs() {
            return cleanupIntervalMs;
        }

        public void setCleanupIntervalMs(long cleanupIntervalMs) {
            this.cleanupIntervalMs = cleanupIntervalMs;
        }
    }

    public static class Auth {
        private boolean signupEnabled = false;
        private long sessionTtlHours = 24;
        private int bcryptStrength = 12;
        private int loginIpPerMinute = 10;
        private int loginEmailPerMinute = 5;
        private int signupIpPerMinute = 5;

        public boolean isSignupEnabled() {
            return signupEnabled;
        }

        public void setSignupEnabled(boolean signupEnabled) {
            this.signupEnabled = signupEnabled;
        }

        public long getSessionTtlHours() {
            return sessionTtlHours;
        }

        public void setSessionTtlHours(long sessionTtlHours) {
            this.sessionTtlHours = sessionTtlHours;
        }

        public int getBcryptStrength() {
            return bcryptStrength;
        }

        public void setBcryptStrength(int bcryptStrength) {
            this.bcryptStrength = bcryptStrength;
        }

        public int getLoginIpPerMinute() {
            return loginIpPerMinute;
        }

        public void setLoginIpPerMinute(int loginIpPerMinute) {
            this.loginIpPerMinute = loginIpPerMinute;
        }

        public int getLoginEmailPerMinute() {
            return loginEmailPerMinute;
        }

        public void setLoginEmailPerMinute(int loginEmailPerMinute) {
            this.loginEmailPerMinute = loginEmailPerMinute;
        }

        public int getSignupIpPerMinute() {
            return signupIpPerMinute;
        }

        public void setSignupIpPerMinute(int signupIpPerMinute) {
            this.signupIpPerMinute = signupIpPerMinute;
        }
    }
}
