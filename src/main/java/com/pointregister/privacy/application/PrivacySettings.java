package com.pointregister.privacy.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.privacy.domain.PrivacySetting;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A person's privacy settings: consent to product news and tips (s.40). Off unless the person turned it on (an unticked
 * box at sign-up, or the switch in Account › Privacy); turning it off takes effect at once. Anything that sends
 * product news asks {@link #marketingRecipients} first.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class PrivacySettings {
    private final CrudService cs;
    private final AuditService audit;

    public PrivacySettings(CrudService cs, AuditService audit) {
        this.cs = cs;
        this.audit = audit;
    }

    public record PrivacyView(boolean marketingConsent, OffsetDateTime marketingConsentAt, String marketingConsentSource, long version) {
    }

    /** Only what is sent changes; {@code version} is the one read (0 before the first change). */
    public record PrivacyPatch(Boolean marketingConsent, Long version) {
    }

    /** {@code GET /me/privacy}. */
    public PrivacyView mine() {
        return view(find(RequestContext.current().userId()));
    }

    /** {@code PATCH /me/privacy}: 400 {@code VERSION_REQUIRED}; 409 {@code VERSION_CONFLICT}. */
    @Transactional(noRollbackFor = ApiError.class)
    public PrivacyView update(PrivacyPatch in) {
        RequestContext ctx = RequestContext.current();
        PrivacySetting s = find(ctx.userId());
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        long current = s == null ? 0 : s.getVersion();
        if (in.version() != current) {
            throw new ApiError(HttpStatus.CONFLICT, "Your settings were changed elsewhere. Reload them.", "VERSION_CONFLICT");
        }
        if (in.marketingConsent() != null) {
            s = set(ctx.userId(), in.marketingConsent(), PrivacySetting.Source.SETTINGS, ctx.organisationId());
        }
        return view(s);
    }

    /**
     * Records the consent given (or withheld) at sign-up or on joining; only a ticked box writes anything. The person must
     * be bound in this transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void recordAtSignup(UUID userId, boolean consent, PrivacySetting.Source source, UUID organisationId) {
        if (consent) set(userId, true, source, organisationId);
    }

    /** Turns product news off (an opt-out request, effective at once). */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void optOut(UUID userId, UUID organisationId) {
        PrivacySetting s = find(userId);
        if (s != null && s.isMarketingConsent()) set(userId, false, PrivacySetting.Source.REQUEST, organisationId);
    }

    /** Of {@code userIds}, the people who agreed to product news. Nobody else is ever sent it. */
    public Set<UUID> marketingRecipients(Collection<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) return Set.of();
        return new HashSet<>(cs.sql("SELECT user_id FROM privacy_setting WHERE marketing_consent AND user_id IN (:users)")
                .paramIn("users", userIds)
                .list(r -> (UUID) r.get(0)));
    }

    /** The person's settings, for their data export. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public PrivacyView of(UUID userId) {
        return view(find(userId));
    }

    /** Removes the person's settings (an erased account). */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void erase(UUID userId) {
        cs.sql("DELETE FROM privacy_setting WHERE user_id = :user").param("user", userId).update();
    }

    private PrivacySetting set(UUID userId, boolean consent, PrivacySetting.Source source, UUID organisationId) {
        PrivacySetting s = find(userId);
        if (s == null) {
            s = new PrivacySetting();
            s.ensureId();
            s.setUserId(userId);
        } else if (s.isMarketingConsent() == consent) {
            return s;
        }
        s.setMarketingConsent(consent);
        s.setMarketingConsentAt(AppTime.now());
        s.setMarketingConsentSource(source);
        cs.save(s);
        cs.flush();
        if (organisationId != null) {
            audit.record(organisationId, userId, consent ? "MARKETING_CONSENT_GIVEN" : "MARKETING_CONSENT_WITHDRAWN", "app_user", userId,
                    Map.of("source", source.name()));
        }
        return s;
    }

    private PrivacySetting find(UUID userId) {
        List<PrivacySetting> found = PrivacySetting.query(cs.getEm()).where(PrivacySetting._userId, userId).list();
        return found.isEmpty() ? null : found.getFirst();
    }

    private static PrivacyView view(PrivacySetting s) {
        if (s == null) return new PrivacyView(false, null, null, 0);
        return new PrivacyView(s.isMarketingConsent(), s.getMarketingConsentAt(),
                s.getMarketingConsentSource() == null ? null : s.getMarketingConsentSource().name(), s.getVersion());
    }
}
