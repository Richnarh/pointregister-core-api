package com.pointregister.land.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.land.domain.*;
import com.pointregister.media.application.MediaService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * The Land pack (Phase 9): the parcels with their boundaries and flags (LAND_PARCELS) and their map, the document vault
 * (DOCUMENT_VAULT), ground rent and property rates paid (LEASES), court hearings (COURT_DATES) and patrols with the
 * encroachments they find (ENCROACHMENT). The parcel's own fields (its due dates, next court date, last inspection,
 * encroachment) are kept current through the asset service, so the tracked-date reminders announce them. Each answers
 * 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class LandService {
    public static final String DOCUMENT_TARGET = "land_document";
    public static final String PATROL_TARGET = "land_patrol";
    /** The most rows a list answers; a list that reaches it is cut off (the controller says so with X-Result-Truncated). */
    public static final int MAX_ROWS = 5000;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PARCELS = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'LAND' AND top.code = 'PARCELS' AND top.deleted_at IS NULL)";
    private static final Set<String> ACTIONS = Set.of("WARNING_LETTER", "STOP_WORK_NOTICE", "POLICE", "COURT", "DEMOLITION", "NEGOTIATION", "OTHER");

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final MediaService media;

    public LandService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger, AssetService assets,
                       MediaService media) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.assets = assets;
        this.media = media;
    }

    // ---- views and requests

    public record ParcelLine(UUID assetId, String code, String name, UUID branchId, String branchName, String parcelNumber, String tenure, String landUse,
                             BigDecimal recordedAcres, BigDecimal measuredAcres, String digitalAddress, String titleNumber, String lessee,
                             LocalDate leaseExpiry, BigDecimal groundRent, LocalDate groundRentDue, LocalDate ratesDue, String litigation,
                             String suitNumber, LocalDate nextCourtDate, LocalDate lastInspected, int openEncroachments, List<LandRules.Flag> flags) {
    }

    /** {@code truncated}: the parcels reached MAX_ROWS, so the counts and totals cover only those. */
    public record Parcels(int parcels, BigDecimal acres, Map<LandRules.Flag, Integer> flagged, boolean truncated, PagedResult<ParcelLine> page) {
    }

    public record ParcelDetail(ParcelLine parcel, List<LandRules.Point> boundary, List<DocumentView> documents, List<PaymentView> payments,
                               List<HearingView> hearings, List<PatrolView> patrols, List<EncroachmentView> encroachments) {
    }

    public record DocumentIn(UUID parcelId, LandDocument.DocType docType, String title, String reference, LocalDate issuedOn, LocalDate expiresOn,
                             UUID mediaId, String notes) {
    }

    public record DocumentView(UUID id, UUID parcelId, String parcelCode, String parcelName, LandDocument.DocType docType, String title, String reference,
                               LocalDate issuedOn, LocalDate expiresOn, UUID mediaId, String fileName, String notes, String createdBy, long version) {
    }

    public record PaymentIn(LandPayment.Kind kind, Integer year, BigDecimal amount, String currency, LocalDate paidOn, String paidTo, String reference) {
    }

    public record PaymentView(UUID id, UUID parcelId, String parcelCode, String parcelName, LandPayment.Kind kind, int year, BigDecimal amount,
                              String currency, LocalDate paidOn, String paidTo, String reference, String createdBy) {
    }

    public record HearingIn(Long version, String suitNumber, String court, LocalDate hearingOn, String purpose, String lawyer, LandHearing.Status status,
                            String outcome, LocalDate adjournedTo) {
    }

    public record HearingView(UUID id, UUID parcelId, String parcelCode, String parcelName, String suitNumber, String court, LocalDate hearingOn,
                              String purpose, String lawyer, LandHearing.Status status, String outcome, LocalDate adjournedTo, long version) {
    }

    public record EncroachmentIn(LandEncroachment.Kind kind, String description, String encroacher) {
    }

    public record PatrolIn(LocalDate visitedOn, String visitedBy, Boolean pillarsIntact, Boolean signboardStanding, String note, BigDecimal latitude,
                           BigDecimal longitude, List<EncroachmentIn> encroachments, List<UUID> mediaIds) {
    }

    public record PatrolView(UUID id, UUID parcelId, LocalDate visitedOn, String visitedBy, Boolean pillarsIntact, Boolean signboardStanding,
                             boolean encroachmentFound, String note, BigDecimal latitude, BigDecimal longitude, List<UUID> mediaIds) {
    }

    public record ActionIn(Long version, LocalDate on, String action, String note, Boolean resolve) {
    }

    public record EncroachmentView(UUID id, UUID parcelId, String parcelCode, String parcelName, UUID patrolId, LocalDate foundOn,
                                   LandEncroachment.Kind kind, String description, String encroacher, JsonNode actions, LandEncroachment.Status status,
                                   LocalDate resolvedOn, long version) {
    }

    // ---- parcels and their map

    /**
     * {@code GET /land/parcels}: the parcels in reach with their tenure, area (recorded and from the boundary), lease,
     * ground rent, rates, litigation and patrols, and their flags; with the total area and how many carry each flag.
     */
    public Parcels parcels(UUID branchId, String sector, LandRules.Flag flag, String q, Pageable pageable) {
        require("LAND_PARCELS", "Land parcels");
        List<ParcelLine> all = parcelLines(branchId, sector, null, new HashMap<>());
        Map<LandRules.Flag, Integer> flagged = new EnumMap<>(LandRules.Flag.class);
        all.forEach(l -> l.flags().forEach(f -> flagged.merge(f, 1, Integer::sum)));
        BigDecimal acres = all.stream().map(l -> l.recordedAcres() != null ? l.recordedAcres() : l.measuredAcres()).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        String like = q == null || q.isBlank() ? null : q.strip().toLowerCase(Locale.ROOT);
        List<ParcelLine> shown = all.stream().filter(l -> flag == null || l.flags().contains(flag))
                .filter(l -> like == null || java.util.stream.Stream.of(l.code(), l.name(), l.parcelNumber(), l.titleNumber(), l.digitalAddress(), l.lessee())
                        .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains(like)))
                .toList();
        return new Parcels(all.size(), acres, flagged, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /land/parcels/{id}}: a parcel with its boundary, documents, payments, hearings, patrols and encroachments. */
    public ParcelDetail parcel(UUID id) {
        require("LAND_PARCELS", "Land parcels");
        AssetLedger.AssetRef a = parcelRef(id);
        Map<String, Object> p = new HashMap<>();
        p.put("one", a.id());
        ParcelLine line = parcelLines(null, null, " AND a.id = :one", p).stream().findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND"));
        String boundary = cs.sql("SELECT attributes ->> 'gps_boundary' FROM asset WHERE id = :id").param("id", a.id()).scalar(String.class);
        return new ParcelDetail(line, LandRules.boundaryOrEmpty(boundary), documentViews(" AND d.asset_id = :parcel", Map.of("parcel", a.id())),
                paymentViews(" AND x.asset_id = :parcel", Map.of("parcel", a.id())), hearingViews(" AND h.asset_id = :parcel", Map.of("parcel", a.id())),
                patrols(a.id()), encroachmentViews(" AND e.asset_id = :parcel", Map.of("parcel", a.id())));
    }

    /**
     * {@code GET /land/map}: the parcels in reach as GeoJSON: each a polygon from its boundary (a point when it has one
     * corner), with its code, parcel number, tenure, state (ENCROACHED, IN_LITIGATION, LEASED or FREE) and flags; those
     * without a boundary are left out ({@code withoutBoundary} counts them).
     */
    public ObjectNode map(UUID branchId, String sector) {
        require("LAND_PARCELS", "Land parcels");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        ObjectNode fc = JsonNodeFactory.instance.objectNode();
        fc.put("type", "FeatureCollection");
        ArrayNode features = fc.putArray("features");
        Map<UUID, ParcelLine> lines = new HashMap<>();
        parcelLines(branchId, sector, null, new HashMap<>()).forEach(l -> lines.put(l.assetId(), l));
        int[] without = new int[1];
        cs.sql("SELECT a.id AS id, a.attributes ->> 'gps_boundary' AS boundary FROM asset a WHERE a.deleted_at IS NULL"
                        + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN " + PARCELS + where + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    ParcelLine l = lines.get((UUID) r.get(0));
                    List<LandRules.Point> b = LandRules.boundaryOrEmpty(r.getString(1));
                    if (l == null || b.isEmpty()) {
                        without[0]++;
                        return null;
                    }
                    ObjectNode f = features.addObject();
                    f.put("type", "Feature");
                    ObjectNode g = f.putObject("geometry");
                    if (b.size() == 1) {
                        g.put("type", "Point");
                        g.putArray("coordinates").add(b.getFirst().lng()).add(b.getFirst().lat());
                    } else {
                        g.put("type", "Polygon");
                        ArrayNode ring = g.putArray("coordinates").addArray();
                        for (LandRules.Point pt : b) ring.addArray().add(pt.lng()).add(pt.lat());
                        // a closed ring: back to the first corner
                        LandRules.Point first = b.getFirst();
                        LandRules.Point last = b.getLast();
                        if (first.lat() != last.lat() || first.lng() != last.lng()) ring.addArray().add(first.lng()).add(first.lat());
                    }
                    ObjectNode props = f.putObject("properties");
                    props.put("assetId", l.assetId().toString());
                    props.put("code", l.code());
                    props.put("name", l.name());
                    props.put("parcelNumber", l.parcelNumber());
                    props.put("tenure", l.tenure());
                    props.put("acres", l.recordedAcres() != null ? l.recordedAcres() : l.measuredAcres());
                    props.put("state", l.flags().contains(LandRules.Flag.ENCROACHED) ? "ENCROACHED"
                            : l.flags().contains(LandRules.Flag.IN_LITIGATION) ? "IN_LITIGATION" : l.lessee() != null ? "LEASED" : "FREE");
                    ArrayNode fl = props.putArray("flags");
                    l.flags().forEach(x -> fl.add(x.name()));
                    return null;
                });
        fc.put("withoutBoundary", without[0]);
        return fc;
    }

    private List<ParcelLine> parcelLines(UUID branchId, String sector, String extra, Map<String, Object> p) {
        String where = scope(branchId, sector, p) + (extra == null ? "" : extra);
        LocalDate today = AppTime.today();
        return cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.branch_id AS branch, b.name AS branch_name,
                               a.attributes ->> 'parcel_number' AS parcel, a.attributes ->> 'land_tenure' AS tenure, a.attributes ->> 'land_use' AS land_use,
                               a.attributes ->> 'area_acres' AS acres, a.attributes ->> 'gps_boundary' AS boundary,
                               a.attributes ->> 'digital_address' AS gps, a.attributes ->> 'land_title_number' AS title, a.attributes ->> 'lessee' AS lessee,
                               a.attributes ->> 'lease_expiry' AS lease_end, a.attributes ->> 'ground_rent_amount' AS rent,
                               a.attributes ->> 'ground_rent_due' AS rent_due, a.attributes ->> 'property_rates_due' AS rates_due,
                               a.attributes ->> 'litigation_status' AS litigation, a.attributes ->> 'suit_number' AS suit,
                               a.attributes ->> 'next_court_date' AS court, a.attributes ->> 'last_inspection_date' AS inspected,
                               (SELECT count(*) FROM land_encroachment e WHERE e.asset_id = a.id AND e.status = 'OPEN' AND e.deleted_at IS NULL) AS open_enc
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN\s""" + PARCELS + where
                        + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    List<LandRules.Point> boundary = LandRules.boundaryOrEmpty(r.getString(9));
                    BigDecimal recorded = LandRules.decimal(r.getString(8));
                    int open = ((Number) r.get(21)).intValue();
                    LandRules.Parcel parcel = new LandRules.Parcel(boundary, recorded, LandRules.date(r.getString(13)), LandRules.date(r.getString(15)),
                            LandRules.date(r.getString(16)), r.getString(17), LandRules.date(r.getString(19)), LandRules.date(r.getString(20)), open > 0);
                    return new ParcelLine((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4), r.getString(5), r.getString(6),
                            r.getString(7), recorded, LandRules.acres(boundary), r.getString(10), r.getString(11), r.getString(12),
                            LandRules.date(r.getString(13)), LandRules.decimal(r.getString(14)), LandRules.date(r.getString(15)),
                            LandRules.date(r.getString(16)), r.getString(17), r.getString(18), LandRules.date(r.getString(19)),
                            LandRules.date(r.getString(20)), open, LandRules.flags(parcel, today));
                });
    }

    // ---- the document vault

    /** {@code GET /land/documents}: the parcels' documents in reach (?parcelId=&docType=&expiringWithin=days), newest first. */
    public List<DocumentView> documents(UUID parcelId, LandDocument.DocType docType, Integer expiringWithin, UUID branchId) {
        require("DOCUMENT_VAULT", "Document vault");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder();
        if (parcelId != null) {
            w.append(" AND d.asset_id = :parcel");
            p.put("parcel", parcelRef(parcelId).id());
        }
        if (docType != null) {
            w.append(" AND d.doc_type = :type");
            p.put("type", docType.name());
        }
        if (expiringWithin != null) {
            w.append(" AND d.expires_on IS NOT NULL AND d.expires_on <= :until");
            p.put("until", AppTime.today().plusDays(Math.max(0, expiringWithin)));
        }
        return documentViews(w + scope(branchId, null, p), p);
    }

    /** {@code POST /land/documents}: a document filed on a parcel with its file (an uploaded DOCUMENT or photo). 400 {@code FILE_REQUIRED}, {@code DATES_INVALID}. */
    @Transactional
    public DocumentView fileDocument(DocumentIn in) {
        require("DOCUMENT_VAULT", "Document vault");
        if (in == null || in.parcelId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the parcel.", "PARCEL_REQUIRED");
        AssetLedger.AssetRef a = parcelRef(in.parcelId());
        if (in.docType() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the kind of document.", "TYPE_REQUIRED");
        if (in.mediaId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Attach the document's file.", "FILE_REQUIRED");
        if (in.issuedOn() != null && in.expiresOn() != null && in.expiresOn().isBefore(in.issuedOn())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It expires after it is issued.", "DATES_INVALID");
        }
        LandDocument d = new LandDocument();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(CurrentUser.organisationId());
        d.setAssetId(a.id());
        d.setDocType(in.docType());
        d.setTitle(LandRules.required(in.title(), 200, "TITLE_REQUIRED", "Give the document a title."));
        d.setReference(LandRules.text(in.reference(), 100, "TEXT_TOO_LONG"));
        d.setIssuedOn(in.issuedOn());
        d.setExpiresOn(in.expiresOn());
        d.setMediaId(in.mediaId());
        d.setNotes(LandRules.text(in.notes(), 1000, "TEXT_TOO_LONG"));
        cs.save(d);
        cs.flush();
        media.attach(in.mediaId(), DOCUMENT_TARGET, d.getId(), true);
        return documentViews(" AND d.id = :id", Map.of("id", d.getId())).getFirst();
    }

    private List<DocumentView> documentViews(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT d.id AS id, d.asset_id AS parcel, a.code AS code, a.name AS name, d.doc_type AS type, d.title AS title, d.reference AS ref,
                               d.issued_on AS issued, d.expires_on AS expires, d.media_id AS media, m.file_name AS file, d.notes AS notes,
                               d.created_by AS created_by, d.version AS version
                        FROM land_document d JOIN asset a ON a.id = d.asset_id LEFT JOIN media m ON m.id = d.media_id
                        WHERE d.deleted_at IS NULL""" + where + " ORDER BY d.created_at DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new DocumentView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), LandDocument.DocType.valueOf(r.getString(4)),
                        r.getString(5), r.getString(6), localDate(r.get(7)), localDate(r.get(8)), (UUID) r.get(9), r.getString(10), r.getString(11),
                        r.getString(12), ((Number) r.get(13)).longValue()));
    }

    // ---- ground rent and rates

    /** {@code GET /land/payments}: ground rent and rates paid (?parcelId=&kind=&year=&branchId=), newest first. */
    public List<PaymentView> payments(UUID parcelId, LandPayment.Kind kind, Integer year, UUID branchId) {
        require("LEASES", "Leases");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder();
        if (parcelId != null) {
            w.append(" AND x.asset_id = :parcel");
            p.put("parcel", parcelRef(parcelId).id());
        }
        if (kind != null) {
            w.append(" AND x.kind = :kind");
            p.put("kind", kind.name());
        }
        if (year != null) {
            w.append(" AND x.period_year = :year");
            p.put("year", year);
        }
        return paymentViews(w + scope(branchId, null, p), p);
    }

    /**
     * {@code POST /land/parcels/{id}/payments}: ground rent or property rates paid for a year; the parcel's due date of
     * that kind moves on a year. 400 {@code KIND_REQUIRED}, {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE}; 409
     * {@code YEAR_PAID}.
     */
    @Transactional
    public PaymentView pay(UUID parcelId, PaymentIn in) {
        require("LEASES", "Leases");
        AssetLedger.AssetRef a = parcelRef(parcelId);
        if (in == null || in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Ground rent or property rates?", "KIND_REQUIRED");
        if (in.amount() == null || in.amount().signum() <= 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount paid.", "AMOUNT_INVALID");
        LocalDate paidOn = in.paidOn() == null ? AppTime.today() : in.paidOn();
        if (paidOn.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Not in the future.", "DATE_IN_FUTURE");
        int year = in.year() == null ? paidOn.getYear() : in.year();
        boolean paid = LandPayment.query(cs.getEm()).where(LandPayment._assetId, a.id()).andWhere(LandPayment._kind, in.kind())
                .andWhere(LandPayment._periodYear, year).andWhereIsNull(LandPayment._deletedAt).count() > 0;
        if (paid) throw new ApiError(HttpStatus.CONFLICT, "That year is paid already.", "YEAR_PAID");
        LandPayment x = new LandPayment();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setAssetId(a.id());
        x.setKind(in.kind());
        x.setPeriodYear(year);
        x.setAmount(in.amount().setScale(2, RoundingMode.HALF_UP));
        String cur = in.currency() == null || in.currency().isBlank() ? "GHS" : in.currency().strip().toUpperCase(Locale.ROOT);
        if (!cur.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is three letters, like GHS.", "CURRENCY_INVALID");
        x.setCurrency(cur);
        x.setPaidOn(paidOn);
        x.setPaidTo(LandRules.text(in.paidTo(), 160, "TEXT_TOO_LONG"));
        x.setReference(LandRules.text(in.reference(), 100, "TEXT_TOO_LONG"));
        cs.save(x);
        cs.flush();
        String field = in.kind() == LandPayment.Kind.GROUND_RENT ? "ground_rent_due" : "property_rates_due";
        LocalDate due = LandRules.date(attribute(a.id(), field));
        setFields(a.id(), Map.of(field, LandRules.nextDue(due, year, paidOn).toString()), List.of());
        return paymentViews(" AND x.id = :id", Map.of("id", x.getId())).getFirst();
    }

    private List<PaymentView> paymentViews(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT x.id AS id, x.asset_id AS parcel, a.code AS code, a.name AS name, x.kind AS kind, x.period_year AS year, x.amount AS amount,
                               x.currency AS currency, x.paid_on AS paid_on, x.paid_to AS paid_to, x.reference AS ref, x.created_by AS created_by
                        FROM land_payment x JOIN asset a ON a.id = x.asset_id
                        WHERE x.deleted_at IS NULL""" + where + " ORDER BY x.paid_on DESC, x.created_at DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new PaymentView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), LandPayment.Kind.valueOf(r.getString(4)),
                        ((Number) r.get(5)).intValue(), (BigDecimal) r.get(6), r.getString(7), localDate(r.get(8)), r.getString(9), r.getString(10),
                        r.getString(11)));
    }

    // ---- court hearings

    /** {@code GET /land/hearings}: the hearings in reach (?from=&to=&parcelId=&branchId=; by default from today), soonest first: the court diary. */
    public List<HearingView> hearings(LocalDate from, LocalDate to, UUID parcelId, UUID branchId) {
        require("COURT_DATES", "Court dates");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(" AND h.hearing_on >= :from");
        p.put("from", from == null ? AppTime.today() : from);
        if (to != null) {
            w.append(" AND h.hearing_on <= :to");
            p.put("to", to);
        }
        if (parcelId != null) {
            w.append(" AND h.asset_id = :parcel");
            p.put("parcel", parcelRef(parcelId).id());
        }
        return hearingViews(w + scope(branchId, null, p), p);
    }

    /**
     * {@code POST /land/parcels/{id}/hearings}: a hearing of the parcel's suit; the parcel's next court date becomes its
     * soonest hearing to come, its suit number this one's (when given), and its litigation Pending. 400
     * {@code COURT_REQUIRED}, {@code DATE_REQUIRED}.
     */
    @Transactional
    public HearingView addHearing(UUID parcelId, HearingIn in) {
        require("COURT_DATES", "Court dates");
        AssetLedger.AssetRef a = parcelRef(parcelId);
        if (in == null || in.hearingOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the hearing date.", "DATE_REQUIRED");
        LandHearing h = new LandHearing();
        h.setId(JavaUtils.genId());
        h.setOrganisationId(CurrentUser.organisationId());
        h.setAssetId(a.id());
        String suit = LandRules.text(in.suitNumber(), 60, "TEXT_TOO_LONG");
        h.setSuitNumber(suit != null ? suit : attribute(a.id(), "suit_number"));
        h.setCourt(LandRules.required(in.court(), 160, "COURT_REQUIRED", "Name the court."));
        h.setHearingOn(in.hearingOn());
        h.setPurpose(LandRules.text(in.purpose(), 200, "TEXT_TOO_LONG"));
        h.setLawyer(LandRules.text(in.lawyer(), 160, "TEXT_TOO_LONG"));
        cs.save(h);
        cs.flush();
        followHearings(a.id(), h.getSuitNumber());
        return hearingViews(" AND h.id = :id", Map.of("id", h.getId())).getFirst();
    }

    /**
     * {@code PATCH /land/hearings/{id}}: a hearing's outcome {version, status HEARD|ADJOURNED|JUDGMENT|STRUCK_OUT|SETTLED,
     * outcome, adjournedTo}: adjourned to a day, the next hearing is added; judgment, struck out or settled, the parcel's
     * litigation follows. 400 {@code ADJOURNED_TO_REQUIRED}.
     */
    @Transactional
    public HearingView updateHearing(UUID id, HearingIn in) {
        require("COURT_DATES", "Court dates");
        LandHearing h = id == null ? null : LandHearing.query(cs.getEm()).where(LandHearing._id, id).andWhereIsNull(LandHearing._deletedAt).execute();
        if (h == null || !inReach(h.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Hearing not found", "HEARING_NOT_FOUND");
        lock(h, in == null ? null : in.version());
        if (in.status() != null) h.setStatus(in.status());
        if (in.outcome() != null) h.setOutcome(LandRules.text(in.outcome(), 2000, "TEXT_TOO_LONG"));
        if (in.court() != null) h.setCourt(LandRules.required(in.court(), 160, "COURT_REQUIRED", "Name the court."));
        if (in.lawyer() != null) h.setLawyer(LandRules.text(in.lawyer(), 160, "TEXT_TOO_LONG"));
        if (h.getStatus() == LandHearing.Status.ADJOURNED) {
            if (in.adjournedTo() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the date it was adjourned to.", "ADJOURNED_TO_REQUIRED");
            if (!in.adjournedTo().isAfter(h.getHearingOn())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "It is adjourned to a day after the hearing (" + h.getHearingOn() + ").", "ADJOURNED_TO_INVALID");
            }
            if (!in.adjournedTo().equals(h.getAdjournedTo())) {
                h.setAdjournedTo(in.adjournedTo());
                LandHearing next = new LandHearing();
                next.setId(JavaUtils.genId());
                next.setOrganisationId(h.getOrganisationId());
                next.setAssetId(h.getAssetId());
                next.setSuitNumber(h.getSuitNumber());
                next.setCourt(h.getCourt());
                next.setHearingOn(in.adjournedTo());
                next.setPurpose("Adjourned from " + h.getHearingOn());
                next.setLawyer(h.getLawyer());
                cs.save(next);
            }
        }
        cs.save(h);
        cs.flush();
        followHearings(h.getAssetId(), h.getSuitNumber());
        if (h.getStatus() == LandHearing.Status.JUDGMENT || h.getStatus() == LandHearing.Status.SETTLED || h.getStatus() == LandHearing.Status.STRUCK_OUT) {
            boolean more = LandHearing.query(cs.getEm()).where(LandHearing._assetId, h.getAssetId()).andWhere(LandHearing._status, LandHearing.Status.SCHEDULED)
                    .andWhereIsNull(LandHearing._deletedAt).count() > 0;
            if (!more) setFields(h.getAssetId(), Map.of("litigation_status", h.getStatus() == LandHearing.Status.JUDGMENT ? "Judgment given" : "Settled"),
                    List.of());
        }
        return hearingViews(" AND h.id = :id", Map.of("id", h.getId())).getFirst();
    }

    /** The parcel's next court date (its soonest scheduled hearing from today, cleared when none), suit and litigation. */
    private void followHearings(UUID asset, String suit) {
        LocalDate next = cs.sql("SELECT min(hearing_on) FROM land_hearing WHERE asset_id = :a AND status = 'SCHEDULED' AND deleted_at IS NULL"
                + " AND hearing_on >= :today").param("a", asset).param("today", AppTime.today()).list(r -> localDate(r.get(0))).stream()
                .filter(Objects::nonNull).findFirst().orElse(null);
        Map<String, Object> set = new HashMap<>();
        List<String> clear = new ArrayList<>();
        if (next != null) set.put("next_court_date", next.toString());
        else clear.add("next_court_date");
        if (suit != null) set.put("suit_number", suit);
        String litigation = LandRules.litigation(attribute(asset, "litigation_status"), next != null);
        if (litigation != null) set.put("litigation_status", litigation);
        setFields(asset, set, clear);
    }

    private List<HearingView> hearingViews(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT h.id AS id, h.asset_id AS parcel, a.code AS code, a.name AS name, h.suit_number AS suit, h.court AS court, h.hearing_on AS on_day,
                               h.purpose AS purpose, h.lawyer AS lawyer, h.status AS status, h.outcome AS outcome, h.adjourned_to AS adjourned, h.version AS version
                        FROM land_hearing h JOIN asset a ON a.id = h.asset_id
                        WHERE h.deleted_at IS NULL""" + where + " ORDER BY h.hearing_on, a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new HearingView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                        localDate(r.get(6)), r.getString(7), r.getString(8), LandHearing.Status.valueOf(r.getString(9)), r.getString(10),
                        localDate(r.get(11)), ((Number) r.get(12)).longValue()));
    }

    // ---- patrols and encroachments

    /**
     * {@code POST /land/parcels/{id}/patrols}: a visit to a parcel: pillars, signboard, a note, where the patrol stood,
     * its photos, and each encroachment found (opened as a case). The parcel's last inspected date and encroachment flag
     * follow. 400 {@code DATE_IN_FUTURE}.
     */
    @Transactional
    public ParcelDetail patrol(UUID parcelId, PatrolIn in) {
        require("ENCROACHMENT", "Encroachment");
        AssetLedger.AssetRef a = parcelRef(parcelId);
        LocalDate on = in == null || in.visitedOn() == null ? AppTime.today() : in.visitedOn();
        if (on.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Not in the future.", "DATE_IN_FUTURE");
        List<EncroachmentIn> found = in == null || in.encroachments() == null ? List.of() : in.encroachments().stream().filter(Objects::nonNull).toList();
        LandPatrol pt = new LandPatrol();
        pt.setId(JavaUtils.genId());
        pt.setOrganisationId(CurrentUser.organisationId());
        pt.setAssetId(a.id());
        pt.setVisitedOn(on);
        pt.setVisitedBy(in == null ? null : LandRules.text(in.visitedBy(), 160, "TEXT_TOO_LONG"));
        pt.setPillarsIntact(in == null ? null : in.pillarsIntact());
        pt.setSignboardStanding(in == null ? null : in.signboardStanding());
        pt.setEncroachmentFound(!found.isEmpty());
        pt.setNote(in == null ? null : LandRules.text(in.note(), 2000, "TEXT_TOO_LONG"));
        if (in != null && in.latitude() != null && in.longitude() != null) {
            pt.setLatitude(in.latitude().setScale(6, RoundingMode.HALF_UP));
            pt.setLongitude(in.longitude().setScale(6, RoundingMode.HALF_UP));
        }
        cs.save(pt);
        for (EncroachmentIn e : found) {
            LandEncroachment x = new LandEncroachment();
            x.setId(JavaUtils.genId());
            x.setOrganisationId(CurrentUser.organisationId());
            x.setAssetId(a.id());
            x.setPatrolId(pt.getId());
            x.setFoundOn(on);
            if (e.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the encroachment is.", "KIND_REQUIRED");
            x.setKind(e.kind());
            x.setDescription(LandRules.required(e.description(), 1000, "DESCRIPTION_REQUIRED", "Describe the encroachment."));
            x.setEncroacher(LandRules.text(e.encroacher(), 160, "TEXT_TOO_LONG"));
            cs.save(x);
        }
        cs.flush();
        if (in != null && in.mediaIds() != null) in.mediaIds().stream().filter(Objects::nonNull).distinct().forEach(m -> media.attach(m, PATROL_TARGET, pt.getId(), true));
        LocalDate last = LandRules.date(attribute(a.id(), "last_inspection_date"));
        Map<String, Object> set = new HashMap<>();
        if (last == null || on.isAfter(last)) set.put("last_inspection_date", on.toString());
        set.put("encroachment", openEncroachments(a.id()) > 0);
        setFields(a.id(), set, List.of());
        return parcel(a.id());
    }

    /** {@code GET /land/encroachments}: the encroachments in reach (?status=OPEN|RESOLVED&parcelId=&branchId=), newest first. */
    public List<EncroachmentView> encroachments(LandEncroachment.Status status, UUID parcelId, UUID branchId) {
        require("ENCROACHMENT", "Encroachment");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder();
        if (status != null) {
            w.append(" AND e.status = :status");
            p.put("status", status.name());
        }
        if (parcelId != null) {
            w.append(" AND e.asset_id = :parcel");
            p.put("parcel", parcelRef(parcelId).id());
        }
        return encroachmentViews(w + scope(branchId, null, p), p);
    }

    /**
     * {@code POST /land/encroachments/{id}/actions}: an action on an encroachment {version, action WARNING_LETTER|
     * STOP_WORK_NOTICE|POLICE|COURT|DEMOLITION|NEGOTIATION|OTHER, on?, note?, resolve?}; resolved, the parcel's flag
     * follows. 400 {@code ACTION_INVALID}; 409 {@code ENCROACHMENT_RESOLVED}.
     */
    @Transactional
    public EncroachmentView act(UUID id, ActionIn in) {
        require("ENCROACHMENT", "Encroachment");
        LandEncroachment e = id == null ? null : LandEncroachment.query(cs.getEm()).where(LandEncroachment._id, id)
                .andWhereIsNull(LandEncroachment._deletedAt).execute();
        if (e == null || !inReach(e.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Encroachment not found", "ENCROACHMENT_NOT_FOUND");
        lock(e, in == null ? null : in.version());
        if (e.getStatus() == LandEncroachment.Status.RESOLVED) throw new ApiError(HttpStatus.CONFLICT, "This encroachment is resolved.", "ENCROACHMENT_RESOLVED");
        LocalDate on = in.on() == null ? AppTime.today() : in.on();
        if (on.isAfter(AppTime.today()) || (e.getFoundOn() != null && on.isBefore(e.getFoundOn()))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The date falls between the day it was found (" + e.getFoundOn() + ") and today.", "DATE_INVALID");
        }
        String note = LandRules.text(in.note(), 500, "TEXT_TOO_LONG");
        boolean resolve = Boolean.TRUE.equals(in.resolve());
        ArrayNode list = (ArrayNode) JSON.readTree(e.getActions());
        if (in.action() != null) {
            String action = in.action().strip().toUpperCase(Locale.ROOT);
            if (!ACTIONS.contains(action)) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose one of " + new TreeSet<>(ACTIONS) + ".", "ACTION_INVALID");
            ObjectNode a = list.addObject();
            a.put("on", on.toString());
            a.put("action", action);
            if (note != null) a.put("note", note);
        }
        if (resolve) {
            // resolving is logged too, with its note when no other action carried it
            ObjectNode r = list.addObject();
            r.put("on", on.toString());
            r.put("action", "RESOLVED");
            if (note != null && in.action() == null) r.put("note", note);
            e.setStatus(LandEncroachment.Status.RESOLVED);
            e.setResolvedOn(on);
        }
        e.setActions(JSON.writeValueAsString(list));
        cs.save(e);
        cs.flush();
        setFields(e.getAssetId(), Map.of("encroachment", openEncroachments(e.getAssetId()) > 0), List.of());
        return encroachmentViews(" AND e.id = :id", Map.of("id", e.getId())).getFirst();
    }

    private long openEncroachments(UUID asset) {
        return LandEncroachment.query(cs.getEm()).where(LandEncroachment._assetId, asset).andWhere(LandEncroachment._status, LandEncroachment.Status.OPEN)
                .andWhereIsNull(LandEncroachment._deletedAt).count();
    }

    private List<PatrolView> patrols(UUID asset) {
        return LandPatrol.query(cs.getEm()).where(LandPatrol._assetId, asset).andWhereIsNull(LandPatrol._deletedAt).orderByDesc(LandPatrol._visitedOn)
                .limit(20).list().stream()
                .map(t -> new PatrolView(t.getId(), t.getAssetId(), t.getVisitedOn(), t.getVisitedBy(), t.getPillarsIntact(), t.getSignboardStanding(),
                        t.isEncroachmentFound(), t.getNote(), t.getLatitude(), t.getLongitude(),
                        media.listFor(PATROL_TARGET, t.getId()).stream().map(MediaService.MediaView::id).toList()))
                .toList();
    }

    private List<EncroachmentView> encroachmentViews(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT e.id AS id, e.asset_id AS parcel, a.code AS code, a.name AS name, e.patrol_id AS patrol, e.found_on AS found_on, e.kind AS kind,
                               e.description AS description, e.encroacher AS encroacher, e.actions::text AS actions, e.status AS status,
                               e.resolved_on AS resolved_on, e.version AS version
                        FROM land_encroachment e JOIN asset a ON a.id = e.asset_id
                        WHERE e.deleted_at IS NULL""" + where + " ORDER BY e.found_on DESC, e.created_at DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new EncroachmentView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), (UUID) r.get(4), localDate(r.get(5)),
                        LandEncroachment.Kind.valueOf(r.getString(6)), r.getString(7), r.getString(8), JSON.readTree(r.getString(9)),
                        LandEncroachment.Status.valueOf(r.getString(10)), localDate(r.get(11)), ((Number) r.get(12)).longValue()));
    }

    // ---- helpers

    /** For the media hooks: whether the signed-in person can see this document or patrol (its parcel in reach). */
    public boolean canSee(String targetType, UUID id) {
        String table = DOCUMENT_TARGET.equals(targetType) ? "land_document" : PATROL_TARGET.equals(targetType) ? "land_patrol" : null;
        if (table == null || id == null) return false;
        UUID asset = cs.sql("SELECT asset_id FROM " + table + " WHERE id = :id AND deleted_at IS NULL").param("id", id).list(r -> (UUID) r.get(0))
                .stream().findFirst().orElse(null);
        return asset != null && inReach(asset);
    }

    /** The parcel in reach (404), one of the pack's parcels (400 {@code NOT_A_PARCEL}). */
    private AssetLedger.AssetRef parcelRef(UUID id) {
        AssetLedger.AssetRef a = ledger.reachable(id);
        Long n = cs.sql("SELECT count(*) FROM asset a WHERE a.id = :id AND a.category_id IN " + PARCELS).param("id", a.id()).scalar(Long.class);
        if (n == null || n == 0) throw new ApiError(HttpStatus.BAD_REQUEST, "This is not a land parcel.", "NOT_A_PARCEL");
        return a;
    }

    private boolean inReach(UUID asset) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(null, null, p);
        p.put("id", asset);
        Long n = cs.sql("SELECT count(*) FROM asset a WHERE a.id = :id" + where).params(p).scalar(Long.class);
        return n != null && n > 0;
    }

    private String attribute(UUID asset, String key) {
        return cs.sql("SELECT attributes ->> :k FROM asset WHERE id = :id").param("k", key).param("id", asset).scalar(String.class);
    }

    /** The parcel's own fields set or cleared through the asset service (its event, its audit, its tracked dates). */
    private void setFields(UUID asset, Map<String, Object> set, List<String> clear) {
        AssetService.AssetView now = assets.get(asset);
        ObjectNode attrs = now.attributes() == null ? JsonNodeFactory.instance.objectNode() : ((ObjectNode) now.attributes()).deepCopy();
        boolean changed = false;
        for (Map.Entry<String, Object> e : set.entrySet()) {
            JsonNode before = attrs.get(e.getKey());
            JsonNode after = JSON.valueToTree(e.getValue());
            if (before == null || !before.equals(after)) {
                attrs.set(e.getKey(), after);
                changed = true;
            }
        }
        for (String k : clear) if (attrs.remove(k) != null) changed = true;
        if (!changed) return;
        assets.update(asset, new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    /** The asset filter (on {@code a}): the LAND sector, the branches in reach (narrowed to a branch), the sector reach and switcher. */
    private String scope(UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'LAND'");
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path = branches.getReachable(branchId).getPath();
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            within = within == null ? subtree : subtree.stream().filter(within::contains).toList();
        }
        if (within != null) {
            if (within.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.sector_code IN (:reachSectors)");
            p.put("reachSectors", List.copyOf(sectors.codes()));
        }
        if (sector != null && !sector.isBlank()) {
            String code = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(code);
            w.append(" AND a.sector_code = :sector");
            p.put("sector", code);
        }
        return w.toString();
    }

    static LocalDate localDate(Object v) {
        return switch (v) {
            case null -> null;
            case LocalDate d -> d;
            case java.sql.Date d -> d.toLocalDate();
            default -> LocalDate.parse(v.toString().substring(0, 10));
        };
    }
}
