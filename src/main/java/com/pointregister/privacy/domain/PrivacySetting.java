package com.pointregister.privacy.domain;

import com.pointregister.entities.BaseModel;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A person's privacy settings (one row a person, global like {@code app_user}): whether they agreed to product news
 * and tips (s.40 of Act 843: direct marketing only with prior consent, withdrawn at any time). No row means no consent.
 */
@Entity
@Table(name = "privacy_setting")
public class PrivacySetting extends BaseModel {
    public enum Source { SIGNUP, INVITATION, SETTINGS, REQUEST }

    public static final String _userId = "userId";
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "marketing_consent", nullable = false)
    private boolean marketingConsent;

    @Column(name = "marketing_consent_at")
    private OffsetDateTime marketingConsentAt;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "marketing_consent_source")
    private Source marketingConsentSource;

    public static QueryBuilder<PrivacySetting> query(EntityManager em) {
        return new QueryBuilder<>(em, PrivacySetting.class);
    }

    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public boolean isMarketingConsent() { return marketingConsent; }
    public void setMarketingConsent(boolean marketingConsent) { this.marketingConsent = marketingConsent; }
    public OffsetDateTime getMarketingConsentAt() { return marketingConsentAt; }
    public void setMarketingConsentAt(OffsetDateTime marketingConsentAt) { this.marketingConsentAt = marketingConsentAt; }
    public Source getMarketingConsentSource() { return marketingConsentSource; }
    public void setMarketingConsentSource(Source marketingConsentSource) { this.marketingConsentSource = marketingConsentSource; }
}
