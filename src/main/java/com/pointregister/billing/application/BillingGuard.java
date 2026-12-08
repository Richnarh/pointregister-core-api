package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import com.pointregister.billing.domain.SubscriptionItem;
import com.pointregister.catalogue.application.SectorEnabled;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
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

    BillingGuard(CrudService cs, BillingCore core) {
        this.cs = cs;
        this.core = core;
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

    /** 402 {@code ASSET_LIMIT_REACHED} when {@code adding} more assets would pass the sector's limit; read only as above. */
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
        if (have + adding > t.assetLimit()) {
            throw new ApiError(HttpStatus.PAYMENT_REQUIRED, "This sector has reached its " + t.name() + " limit of " + t.assetLimit()
                    + " assets. Move to a higher tier in Billing to add more.", "ASSET_LIMIT_REACHED");
        }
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
