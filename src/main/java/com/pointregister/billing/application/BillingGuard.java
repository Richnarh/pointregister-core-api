package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import com.pointregister.billing.domain.SubscriptionItem;
import com.pointregister.catalogue.application.SectorEnabled;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the plan allows, checked where assets and files are added or changed: a read-only sector takes no changes
 * (402 {@code SECTOR_READ_ONLY}), and a sector at its tier's limit takes no new assets (402 {@code ASSET_LIMIT_REACHED})
 * or files (402 {@code STORAGE_LIMIT_REACHED}). Other sectors carry on. Also opens a sector's line when it is enabled.
 */
@Component
public class BillingGuard implements SectorEnabled {
    private final CrudService cs;
    private final BillingCore core;
    private final PriceBook book;
    private final BillingNotices notices;

    BillingGuard(CrudService cs, BillingCore core, PriceBook book, BillingNotices notices) {
        this.notices = notices;
        this.cs = cs;
        this.core = core;
        this.book = book;
    }

    /** A sector just enabled gets its line: on trial, or active (billed by the next morning's run). */
    @Override
    public void enabled(UUID organisationId, String sectorCode, OffsetDateTime trialEndsAt) {
        // under the subscription's lock, as the job's syncing of lines is
        Subscription s = core.lock(organisationId);
        SubscriptionItem existing = SubscriptionItem.query(cs.getEm()).where(SubscriptionItem._organisationId, organisationId)
                .andWhere(SubscriptionItem._sectorCode, sectorCode).andWhereIsNull(SubscriptionItem._deletedAt).execute();
        if (existing != null) return;
        core.newItem(organisationId, s, sectorCode, trialEndsAt != null ? SubscriptionItem.Status.TRIAL : SubscriptionItem.Status.ACTIVE, trialEndsAt);
    }

    private SubscriptionItem line(UUID org, String sector) {
        if (sector == null) return null;
        return SubscriptionItem.query(cs.getEm()).where(SubscriptionItem._organisationId, org).andWhere(SubscriptionItem._sectorCode, sector)
                .andWhereIsNull(SubscriptionItem._deletedAt).execute();
    }

    /** 402 {@code SECTOR_READ_ONLY}: the sector's subscription ended or went unpaid past its grace. */
    public void requireWritable(UUID org, String sector) {
        SubscriptionItem i = line(org, sector);
        if (i != null && (i.getStatus() == SubscriptionItem.Status.READ_ONLY || i.getStatus() == SubscriptionItem.Status.CANCELLED)) {
            throw new ApiError(HttpStatus.PAYMENT_REQUIRED, "This sector is read only: its subscription "
                    + (i.getStatus() == SubscriptionItem.Status.CANCELLED ? "was cancelled" : "is unpaid") + ". Its assets can still be seen and exported.",
                    "SECTOR_READ_ONLY");
        }
    }

    /**
     * 402 {@code ASSET_LIMIT_REACHED} when {@code adding} more assets would pass the sector's limit plus its grace
     * ({@code billing.asset_grace_percent}, 10%: Starter's 500 takes up to 550); read only as above. Going over the limit
     * itself, within the grace, tells the billing managers once ({@code ASSET_LIMIT_GRACE}).
     */
    public void requireRoomForAssets(UUID org, String sector, int adding) {
        requireWritable(org, sector);
        SubscriptionItem i = line(org, sector);
        if (i == null) return;
        PriceBook.Tier t = core.limitsOf(i);
        if (t.assetLimit() == null) return;
        Long n = cs.sql("""
                        SELECT count(*) FROM asset WHERE organisation_id = :org AND sector_code = :sector AND deleted_at IS NULL
                          AND status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""")
                .param("org", org).param("sector", sector).scalar(Long.class);
        long have = n == null ? 0 : n;
        long ceiling = BillingRules.assetCeiling(t.assetLimit(), book.assetGracePercent());
        if (have + adding > ceiling) {
            throw new ApiError(HttpStatus.PAYMENT_REQUIRED, "This sector has reached its " + t.name() + " limit of " + t.assetLimit()
                    + " assets" + (ceiling > t.assetLimit() ? " (and its grace of " + (ceiling - t.assetLimit()) + ")" : "")
                    + ". Move to a higher tier in Billing to add more.", "ASSET_LIMIT_REACHED");
        }
        if (have + adding > t.assetLimit()) {
            notices.tell(org, "ASSET_LIMIT_GRACE", core.sectorName(sector) + " is over its " + t.name() + " limit",
                    "The sector holds more than the " + t.assetLimit() + " assets of the " + t.name() + " tier. Up to " + ceiling
                            + " can be added while you move to a higher tier in Billing; after that new assets are refused.",
                    "ASSET_LIMIT_GRACE:" + i.getId() + ":" + t.code());
        }
    }

    // ---- API keys and webhooks

