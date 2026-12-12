package com.pointregister.maintenance.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.maintenance.domain.AssetPublicToken;
import com.pointregister.maintenance.domain.FaultRequest;
import com.pointregister.media.application.MediaService;
import com.pointregister.media.domain.Media;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The public QR fault link of an asset, and the page behind it.
 * <ul>
 *   <li>Members (MAINTENANCE_SETTINGS) make, rotate or revoke an asset's link, {@code <web>/f/<token>}: the token is
 *       random and shown once, only its hash is kept; a new one replaces the old.</li>
 *   <li>The page (no sign-in) shows only the asset's name and its branch's name, and takes a description, whether it
 *       can still be used, an optional name and phone, and up to 3 photos. It becomes a fault request (channel
 *       PUBLIC_QR) in the branch's inbox, with the reporter's address only as a salted hash. A revoked or unknown token,
 *       an asset off the register, or an organisation with public reporting off: 404 for all, telling nothing.</li>
 * </ul>
 * The rate limits (per address, per asset) are the controller's, before any transaction opens. Uploaded photos are
 * checked by size and file signature (there is no virus scanner yet).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class PublicFaultService {
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The uploader recorded on a photo sent by someone with no account. */
    static final UUID NOBODY = new UUID(0, 0);

    private final CrudService cs;
    private final AssetLedger ledger;
    private final MediaService media;
    private final MaintenanceSettingsService settings;
    private final FaultRequestService faults;
    private final TransactionTemplate system;
    private final String webUrl;
    private final String ipSalt;

    public PublicFaultService(CrudService cs, AssetLedger ledger, MediaService media, MaintenanceSettingsService settings,
                              FaultRequestService faults, PlatformTransactionManager tm, @Value("${app.web-url}") String webUrl,
                              @Value("${maintenance.public-faults.ip-salt:${auth.mfa.encryption-key:point-register}}") String ipSalt) {
        this.cs = cs;
        this.ledger = ledger;
        this.media = media;
        this.settings = settings;
        this.faults = faults;
        this.system = new TransactionTemplate(tm);
        this.system.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
        this.ipSalt = ipSalt;
    }

    // ---- the link (members)

    /** {@code token}: shown only when it is made; {@code url} the page it opens. */
    public record LinkView(boolean active, OffsetDateTime createdAt, String token, String url, boolean publicReporting) {
    }

    /** {@code GET /assets/{id}/public-token}: whether the asset has a live link (never the token itself). */
    public LinkView link(UUID assetId) {
        ledger.reachable(assetId);
        AssetPublicToken t = activeToken(assetId);
        return new LinkView(t != null, t == null ? null : t.getCreatedAt(), null, null, settings.current(currentOrg()).isPublicFaults());
    }

    /**
     * {@code POST /assets/{id}/public-token}: a new link for the asset, replacing (revoking) the one before; the token is
     * in the answer once. 404 {@code ASSET_NOT_FOUND}; 409 {@code ASSET_DISPOSED}.
     */
    @Transactional
    public LinkView rotate(UUID assetId) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        FaultRequestService.requireOnRegister(a.status());
        revokeActive(assetId);
        String token = FaultRules.newToken(RANDOM);
        AssetPublicToken t = new AssetPublicToken();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(currentOrg());
        t.setAssetId(assetId);
        t.setTokenHash(FaultRules.hash(token));
        t.setActive(true);
        cs.save(t);
        cs.flush();
        return new LinkView(true, t.getCreatedAt(), token, webUrl + "/f/" + token, settings.current(currentOrg()).isPublicFaults());
    }

    /** {@code DELETE /assets/{id}/public-token}: the link stops working (its page answers 404). */
    @Transactional
    public LinkView revoke(UUID assetId) {
        ledger.reachable(assetId);
        revokeActive(assetId);
        return new LinkView(false, null, null, null, settings.current(currentOrg()).isPublicFaults());
    }

    private void revokeActive(UUID assetId) {
        AssetPublicToken t = activeToken(assetId);
        if (t == null) return;
        t.setActive(false);
        t.setRevokedAt(AppTime.now());
        cs.save(t);
        cs.flush();
    }

    private AssetPublicToken activeToken(UUID assetId) {
        return AssetPublicToken.query(cs.getEm()).where(AssetPublicToken._assetId, assetId).andWhere(AssetPublicToken._active, true)
                .andWhereIsNull(AssetPublicToken._deletedAt).execute();
    }

    // ---- the page (no sign-in)

    /** All the page shows of the asset. */
    public record PageView(String assetName, String branchName, int maxPhotos) {
    }

    public record PhotoTicket(String key, String url, String method, Map<String, String> headers, Map<String, String> form,
                              java.time.Instant expiresAt) {
    }

    /** {@code photoKeys}: the keys of photos uploaded with {@link #photoTicket} tickets. */
    public record PublicReport(String description, Boolean usable, String name, String phone, List<String> photoKeys) {
    }

    /** The reference to quote, and nothing else. */
    public record Reported(String reference) {
    }

    private record Target(UUID organisationId, UUID assetId) {
    }

    /** {@code GET /public/faults/{token}}: the asset's name and branch. 404 {@code NOT_FOUND}. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PageView page(String token) {
        Target t = target(token);
        return SystemContext.run(() -> system.execute(s -> {
            TenantSession.bind(cs.getEm(), t.organisationId(), null);
            String[] asset = assetAndBranch(t);
            return new PageView(asset[0], asset[1], FaultRules.MAX_PUBLIC_PHOTOS);
        }));
    }

    /** {@code POST /public/faults/{token}/photos}: an upload ticket for one photo. 400 {@code FILE_TYPE_INVALID}, {@code FILE_TOO_LARGE}; 404. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PhotoTicket photoTicket(String token, String contentType, long size) {
        Target t = open(token);
        Uploads.Ticket ticket = media.ticketFor(t.organisationId(), Media.Kind.PHOTO, contentType, size);
        return new PhotoTicket(ticket.key(), ticket.url(), ticket.method(), ticket.headers(), ticket.form(), ticket.expiresAt());
    }

    /**
     * {@code POST /public/faults/{token}}: the report. 400 {@code DESCRIPTION_REQUIRED}, {@code USABLE_REQUIRED},
     * {@code NAME_TOO_LONG}, {@code PHONE_INVALID}, {@code TOO_MANY_PHOTOS}, and a photo's own checks; 404.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Reported report(String token, PublicReport in, String ip) {
        Target t = open(token);
        String description = FaultRules.description(in.description());
        boolean usable = FaultRules.usable(in.usable());
        String name = FaultRules.reporterName(in.name());
        String phone = FaultRules.reporterPhone(in.phone());
        List<String> keys = in.photoKeys() == null ? List.of() : in.photoKeys().stream().filter(Objects::nonNull).distinct().toList();
        if (keys.size() > FaultRules.MAX_PUBLIC_PHOTOS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + FaultRules.MAX_PUBLIC_PHOTOS + " photos.", "TOO_MANY_PHOTOS");
        }
        // the photos are checked and moved to their final keys first, outside any transaction (no connection held)
        List<Uploads.Confirmed> photos = new ArrayList<>();
        try {
            for (String key : keys) photos.add(media.checkUpload(t.organisationId(), Media.Kind.PHOTO, key));
            return SystemContext.run(() -> system.execute(s -> {
                TenantSession.bind(cs.getEm(), t.organisationId(), null);
                // checked again inside: the link revoked or reporting switched off meanwhile
                assetAndBranch(t);
                AssetLedger.AssetRef a = ledger.find(t.assetId());
                FaultRequest f = faults.newRequest(t.organisationId(), a, FaultRequest.Channel.PUBLIC_QR, description, usable);
                f.setReporterName(name);
                f.setReporterPhone(phone);
                f.setIpHash(FaultRules.ipHash(ipSalt, ip));
                cs.save(f);
                cs.flush();
                for (Uploads.Confirmed p : photos) {
                    media.recordCopy(t.organisationId(), Media.Kind.PHOTO, p.contentType(), p.size(), p.sha256(), p.key(), "fault-photo",
                            NOBODY, FaultRequestService.MEDIA_TARGET, f.getId());
                }
                faults.reported(f, name == null ? "a visitor (QR page)" : name + " (QR page)");
                return new Reported(f.getReference());
            }));
        } catch (RuntimeException e) {
            // nothing was recorded: the photos moved for it go
            for (Uploads.Confirmed p : photos) media.discard(p.key());
            throw e;
        }
    }

    /** {@link #target}, checked as the page is: reporting on, the token live, the asset on the register (404 otherwise). */
    private Target open(String token) {
        Target t = target(token);
        SystemContext.run(() -> system.execute(s -> {
            TenantSession.bind(cs.getEm(), t.organisationId(), null);
            return assetAndBranch(t);
        }));
        return t;
    }

    /** The organisation and asset of an active token; 404 {@code NOT_FOUND} for anything else (malformed, unknown, revoked). */
    private Target target(String token) {
        if (!FaultRules.looksLikeToken(token)) throw notFound();
        Target t = SystemContext.run(() -> system.execute(s -> cs.sql("SELECT organisation_id, asset_id FROM asset_public_token_find(:hash)")
                .param("hash", FaultRules.hash(token))
                .list(r -> new Target((UUID) r.get(0), (UUID) r.get(1))).stream().findFirst().orElse(null)));
        if (t == null) throw notFound();
        return t;
    }

    /**
     * The asset's name and its branch's name, with the organisation bound; 404 when public reporting is off or the asset
     * has left the register (or the token was revoked meanwhile).
     */
    private String[] assetAndBranch(Target t) {
        if (!settings.current(t.organisationId()).isPublicFaults()) throw notFound();
        AssetPublicToken token = AssetPublicToken.query(cs.getEm()).where(AssetPublicToken._assetId, t.assetId())
                .andWhere(AssetPublicToken._active, true).andWhereIsNull(AssetPublicToken._deletedAt).execute();
        if (token == null) throw notFound();
        AssetLedger.AssetRef a;
        try {
            a = ledger.find(t.assetId());
        } catch (ApiError e) {
            throw notFound();
        }
        if (com.pointregister.asset.application.AssetRules.gone(a.status())) throw notFound();
        String branch = cs.sql("SELECT name FROM branch WHERE id = :id").param("id", a.branchId()).scalar(String.class);
        return new String[]{a.name(), branch};
    }

    private static UUID currentOrg() {
        return com.pointregister.utils.CurrentUser.organisationId();
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "This fault link does not work.", "NOT_FOUND");
    }
}
