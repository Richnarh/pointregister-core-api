package com.pointregister.telecom.application;

import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.telecom.domain.CpeInstall;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Customer premises equipment (CUSTOMER_EQUIPMENT): routers, ONTs and decoders installed at a customer's address under
 * their account and contract; the asset is with a third party while it is there. Its contract ending, a recovery asked
 * for, and the asset recovered (back in store) or lost (missing). Answers 404 FEATURE_NOT_ENABLED to an organisation
 * whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true)
public class CpeService {
    static final String FEATURE = "CUSTOMER_EQUIPMENT";
    static final String HOLD_KIND = "CPE_INSTALL";
    private static final String CATEGORY = "CUSTOMER_PREMISES";
    private static final String COUNTER = "CPE";
    private static final ZoneId ZONE = ZoneId.of("Africa/Accra");
    private static final int MAX_ROWS = 5000;
    private static final Set<CpeInstall.Status> OPEN = EnumSet.of(CpeInstall.Status.INSTALLED, CpeInstall.Status.RECOVERY_DUE);

    private final CrudService cs;
    private final TelecomScope scope;
    private final AssetLedger ledger;
    private final BranchService branches;
    private final OrgCounters counters;

    public CpeService(CrudService cs, TelecomScope scope, AssetLedger ledger, BranchService branches, OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.branches = branches;
        this.counters = counters;
    }

    // ---- views and requests

    public record CpeView(UUID id, String number, UUID assetId, String assetCode, String assetName, String serialNumber, String macAddress,
                          UUID branchId, String branchName, String customerAccount, String customerName, String customerPhone, String address,
                          BigDecimal lat, BigDecimal lng, LocalDate installedOn, LocalDate contractEnd, String technician, CpeInstall.Status status,
                          TelecomRules.CpeState state, String recoveryReason, LocalDate recoveryDue, LocalDate closedOn, String outcomeNote, String note,
                          long version) {
    }

    /**
     * The page asked for, and how many installs in reach (by the filters other than the state) are in each state;
     * {@code truncated}: more than the newest 5000 were in reach, so narrow by branch or search.
     */
    public record CpeList(Map<TelecomRules.CpeState, Integer> states, boolean truncated, PagedResult<CpeView> page) {
    }

    /** {@code installedOn}: today when not given. */
    public record InstallIn(UUID assetId, String customerAccount, String customerName, String customerPhone, String address, BigDecimal lat,
                            BigDecimal lng, LocalDate installedOn, LocalDate contractEnd, String technician, String note) {
    }

    /**
     * Only the values sent change (a blank text is left as it is); {@code clearContractEnd} / {@code clearPosition} empty
     * them, and {@code clear} names texts to empty: customerPhone, technician, note.
     */
    public record ChangeIn(Long version, String customerAccount, String customerName, String customerPhone, String address, BigDecimal lat,
                           BigDecimal lng, LocalDate contractEnd, Boolean clearContractEnd, Boolean clearPosition, String technician, String note,
                           List<String> clear) {
    }

    /** The texts {@link ChangeIn#clear()} may empty. */
    static final Set<String> CLEARABLE = Set.of("customerPhone", "technician", "note");

    public record RecoveryIn(Long version, String reason, LocalDate dueDate) {
    }

    public enum Outcome { RECOVERED, LOST }

    /** RECOVERED: back in store at {@code branchId} (the install's branch by default) and {@code locationId}; LOST: the asset is missing. */
    public record RecoverIn(Long version, Outcome outcome, LocalDate on, UUID branchId, UUID locationId, String note) {
    }

    // ---- reading

