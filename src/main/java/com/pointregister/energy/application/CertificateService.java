package com.pointregister.energy.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.energy.domain.ComplianceCertificate;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Certificates (CERTIFICATES): the NPA licences, EPA permits, pressure tests, GSA calibrations, fire certificates and
 * insurance each asset holds. A new certificate of a kind replaces the current one (its renewal), and its expiry is
 * written to the asset's tracked date of that kind when its category has it, so the reminders follow. Answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true)
public class CertificateService {
    static final String FEATURE = "CERTIFICATES";
    private static final int MAX_ROWS = 5000;

    private final CrudService cs;
    private final EnergyScope scope;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final CategoryService categories;

    public CertificateService(CrudService cs, EnergyScope scope, AssetLedger ledger, AssetService assets, CategoryService categories) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.assets = assets;
        this.categories = categories;
    }

    // ---- views and requests

    /** {@code dateField}: the asset's tracked date this certificate keeps, when its category has one for the kind. */
    public record CertificateView(UUID id, UUID assetId, String assetCode, String assetName, String categoryName, UUID branchId, String branchName,
                                  EnergyRules.Kind kind, String kindLabel, String title, String number, String issuer, LocalDate issuedOn,
                                  LocalDate expiresOn, EnergyRules.CertificateState state, Long daysLeft, UUID replacedById, OffsetDateTime replacedAt,
                                  String note, long version) {
    }

    /** The page asked for, and how many (by the filters other than the state) are in each state; {@code truncated}: past 5000. */
    public record CertificateList(Map<EnergyRules.CertificateState, Integer> states, boolean truncated, PagedResult<CertificateView> page) {
    }

    public record KindLine(EnergyRules.Kind kind, String label, int valid, int expiring, int expired, int noExpiry) {
    }

    /** The current certificates in reach by kind and state. */
    public record Summary(boolean truncated, int current, Map<EnergyRules.CertificateState, Integer> states, List<KindLine> byKind) {
    }

    /** A certificate, or a renewal of the asset's current one of its kind. {@code title} is needed for OTHER. */
    public record RecordIn(UUID assetId, EnergyRules.Kind kind, String title, String number, String issuer, LocalDate issuedOn, LocalDate expiresOn,
                           String note) {
    }

    /**
     * Only the values sent change (a blank text is left as it is); {@code clearExpiry} empties the expiry, and
     * {@code clear} names texts to empty: title (not of OTHER), number, issuer, note.
     */
    public record ChangeIn(Long version, String title, String number, String issuer, LocalDate issuedOn, LocalDate expiresOn, Boolean clearExpiry,
                           String note, List<String> clear) {
    }

    /** The texts {@link ChangeIn#clear()} may empty. */
    static final Set<String> CLEARABLE = Set.of("title", "number", "issuer", "note");

    // ---- reading

    /**
     * {@code GET /energy/certificates}: certificates of assets in reach, the soonest expiry first; the current ones
     * unless {@code history}; by kind, state, asset, search ({@code q}: number, issuer, title, asset code or name),
     * branch and sector switcher.
     */
    public CertificateList list(EnergyRules.Kind kind, EnergyRules.CertificateState state, UUID assetId, String q, boolean history, UUID branchId,
                                String sector, Pageable pageable) {
        scope.require(FEATURE, "Certificates");
        List<CertificateView> all = rows(kind, assetId, q, history, branchId, sector, null);
        Map<EnergyRules.CertificateState, Integer> states = new EnumMap<>(EnergyRules.CertificateState.class);
        for (EnergyRules.CertificateState s : EnergyRules.CertificateState.values()) states.put(s, 0);
        all.forEach(v -> states.merge(v.state(), 1, Integer::sum));
        List<CertificateView> shown = state == null ? all : all.stream().filter(v -> v.state() == state).toList();
        return new CertificateList(states, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /energy/certificates/summary}: the current certificates in reach by kind and state. */
    public Summary summary(UUID branchId, String sector) {
        scope.require(FEATURE, "Certificates");
        List<CertificateView> all = rows(null, null, null, false, branchId, sector, null);
        Map<EnergyRules.CertificateState, Integer> states = new EnumMap<>(EnergyRules.CertificateState.class);
        for (EnergyRules.CertificateState s : EnergyRules.CertificateState.values()) if (s != EnergyRules.CertificateState.REPLACED) states.put(s, 0);
        all.forEach(v -> states.merge(v.state(), 1, Integer::sum));
        List<KindLine> byKind = new ArrayList<>();
        for (EnergyRules.Kind k : EnergyRules.Kind.values()) {
            List<CertificateView> of = all.stream().filter(v -> v.kind() == k).toList();
            byKind.add(new KindLine(k, EnergyRules.label(k), count(of, EnergyRules.CertificateState.VALID), count(of, EnergyRules.CertificateState.EXPIRING),
                    count(of, EnergyRules.CertificateState.EXPIRED), count(of, EnergyRules.CertificateState.NO_EXPIRY)));
        }
        return new Summary(all.size() >= MAX_ROWS, all.size(), states, byKind);
    }

    /** {@code GET /energy/certificates/{id}}. 404 {@code CERTIFICATE_NOT_FOUND}. */
    public CertificateView get(UUID id) {
        scope.require(FEATURE, "Certificates");
        return view(entity(id).getId());
    }

    // ---- writing

    /**
     * {@code POST /energy/certificates}: a certificate of an asset; one of a kind the asset already holds replaces it.
     * The expiry goes to the asset's tracked date of that kind (and an NPA licence's number to its field) when its
     * category has them. 400 {@code ASSET_REQUIRED}, {@code KIND_REQUIRED}, {@code TITLE_REQUIRED},
     * {@code DATE_IN_FUTURE}, {@code EXPIRY_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND}; 409
     * {@code ASSET_NOT_AVAILABLE}.
     */
    @Transactional
    public CertificateView record(RecordIn in) {
        scope.require(FEATURE, "Certificates");
        if (in == null || in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the asset.", "ASSET_REQUIRED");
        AssetLedger.AssetRef asset = ledger.reachable(in.assetId());
        if (in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the kind of certificate.", "KIND_REQUIRED");
        String title = EnergyRules.text(in.title(), 120);
        if (in.kind() == EnergyRules.Kind.OTHER && title == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the certificate.", "TITLE_REQUIRED");
        }
        String number = EnergyRules.text(in.number(), 60);
        String issuer = EnergyRules.text(in.issuer(), 120);
        String note = EnergyRules.text(in.note(), 1000);
        requireDates(in.issuedOn(), in.expiresOn());
        // the asset's row first: renewals of one asset queue on it
        asset = ledger.lockCurrent(asset.id());
        if (asset.status() == Asset.Status.DISPOSED || asset.status() == Asset.Status.TRANSFERRED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " has left the register.", "ASSET_NOT_AVAILABLE");
        }
        UUID id = JavaUtils.genId();
        ComplianceCertificate.Kind kind = ComplianceCertificate.Kind.valueOf(in.kind().name());
        if (in.kind() != EnergyRules.Kind.OTHER) {
            ComplianceCertificate current = ComplianceCertificate.query(cs.getEm()).where(ComplianceCertificate._assetId, asset.id())
                    .andWhere(ComplianceCertificate._kind, kind).andWhereIsNull(ComplianceCertificate._replacedById)
                    .andWhereIsNull(ComplianceCertificate._deletedAt).list().stream().findFirst().orElse(null);
            if (current != null) {
                current.setReplacedById(id);
                current.setReplacedAt(AppTime.now());
                cs.save(current);
                cs.flush();
            }
        }
        ComplianceCertificate c = new ComplianceCertificate();
        c.setId(id);
        c.setOrganisationId(CurrentUser.organisationId());
        c.setAssetId(asset.id());
        c.setKind(kind);
        c.setTitle(title);
        c.setNumber(number);
        c.setIssuer(issuer);
        c.setIssuedOn(in.issuedOn());
        c.setExpiresOn(in.expiresOn());
        c.setNote(note);
        cs.save(c);
        cs.flush();
        keepFields(c);
        return view(c.getId());
    }

    /**
     * {@code PATCH /energy/certificates/{id}}: a current certificate corrected (its number, issuer, dates); the asset's
     * tracked date follows. 400 {@code VERSION_REQUIRED}, {@code TITLE_REQUIRED}, {@code DATE_IN_FUTURE},
     * {@code EXPIRY_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code CERTIFICATE_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code CERTIFICATE_REPLACED}.
     */
    @Transactional
    public CertificateView change(UUID id, ChangeIn in) {
        scope.require(FEATURE, "Certificates");
        ComplianceCertificate c = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String title = EnergyRules.text(in.title(), 120);
        String number = EnergyRules.text(in.number(), 60);
        String issuer = EnergyRules.text(in.issuer(), 120);
        String note = EnergyRules.text(in.note(), 1000);
        Set<String> clear = new HashSet<>(in.clear() == null ? List.of() : in.clear());
        for (String k : clear) {
            if (!CLEARABLE.contains(k)) throw new ApiError(HttpStatus.BAD_REQUEST, k + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        }
        if (clear.contains("title") && c.getKind() == ComplianceCertificate.Kind.OTHER) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the certificate.", "TITLE_REQUIRED");
        }
        ledger.lockCurrent(c.getAssetId());
        cs.getEm().refresh(c, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (in.version() != c.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (c.getReplacedById() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "A newer certificate replaced this one: change that one.", "CERTIFICATE_REPLACED");
        }
        LocalDate issued = in.issuedOn() != null ? in.issuedOn() : c.getIssuedOn();
        LocalDate expires = Boolean.TRUE.equals(in.clearExpiry()) ? null : in.expiresOn() != null ? in.expiresOn() : c.getExpiresOn();
        requireDates(issued, expires);
        if (title != null) c.setTitle(title);
        if (number != null) c.setNumber(number);
        if (issuer != null) c.setIssuer(issuer);
        if (note != null) c.setNote(note);
        if (clear.contains("title")) c.setTitle(null);
        if (clear.contains("number")) c.setNumber(null);
        if (clear.contains("issuer")) c.setIssuer(null);
        if (clear.contains("note")) c.setNote(null);
        c.setIssuedOn(issued);
        c.setExpiresOn(expires);
        cs.save(c);
        cs.flush();
        keepFields(c);
        return view(c.getId());
    }

    // ---- helpers

    private static int count(List<CertificateView> of, EnergyRules.CertificateState s) {
        return (int) of.stream().filter(v -> v.state() == s).count();
    }

    private static void requireDates(LocalDate issued, LocalDate expires) {
        if (issued != null && issued.isAfter(AppTime.today())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It cannot be issued in the future.", "DATE_IN_FUTURE");
        }
        if (issued != null && expires != null && expires.isBefore(issued)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It expires after it was issued.", "EXPIRY_INVALID");
        }
    }

    /**
     * The asset's tracked date of the certificate's kind (and an NPA licence's number) set to the certificate's, or
     * emptied when it has no expiry, when its category has the field and the value differs; through the asset service,
     * so the change is logged and checked. Only the category's visible fields are sent; nothing is written for an asset
     * that has left the register or misses a required value (the certificate stands either way).
     */
    private void keepFields(ComplianceCertificate c) {
        EnergyRules.Kind kind = EnergyRules.Kind.valueOf(c.getKind().name());
        String dateField = EnergyRules.dateField(kind);
        String numberField = EnergyRules.numberField(kind);
        if (dateField == null) return;
        AssetService.AssetView a = assets.get(c.getAssetId());
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) return;
        List<CategoryService.FieldView> fields = categories.fieldsForRecord(a.categoryId()).stream().filter(f -> !f.hidden()).toList();
        Set<String> keys = new HashSet<>();
        fields.forEach(f -> keys.add(f.key()));
        ObjectNode stored = a.attributes() instanceof ObjectNode o ? o : JsonNodeFactory.instance.objectNode();
        ObjectNode attrs = JsonNodeFactory.instance.objectNode();
        for (String k : keys) if (stored.has(k) && !stored.get(k).isNull()) attrs.set(k, stored.get(k).deepCopy());
        for (CategoryService.FieldView f : fields) {
            if (f.required() && text(attrs.get(f.key())) == null && !f.key().equals(dateField)) return;
        }
        boolean changed = false;
        String expiry = c.getExpiresOn() == null ? null : c.getExpiresOn().toString();
        if (keys.contains(dateField) && !Objects.equals(expiry, text(attrs.get(dateField)))) {
            if (expiry == null) attrs.remove(dateField);
            else attrs.put(dateField, expiry);
            changed = true;
        }
        if (numberField != null && keys.contains(numberField) && c.getNumber() != null && !c.getNumber().equals(text(attrs.get(numberField)))) {
            attrs.put(numberField, c.getNumber());
            changed = true;
        }
        if (!changed) return;
        assets.update(a.id(), new AssetService.AssetChange(a.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    private static String text(JsonNode n) {
        return n == null || n.isNull() ? null : n.asString();
    }

    private static final String SELECT = """
            SELECT c.id, c.asset_id, a.code, a.name, cat.name, a.branch_id, b.name, c.kind, c.title, c.number, c.issuer, c.issued_on, c.expires_on,
                   c.replaced_by_id, c.replaced_at, c.note, c.version
            FROM compliance_certificate c JOIN asset a ON a.id = c.asset_id JOIN branch b ON b.id = a.branch_id
            LEFT JOIN asset_category cat ON cat.id = a.category_id""";

    private List<CertificateView> rows(EnergyRules.Kind kind, UUID assetId, String q, boolean history, UUID branchId, String sector, UUID only) {
        Map<String, Object> p = new HashMap<>();
        String where = only == null ? scope.scope(branchId, sector, p) : " AND c.id = :only";
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql(SELECT + " WHERE c.organisation_id = :org AND c.deleted_at IS NULL AND a.deleted_at IS NULL" + where
                + (only != null || history ? "" : " AND c.replaced_by_id IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')")
                + (kind == null ? "" : " AND c.kind = :kind")
                + (assetId == null ? "" : " AND c.asset_id = :asset")
                + (like == null ? "" : """
                 AND (lower(coalesce(c.number, '')) LIKE :q OR lower(coalesce(c.issuer, '')) LIKE :q OR lower(coalesce(c.title, '')) LIKE :q
                      OR lower(coalesce(a.code, '')) LIKE :q OR lower(a.name) LIKE :q)""")
                // with the history, the current ones first, then the replaced ones latest first
                + (history ? " ORDER BY c.replaced_at DESC NULLS FIRST, c.expires_on NULLS LAST, a.code"
                           : " ORDER BY c.expires_on NULLS LAST, a.code, c.created_at DESC")
                + " LIMIT " + MAX_ROWS).param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (kind != null) query.param("kind", kind.name());
        if (assetId != null) query.param("asset", assetId);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        return query.list(r -> {
            EnergyRules.Kind k = EnergyRules.Kind.valueOf(r.getString(7));
            LocalDate expires = date(r.get(12));
            UUID replacedBy = (UUID) r.get(13);
            return new CertificateView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), (UUID) r.get(5), r.getString(6),
                    k, r.getString(8) != null && k == EnergyRules.Kind.OTHER ? r.getString(8) : EnergyRules.label(k), r.getString(8), r.getString(9),
                    r.getString(10), date(r.get(11)), expires, EnergyRules.certificateState(expires, replacedBy != null, today),
                    expires == null || replacedBy != null ? null : ChronoUnit.DAYS.between(today, expires), replacedBy, time(r.get(14)), r.getString(15),
                    ((Number) r.get(16)).longValue());
        });
    }

    private CertificateView view(UUID id) {
        return rows(null, null, null, true, null, null, id).getFirst();
    }

    /** The certificate, its asset in reach; 404 {@code CERTIFICATE_NOT_FOUND} otherwise. */
    private ComplianceCertificate entity(UUID id) {
        ComplianceCertificate c = cs.findById(ComplianceCertificate.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (c == null) throw new ApiError(HttpStatus.NOT_FOUND, "Certificate not found", "CERTIFICATE_NOT_FOUND");
        try {
            ledger.reachable(c.getAssetId());
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Certificate not found", "CERTIFICATE_NOT_FOUND");
        }
        return c;
    }

    static LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(v.toString());
    }

    static OffsetDateTime time(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime t) return t;
        if (v instanceof java.time.Instant t) return t.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return OffsetDateTime.parse(v.toString());
    }

    private static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }
}
