package com.pointregister.apikey.application;

import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Turns an API key into the request's context: the key is found by its prefix (the SECURITY DEFINER
 * {@code api_key_lookup}, before any organisation is bound), its hash compared in constant time, then its status,
 * expiry and IP allow-list checked. The context is the key's service member, with {@code amr = [apikey]} and no
 * {@code authTime}. Scopes and the rate limit are checked by the filter once the context is set.
 */
@Component
public class ApiKeyAuthenticator {
    public static final String KEY_INVALID = "KEY_INVALID";
    public static final String KEY_REVOKED = "KEY_REVOKED";
    public static final String KEY_EXPIRED = "KEY_EXPIRED";
    public static final String KEY_IP_REFUSED = "KEY_IP_REFUSED";

    private final CrudService cs;
    private final TransactionTemplate read;

    public ApiKeyAuthenticator(CrudService cs, PlatformTransactionManager tm) {
        this.cs = cs;
        this.read = new TransactionTemplate(tm);
        this.read.setReadOnly(true);
    }

    /** The key's context, or why it is refused (with the key's id and organisation once the key is known). */
    public record Outcome(RequestContext context, int rateLimit, HttpStatus status, String message, String code) {
        public boolean refused() {
            return context == null;
        }

        static Outcome refuse(HttpStatus status, String message, String code) {
            return new Outcome(null, 0, status, message, code);
        }
    }

    record Found(UUID id, UUID organisationId, UUID membershipId, UUID userId, String role, String keyHash,
                 String previousHash, OffsetDateTime previousExpiresAt, String status, OffsetDateTime expiresAt,
                 List<String> scopes, int rateLimit, List<String> allowedIps) {
    }

    public Outcome authenticate(String key, String ip) {
        String prefix = ApiKeySecrets.prefixOf(key);
        if (prefix == null) return invalid();
        Found found = read.execute(s -> cs.sql("SELECT * FROM api_key_lookup(:prefix)").param("prefix", prefix)
                .rows().stream().findFirst().map(ApiKeyAuthenticator::found).orElse(null));
        return decide(found, key, prefix, ip, AppTime.now());
    }

    /** The checks on a found key, in order: the secret, revoked, expired, the address. */
    static Outcome decide(Found k, String key, String prefix, String ip, OffsetDateTime now) {
        if (k == null) return invalid();
        boolean current = ApiKeySecrets.matches(key, k.keyHash());
        boolean previous = !current && k.previousExpiresAt() != null && k.previousExpiresAt().isAfter(now)
                && ApiKeySecrets.matches(key, k.previousHash());
        if (!current && !previous) return invalid();
        if (!"ACTIVE".equals(k.status())) {
            return Outcome.refuse(HttpStatus.UNAUTHORIZED, "This API key was revoked.", KEY_REVOKED);
        }
        if (k.expiresAt() != null && !k.expiresAt().isAfter(now)) {
            return Outcome.refuse(HttpStatus.UNAUTHORIZED, "This API key has expired.", KEY_EXPIRED);
        }
        if (!ApiKeySecrets.ipAllowed(k.allowedIps(), ip)) {
            return Outcome.refuse(HttpStatus.FORBIDDEN, "This API key is not allowed from this address.", KEY_IP_REFUSED);
        }
        Instant at = now.toInstant();
        RequestContext ctx = new RequestContext(k.userId(), k.organisationId(), k.membershipId(), k.role(), List.of("apikey"),
                null, false, at, null, null, new RequestContext.ApiKey(k.id(), prefix, k.scopes()));
        return new Outcome(ctx, k.rateLimit(), null, null, null);
    }

    private static Outcome invalid() {
        return Outcome.refuse(HttpStatus.UNAUTHORIZED, "Invalid API key", KEY_INVALID);
    }

    private static Found found(Row r) {
        return new Found((UUID) r.get("id"), (UUID) r.get("organisation_id"), (UUID) r.get("membership_id"),
                (UUID) r.get("user_id"), r.getString("role_code"), r.getString("key_hash"), r.getString("previous_hash"),
                r.getOffsetDateTime("previous_expires_at"), r.getString("status"), r.getOffsetDateTime("expires_at"),
                r.getStringList("scopes"), r.intValue("rate_limit"), r.getStringList("allowed_ips"));
    }
}
