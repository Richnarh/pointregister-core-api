package com.pointregister.stocktake.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.factory.SyncCursor;
import com.pointregister.location.application.LocationService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.records.PagedResult;
import com.pointregister.stocktake.domain.Stocktake;
import com.pointregister.stocktake.domain.StocktakeExtra;
import com.pointregister.stocktake.domain.StocktakeLine;
import com.pointregister.stocktake.domain.StocktakeScan;
import com.pointregister.stocktake.domain.StocktakeScope;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Stock-take on the web.
 * <ol>
 *   <li>A draft names the branch and, optionally, the locations counted (each with the rooms below it).</li>
 *   <li>{@code start} snapshots the assets expected there: one line each, PENDING. Assets away (in transit, with a third
 *       party) or disposed of are not expected. One count runs per branch at a time.</li>
 *   <li>Scans and ticks come in batches, each with a client id so a resent batch changes nothing. A scan finds the
 *       asset's line (FOUND, or WRONG_LOCATION when scanned elsewhere) or adds an UNEXPECTED one; an unknown code is
 *       kept as UNKNOWN_CODE.</li>
 *   <li>{@code finish-count} turns what is still pending into MISSING.</li>
 *   <li>Every difference is reconciled: MARK_MISSING (the asset becomes missing), RELOCATE (it gets the location where
 *       it was found), MARK_FOUND (a missing asset is back in use) or IGNORE with a reason. Adjustments go through the
 *       ledger (STOCKTAKE_MISSING, STOCKTAKE_RELOCATED, FOUND) and are refused while a movement or exit holds the
 *       asset.</li>
 *   <li>{@code close} needs every difference reconciled, and records STOCKTAKE_COUNTED on each asset seen: its last
 *       verification.</li>
 * </ol>
 * While counting or reconciling, the stock-take holds its assets: no moves, exits or status edits elsewhere. Starting,
 * reconciling and closing need someone who reaches every sector, since the count covers them all.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class StocktakeService {
    static final String COUNTER = "stocktake_number";
    static final String HOLD_KIND = "STOCKTAKE";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final LocationService locations;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final OrgCounters counters;

    public StocktakeService(CrudService cs, AccessService access, BranchService branches, LocationService locations,
                            AssetLedger ledger, AssetService assets, OrgCounters counters) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.locations = locations;
        this.ledger = ledger;
        this.assets = assets;
        this.counters = counters;
    }

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    public record NewStocktake(String name, UUID branchId, List<UUID> locationIds, String note) {
    }

    /** Only the values sent change; {@code locationIds} replaces the scope (empty: the whole branch). */
    public record StocktakeChange(Long version, String name, List<UUID> locationIds, String note) {
    }

    public record Step(Long version) {
    }

    /** {@code condition}: the condition seen, optional (the count updates the register's when it closes). */
    public record ScanIn(String clientId, StocktakeScan.Method method, String code, UUID assetId, UUID locationId,
                         OffsetDateTime scannedAt, Asset.Condition condition) {
        public ScanIn(String clientId, StocktakeScan.Method method, String code, UUID assetId, UUID locationId, OffsetDateTime scannedAt) {
            this(clientId, method, code, assetId, locationId, scannedAt, null);
        }
    }

    public record ScanBatch(List<ScanIn> scans) {
    }

    public record ScanOut(String clientId, StocktakeScan.Outcome outcome, UUID assetId, String assetCode, String assetName,
                          StocktakeLine.Result result) {
    }

    public record ScanResult(List<ScanOut> scans, Map<StocktakeLine.Result, Long> counts) {
    }

    public record Resolution(UUID lineId, StocktakeLine.Resolution resolution, String note) {
    }

    public record Resolutions(List<Resolution> lines) {
    }

    /** A code scanned that matched no asset: {@code assetId} the asset registered for it since (taken on charge), or none with a reason. */
    public record ExtraIn(String code, UUID assetId, String note) {
    }

    public record ExtraView(String code, StocktakeExtra.Resolution resolution, UUID assetId, String assetCode, String note, OffsetDateTime resolvedAt) {
    }

    public record StocktakeView(UUID id, String number, String name, UUID branchId, String branchName, List<UUID> locationIds,
                                Stocktake.Status status, String note, OffsetDateTime startedAt, OffsetDateTime countedAt,
                                OffsetDateTime closedAt, Map<StocktakeLine.Result, Long> counts, long toReconcile,
                                OffsetDateTime createdAt, String createdBy, long version, long unknownToSettle, boolean selfClosed) {
    }

    public record LineView(UUID id, UUID assetId, String assetCode, String assetName, String categoryName, boolean expected,
                           UUID expectedLocationId, UUID foundLocationId, String expectedStatus, StocktakeLine.Result result,
                           boolean needsReconciling, Set<StocktakeLine.Resolution> allowed, OffsetDateTime firstScannedAt,
                           StocktakeLine.Resolution resolution, String resolutionNote, OffsetDateTime resolvedAt, long version,
                           Asset.Condition conditionSeen, String countedBy, String resolvedBy) {
    }

    /** The variance report: per result, how many assets and their cost per currency; and the unknown codes scanned. */
    public record Variance(UUID stocktakeId, String number, Stocktake.Status status, long expected,
                           Map<StocktakeLine.Result, Long> counts, Map<StocktakeLine.Result, Map<String, BigDecimal>> cost,
                           List<String> unknownCodes, Map<String, Long> resolutions, List<ExtraView> unknown) {
    }

    // ---- drafting

    /**
     * {@code POST /stocktakes} (a draft). 400 {@code NAME_REQUIRED}, {@code BRANCH_REQUIRED}, {@code NOTE_TOO_LONG},
     * {@code TOO_MANY_LOCATIONS}, {@code LOCATION_BRANCH_MISMATCH}; 403 {@code SECTOR_OUT_OF_SCOPE}; 404
     * {@code BRANCH_NOT_FOUND}, {@code LOCATION_NOT_FOUND}; 409 {@code BRANCH_CLOSED}, {@code LOCATION_CLOSED}.
     */
    @Transactional
    public StocktakeView create(NewStocktake in) {
        requireAllSectors();
        String name = StocktakeRules.name(in.name());
        String note = StocktakeRules.note(in.note());
        if (in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch to count.", "BRANCH_REQUIRED");
        Branch branch = branch(in.branchId());
        if (!branch.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This branch is closed.", "BRANCH_CLOSED");
        List<UUID> scope = scope(in.locationIds(), branch.getId());
        Stocktake s = new Stocktake();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        s.setNumber(StocktakeRules.number(AppTime.today().getYear(), counters.next(CurrentUser.organisationId(), COUNTER)));
        s.setName(name);
        s.setBranchId(branch.getId());
        s.setNote(note);
        cs.save(s);
        saveScope(s, scope);
        cs.flush();
        return view(s);
    }

    /** {@code PATCH /stocktakes/{id}}: a draft only (409 {@code STOCKTAKE_WRONG_STATUS}); as {@link #create}. */
    @Transactional
    public StocktakeView update(UUID id, StocktakeChange in) {
        requireAllSectors();
        Stocktake s = current(id, in.version());
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.DRAFT);
        if (in.name() != null) s.setName(StocktakeRules.name(in.name()));
        if (in.note() != null) s.setNote(StocktakeRules.note(in.note()));
        if (in.locationIds() != null) {
            List<UUID> scope = scope(in.locationIds(), s.getBranchId());
            StocktakeScope.query(cs.getEm()).where(StocktakeScope._stocktakeId, s.getId()).list().forEach(cs::delete);
            cs.flush();
            saveScope(s, scope);
        }
        cs.save(s);
        cs.flush();
        return view(s);
    }

    // ---- counting

    /**
     * {@code POST /stocktakes/{id}/start}: snapshots the expected assets and opens the count. 409
     * {@code STOCKTAKE_WRONG_STATUS}, {@code STOCKTAKE_OPEN_IN_BRANCH} (another count of the branch is open),
     * {@code VERSION_CONFLICT}, {@code BRANCH_CLOSED}.
     */
    @Transactional
    public StocktakeView start(UUID id, Step in) {
        requireAllSectors();
        Stocktake s = current(id, in.version());
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.DRAFT);
        Branch branch = branch(s.getBranchId());
        if (!branch.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This branch is closed.", "BRANCH_CLOSED");
        // the branch row orders two starts of the same branch
        cs.sql("SELECT 1 FROM branch WHERE id = :id FOR UPDATE").param("id", branch.getId()).scalar(Integer.class);
        boolean open = Stocktake.query(cs.getEm()).where(Stocktake._branchId, branch.getId())
                .andWhereIn(Stocktake._status, List.of(Stocktake.Status.COUNTING, Stocktake.Status.RECONCILING))
                .andWhereIsNull(Stocktake._deletedAt).count() > 0;
        if (open) {
            throw new ApiError(HttpStatus.CONFLICT, "Another stock-take of this branch is open: close or cancel it first.",
                    "STOCKTAKE_OPEN_IN_BRANCH");
        }
        List<Object[]> expected = cs.sql("""
                        SELECT a.id, a.location_id, a.status FROM asset a
                        WHERE a.branch_id = :branch AND a.deleted_at IS NULL
                          AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT', 'IN_TRANSIT', 'WITH_THIRD_PARTY')
                          AND (NOT EXISTS (SELECT 1 FROM stocktake_scope s WHERE s.stocktake_id = :st)
                               OR EXISTS (SELECT 1 FROM stocktake_scope s
                                          JOIN location sl ON sl.id = s.location_id
                                          JOIN location al ON al.id = a.location_id
                                          WHERE s.stocktake_id = :st AND al.path <@ sl.path))""")
                .param("branch", branch.getId())
                .param("st", s.getId())
                .list(r -> new Object[]{r.get(0), r.get(1), r.get(2)});
        for (Object[] row : expected) {
            StocktakeLine l = new StocktakeLine();
            l.setId(JavaUtils.genId());
            l.setOrganisationId(s.getOrganisationId());
            l.setStocktakeId(s.getId());
            l.setAssetId((UUID) row[0]);
            l.setExpected(true);
            l.setExpectedLocationId((UUID) row[1]);
            l.setExpectedStatus((String) row[2]);
            cs.save(l);
        }
        s.setStatus(Stocktake.Status.COUNTING);
        s.setStartedAt(AppTime.now());
        s.setStartedByMembershipId(CurrentUser.membershipId());
        cs.save(s);
        cs.flush();
        return view(s);
    }

    /**
     * {@code POST /stocktakes/{id}/scans}: a batch of scans (a code) and ticks (an asset id), each with its client id and
     * optionally where it was found. Resending a client id returns what it did the first time. 400
     * {@code SCANS_REQUIRED}, {@code TOO_MANY_SCANS}, {@code CLIENT_ID_REQUIRED}, {@code CODE_OR_ASSET_REQUIRED},
     * {@code LOCATION_BRANCH_MISMATCH}; 404 {@code LOCATION_NOT_FOUND}; 409 {@code STOCKTAKE_WRONG_STATUS}.
     */
    @Transactional
    public ScanResult scan(UUID id, ScanBatch in) {
        Stocktake s = stocktake(id);
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.COUNTING);
        List<ScanIn> batch = in == null || in.scans() == null ? List.of() : in.scans();
        if (batch.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send at least one scan.", "SCANS_REQUIRED");
        if (batch.size() > StocktakeRules.BATCH_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + StocktakeRules.BATCH_MAX + " scans at a time.", "TOO_MANY_SCANS");
        }
        // every check first, so a bad scan changes nothing of the batch
        Set<UUID> places = new HashSet<>();
        for (ScanIn x : batch) {
            StocktakeRules.clientId(x.clientId());
            if (x.assetId() == null && (x.code() == null || x.code().isBlank())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Each scan has a code or an asset.", "CODE_OR_ASSET_REQUIRED");
            }
            if (x.locationId() != null && places.add(x.locationId())) locations.requireUnderBranch(x.locationId(), s.getBranchId());
        }
        OffsetDateTime now = AppTime.now();
        List<ScanOut> out = new ArrayList<>();
        for (ScanIn x : batch) {
            String clientId = StocktakeRules.clientId(x.clientId());
            StocktakeScan earlier = StocktakeScan.query(cs.getEm()).where(StocktakeScan._stocktakeId, s.getId())
                    .andWhere(StocktakeScan._clientId, clientId).execute();
            if (earlier != null) {
                out.add(scanOut(earlier, s.getId()));
                continue;
            }
            UUID assetId = resolve(s, x);
            StocktakeScan scan = new StocktakeScan();
            scan.setId(JavaUtils.genId());
            scan.setOrganisationId(s.getOrganisationId());
            scan.setStocktakeId(s.getId());
            scan.setClientId(clientId);
            scan.setMethod(x.method() != null ? x.method() : x.assetId() != null ? StocktakeScan.Method.TICK : StocktakeScan.Method.SCAN);
            scan.setCode(x.code() == null ? null : x.code().trim());
            scan.setAssetId(assetId);
            scan.setLocationId(x.locationId());
            scan.setScannedAt(x.scannedAt() != null && !x.scannedAt().isAfter(now) ? x.scannedAt() : now);
            scan.setScannedByMembershipId(CurrentUser.membershipId());
            scan.setCondition(x.condition() == null ? null : x.condition().name());
            if (assetId == null) {
                scan.setOutcome(StocktakeScan.Outcome.UNKNOWN_CODE);
            } else {
                StocktakeLine line = line(s.getId(), assetId);
                StocktakeScan.Outcome outcome = StocktakeRules.outcome(line == null ? null : line.getResult(),
                        line == null ? null : line.getExpectedLocationId(), x.locationId());
                scan.setOutcome(outcome);
                if (line == null) {
                    AssetLedger.AssetRef a = ledger.find(assetId);
                    line = new StocktakeLine();
                    line.setId(JavaUtils.genId());
                    line.setOrganisationId(s.getOrganisationId());
                    line.setStocktakeId(s.getId());
                    line.setAssetId(assetId);
                    line.setExpected(false);
                    line.setExpectedLocationId(a.locationId());
                    line.setExpectedStatus(a.status().name());
                }
                if (outcome != StocktakeScan.Outcome.REPEAT) {
                    line.setResult(StocktakeRules.resultOf(outcome, line.getResult()));
                    line.setFoundLocationId(x.locationId());
                    line.setFirstScannedAt(scan.getScannedAt());
                }
                // the condition seen: the latest scan that gives one
                if (x.condition() != null) line.setConditionSeen(x.condition().name());
                if (outcome != StocktakeScan.Outcome.REPEAT || x.condition() != null) cs.save(line);
            }
            cs.save(scan);
            cs.flush();
            out.add(scanOut(scan, s.getId()));
        }
        return new ScanResult(out, counts(s.getId()));
    }

    /**
     * {@code POST /stocktakes/{id}/finish-count}: counting ends; what was not found is MISSING and reconciling starts.
     * 409 {@code STOCKTAKE_WRONG_STATUS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public StocktakeView finishCount(UUID id, Step in) {
        requireAllSectors();
        Stocktake s = current(id, in.version());
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.COUNTING);
        cs.sql("""
                        UPDATE stocktake_variance SET result = 'MISSING', version = version + 1, updated_at = now(), updated_by = :by
                        WHERE stocktake_id = :st AND result = 'PENDING'""")
                .param("st", s.getId())
                .param("by", com.pointregister.config.Auditor.current())
                .update();
        s.setStatus(Stocktake.Status.RECONCILING);
        s.setCountedAt(AppTime.now());
        cs.save(s);
        cs.flush();
        cs.getEm().clear();
        return view(stocktake(id));
    }

    // ---- reconciling

    /**
     * {@code POST /stocktakes/{id}/reconcile}: resolutions for lines, each applied on its own asset through the ledger.
     * 400 {@code LINES_REQUIRED}, {@code RESOLUTION_NOT_ALLOWED}, {@code NOTE_REQUIRED}, {@code NOTE_TOO_LONG},
     * {@code LOCATION_UNKNOWN} (relocating a line found without a place); 404 {@code LINE_NOT_FOUND}; 409
     * {@code STOCKTAKE_WRONG_STATUS}, {@code LINE_RESOLVED}, {@code ASSET_HELD} (a movement or exit holds it),
     * {@code STATUS_TRANSITION_NOT_ALLOWED}, {@code ASSET_DISPOSED}. Returns the reconciled lines.
     */
    @Transactional
    public List<LineView> reconcile(UUID id, Resolutions in) {
        requireAllSectors();
        Stocktake s = stocktake(id);
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.RECONCILING);
        List<Resolution> items = in == null || in.lines() == null ? List.of() : in.lines();
        if (items.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send at least one line.", "LINES_REQUIRED");
        if (items.size() > StocktakeRules.BATCH_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + StocktakeRules.BATCH_MAX + " lines at a time.", "TOO_MANY_LINES");
        }
        List<StocktakeLine> done = new ArrayList<>();
        OffsetDateTime now = AppTime.now();
        for (Resolution r : items) {
            StocktakeLine l = r.lineId() == null ? null : StocktakeLine.query(cs.getEm()).where(StocktakeLine._id, r.lineId())
                    .andWhere(StocktakeLine._stocktakeId, s.getId()).execute();
            if (l == null) throw new ApiError(HttpStatus.NOT_FOUND, "Line not found", "LINE_NOT_FOUND");
            if (l.getResolution() != null) throw new ApiError(HttpStatus.CONFLICT, "This line is already reconciled.", "LINE_RESOLVED");
            String note = StocktakeRules.note(r.note());
            AssetLedger.AssetRef a = ledger.find(l.getAssetId());
            boolean wasMissing = a.status() == Asset.Status.MISSING;
            boolean sameBranch = s.getBranchId().equals(a.branchId());
            StocktakeRules.requireResolution(l.getResult(), wasMissing, sameBranch, r.resolution(), note);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("stocktakeId", s.getId().toString());
            data.put("number", s.getNumber());
            if (note != null) data.put("note", note);
            UUID event = null;
            switch (r.resolution()) {
                case MARK_MISSING -> {
                    ledger.requireFree(List.of(a.id()), AssetHold.Purpose.ADJUST, HOLD_KIND, s.getId());
                    event = ledger.apply(a.id(), AssetEventType.STOCKTAKE_MISSING,
                            AssetLedger.Change.none().withStatus(Asset.Status.MISSING), data);
                }
                case RELOCATE -> {
                    if (l.getFoundLocationId() == null) {
                        throw new ApiError(HttpStatus.BAD_REQUEST, "This asset was found without a location to move it to.",
                                "LOCATION_UNKNOWN");
                    }
                    ledger.requireFree(List.of(a.id()), AssetHold.Purpose.ADJUST, HOLD_KIND, s.getId());
                    AssetLedger.Change change = AssetLedger.Change.none().withPlace(null, l.getFoundLocationId());
                    if (wasMissing) change = change.withStatus(Asset.Status.IN_USE);
                    event = ledger.apply(a.id(), AssetEventType.STOCKTAKE_RELOCATED, change, data);
                }
                case MARK_FOUND -> {
                    ledger.requireFree(List.of(a.id()), AssetHold.Purpose.ADJUST, HOLD_KIND, s.getId());
                    event = ledger.apply(a.id(), AssetEventType.FOUND, AssetLedger.Change.none().withStatus(Asset.Status.IN_USE), data);
                }
                case IGNORE -> {
                }
            }
            l.setResolution(r.resolution());
            l.setResolutionNote(note);
            l.setResolvedByMembershipId(CurrentUser.membershipId());
            l.setResolvedAt(now);
            l.setEventId(event);
            cs.save(l);
            done.add(l);
        }
        cs.flush();
        return lineViews(done);
    }

    /**
     * {@code POST /stocktakes/{id}/close}: every difference reconciled (409 {@code STOCKTAKE_UNRECONCILED}, how many in
     * {@code data}); records STOCKTAKE_COUNTED on every asset seen. 409 {@code STOCKTAKE_WRONG_STATUS},
     * {@code VERSION_CONFLICT}.
     */
    @Transactional
    public StocktakeView close(UUID id, Step in) {
        requireAllSectors();
        Stocktake s = current(id, in.version());
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.RECONCILING);
        List<StocktakeLine> lines = StocktakeLine.query(cs.getEm()).where(StocktakeLine._stocktakeId, s.getId()).list();
        long open = lines.stream().filter(l -> l.getResolution() == null
                && StocktakeRules.needsReconciling(l.getResult(), "MISSING".equals(l.getExpectedStatus()))).count();
        long unknown = unknownToSettle(s.getId());
        if (open > 0 || unknown > 0) {
            String what = open > 0 && unknown > 0 ? open + " differences and " + unknown + " unknown codes are"
                    : open > 0 ? open + " differences are" : unknown + " unknown codes are";
            throw new ApiError(HttpStatus.CONFLICT, what + " not settled yet.", "STOCKTAKE_UNRECONCILED",
                    Map.of("toReconcile", open, "unknownCodes", unknown));
        }
        s.setSelfClosed(requireSeparateCloser(s, lines));
        for (StocktakeLine l : lines) {
            // the condition seen at the count becomes the register's
            boolean counted = l.getResult() == StocktakeLine.Result.FOUND || l.getResult() == StocktakeLine.Result.WRONG_LOCATION;
            if (l.getConditionSeen() != null && counted && l.getResolution() != StocktakeLine.Resolution.IGNORE) {
                AssetLedger.AssetRef c = ledger.find(l.getAssetId());
                Asset.Condition seen = Asset.Condition.valueOf(l.getConditionSeen());
                if (!com.pointregister.asset.application.AssetRules.gone(c.status()) && seen != c.currentCondition()) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("stocktakeId", s.getId().toString());
                    data.put("number", s.getNumber());
                    ledger.apply(c.id(), AssetEventType.CONDITION_CHANGED, AssetLedger.Change.none().withCondition(seen), data);
                }
            }
        }
        for (StocktakeLine l : lines) {
            if (l.getResult() == StocktakeLine.Result.MISSING || l.getResult() == StocktakeLine.Result.PENDING) continue;
            AssetLedger.AssetRef a = ledger.find(l.getAssetId());
            if (com.pointregister.asset.application.AssetRules.gone(a.status())) continue;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("stocktakeId", s.getId().toString());
            data.put("number", s.getNumber());
            data.put("result", l.getResult().name());
            if (l.getFoundLocationId() != null) data.put("locationId", l.getFoundLocationId().toString());
            ledger.record(a.id(), AssetEventType.STOCKTAKE_COUNTED, data);
        }
        s.setStatus(Stocktake.Status.CLOSED);
        s.setClosedAt(AppTime.now());
        s.setClosedByMembershipId(CurrentUser.membershipId());
        cs.save(s);
        cs.flush();
        completed(s, lines);
        return view(s);
    }

    /**
     * stocktake.completed, for the endpoints that want it, in the closing transaction: what was expected, found, missing
     * and unexpected, with a link to the variance report. Its sector is the count's when all its assets are of one.
     */
    private void completed(Stocktake s, List<StocktakeLine> lines) {
        String type = com.pointregister.webhook.application.WebhookRules.STOCKTAKE_COMPLETED;
        if (webhooks == null || !webhooks.wants(s.getOrganisationId(), type)) return;
        long unexpected = lines.stream().filter(l -> l.getResult() == StocktakeLine.Result.UNEXPECTED).count();
        long found = lines.stream().filter(l -> l.getResult() == StocktakeLine.Result.FOUND).count();
        long wrongPlace = lines.stream().filter(l -> l.getResult() == StocktakeLine.Result.WRONG_LOCATION).count();
        long missing = lines.stream().filter(l -> l.getResult() == StocktakeLine.Result.MISSING).count();
        Map<String, Object> stocktake = new LinkedHashMap<>();
        stocktake.put("id", s.getId());
        stocktake.put("number", s.getNumber());
        stocktake.put("name", s.getName());
        stocktake.put("branchId", s.getBranchId());
        stocktake.put("closedAt", s.getClosedAt() == null ? null : s.getClosedAt().toString());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("stocktake", stocktake);
        data.put("expected", lines.size() - unexpected);
        data.put("found", found + wrongPlace);
        data.put("foundElsewhere", wrongPlace);
        data.put("missing", missing);
        data.put("unexpected", unexpected);
        data.put("link", "/api/v1/stocktakes/" + s.getId() + "/variance");
        List<String> sectors = cs.sql("""
                        SELECT DISTINCT a.sector_code FROM stocktake_variance v JOIN asset a ON a.id = v.asset_id
                        WHERE v.stocktake_id = :s LIMIT 2""").param("s", s.getId()).list(r -> (String) r.get(0));
        webhooks.publish(s.getOrganisationId(), type, s.getBranchId(), sectors.size() == 1 ? sectors.getFirst() : null, data);
    }

    /**
     * Segregation of duties: a count whose differences were written off (marked missing) or ignored is closed by someone
     * other than who settled them. When nobody else could close it (no other active member with STOCKTAKE_MANAGE reaching
     * the branch), the same person may, and the count says so (true is returned). 409 {@code SEPARATE_CLOSER_REQUIRED}.
     */
    private boolean requireSeparateCloser(Stocktake s, List<StocktakeLine> lines) {
        Set<UUID> settlers = new HashSet<>();
        lines.stream().filter(l -> l.getResolution() == StocktakeLine.Resolution.MARK_MISSING || l.getResolution() == StocktakeLine.Resolution.IGNORE)
                .map(StocktakeLine::getResolvedByMembershipId).filter(Objects::nonNull).forEach(settlers::add);
        StocktakeExtra.query(cs.getEm()).where(StocktakeExtra._stocktakeId, s.getId()).andWhere(StocktakeExtra._resolution, StocktakeExtra.Resolution.IGNORE)
                .list().stream().map(StocktakeExtra::getResolvedByMembershipId).filter(Objects::nonNull).forEach(settlers::add);
        UUID me = CurrentUser.membershipId();
        if (me == null || !settlers.contains(me)) return false;
        boolean someoneElse = access.recipients(s.getOrganisationId(), "STOCKTAKE_MANAGE", List.of(s.getBranchId()), null, null).stream()
                .anyMatch(r -> !settlers.contains(r.membershipId()));
        if (someoneElse) {
            throw new ApiError(HttpStatus.CONFLICT, "Differences you wrote off or ignored are approved by someone else: ask another stock-take manager to close this count.",
                    "SEPARATE_CLOSER_REQUIRED");
        }
        return true;
    }

    /** The distinct codes scanned that matched no asset and are not settled yet. */
    private long unknownToSettle(UUID stocktakeId) {
        Long n = cs.sql("""
                        SELECT count(DISTINCT sc.code) FROM stocktake_scan sc
                        WHERE sc.stocktake_id = :st AND sc.outcome = 'UNKNOWN_CODE' AND sc.code IS NOT NULL
                          AND NOT EXISTS (SELECT 1 FROM stocktake_extra e WHERE e.stocktake_id = sc.stocktake_id AND e.code = sc.code)""")
                .param("st", stocktakeId).scalar(Long.class);
        return n == null ? 0 : n;
    }

    /**
     * {@code POST /stocktakes/{id}/unknown-codes}: settles a code scanned that matched no asset (the Stores Regulations'
     * excess): taken on charge with the asset registered for it since (its code or tag is the code scanned), or left off
     * the register with a reason. 404 {@code STOCKTAKE_NOT_FOUND}, {@code CODE_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 400
     * {@code NOTE_REQUIRED}, {@code NOTE_TOO_LONG}, {@code CODE_MISMATCH}; 409 {@code STOCKTAKE_WRONG_STATUS},
     * {@code CODE_SETTLED}.
     */
    @Transactional
    public ExtraView settleUnknown(UUID id, ExtraIn in) {
        requireAllSectors();
        Stocktake s = stocktake(id);
        // one settlement of a code at a time: the second waits, then finds it settled (409 CODE_SETTLED)
        cs.getEm().refresh(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        String code = in == null || in.code() == null ? null : in.code().trim();
        Long scanned = code == null || code.isEmpty() ? Long.valueOf(0) : cs.sql("""
                        SELECT count(*) FROM stocktake_scan WHERE stocktake_id = :st AND outcome = 'UNKNOWN_CODE' AND code = :code""")
                .param("st", s.getId()).param("code", code).scalar(Long.class);
        if (scanned == null || scanned == 0) throw new ApiError(HttpStatus.NOT_FOUND, "This code was not scanned as unknown here.", "CODE_NOT_FOUND");
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.RECONCILING);
        if (StocktakeExtra.query(cs.getEm()).where(StocktakeExtra._stocktakeId, s.getId()).andWhere(StocktakeExtra._code, code).execute() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This code is settled already.", "CODE_SETTLED");
        }
        String note = StocktakeRules.note(in.note());
        StocktakeExtra e = new StocktakeExtra();
        e.setId(JavaUtils.genId());
        e.setOrganisationId(s.getOrganisationId());
        e.setStocktakeId(s.getId());
        e.setCode(code);
        e.setNote(note);
        if (in.assetId() != null) {
            AssetLedger.AssetRef a;
            try {
                a = ledger.reachable(in.assetId());
            } catch (ApiError x) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
            }
            Asset asset = cs.findById(Asset.class, a.id()).orElseThrow();
            if (!StocktakeRules.codeMatches(code, asset.getCode(), asset.getTagCode())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The asset's code or tag is not the code scanned: register it with that tag first.", "CODE_MISMATCH");
            }
            e.setResolution(StocktakeExtra.Resolution.TAKEN_ON_CHARGE);
            e.setAssetId(a.id());
        } else {
            if (note == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why this item is left off the register.", "NOTE_REQUIRED");
            e.setResolution(StocktakeExtra.Resolution.IGNORE);
        }
        e.setResolvedByMembershipId(CurrentUser.membershipId());
        e.setResolvedAt(AppTime.now());
        cs.save(e);
        cs.flush();
        return extraViews(s.getId()).stream().filter(x -> x.code().equals(code)).findFirst().orElseThrow();
    }

    private List<ExtraView> extraViews(UUID stocktakeId) {
        List<StocktakeExtra> rows = StocktakeExtra.query(cs.getEm()).where(StocktakeExtra._stocktakeId, stocktakeId).list();
        Map<UUID, String> codes = new HashMap<>();
        List<UUID> ids = rows.stream().map(StocktakeExtra::getAssetId).filter(Objects::nonNull).toList();
        if (!ids.isEmpty()) Asset.query(cs.getEm()).whereIn(Asset._id, ids).list().forEach(a -> codes.put(a.getId(), a.getCode()));
        return rows.stream().sorted(Comparator.comparing(StocktakeExtra::getCode))
                .map(e -> new ExtraView(e.getCode(), e.getResolution(), e.getAssetId(), e.getAssetId() == null ? null : codes.get(e.getAssetId()),
                        e.getNote(), e.getResolvedAt())).toList();
    }

    /** Who counted, reconciled and closed the count: the names for the report's signature lines. */
    public record People(List<String> counters, List<String> reconcilers, String closedBy, boolean selfClosed) {
    }

    /** The people of a stock-take (for its report). 404 {@code STOCKTAKE_NOT_FOUND}. */
    public People people(UUID id) {
        Stocktake s = stocktake(id);
        List<UUID> counterIds = cs.sql("""
                        SELECT scanned_by_membership_id FROM stocktake_scan WHERE stocktake_id = :st AND scanned_by_membership_id IS NOT NULL
                        GROUP BY scanned_by_membership_id ORDER BY min(scanned_at)""")
                .param("st", s.getId()).list(r -> (UUID) r.get(0));
        List<UUID> reconcilerIds = cs.sql("""
                        SELECT resolved_by_membership_id FROM stocktake_variance WHERE stocktake_id = :st AND resolved_by_membership_id IS NOT NULL
                        UNION SELECT resolved_by_membership_id FROM stocktake_extra WHERE stocktake_id = :st AND resolved_by_membership_id IS NOT NULL""")
                .param("st", s.getId()).list(r -> (UUID) r.get(0));
        Set<UUID> all = new LinkedHashSet<>(counterIds);
        all.addAll(reconcilerIds);
        if (s.getClosedByMembershipId() != null) all.add(s.getClosedByMembershipId());
        Map<UUID, String> names = access.memberNamesIn(s.getOrganisationId(), all);
        return new People(counterIds.stream().map(i -> names.getOrDefault(i, "")).toList(),
                reconcilerIds.stream().map(i -> names.getOrDefault(i, "")).sorted().toList(),
                s.getStatus() == Stocktake.Status.CLOSED && s.getClosedByMembershipId() != null ? names.get(s.getClosedByMembershipId()) : null,
                s.isSelfClosed());
    }

    /**
     * {@code POST /stocktakes/{id}/cancel}: drops a draft or an open count; adjustments already reconciled stay. 409
     * {@code STOCKTAKE_WRONG_STATUS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public StocktakeView cancel(UUID id, Step in) {
        Stocktake s = current(id, in.version());
        StocktakeRules.requireStatus(s.getStatus(), Stocktake.Status.DRAFT, Stocktake.Status.COUNTING, Stocktake.Status.RECONCILING);
        s.setStatus(Stocktake.Status.CANCELLED);
        s.setClosedAt(AppTime.now());
        s.setClosedByMembershipId(CurrentUser.membershipId());
        cs.save(s);
        cs.flush();
        return view(s);
    }

    // ---- reading

    /** One stock-take with its counts. 404 {@code STOCKTAKE_NOT_FOUND} (also when its branch is out of reach). */
    public StocktakeView get(UUID id) {
        return get(id, null);
    }

    /** As above, its counts of the active {@code sector}'s assets only (404 {@code SECTOR_NOT_FOUND}). */
    public StocktakeView get(UUID id, String sector) {
        String code = activeSector(sector);
        return view(stocktake(id), code);
    }

    /** Stock-takes of reachable branches, newest first. */
    public PagedResult<StocktakeView> list(Pageable pageable, Stocktake.Status status, UUID branchId) {
        return list(pageable, status, branchId, null);
    }

    /**
     * As above: {@code branchId} is the branch and those below it (the active branch; 404 {@code BRANCH_NOT_FOUND});
     * {@code sector} keeps the stock-takes that count assets of that sector (lines of it, or, for a draft, assets of it
     * in its branch; 404 {@code SECTOR_NOT_FOUND}).
     */
    public PagedResult<StocktakeView> list(Pageable pageable, Stocktake.Status status, UUID branchId, String sector) {
        return list(pageable, status, branchId, sector, null);
    }

    /**
     * As above; with a {@code window} ({@code ?updatedSince=}) the same filters and reach, but the stock-takes changed at
     * or after its time (cancelled and completed ones too), ordered by (change time, id) and paged by cursor
     * ({@link Pagination#sync}), of at most {@code pageable}'s size. Soft-deleted rows stay out.
     */
    public PagedResult<StocktakeView> list(Pageable pageable, Stocktake.Status status, UUID branchId, String sector,
                                           SyncCursor.Window window) {
        BranchScope scope = access.scope();
        List<UUID> reachable = scope.all() ? null : branches.reachableIds(scope);
        List<UUID> subtree = branchId == null ? null : cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId())
                .param("path", branch(branchId).getPath())
                .list(r -> (UUID) r.get(0));
        String code = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(java.util.Locale.ROOT);
        if (code != null) access.requireSector(code);
        List<UUID> ofSector = code == null ? null : cs.sql("""
                        SELECT s.id FROM stocktake s WHERE s.organisation_id = :org AND (
                          EXISTS (SELECT 1 FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id
                                  WHERE l.stocktake_id = s.id AND a.sector_code = :sector)
                          OR (s.status = 'DRAFT' AND EXISTS (SELECT 1 FROM asset a WHERE a.branch_id = s.branch_id
                                  AND a.sector_code = :sector AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT'))))""")
                .param("org", CurrentUser.organisationId())
                .param("sector", code)
                .list(r -> (UUID) r.get(0));
        Pagination<Stocktake> pagination = new Pagination<>(Stocktake.class, cs);
        java.util.function.Consumer<QueryBuilder<Stocktake>> filters = qb -> {
            qb.whereIsNull(Stocktake._deletedAt);
            if (reachable != null) qb.andWhereIn(Stocktake._branchId, reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
            if (subtree != null) qb.andWhereIn(Stocktake._branchId, subtree.isEmpty() ? List.of(new UUID(0, 0)) : subtree);
            if (ofSector != null) qb.andWhereIn(Stocktake._id, ofSector.isEmpty() ? List.of(new UUID(0, 0)) : ofSector);
            if (status != null) qb.andWhere(Stocktake._status, status);
        };
        PagedResult<Stocktake> page = window != null ? pagination.sync(window, pageable.getPageSize(), filters)
                : pagination.page(pageable, qb -> {
                    filters.accept(qb);
                    qb.orderByDesc(Stocktake._createdAt).thenByAsc(Stocktake._id);
                });
        return pagination.map(page, st -> view(st, code));
    }

    /**
     * The lines of a stock-take, by result (and only those still to reconcile with {@code toReconcile}); assets of
     * sectors the person does not reach are left out.
     */
    public PagedResult<LineView> lines(UUID id, Pageable pageable, StocktakeLine.Result result, boolean toReconcile) {
        return lines(id, pageable, result, toReconcile, null);
    }

    /** As above, of the active {@code sector}'s assets only (404 {@code SECTOR_NOT_FOUND}). */
    public PagedResult<LineView> lines(UUID id, Pageable pageable, StocktakeLine.Result result, boolean toReconcile, String sector) {
        String code = activeSector(sector);
        Stocktake s = stocktake(id);
        StringBuilder sql = new StringBuilder("""
                SELECT l.id FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id WHERE l.stocktake_id = :st""");
        Map<String, Object> params = new HashMap<>();
        params.put("st", s.getId());
        if (result != null) {
            sql.append(" AND l.result = :result");
            params.put("result", result.name());
        }
        if (toReconcile) {
            sql.append(" AND l.resolution IS NULL AND (l.result IN ('WRONG_LOCATION', 'UNEXPECTED', 'MISSING')"
                    + " OR (l.result = 'FOUND' AND l.expected_status = 'MISSING'))");
        }
        sql.append(sectorFilter(params, code));
        sql.append(" ORDER BY a.name, l.id");
        QueryBuilder<?> q = cs.sql(sql.toString()).params(params);
        PagedResult<UUID> ids = Pagination.nativePage(q, pageable, r -> (UUID) r.get("id"));
        Map<UUID, StocktakeLine> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) {
            StocktakeLine.query(cs.getEm()).whereIn(StocktakeLine._id, ids.pageResult()).list().forEach(l -> byId.put(l.getId(), l));
        }
        return Pagination.withContent(ids, lineViews(ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).toList()));
    }

    /** {@code GET /stocktakes/{id}/variance}: counts and cost by result, unknown codes and how differences were settled. */
    public Variance variance(UUID id) {
        return variance(id, null);
    }

    /** As above, of the active {@code sector}'s assets only (404 {@code SECTOR_NOT_FOUND}). */
    public Variance variance(UUID id, String sector) {
        String code = activeSector(sector);
        Stocktake s = stocktake(id);
        Map<StocktakeLine.Result, Long> counts = counts(s.getId(), code);
        Map<StocktakeLine.Result, Map<String, BigDecimal>> cost = new EnumMap<>(StocktakeLine.Result.class);
        Map<String, Object> p = new HashMap<>();
        p.put("st", s.getId());
        String inSectors = sectorFilter(p, code);
        cs.sql("SELECT l.result, a.currency, coalesce(sum(a.acquisition_cost), 0) AS cost"
                        + " FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id"
                        + " WHERE l.stocktake_id = :st" + inSectors + " GROUP BY l.result, a.currency")
                .params(p)
                .list(r -> new Object[]{r.get(0), r.get(1), r.get(2)})
                .forEach(r -> cost.computeIfAbsent(StocktakeLine.Result.valueOf((String) r[0]), k -> new TreeMap<>())
                        .put((String) r[1], (BigDecimal) r[2]));
        List<String> unknown = cs.sql("""
                        SELECT DISTINCT code FROM stocktake_scan WHERE stocktake_id = :st AND outcome = 'UNKNOWN_CODE'
                        AND code IS NOT NULL ORDER BY code""")
                .param("st", s.getId())
                .list(r -> (String) r.get(0));
        Map<String, Long> resolutions = new TreeMap<>();
        cs.sql("SELECT l.resolution, count(*) FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id"
                        + " WHERE l.stocktake_id = :st AND l.resolution IS NOT NULL" + inSectors + " GROUP BY l.resolution")
                .params(p)
                .list(r -> new Object[]{r.get(0), r.get(1)})
                .forEach(r -> resolutions.put((String) r[0], ((Number) r[1]).longValue()));
        Long expectedCount = cs.sql("SELECT count(*) FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id"
                        + " WHERE l.stocktake_id = :st AND l.expected" + inSectors)
                .params(p)
                .scalar(Long.class);
        long expected = expectedCount == null ? 0 : expectedCount;
        return new Variance(s.getId(), s.getNumber(), s.getStatus(), expected, counts, cost, unknown, resolutions, extraViews(s.getId()));
    }

    // ---- helpers

    private void requireAllSectors() {
        if (!access.sectorScope().all()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only someone who reaches every sector runs a stock-take.", "SECTOR_OUT_OF_SCOPE");
        }
    }

    private Branch branch(UUID id) {
        try {
            return branches.getReachable(id);
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        }
    }

    private Stocktake stocktake(UUID id) {
        Stocktake s = id == null ? null : Stocktake.query(cs.getEm()).where(Stocktake._id, id).andWhereIsNull(Stocktake._deletedAt).execute();
        if (s == null) throw notFound();
        try {
            branches.getReachable(s.getBranchId());
        } catch (ApiError e) {
            throw notFound();
        }
        return s;
    }

    private Stocktake current(UUID id, Long version) {
        Stocktake s = stocktake(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != s.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This stock-take was changed by someone else. Reload it and try again.",
                    "VERSION_CONFLICT");
        }
        return s;
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Stock-take not found", "STOCKTAKE_NOT_FOUND");
    }

    private List<UUID> scope(List<UUID> locationIds, UUID branchId) {
        List<UUID> ids = locationIds == null ? List.of() : locationIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.size() > StocktakeRules.SCOPE_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + StocktakeRules.SCOPE_MAX + " locations.", "TOO_MANY_LOCATIONS");
        }
        for (UUID l : ids) {
            LocationService.LocationRef ref = locations.requireUnderBranch(l, branchId);
            if (!ref.active()) throw new ApiError(HttpStatus.CONFLICT, "A chosen location is closed.", "LOCATION_CLOSED");
        }
        return ids;
    }

    private void saveScope(Stocktake s, List<UUID> locationIds) {
        for (UUID l : locationIds) {
            StocktakeScope sc = new StocktakeScope();
            sc.setId(JavaUtils.genId());
            sc.setOrganisationId(s.getOrganisationId());
            sc.setStocktakeId(s.getId());
            sc.setBranchId(s.getBranchId());
            sc.setLocationId(l);
            cs.save(sc);
        }
    }

    /** The asset a scan stands for: the ticked asset, or the one its code names (its line here first); null when unknown. */
    private UUID resolve(Stocktake s, ScanIn x) {
        if (x.assetId() != null) {
            // an asset out of the counter's reach (branch or sector) is unknown to them, like a code they cannot scan
            try {
                return ledger.reachable(x.assetId()).id();
            } catch (ApiError e) {
                return null;
            }
        }
        List<AssetService.AssetView> found = assets.scan(x.code().trim());
        if (found.isEmpty()) return null;
        for (AssetService.AssetView v : found) {
            if (line(s.getId(), v.id()) != null) return v.id();
        }
        return found.getFirst().id();
    }

    private StocktakeLine line(UUID stocktakeId, UUID assetId) {
        return StocktakeLine.query(cs.getEm()).where(StocktakeLine._stocktakeId, stocktakeId).andWhere(StocktakeLine._assetId, assetId)
                .execute();
    }

    /** The counts by result of the lines whose asset is in a sector the person reaches. */
    private Map<StocktakeLine.Result, Long> counts(UUID stocktakeId) {
        return counts(stocktakeId, null);
    }

    private Map<StocktakeLine.Result, Long> counts(UUID stocktakeId, String activeSector) {
        Map<String, Object> p = new HashMap<>();
        p.put("st", stocktakeId);
        List<StocktakeLine.Result> results = cs.sql("SELECT l.result FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id"
                        + " WHERE l.stocktake_id = :st" + sectorFilter(p, activeSector))
                .params(p)
                .list(r -> StocktakeLine.Result.valueOf((String) r.get(0)));
        return StocktakeRules.counts(results);
    }

    /** {@code AND a.sector_code IN (...)} for a person limited to some sectors (parameters into {@code p}); else nothing. */
    private String sectorFilter(Map<String, Object> p) {
        return sectorFilter(p, null);
    }

    /** The person's sectors, and the active sector when one is chosen (already checked by {@link #activeSector}). */
    private String sectorFilter(Map<String, Object> p, String activeSector) {
        var sectors = access.sectorScope();
        StringBuilder w = new StringBuilder();
        if (!sectors.all()) {
            p.put("sectors", sectors.codes().isEmpty() ? List.of("") : List.copyOf(sectors.codes()));
            w.append(" AND a.sector_code IN (:sectors)");
        }
        if (activeSector != null) {
            p.put("activeSector", activeSector);
            w.append(" AND a.sector_code = :activeSector");
        }
        return w.toString();
    }

    /** A sector chosen in the switcher: upper-cased and reachable (404 {@code SECTOR_NOT_FOUND}); null for none. */
    private String activeSector(String sector) {
        if (sector == null || sector.isBlank()) return null;
        String code = sector.strip().toUpperCase(java.util.Locale.ROOT);
        access.requireSector(code);
        return code;
    }

    private ScanOut scanOut(StocktakeScan scan, UUID stocktakeId) {
        if (scan.getAssetId() == null) return new ScanOut(scan.getClientId(), scan.getOutcome(), null, null, null, null);
        Asset a = cs.findById(Asset.class, scan.getAssetId()).orElse(null);
        if (a == null || !access.sectorScope().reaches(a.getSectorCode())) {
            return new ScanOut(scan.getClientId(), StocktakeScan.Outcome.UNKNOWN_CODE, null, null, null, null);
        }
        StocktakeLine l = line(stocktakeId, scan.getAssetId());
        return new ScanOut(scan.getClientId(), scan.getOutcome(), scan.getAssetId(), a == null ? null : a.getCode(),
                a == null ? null : a.getName(), l == null ? null : l.getResult());
    }

    private StocktakeView view(Stocktake s) {
        return view(s, null);
    }

    /** The stock-take with its counts, of the active sector's assets when one is chosen. */
    private StocktakeView view(Stocktake s, String activeSector) {
        Map<StocktakeLine.Result, Long> counts = counts(s.getId(), activeSector);
        long toReconcile = 0;
        if (s.getStatus() == Stocktake.Status.RECONCILING) {
            Map<String, Object> p = new HashMap<>();
            p.put("st", s.getId());
            Long n = cs.sql("SELECT count(*) FROM stocktake_variance l JOIN asset a ON a.id = l.asset_id"
                            + " WHERE l.stocktake_id = :st AND l.resolution IS NULL"
                            + " AND (l.result IN ('WRONG_LOCATION', 'UNEXPECTED', 'MISSING')"
                            + " OR (l.result = 'FOUND' AND l.expected_status = 'MISSING'))" + sectorFilter(p, activeSector))
                    .params(p)
                    .scalar(Long.class);
            toReconcile = n == null ? 0 : n;
        }
        Branch branch = cs.findById(Branch.class, s.getBranchId()).orElse(null);
        List<UUID> scope = StocktakeScope.query(cs.getEm()).where(StocktakeScope._stocktakeId, s.getId()).list().stream()
                .map(StocktakeScope::getLocationId).toList();
        return new StocktakeView(s.getId(), s.getNumber(), s.getName(), s.getBranchId(), branch == null ? null : branch.getName(),
                scope, s.getStatus(), s.getNote(), s.getStartedAt(), s.getCountedAt(), s.getClosedAt(), counts, toReconcile,
                s.getCreatedAt(), s.getCreatedBy(), s.getVersion(),
                s.getStatus() == Stocktake.Status.RECONCILING ? unknownToSettle(s.getId()) : 0, s.isSelfClosed());
    }

    private List<LineView> lineViews(List<StocktakeLine> lines) {
        if (lines.isEmpty()) return List.of();
        List<UUID> assetIds = lines.stream().map(StocktakeLine::getAssetId).distinct().toList();
        Map<UUID, Asset> byAsset = new HashMap<>();
        Asset.query(cs.getEm()).whereIn(Asset._id, assetIds).list().forEach(a -> byAsset.put(a.getId(), a));
        Map<UUID, String> categories = new HashMap<>();
        assets.views(new ArrayList<>(byAsset.values())).forEach(v -> categories.put(v.id(), v.categoryName()));
        Map<UUID, UUID> stocktakeBranch = new HashMap<>();
        // who first counted each line's asset, and who settled it
        Map<String, UUID> firstCounter = new HashMap<>();
        for (UUID st : lines.stream().map(StocktakeLine::getStocktakeId).distinct().toList()) {
            cs.sql("""
                            SELECT DISTINCT ON (asset_id) asset_id, scanned_by_membership_id FROM stocktake_scan
                            WHERE stocktake_id = :st AND asset_id IN (:assets) AND scanned_by_membership_id IS NOT NULL
                            ORDER BY asset_id, scanned_at""")
                    .param("st", st).param("assets", assetIds)
                    .list(r -> new Object[]{r.get(0), r.get(1)})
                    .forEach(r -> firstCounter.put(st + ":" + r[0], (UUID) r[1]));
        }
        Set<UUID> people = new HashSet<>(firstCounter.values());
        lines.stream().map(StocktakeLine::getResolvedByMembershipId).filter(Objects::nonNull).forEach(people::add);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : access.memberNamesIn(lines.getFirst().getOrganisationId(), people);
        return lines.stream().map(l -> {
            Asset a = byAsset.get(l.getAssetId());
            UUID branch = stocktakeBranch.computeIfAbsent(l.getStocktakeId(), k -> cs.findById(Stocktake.class, k)
                    .map(Stocktake::getBranchId).orElse(null));
            boolean wasMissing = a != null && a.getStatus() == Asset.Status.MISSING;
            boolean sameBranch = a != null && a.getBranchId().equals(branch);
            boolean needs = StocktakeRules.needsReconciling(l.getResult(), "MISSING".equals(l.getExpectedStatus()));
            return new LineView(l.getId(), l.getAssetId(), a == null ? null : a.getCode(), a == null ? null : a.getName(),
                    categories.get(l.getAssetId()), l.isExpected(), l.getExpectedLocationId(), l.getFoundLocationId(),
                    l.getExpectedStatus(), l.getResult(), needs && l.getResolution() == null,
                    l.getResolution() == null && needs ? StocktakeRules.allowed(l.getResult(), wasMissing, sameBranch) : Set.of(),
                    l.getFirstScannedAt(), l.getResolution(), l.getResolutionNote(), l.getResolvedAt(), l.getVersion(),
                    l.getConditionSeen() == null ? null : Asset.Condition.valueOf(l.getConditionSeen()),
                    names.get(firstCounter.get(l.getStocktakeId() + ":" + l.getAssetId())),
                    l.getResolvedByMembershipId() == null ? null : names.get(l.getResolvedByMembershipId()));
        }).toList();
    }
}
