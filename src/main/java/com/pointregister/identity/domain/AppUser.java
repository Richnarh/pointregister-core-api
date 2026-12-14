package com.pointregister.identity.domain;

import com.pointregister.entities.BaseModel;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;

/** One row per person. A global table: a person can belong to several organisations through memberships. */
@Entity
@Table(name = "app_user")
public class AppUser extends BaseModel {
    public enum Status { ACTIVE, LOCKED, DISABLED }

    /** Stored lowercased; the column is citext as well. */
    public static final String _email = "email";
    @Column(name = "email", nullable = false, unique = true, columnDefinition = "citext")
    private String email;

    @Column(name = "email_verified_at")
    private OffsetDateTime emailVerifiedAt;

    @Column(name = "full_name")
    private String fullName;

    @Column(name = "phone_e164")
    private String phoneE164;

    @Column(name = "phone_verified_at")
    private OffsetDateTime phoneVerifiedAt;

    /** Null for accounts that only sign in with Google or Apple. Never serialised. */
    @com.pointregister.audit.AuditIgnore
    @Column(name = "password_hash")
    private String passwordHash;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.ACTIVE;

    @Column(name = "mfa_enabled", nullable = false)
    private boolean mfaEnabled;

    @Column(name = "failed_logins", nullable = false)
    private int failedLogins;

    @Column(name = "locked_until")
    private OffsetDateTime lockedUntil;

    @Column(name = "last_login_at")
    private OffsetDateTime lastLoginAt;

    /** A work email (Apple relay users), used for notices and email codes once verified. */
    @Column(name = "notification_email", columnDefinition = "citext")
    private String notificationEmail;

    @Column(name = "notification_email_verified_at")
    private OffsetDateTime notificationEmailVerifiedAt;

    /** JSON: the person's own setup-wizard steps they skipped. */
    @Column(name = "setup_progress", nullable = false, columnDefinition = "jsonb")
    @org.hibernate.annotations.ColumnTransformer(write = "?::jsonb")
    private String setupProgress = "{}";

    /** Access tokens issued before this are refused (set by a password reset). */
    @Column(name = "sessions_revoked_at")
    private OffsetDateTime sessionsRevokedAt;

    /** When the person erased their account: the row stays (history points at it), de-identified. */
    @Column(name = "erased_at")
    private OffsetDateTime erasedAt;

    public OffsetDateTime getErasedAt() {
        return erasedAt;
    }

    public void setErasedAt(OffsetDateTime erasedAt) {
        this.erasedAt = erasedAt;
    }

    public OffsetDateTime getSessionsRevokedAt() {
        return sessionsRevokedAt;
    }

    public void setSessionsRevokedAt(OffsetDateTime sessionsRevokedAt) {
        this.sessionsRevokedAt = sessionsRevokedAt;
    }

    public boolean isEmailVerified() {
        return emailVerifiedAt != null;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public OffsetDateTime getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    public void setEmailVerifiedAt(OffsetDateTime emailVerifiedAt) {
        this.emailVerifiedAt = emailVerifiedAt;
    }

    public String getFullName() {
        return fullName;
    }

    public void setFullName(String fullName) {
        this.fullName = fullName;
    }

    public String getPhoneE164() {
        return phoneE164;
    }

    public void setPhoneE164(String phoneE164) {
        this.phoneE164 = phoneE164;
    }

    public OffsetDateTime getPhoneVerifiedAt() {
        return phoneVerifiedAt;
    }

    public void setPhoneVerifiedAt(OffsetDateTime phoneVerifiedAt) {
        this.phoneVerifiedAt = phoneVerifiedAt;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    /** An API key's user (status DISABLED, no password): never signs in. */
    @Column(name = "service", nullable = false, updatable = false)
    private boolean service;

    public boolean isService() {
        return service;
    }

    public void setService(boolean service) {
        this.service = service;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public boolean isMfaEnabled() {
        return mfaEnabled;
    }

    public void setMfaEnabled(boolean mfaEnabled) {
        this.mfaEnabled = mfaEnabled;
    }

    public int getFailedLogins() {
        return failedLogins;
    }

    public void setFailedLogins(int failedLogins) {
        this.failedLogins = failedLogins;
    }

    public OffsetDateTime getLockedUntil() {
        return lockedUntil;
    }

    public void setLockedUntil(OffsetDateTime lockedUntil) {
        this.lockedUntil = lockedUntil;
    }

    public OffsetDateTime getLastLoginAt() {
        return lastLoginAt;
    }

    public void setLastLoginAt(OffsetDateTime lastLoginAt) {
        this.lastLoginAt = lastLoginAt;
    }

    public String getNotificationEmail() {
        return notificationEmail;
    }

    public void setNotificationEmail(String notificationEmail) {
        this.notificationEmail = notificationEmail;
    }

    public OffsetDateTime getNotificationEmailVerifiedAt() {
        return notificationEmailVerifiedAt;
    }

    public void setNotificationEmailVerifiedAt(OffsetDateTime notificationEmailVerifiedAt) {
        this.notificationEmailVerifiedAt = notificationEmailVerifiedAt;
    }

    public String getSetupProgress() {
        return setupProgress;
    }

    public void setSetupProgress(String setupProgress) {
        this.setupProgress = setupProgress;
    }

    /** Where notices and email codes go: the verified work email if there is one, else the sign-in email. */
    public String contactEmail() {
        return notificationEmail != null && notificationEmailVerifiedAt != null ? notificationEmail : email;
    }

    public static QueryBuilder<AppUser> query(EntityManager em) {
        return new QueryBuilder<>(em, AppUser.class);
    }
}