    /** The plan's allowance for keys, webhook endpoints and a key's rate limit (lines on trial, active or in grace). */
    public BillingRules.ApiAllowance apiAllowance(UUID org) {
        java.util.Map<String, PriceBook.Tier> tiers = new java.util.HashMap<>();
        book.tiers().forEach(t -> tiers.put(t.code(), t));
        List<PriceBook.Tier> inUse = SubscriptionItem.query(cs.getEm()).where(SubscriptionItem._organisationId, org)
                .andWhereIsNull(SubscriptionItem._deletedAt).list().stream()
                .filter(i -> i.getStatus() == SubscriptionItem.Status.TRIAL || i.getStatus() == SubscriptionItem.Status.ACTIVE
                        || i.getStatus() == SubscriptionItem.Status.GRACE)
                .map(i -> tiers.get(i.getStatus() == SubscriptionItem.Status.TRIAL ? BillingRules.TRIAL_TIER : i.getTierCode()))
                .filter(java.util.Objects::nonNull).toList();
        return BillingRules.apiAllowance(inUse);
    }

    /**
     * 402 {@code PLAN_LIMIT} unless the plan allows one more API key (keys in use counted: not revoked, not expired) and
     * a key of {@code rateLimit} requests a minute. Holds the organisation's key lock to the end of the transaction, so
     * two creates at once cannot both pass.
     */
    public void requireApiKeyRoom(UUID org, int rateLimit) {
        lock("api-keys", org);
        BillingRules.ApiAllowance a = apiAllowance(org);
        Long n = cs.sql("""
                        SELECT count(*) FROM api_key WHERE organisation_id = :org AND status = 'ACTIVE' AND deleted_at IS NULL
                          AND (expires_at IS NULL OR expires_at > now())""")
                .param("org", org).scalar(Long.class);
        int have = n == null ? 0 : n.intValue();
        if (have + 1 > a.apiKeys()) {
            throw planLimit(a.apiKeys() == 0 ? "Your plan doesn't include API keys." : "Your plan allows " + a.apiKeys() + " API keys.",
                    "apiKeys", a.apiKeys(), PriceBook.Tier::apiKeyLimit, have + 1);
        }
        requireApiRate(org, rateLimit, a);
    }

    /** 402 {@code PLAN_LIMIT} unless the plan allows a key {@code rateLimit} requests a minute. */
    public void requireApiRate(UUID org, int rateLimit) {
        requireApiRate(org, rateLimit, apiAllowance(org));
    }

    private void requireApiRate(UUID org, int rateLimit, BillingRules.ApiAllowance a) {
        if (rateLimit > a.rateLimit()) {
            throw planLimit("Your plan allows a key at most " + a.rateLimit() + " requests a minute.", "rateLimit", a.rateLimit(),
                    PriceBook.Tier::apiRateLimit, rateLimit);
        }
    }

    /** 402 {@code PLAN_LIMIT} unless the plan allows one more webhook endpoint (every endpoint not removed counts). */
    public void requireWebhookEndpointRoom(UUID org) {
        lock("webhook-endpoints", org);
        BillingRules.ApiAllowance a = apiAllowance(org);
        Long n = cs.sql("SELECT count(*) FROM webhook_endpoint WHERE organisation_id = :org AND deleted_at IS NULL")
                .param("org", org).scalar(Long.class);
        int have = n == null ? 0 : n.intValue();
        if (have + 1 > a.webhookEndpoints()) {
            throw planLimit(a.webhookEndpoints() == 0 ? "Your plan doesn't include webhooks."
                            : "Your plan allows " + a.webhookEndpoints() + " webhook endpoints.",
                    "webhookEndpoints", a.webhookEndpoints(), PriceBook.Tier::webhookEndpointLimit, have + 1);
        }
    }

    /** A transaction-scoped lock on the organisation's count of {@code what}. */
    private void lock(String what, UUID org) {
        cs.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0)) IS NOT NULL").param("k", what + ":" + org).scalar(Boolean.class);
    }

    /** 402 {@code PLAN_LIMIT}; data: {@code limit} (what), {@code allowed} (now), {@code tier} (the first tier allowing it, or null). */
    private ApiError planLimit(String message, String what, int allowed, java.util.function.ToIntFunction<PriceBook.Tier> limit, int needed) {
        String tier = BillingRules.tierAllowing(book.tiers(), limit, needed);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("limit", what);
        data.put("allowed", allowed);
        data.put("tier", tier);
        return new ApiError(HttpStatus.PAYMENT_REQUIRED, message + (tier == null ? "" : " Move to a higher tier in Billing."), "PLAN_LIMIT", data);
    }

    /** 402 {@code STORAGE_LIMIT_REACHED} when a file of {@code bytes} would pass the sector's storage; read only as above. */
    public void requireStorage(UUID org, String sector, long bytes) {
        requireWritable(org, sector);
        SubscriptionItem i = line(org, sector);
        if (i == null) return;
        PriceBook.Tier t = core.limitsOf(i);
        Long used = cs.sql("""
                        SELECT coalesce(sum(m.size_bytes), 0) FROM media m JOIN asset a ON a.id = m.target_id AND a.organisation_id = m.organisation_id
                        WHERE m.organisation_id = :org AND m.target_type = 'asset' AND m.deleted_at IS NULL AND a.sector_code = :sector
                          AND a.deleted_at IS NULL""")
                .param("org", org).param("sector", sector).scalar(Long.class);
        if ((used == null ? 0 : used) + bytes > t.storageBytes()) {
            throw new ApiError(HttpStatus.PAYMENT_REQUIRED, "This sector's files have reached its " + t.name() + " storage of " + t.storageMb()
                    + " MB. Move to a higher tier in Billing to add more.", "STORAGE_LIMIT_REACHED");
        }
    }
}
