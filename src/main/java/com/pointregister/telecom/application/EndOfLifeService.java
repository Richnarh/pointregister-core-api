package com.pointregister.telecom.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.telecom.domain.EolPlan;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * End of life (END_OF_LIFE): network equipment and servers whose vendor support ends (the template's End of vendor
 * support), and the plan for each: replace, extend support, retire or accept the risk, by when, with what budget, and
 * when it was done. Answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true)
public class EndOfLifeService {
    static final String FEATURE = "END_OF_LIFE";
    private static final List<String> CATEGORIES = List.of("NETWORK", "SERVERS");
    private static final int MAX_ROWS = 5000;

    private final CrudService cs;
    private final TelecomScope scope;
    private final AssetLedger ledger;

    public EndOfLifeService(CrudService cs, TelecomScope scope, AssetLedger ledger) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
    }

    // ---- views and requests

    /** {@code replacementHidden}: a replacement is chosen but out of the viewer's reach (its id, code and name are left out). */
    public record PlanView(UUID id, TelecomRules.Decision decision, LocalDate plannedOn, BigDecimal budget, LocalDate extendedUntil,
                           UUID replacementAssetId, String replacementCode, String replacementName, boolean replacementHidden,
                           java.time.OffsetDateTime doneAt, String note, long version) {
    }

    public record DeviceView(UUID assetId, String code, String name, String categoryName, UUID branchId, String branchName, String manufacturer,
                             String model, String serialNumber, LocalDate endOfSupport, LocalDate supportedUntil, TelecomRules.SupportState state,
                             Long daysLeft, PlanView plan) {
    }

    /**
     * The page asked for, and how many devices in reach (by the filters other than state and decision) are in each state;
     * {@code truncated}: more than the first 5000 by support end were in reach, so narrow by branch or search.
     */
    public record DeviceList(Map<TelecomRules.SupportState, Integer> states, int unplanned, boolean truncated, PagedResult<DeviceView> page) {
    }

    public record Bucket(String key, int devices, int ended, int ending, int planned, BigDecimal budget) {
    }

    /**
     * By the year support ends (the later of its end and any extension; "none" when not recorded) and by manufacturer and
     * model; {@code truncated}: more than the first 5000 devices by support end were in reach.
     */
    public record Summary(boolean truncated, int devices, Map<TelecomRules.SupportState, Integer> states, int unplanned, BigDecimal budget, List<Bucket> byYear,
                          List<Bucket> byModel) {
    }

    /**
     * {@code version}: the plan's, when it has one. With REPLACE, a {@code replacementAssetId} left out keeps the one chosen
     * (even one out of the sender's reach); {@code clearReplacement} empties it.
     */
    public record PlanIn(Long version, TelecomRules.Decision decision, LocalDate plannedOn, BigDecimal budget, LocalDate extendedUntil,
                         UUID replacementAssetId, Boolean clearReplacement, String note) {
    }

    public record DoneIn(Long version) {
    }

    /** Which devices: those with no plan, those with one not yet done, or those done. */
    public enum PlanFilter { NONE, OPEN, DONE }

    // ---- reading

    /**
     * {@code GET /telecom/end-of-life}: network equipment and servers in reach, the soonest support end first (those with
     * no date last); by support state, plan, decision, search ({@code q}: code, name, manufacturer, model, serial),
     * branch and sector switcher.
     */
    public DeviceList list(TelecomRules.SupportState state, PlanFilter plan, TelecomRules.Decision decision, String q, UUID branchId, String sector,
                           Pageable pageable) {
        scope.require(FEATURE, "End of life");
        List<DeviceView> all = devices(q, branchId, sector, null);
        List<DeviceView> shown = all.stream()
                .filter(d -> state == null || d.state() == state)
                .filter(d -> plan == null || plan == planOf(d))
                .filter(d -> decision == null || (d.plan() != null && d.plan().decision() == decision))
                .toList();
        return new DeviceList(states(all), (int) all.stream().filter(d -> d.plan() == null).count(), all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /telecom/end-of-life/summary}. */
    public Summary summary(UUID branchId, String sector) {
        scope.require(FEATURE, "End of life");
        List<DeviceView> all = devices(null, branchId, sector, null);
        BigDecimal budget = all.stream().map(DeviceView::plan).filter(Objects::nonNull).filter(p -> p.doneAt() == null)
                .map(PlanView::budget).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, List<DeviceView>> byYear = new TreeMap<>(Comparator.comparing((String k) -> k.equals("none")).thenComparing(k -> k));
        Map<String, List<DeviceView>> byModel = new TreeMap<>();
        for (DeviceView d : all) {
            byYear.computeIfAbsent(d.supportedUntil() == null ? "none" : String.valueOf(d.supportedUntil().getYear()), k -> new ArrayList<>()).add(d);
            String model = Objects.requireNonNullElse(d.manufacturer(), "Unknown") + (d.model() == null ? "" : " " + d.model());
            byModel.computeIfAbsent(model, k -> new ArrayList<>()).add(d);
        }
        List<Bucket> models = byModel.entrySet().stream().map(e -> bucket(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt((Bucket b) -> b.ended() + b.ending()).reversed().thenComparing(Bucket::key)).toList();
        return new Summary(all.size() >= MAX_ROWS, all.size(), states(all), (int) all.stream().filter(d -> d.plan() == null).count(), budget,
                byYear.entrySet().stream().map(e -> bucket(e.getKey(), e.getValue())).toList(), models);
    }

    /** {@code GET /telecom/end-of-life/{assetId}}. 404 {@code ASSET_NOT_FOUND}; 400 {@code NOT_SUPPORTED_EQUIPMENT}. */
    public DeviceView get(UUID assetId) {
        scope.require(FEATURE, "End of life");
        AssetLedger.AssetRef asset = device(assetId);
        return view(asset.id());
    }

    // ---- writing

    /**
     * {@code PUT /telecom/end-of-life/{assetId}/plan}: the device's plan, made or changed (the version sent when it has
     * one). 400 {@code NOT_SUPPORTED_EQUIPMENT}, {@code DECISION_REQUIRED}, {@code VERSION_REQUIRED},
     * {@code EXTENSION_REQUIRED}, {@code EXTENSION_INVALID}, {@code REPLACEMENT_INVALID}, {@code AMOUNT_INVALID},
     * {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code PLAN_DONE}.
     */
    @Transactional
    public DeviceView plan(UUID assetId, PlanIn in) {
        scope.require(FEATURE, "End of life");
        AssetLedger.AssetRef asset = device(assetId);
        // the device's row first, so two first plans for it queue instead of clashing on the unique index
        ledger.lockCurrent(asset.id());
        EolPlan p = planOf(asset.id());
        if (p != null) checkVersion(p, in == null ? null : in.version());
        if (in == null || in.decision() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose what is to be done.", "DECISION_REQUIRED");
        }
        if (p != null && p.getDoneAt() != null) throw new ApiError(HttpStatus.CONFLICT, "This plan was carried out already.", "PLAN_DONE");
        BigDecimal budget = TelecomRules.money(in.budget());
        String note = TelecomRules.text(in.note(), 1000, "TEXT_TOO_LONG");
        LocalDate extended = null;
        UUID replacement = null;
        if (in.decision() == TelecomRules.Decision.EXTEND_SUPPORT) {
            if (in.extendedUntil() == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Say until when support is extended.", "EXTENSION_REQUIRED");
            }
            LocalDate eos = TelecomRules.date(scope.attribute(asset.id(), "end_of_support"));
            if (eos != null && !in.extendedUntil().isAfter(eos)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Vendor support already runs to " + eos + ".", "EXTENSION_INVALID");
            }
            extended = in.extendedUntil();
        }
        if (in.decision() == TelecomRules.Decision.REPLACE && in.replacementAssetId() != null) {
            if (in.replacementAssetId().equals(asset.id())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "A device does not replace itself.", "REPLACEMENT_INVALID");
            }
            replacement = ledger.reachable(in.replacementAssetId()).id();
        } else if (in.decision() == TelecomRules.Decision.REPLACE && p != null && !Boolean.TRUE.equals(in.clearReplacement())) {
            replacement = p.getReplacementAssetId();
        }
        if (p == null) {
            p = new EolPlan();
            p.setId(JavaUtils.genId());
            p.setOrganisationId(CurrentUser.organisationId());
            p.setAssetId(asset.id());
        }
        p.setDecision(EolPlan.Decision.valueOf(in.decision().name()));
        p.setPlannedOn(in.plannedOn());
        p.setBudget(budget);
        p.setExtendedUntil(extended);
        p.setReplacementAssetId(replacement);
        p.setNote(note);
        cs.save(p);
        cs.flush();
        return view(asset.id());
    }

    /**
     * {@code POST /telecom/end-of-life/{assetId}/plan/done}: the plan carried out (the replacement installed, the support
     * bought, the device retired, the risk signed off). 404 {@code ASSET_NOT_FOUND}, {@code PLAN_NOT_FOUND}; 400
     * {@code VERSION_REQUIRED}; 409 {@code VERSION_CONFLICT}, {@code PLAN_DONE}.
     */
    @Transactional
    public DeviceView done(UUID assetId, DoneIn in) {
        scope.require(FEATURE, "End of life");
        AssetLedger.AssetRef asset = device(assetId);
        EolPlan p = planOf(asset.id());
        if (p == null) throw new ApiError(HttpStatus.NOT_FOUND, "This device has no plan.", "PLAN_NOT_FOUND");
        checkVersion(p, in == null ? null : in.version());
        if (p.getDoneAt() != null) throw new ApiError(HttpStatus.CONFLICT, "This plan was carried out already.", "PLAN_DONE");
        p.setDoneAt(AppTime.now());
        cs.save(p);
        cs.flush();
        return view(asset.id());
    }

    // ---- helpers

    private static PlanFilter planOf(DeviceView d) {
        if (d.plan() == null) return PlanFilter.NONE;
        return d.plan().doneAt() == null ? PlanFilter.OPEN : PlanFilter.DONE;
    }

    private static Map<TelecomRules.SupportState, Integer> states(List<DeviceView> all) {
        Map<TelecomRules.SupportState, Integer> states = new EnumMap<>(TelecomRules.SupportState.class);
        for (TelecomRules.SupportState s : TelecomRules.SupportState.values()) states.put(s, 0);
        all.forEach(d -> states.merge(d.state(), 1, Integer::sum));
        return states;
    }

    private static Bucket bucket(String key, List<DeviceView> ds) {
        int ended = (int) ds.stream().filter(d -> d.state() == TelecomRules.SupportState.ENDED).count();
        int ending = (int) ds.stream().filter(d -> d.state() == TelecomRules.SupportState.ENDING).count();
        int planned = (int) ds.stream().filter(d -> d.plan() != null).count();
        BigDecimal budget = ds.stream().map(DeviceView::plan).filter(Objects::nonNull).filter(p -> p.doneAt() == null).map(PlanView::budget)
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Bucket(key, ds.size(), ended, ending, planned, budget);
    }

    private static String inCategories() {
        return "(" + String.join(" UNION ", CATEGORIES.stream().map(TelecomScope::category).toList()) + ")";
    }

    /** The devices in reach (or the one asked for, {@code only}, unfiltered by reach: it was checked already). */
    private List<DeviceView> devices(String q, UUID branchId, String sector, UUID only) {
        Map<String, Object> p = new HashMap<>();
        String where = only == null ? scope.scope(branchId, sector, p) : " AND a.id = :only";
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql("""
                SELECT a.id, a.code, a.name, c.name, a.branch_id, b.name, a.attributes ->> 'manufacturer', a.attributes ->> 'model',
                       a.attributes ->> 'serial_number', a.attributes ->> 'end_of_support'
                FROM asset a JOIN branch b ON b.id = a.branch_id JOIN asset_category c ON c.id = a.category_id
                WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.category_id IN\s""" + inCategories() + where
                + (only == null ? " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')" : "")
                + (like == null ? "" : """
                 AND (lower(a.code) LIKE :q OR lower(a.name) LIKE :q OR lower(coalesce(a.attributes ->> 'manufacturer', '')) LIKE :q
                      OR lower(coalesce(a.attributes ->> 'model', '')) LIKE :q OR lower(coalesce(a.attributes ->> 'serial_number', '')) LIKE :q)""")
                + " ORDER BY a.attributes ->> 'end_of_support' NULLS LAST, a.code LIMIT " + MAX_ROWS).param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (like != null) query.param("q", like);
        record Line(UUID id, String code, String name, String category, UUID branch, String branchName, String manufacturer, String model,
                    String serial, String eos) {
        }
        List<Line> lines = query.list(r -> new Line((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9)));
        if (lines.isEmpty()) return List.of();
        Map<UUID, PlanView> plans = plans(lines.stream().map(Line::id).toList());
        LocalDate today = AppTime.today();
        List<DeviceView> out = new ArrayList<>();
        for (Line l : lines) {
            PlanView plan = plans.get(l.id());
            LocalDate eos = TelecomRules.date(l.eos());
            LocalDate until = TelecomRules.later(eos, plan == null ? null : plan.extendedUntil());
            Long left = until == null ? null : java.time.temporal.ChronoUnit.DAYS.between(today, until);
            out.add(new DeviceView(l.id(), l.code(), l.name(), l.category(), l.branch(), l.branchName(), l.manufacturer(), l.model(), l.serial(),
                    eos, until, TelecomRules.supportState(eos, plan == null ? null : plan.extendedUntil(), today), left, plan));
        }
        out.sort(Comparator.comparing(DeviceView::supportedUntil, Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(DeviceView::code,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    private DeviceView view(UUID assetId) {
        return devices(null, null, null, assetId).getFirst();
    }

    private Map<UUID, PlanView> plans(List<UUID> assetIds) {
        Map<UUID, PlanView> out = new HashMap<>();
        for (int i = 0; i < assetIds.size(); i += 1000) {
            cs.sql("""
                            SELECT p.asset_id, p.id, p.decision, p.planned_on, p.budget, p.extended_until, p.replacement_asset_id, r.code, r.name,
                                   p.done_at, p.note, p.version, r.branch_id, r.sector_code
                            FROM eol_plan p LEFT JOIN asset r ON r.id = p.replacement_asset_id
                            WHERE p.asset_id IN (:ids) AND p.deleted_at IS NULL""")
                    .param("ids", assetIds.subList(i, Math.min(assetIds.size(), i + 1000)))
                    .list(r -> {
                        // a replacement out of the viewer's reach shows as chosen, not as the asset
                        boolean seen = r.get(6) != null && scope.reaches((UUID) r.get(12), r.getString(13));
                        return out.put((UUID) r.get(0), new PlanView((UUID) r.get(1), TelecomRules.Decision.valueOf(r.getString(2)), date(r.get(3)),
                                (BigDecimal) r.get(4), date(r.get(5)), seen ? (UUID) r.get(6) : null, seen ? r.getString(7) : null,
                                seen ? r.getString(8) : null, r.get(6) != null && !seen, time(r.get(9)), r.getString(10), ((Number) r.get(11)).longValue()));
                    });
        }
        return out;
    }

    private static LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(v.toString());
    }

    private static java.time.OffsetDateTime time(Object v) {
        if (v == null) return null;
        if (v instanceof java.time.OffsetDateTime t) return t;
        if (v instanceof java.time.Instant t) return t.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return java.time.OffsetDateTime.parse(v.toString());
    }

    /** The asset in reach (404) and of the pack's network or server categories (400 {@code NOT_SUPPORTED_EQUIPMENT}). */
    private AssetLedger.AssetRef device(UUID assetId) {
        AssetLedger.AssetRef asset = ledger.reachable(assetId);
        if (CATEGORIES.stream().noneMatch(c -> scope.inCategory(asset.id(), c))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, (asset.code() == null ? asset.name() : asset.code())
                    + " is not network equipment or a server.", "NOT_SUPPORTED_EQUIPMENT");
        }
        return asset;
    }

    private EolPlan planOf(UUID assetId) {
        return EolPlan.query(cs.getEm()).where(EolPlan._assetId, assetId).andWhereIsNull(EolPlan._deletedAt).list().stream().findFirst().orElse(null);
    }

    private void checkVersion(EolPlan p, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(p, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != p.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }
}