    /**
     * {@code GET /telecom/cpe}: installs in reach, newest first; by state (worked out today), account or customer
     * search ({@code q}: number, account, name, address, asset code, serial), asset, branch and sector switcher.
     */
    public CpeList list(TelecomRules.CpeState state, String q, UUID assetId, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Customer equipment");
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql(SELECT + " WHERE i.organisation_id = :org AND i.deleted_at IS NULL" + where
                + (assetId == null ? "" : " AND i.asset_id = :asset")
                + (like == null ? "" : """
                 AND (lower(i.number) LIKE :q OR lower(i.customer_account) LIKE :q OR lower(i.customer_name) LIKE :q OR lower(i.address) LIKE :q
                      OR lower(a.code) LIKE :q OR lower(coalesce(a.attributes ->> 'serial_number', '')) LIKE :q)""")
                + " ORDER BY i.installed_on DESC, i.number DESC LIMIT " + MAX_ROWS).param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (assetId != null) query.param("asset", assetId);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        List<CpeView> all = query.list(r -> view(r, today));
        Map<TelecomRules.CpeState, Integer> states = new EnumMap<>(TelecomRules.CpeState.class);
        for (TelecomRules.CpeState s : TelecomRules.CpeState.values()) states.put(s, 0);
        all.forEach(v -> states.merge(v.state(), 1, Integer::sum));
        List<CpeView> shown = state == null ? all : all.stream().filter(v -> v.state() == state).toList();
        return new CpeList(states, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /telecom/cpe/{id}}. 404 {@code CPE_NOT_FOUND}. */
    public CpeView get(UUID id) {
        scope.require(FEATURE, "Customer equipment");
        return view(entity(id).getId());
    }

    // ---- writing

    /**
     * {@code POST /telecom/cpe}: customer premises equipment installed at a customer's address; the asset is with a third
     * party until it comes back. 400 {@code ASSET_REQUIRED}, {@code NOT_CUSTOMER_EQUIPMENT}, {@code CUSTOMER_REQUIRED},
     * {@code ADDRESS_REQUIRED}, {@code DATE_IN_FUTURE}, {@code CONTRACT_END_INVALID}, {@code POSITION_INVALID},
     * {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND}; 409 {@code ASSET_NOT_AVAILABLE}, {@code ASSET_IN_CUSTODY},
     * {@code ASSET_HELD}.
     */
    @Transactional
    public CpeView install(InstallIn in) {
        scope.require(FEATURE, "Customer equipment");
        if (in == null || in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the equipment installed.", "ASSET_REQUIRED");
        AssetLedger.AssetRef asset = ledger.reachable(in.assetId());
        if (!scope.inCategory(asset.id(), CATEGORY)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, label(asset) + " is not customer premises equipment.", "NOT_CUSTOMER_EQUIPMENT");
        }
        String account = TelecomRules.text(in.customerAccount(), 60, "TEXT_TOO_LONG");
        String name = TelecomRules.text(in.customerName(), 160, "TEXT_TOO_LONG");
        if (account == null || name == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the customer's account and name.", "CUSTOMER_REQUIRED");
        }
        String address = TelecomRules.text(in.address(), 500, "TEXT_TOO_LONG");
        if (address == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the address it is installed at.", "ADDRESS_REQUIRED");
        LocalDate installed = in.installedOn() == null ? AppTime.today() : notFuture(in.installedOn());
        if (in.contractEnd() != null && in.contractEnd().isBefore(installed)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The contract ends after the installation.", "CONTRACT_END_INVALID");
        }
        BigDecimal[] where = TelecomRules.position(in.lat(), in.lng());
        String phone = TelecomRules.text(in.customerPhone(), 40, "TEXT_TOO_LONG");
        String technician = TelecomRules.text(in.technician(), 160, "TEXT_TOO_LONG");
        String note = TelecomRules.text(in.note(), 1000, "TEXT_TOO_LONG");
        asset = ledger.lockCurrent(asset.id());
        if (asset.status() != Asset.Status.IN_USE && asset.status() != Asset.Status.IN_STORE) {
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " is " + asset.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                    "ASSET_NOT_AVAILABLE");
        }
        if (asset.custodianMembershipId() != null) {
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " is held by someone: take it back first.", "ASSET_IN_CUSTODY");
        }
        ledger.requireFree(List.of(asset.id()), AssetHold.Purpose.MOVE, null, null);
        CpeInstall i = new CpeInstall();
        i.setId(JavaUtils.genId());
        i.setOrganisationId(CurrentUser.organisationId());
        i.setAssetId(asset.id());
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        i.setNumber(TelecomRules.cpeNumber(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        i.setBranchId(asset.branchId());
        i.setCustomerAccount(account);
        i.setCustomerName(name);
        i.setCustomerPhone(phone);
        i.setAddress(address);
        if (where != null) {
            i.setLat(where[0]);
            i.setLng(where[1]);
        }
        i.setInstalledOn(installed);
        i.setContractEnd(in.contractEnd());
        i.setTechnician(technician);
        i.setStatus(CpeInstall.Status.INSTALLED);
        i.setNote(note);
        cs.save(i);
        cs.flush();
        ledger.apply(asset.id(), AssetEventType.SENT_TO_THIRD_PARTY, AssetLedger.Change.none().withStatus(Asset.Status.WITH_THIRD_PARTY), data(i, null));
        return view(i.getId());
    }

    /**
     * {@code PATCH /telecom/cpe/{id}}: the customer's details, the address or the contract's end (a renewal) while it
     * is out. 400 {@code VERSION_REQUIRED}, {@code CONTRACT_END_INVALID}, {@code POSITION_INVALID}, {@code TEXT_TOO_LONG},
     * {@code CLEAR_NOT_ALLOWED};
     * 404 {@code CPE_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code CPE_CLOSED}.
     */
    @Transactional
    public CpeView change(UUID id, ChangeIn in) {
        scope.require(FEATURE, "Customer equipment");
        CpeInstall i = locked(id, in == null ? null : in.version());
        requireOpen(i);
        String account = TelecomRules.text(in.customerAccount(), 60, "TEXT_TOO_LONG");
        String name = TelecomRules.text(in.customerName(), 160, "TEXT_TOO_LONG");
        String phone = TelecomRules.text(in.customerPhone(), 40, "TEXT_TOO_LONG");
        String address = TelecomRules.text(in.address(), 500, "TEXT_TOO_LONG");
        String technician = TelecomRules.text(in.technician(), 160, "TEXT_TOO_LONG");
        String note = TelecomRules.text(in.note(), 1000, "TEXT_TOO_LONG");
        Set<String> clear = new HashSet<>(in.clear() == null ? List.of() : in.clear());
        for (String c : clear) {
            if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        }
        BigDecimal[] where = TelecomRules.position(in.lat(), in.lng());
        LocalDate end = Boolean.TRUE.equals(in.clearContractEnd()) ? null : in.contractEnd() != null ? in.contractEnd() : i.getContractEnd();
        if (end != null && end.isBefore(i.getInstalledOn())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The contract ends after the installation.", "CONTRACT_END_INVALID");
        }
        if (account != null) i.setCustomerAccount(account);
        if (name != null) i.setCustomerName(name);
        if (phone != null) i.setCustomerPhone(phone);
        if (address != null) i.setAddress(address);
        if (technician != null) i.setTechnician(technician);
        if (note != null) i.setNote(note);
        if (clear.contains("customerPhone")) i.setCustomerPhone(null);
        if (clear.contains("technician")) i.setTechnician(null);
        if (clear.contains("note")) i.setNote(null);
        if (Boolean.TRUE.equals(in.clearPosition())) {
            i.setLat(null);
            i.setLng(null);
        } else if (where != null) {
            i.setLat(where[0]);
            i.setLng(where[1]);
        }
        i.setContractEnd(end);
        cs.save(i);
        cs.flush();
        return view(i.getId());
    }

    /**
     * {@code POST /telecom/cpe/{id}/recovery-request}: the equipment is to come back (a reason, by when); asked again,
     * the reason and date are replaced. 400 {@code REASON_REQUIRED}, {@code DUE_DATE_PAST}; 404 {@code CPE_NOT_FOUND}; 409
     * {@code CPE_CLOSED}.
     */
    @Transactional
    public CpeView requestRecovery(UUID id, RecoveryIn in) {
        scope.require(FEATURE, "Customer equipment");
        CpeInstall i = locked(id, in == null ? null : in.version());
        requireOpen(i);
        String reason = TelecomRules.text(in.reason(), 500, "TEXT_TOO_LONG");
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why it is to come back.", "REASON_REQUIRED");
        if (in.dueDate() != null && in.dueDate().isBefore(AppTime.today())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It cannot be due before today.", "DUE_DATE_PAST");
        }
        i.setStatus(CpeInstall.Status.RECOVERY_DUE);
        i.setRecoveryReason(reason);
        i.setRecoveryDue(in.dueDate());
        cs.save(i);
        cs.flush();
        return view(i.getId());
    }

    /**
     * {@code POST /telecom/cpe/{id}/recover}: RECOVERED (back in store at a branch in reach) or LOST (the asset is
     * missing). 400 {@code OUTCOME_REQUIRED}, {@code DATE_IN_FUTURE}, {@code DATE_BEFORE_INSTALL},
     * {@code LOCATION_NOT_IN_BRANCH}; 404 {@code CPE_NOT_FOUND}, {@code BRANCH_NOT_FOUND}, {@code LOCATION_NOT_FOUND}; 409
     * {@code CPE_CLOSED}.
     */
    @Transactional
    public CpeView recover(UUID id, RecoverIn in) {
        scope.require(FEATURE, "Customer equipment");
        CpeInstall i = locked(id, in == null ? null : in.version());
        requireOpen(i);
        if (in.outcome() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say whether it came back or is lost.", "OUTCOME_REQUIRED");
        LocalDate on = in.on() == null ? AppTime.today() : notFuture(in.on());
        if (on.isBefore(i.getInstalledOn())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It was installed on " + i.getInstalledOn() + ".", "DATE_BEFORE_INSTALL");
        }
        String note = TelecomRules.text(in.note(), 1000, "TEXT_TOO_LONG");
        ledger.lockCurrent(i.getAssetId());
        Map<String, Object> data = data(i, note);
        if (in.outcome() == Outcome.RECOVERED) {
            UUID branch = branches.getReachable(in.branchId() != null ? in.branchId() : i.getBranchId()).getId();
            UUID location = null;
            if (in.locationId() != null) {
                UUID at = cs.sql("SELECT branch_id FROM location WHERE id = :id AND deleted_at IS NULL").param("id", in.locationId()).scalar(UUID.class);
                if (at == null) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
                if (!at.equals(branch)) throw new ApiError(HttpStatus.BAD_REQUEST, "That location is in another branch.", "LOCATION_NOT_IN_BRANCH");
                location = in.locationId();
            }
            ledger.apply(i.getAssetId(), AssetEventType.RETURNED_FROM_THIRD_PARTY,
                    AssetLedger.Change.none().withStatus(Asset.Status.IN_STORE).withPlace(branch, location), data);
            i.setStatus(CpeInstall.Status.RECOVERED);
        } else {
            data.put("reason", "Not recovered from the customer");
            ledger.apply(i.getAssetId(), AssetEventType.STATUS_CHANGED, AssetLedger.Change.none().withStatus(Asset.Status.MISSING), data);
            i.setStatus(CpeInstall.Status.LOST);
        }
        i.setClosedOn(on);
        i.setOutcomeNote(note);
        cs.save(i);
        cs.flush();
        return view(i.getId());
    }

    // ---- helpers

    private static final String SELECT = """
            SELECT i.id, i.number, i.asset_id, a.code, a.name, a.attributes ->> 'serial_number', a.attributes ->> 'mac_address', i.branch_id, b.name,
                   i.customer_account, i.customer_name, i.customer_phone, i.address, i.lat, i.lng, i.installed_on, i.contract_end, i.technician,
                   i.status, i.recovery_reason, i.recovery_due, i.closed_on, i.outcome_note, i.note, i.version
            FROM cpe_install i JOIN asset a ON a.id = i.asset_id JOIN branch b ON b.id = i.branch_id""";

    private CpeView view(com.pointregister.factory.Row r, LocalDate today) {
        CpeInstall.Status status = CpeInstall.Status.valueOf(r.getString(18));
        LocalDate end = date(r.get(16));
        LocalDate due = date(r.get(20));
        return new CpeView((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                (UUID) r.get(7), r.getString(8), r.getString(9), r.getString(10), r.getString(11), r.getString(12), (BigDecimal) r.get(13),
                (BigDecimal) r.get(14), date(r.get(15)), end, r.getString(17), status, TelecomRules.cpeState(status.name(), end, due, today),
                r.getString(19), due, date(r.get(21)), r.getString(22), r.getString(23), ((Number) r.get(24)).longValue());
    }

    private CpeView view(UUID id) {
        return cs.sql(SELECT + " WHERE i.id = :id").param("id", id).list(r -> view(r, AppTime.today())).getFirst();
    }

    private static LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(v.toString());
    }

    private static Map<String, Object> data(CpeInstall i, String note) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cpeId", i.getId().toString());
        data.put("number", i.getNumber());
        data.put("customerAccount", i.getCustomerAccount());
        data.put("customerName", i.getCustomerName());
        if (note != null) data.put("note", note);
        return data;
    }

    /** The install, its asset in reach; 404 {@code CPE_NOT_FOUND} otherwise. */
    private CpeInstall entity(UUID id) {
        CpeInstall i = cs.findById(CpeInstall.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (i == null) throw new ApiError(HttpStatus.NOT_FOUND, "Customer equipment not found", "CPE_NOT_FOUND");
        try {
            ledger.reachable(i.getAssetId());
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Customer equipment not found", "CPE_NOT_FOUND");
        }
        return i;
    }

    /** Found first (404), then the version checked (400 / 409), then locked. */
    private CpeInstall locked(UUID id, Long version) {
        CpeInstall i = entity(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(i, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != i.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        return i;
    }

    private static void requireOpen(CpeInstall i) {
        if (!OPEN.contains(i.getStatus())) {
            throw new ApiError(HttpStatus.CONFLICT, "This equipment is " + i.getStatus().name().toLowerCase(Locale.ROOT) + " already.", "CPE_CLOSED");
        }
    }

    private static LocalDate notFuture(LocalDate d) {
        if (d.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "The date cannot be in the future.", "DATE_IN_FUTURE");
        return d;
    }

    private static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }

    /** Equipment at a customer's premises is not moved, given to someone, counted away, edited or disposed of until it is recovered. */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;

        Hold(CrudService cs) {
            this.cs = cs;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (assetIds.isEmpty()) return List.of();
            return cs.sql("""
                            SELECT i.asset_id, i.id, i.number, i.customer_name FROM cpe_install i
                            WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND i.status IN ('INSTALLED', 'RECOVERY_DUE')""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2),
                            "It is installed at " + r.getString(3) + "'s premises (" + r.getString(2) + "): recover it first."));
        }
    }
}
