package com.pointregister.report.application;

import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.application.ExitService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.inventory.application.InventoryService;
import com.pointregister.inventory.domain.InventoryRules;
import com.pointregister.movement.application.MovementFilter;
import com.pointregister.movement.application.MovementOverview;
import com.pointregister.movement.application.MovementService;
import com.pointregister.movement.domain.Movement;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.ReportDocument.Fact;
import com.pointregister.report.application.ReportDocument.TableBuilder;
import com.pointregister.report.application.ReportWriter.Format;
import com.pointregister.stocktake.application.StocktakeService;
import com.pointregister.utils.AppTime;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The reports, as PDF or Excel: the asset register, the inventory by branch (rolled up), by location and by custodian,
 * the missing assets, a stock-take's result, the movements, the inventory at any level, and the audit pack (a ZIP of
 * the register, the inventory, the movements, exits, damage and stock-takes of a period). Every one is built from the
 * services the screens use, so it shows exactly what the person may see (their branches and sectors), "as at" a past
 * day where it applies.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ReportService {
    /** Most assets in one register-style report. */
    public static final int MAX_ASSETS = 50_000;
    /** Most movements, exits, damage reports or lines in one report. */
    public static final int MAX_ROWS = 20_000;

    public enum Type {
        REGISTER, BY_BRANCH, BY_LOCATION, BY_CUSTODIAN, MISSING, STOCKTAKE, MOVEMENTS, INVENTORY, AUDIT_PACK;

        /** {@code by-branch}, {@code BY_BRANCH} and {@code by_branch} are all BY_BRANCH; 404 {@code REPORT_NOT_FOUND} otherwise. */
        public static Type of(String s) {
            try {
                return valueOf(s.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (RuntimeException e) {
                throw new ApiError(HttpStatus.NOT_FOUND, "There is no report called " + s + ".", "REPORT_NOT_FOUND");
            }
        }
    }

    /** What a report is narrowed by; each report reads what applies to it. */
    public record Params(LocalDate asAt, LocalDate from, LocalDate to, UUID branchId, UUID locationId, UUID id, String sector,
                         String level, List<String> statuses) {
    }

    /** A written report: its file name, content type and bytes. */
    public record File(String fileName, String contentType, byte[] bytes) {
    }

    private final CrudService cs;
    private final InventoryService inventory;
    private final MovementService movements;
    private final MovementOverview overview;
    private final StocktakeService stocktakes;
    private final ExitService exits;
    private final ConditionService condition;
    private final OrganisationService organisations;
    private final com.pointregister.finance.application.FinanceReports finance;
    private final com.pointregister.access.application.AccessService access;

    public ReportService(CrudService cs, InventoryService inventory, MovementService movements, MovementOverview overview,
                         StocktakeService stocktakes, ExitService exits, ConditionService condition,
                         OrganisationService organisations, com.pointregister.finance.application.FinanceReports finance,
                         com.pointregister.access.application.AccessService access) {
        this.finance = finance;
        this.access = access;
        this.cs = cs;
        this.inventory = inventory;
        this.movements = movements;
        this.overview = overview;
        this.stocktakes = stocktakes;
        this.exits = exits;
        this.condition = condition;
        this.organisations = organisations;
    }

    /** The report as a file. 400 {@code FORMAT_INVALID} for a format other than pdf or xlsx. */
    public File report(Type type, Params p, String format) {
        if (type == Type.AUDIT_PACK) return auditPack(p);
        Format f = Format.of(format);
        if (f == null) throw new ApiError(HttpStatus.BAD_REQUEST, "The format is pdf or xlsx.", "FORMAT_INVALID");
        ReportDocument d = document(type, p);
        return new File(fileName(type, p, f), f.contentType, ReportWriter.write(d, f));
    }

    ReportDocument document(Type type, Params p) {
        return switch (type) {
            case REGISTER -> register(p, null, "Asset register");
            case MISSING -> register(new Params(p.asAt(), null, null, p.branchId(), null, null, p.sector(), null, List.of("MISSING")),
                    null, "Missing assets");
            case BY_BRANCH -> byLevel(InventoryRules.Level.ORGANISATION, p, "Inventory by branch");
            case BY_LOCATION -> byLocation(p);
            case BY_CUSTODIAN -> byCustodian(p);
            case INVENTORY -> byLevel(InventoryRules.level(p.level()), p, "Inventory");
            case STOCKTAKE -> stocktake(p);
            case MOVEMENTS -> movementsReport(p);
            case AUDIT_PACK -> throw new IllegalArgumentException("The audit pack is a ZIP");
        };
    }

    // ---- the register and the missing assets

    private ReportDocument register(Params p, String unused, String title) {
        InventoryService.AssetFilter filter = new InventoryService.AssetFilter(p.branchId(), p.locationId(), null, null, null,
                p.sector(), null, p.statuses());
        List<InventoryService.InventoryAsset> assets = inventory.assetList(filter, p.asAt(), MAX_ASSETS);
        boolean missing = p.statuses() != null && p.statuses().equals(List.of("MISSING"));
        Map<UUID, OffsetDateTime> since = missing ? missingSince(assets.stream().map(InventoryService.InventoryAsset::id).toList()) : Map.of();
        TableBuilder t = new TableBuilder("Assets", missing ? ReportLayouts.MISSING : ReportLayouts.REGISTER);
        for (InventoryService.InventoryAsset a : assets) {
            t.row(a.code(), a.name(), a.sectorCode(), a.categoryName(), a.branchName(), a.locationName(), a.custodianName(),
                    label(a.status()), label(a.condition()), a.acquisitionDate(), a.cost(), a.currency(),
                    missing ? since.get(a.id()) : a.whereNow() == null ? null : a.whereNow().text());
        }
        List<Fact> facts = new ArrayList<>(scopeFacts(p));
        facts.add(new Fact("Assets", String.valueOf(assets.size())));
        facts.add(new Fact("Cost", money(costOf(assets))));
        return new ReportDocument(title, orgName(), facts, List.of(t.build()));
    }

    /** When each missing asset last became missing (the latest change of its status to MISSING). */
    private Map<UUID, OffsetDateTime> missingSince(List<UUID> ids) {
        Map<UUID, OffsetDateTime> out = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 1000) {
            cs.sql("""
                            SELECT e.asset_id, max(e.occurred_at) AS since FROM asset_event e
                            WHERE e.asset_id IN (:ids)
                              AND COALESCE(e.data->'changes', CASE WHEN e.event_type = 'UPDATED' THEN e.data END)->'status'->>1 = 'MISSING'
                            GROUP BY e.asset_id""")
                    .param("ids", ids.subList(i, Math.min(ids.size(), i + 1000)))
                    .list(r -> out.put((UUID) r.get(0), r.getOffsetDateTime(1)));
        }
        return out;
    }

    // ---- inventory by level

    private ReportDocument byLevel(InventoryRules.Level level, Params p, String title) {
        UUID id = level == InventoryRules.Level.ORGANISATION ? null : p.id();
        InventoryRules.Level l = level == InventoryRules.Level.ORGANISATION && p.branchId() != null ? InventoryRules.Level.BRANCH : level;
        if (l == InventoryRules.Level.BRANCH && id == null) id = p.branchId();
        InventoryService.Inventory inv = inventory.inventory(l, id, l == InventoryRules.Level.BRANCH ? null : p.branchId(), p.sector(), p.asAt());
        List<Fact> facts = new ArrayList<>(scopeFacts(p));
        facts.add(new Fact("Level", label(l.name())));
        facts.add(new Fact("Assets", String.valueOf(inv.total().assets())));
        facts.add(new Fact("Cost", money(inv.total().cost())));
        return new ReportDocument(title, orgName(), facts, List.of(linesTable(l.name().charAt(0) + l.name().substring(1).toLowerCase(Locale.ROOT),
                inv)));
    }

    private static final List<String> STATUSES = List.of("IN_USE", "IN_STORE", "UNDER_REPAIR", "MISSING", "IN_TRANSIT", "WITH_THIRD_PARTY");

    static ReportDocument.Table linesTable(String header, InventoryService.Inventory inv) {
        TableBuilder t = new TableBuilder("Inventory", ReportLayouts.LINES).header(0, header);
        for (InventoryService.Line line : inv.lines()) {
            List<Object> cells = new ArrayList<>();
            cells.add(line.name());
            cells.add(line.own().assets());
            cells.add(line.rolledUp().assets());
            cells.add(money(line.rolledUp().cost()));
            for (String s : STATUSES) cells.add(line.rolledUp().byStatus().getOrDefault(s, 0L));
            t.rowAt(Math.max(0, line.depth() - 1), cells.toArray());
        }
        return t.build();
    }

    private ReportDocument byLocation(Params p) {
        if (p.branchId() == null && p.locationId() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch.", "BRANCH_REQUIRED");
        }
        InventoryService.Inventory inv = inventory.inventory(InventoryRules.Level.LOCATION, p.locationId(), p.branchId(), p.sector(), p.asAt());
        // the location level counts that branch only: its assets list the same
        List<InventoryService.InventoryAsset> assets = inventory.assetList(new InventoryService.AssetFilter(p.branchId(), p.locationId(),
                null, null, null, p.sector(), null, null, true), p.asAt(), MAX_ASSETS);
        TableBuilder t = new TableBuilder("Assets", ReportLayouts.LOCATION_ASSETS);
        assets.stream().sorted(Comparator.comparing((InventoryService.InventoryAsset a) -> Objects.requireNonNullElse(a.locationName(), "~"))
                .thenComparing(a -> Objects.requireNonNullElse(a.code(), ""))).forEach(a -> t.row(
                Objects.requireNonNullElse(a.locationName(), "No location"), a.code(), a.name(), a.categoryName(), a.custodianName(),
                label(a.status()), label(a.condition()), a.cost(), a.currency()));
        List<Fact> facts = new ArrayList<>(scopeFacts(p));
        facts.add(new Fact("Assets", String.valueOf(inv.total().assets())));
        return new ReportDocument("Inventory by location", orgName(), facts, List.of(linesTable("Location", inv), t.build()));
    }

    private ReportDocument byCustodian(Params p) {
        InventoryService.Inventory inv = inventory.inventory(InventoryRules.Level.CUSTODIAN, null, p.branchId(), p.sector(), p.asAt());
        List<InventoryService.InventoryAsset> assets = inventory.assetList(new InventoryService.AssetFilter(p.branchId(), null, null,
                null, null, p.sector(), null, null), p.asAt(), MAX_ASSETS).stream().filter(a -> a.custodianMembershipId() != null).toList();
        TableBuilder t = new TableBuilder("Held assets", ReportLayouts.CUSTODIAN_ASSETS);
        assets.stream().sorted(Comparator.comparing((InventoryService.InventoryAsset a) -> Objects.requireNonNullElse(a.custodianName(), ""))
                .thenComparing(a -> Objects.requireNonNullElse(a.code(), ""))).forEach(a -> t.row(a.custodianName(), a.code(), a.name(),
                a.categoryName(), a.branchName(), label(a.status()), label(a.condition()), a.cost(), a.currency()));
        List<Fact> facts = new ArrayList<>(scopeFacts(p));
        facts.add(new Fact("Held", String.valueOf(assets.size())));
        return new ReportDocument("Inventory by custodian", orgName(), facts, List.of(linesTable("Custodian", inv), t.build()));
    }

    // ---- a stock-take's result

    private ReportDocument stocktake(Params p) {
        if (p.id() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the stock-take.", "STOCKTAKE_REQUIRED");
        StocktakeService.StocktakeView s = stocktakes.get(p.id());
        StocktakeService.Variance v = stocktakes.variance(p.id());
        TableBuilder summary = new TableBuilder("Result", ReportLayouts.STOCKTAKE_RESULT);
        v.counts().forEach((result, n) -> summary.row(label(result.name()), n, money(v.cost().getOrDefault(result, Map.of()))));
        TableBuilder lines = new TableBuilder("Lines", ReportLayouts.STOCKTAKE_LINES);
        all(page -> stocktakes.lines(p.id(), page, null, false)).forEach(l -> lines.row(l.assetCode(), l.assetName(), l.categoryName(),
                label(l.result().name()), l.expected(), l.firstScannedAt(), l.countedBy(),
                l.conditionSeen() == null ? null : label(l.conditionSeen().name()),
                l.resolution() == null ? null : label(l.resolution().name()), l.resolvedBy(), l.resolutionNote()));
        // codes found that are not on the register: taken on charge, left off with a reason, or not settled yet
        Map<String, StocktakeService.ExtraView> settled = new HashMap<>();
        v.unknown().forEach(x -> settled.put(x.code(), x));
        TableBuilder unknown = new TableBuilder("Found, not on the register", ReportLayouts.STOCKTAKE_UNKNOWN);
        v.unknownCodes().forEach(c -> {
            StocktakeService.ExtraView x = settled.get(c);
            unknown.row(c, x == null ? "Not settled" : "TAKEN_ON_CHARGE".equals(x.resolution().name()) ? "Taken on charge" : "Left off the register",
                    x == null ? null : x.assetCode(), x == null ? null : x.note());
        });
        StocktakeService.People people = stocktakes.people(p.id());
        List<Fact> facts = new ArrayList<>(List.of(new Fact("Stock-take", s.number() + " " + Objects.requireNonNullElse(s.name(), "")),
                new Fact("Branch", Objects.requireNonNullElse(s.branchName(), "")), new Fact("Status", label(s.status().name())),
                new Fact("Started", ReportDocument.text(s.startedAt())), new Fact("Closed", ReportDocument.text(s.closedAt())),
                new Fact("Expected", String.valueOf(v.expected()))));
        if (!people.counters().isEmpty()) facts.add(new Fact("Counted by", String.join(", ", people.counters())));
        if (!people.reconcilers().isEmpty()) facts.add(new Fact("Reconciled by", String.join(", ", people.reconcilers())));
        if (people.closedBy() != null) facts.add(new Fact("Closed by", people.closedBy()));
        if (people.selfClosed()) facts.add(new Fact("Segregation", "Closed by the person who settled the differences: nobody else could close it"));
        // the count sheet is signed by each counter and by the supervisor who checked the count and its differences
        List<String> signatures = new ArrayList<>();
        people.counters().forEach(c -> signatures.add("Counted by: " + c));
        if (signatures.isEmpty()) signatures.add("Counted by");
        signatures.add(people.closedBy() == null ? "Supervisor" : "Supervisor: " + people.closedBy());
        return new ReportDocument("Stock-take result", orgName(), facts, List.of(summary.build(), lines.build(), unknown.build()), null, null,
                false, signatures);
    }

    // ---- movements

    private ReportDocument movementsReport(Params p) {
        List<Movement.Status> statuses = p.statuses() == null ? null : p.statuses().stream().map(x -> {
            try {
                return Movement.Status.valueOf(x.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown movement status " + x + ".", "STATUS_INVALID");
            }
        }).toList();
        MovementFilter filter = new MovementFilter(null, statuses, true, p.branchId(), null, null, null, null, p.from(), p.to(),
                null, null, null, null, p.sector());
        List<MovementService.MovementSummaryView> rows = all(page -> movements.list(filter, page, null, true));
        TableBuilder t = new TableBuilder("Movements", ReportLayouts.MOVEMENT_LIST);
        for (MovementService.MovementSummaryView m : rows) {
            t.row(m.number(), label(m.type().name()), label(m.status().name()), m.fromBranchName(),
                    m.thirdPartyName() != null ? m.thirdPartyName() : m.toBranchName(), m.requestedAt(), m.dispatchedAt(),
                    m.expectedOn(), m.items(), m.exceptions(), m.totalValue(), m.currency(), m.overdue());
        }
        MovementOverview.Overview o = overview.overview(p.branchId() == null ? "organisation" : "branch", p.branchId(), p.asAt(), p.sector());
        MovementOverview.Totals tot = o.totals();
        TableBuilder totals = new TableBuilder("Totals", ReportLayouts.MOVEMENT_TOTALS);
        totals.row("Away from their location", tot.away().assets(), tot.away().value());
        totals.row("In transit", tot.inTransit().assets(), tot.inTransit().value());
        totals.row("Held by third parties", tot.withThirdParties().assets(), tot.withThirdParties().value());
        totals.row("Leaving the organisation", tot.leavingOrganisation().assets(), tot.leavingOrganisation().value());
        totals.row("Overdue movements", tot.overdue(), null);
        totals.row("Overdue third-party returns", tot.overdueReturns(), null);
        totals.row("Expected today", tot.expectedToday(), null);
        totals.row("Short or damaged this month", tot.shortOrDamagedThisMonth(), null);
        totals.row("Open exceptions", tot.openExceptions(), null);
        TableBuilder routes = new TableBuilder("Routes", ReportLayouts.MOVEMENT_ROUTES);
        o.byRoute().forEach(r -> routes.row(r.fromBranchName(), r.toBranchName(), r.movements(), r.assets(), r.averageDaysInTransit()));
        TableBuilder byBranch = new TableBuilder("By branch", ReportLayouts.MOVEMENT_BRANCHES);
        o.byBranch().forEach(b -> byBranch.rowAt(Math.max(0, b.depth() - 1), b.name(), b.own().assets(), b.rolledUp().assets(),
                b.rolledUp().value()));
        TableBuilder byAge = new TableBuilder("By age", ReportLayouts.MOVEMENT_AGE);
        o.byAge().forEach(a -> byAge.row(a.band(), a.movements()));
        TableBuilder overdue = new TableBuilder("Top overdue", ReportLayouts.MOVEMENT_OVERDUE);
        o.topOverdue().forEach(m -> overdue.row(m.number(), label(m.type().name()), m.fromBranchName(),
                m.thirdPartyName() != null ? m.thirdPartyName() : m.toBranchName(), m.expectedOn(), m.daysAway(), m.totalValue()));
        TableBuilder parties = new TableBuilder("Third parties", ReportLayouts.MOVEMENT_PARTIES);
        o.topThirdParties().forEach(tp -> parties.row(tp.name(), tp.assets(), tp.value()));
        TableBuilder trend = new TableBuilder("Weekly trend", ReportLayouts.MOVEMENT_TREND);
        o.trend().forEach(w -> trend.row(w.weekStarting(), w.started(), w.completed()));
        // with a sector: the movements carrying its assets, and the overview of its assets alone
        List<Fact> facts = new ArrayList<>(scopeFacts(p));
        if (p.from() != null || p.to() != null) {
            facts.add(new Fact("Requested", ReportDocument.text(p.from()) + " to " + ReportDocument.text(p.to())));
        }
        facts.add(new Fact("Movements", String.valueOf(rows.size())));
        return new ReportDocument("Movements", orgName(), facts, List.of(totals.build(), t.build(), byBranch.build(), routes.build(),
                byAge.build(), overdue.build(), parties.build(), trend.build()));
    }

    // ---- the audit pack

    /**
     * A ZIP for the auditors: the register and the inventory by branch at the period's end, and the movements, exits,
     * damage reports and stock-takes of the period, each as an Excel workbook; with the finance schedules (fixed asset
     * schedule, net book values, depreciation, additions and disposals, capital allowances, revaluations) for a member
     * who may see the finance books. {@code from} and {@code to} are required.
     */
    private File auditPack(Params p) {
        if (p.from() == null || p.to() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the period.", "PERIOD_REQUIRED");
        if (p.to().isBefore(p.from())) throw new ApiError(HttpStatus.BAD_REQUEST, "The period ends before it starts.", "PERIOD_INVALID");
        LocalDate today = AppTime.now().toLocalDate();
        LocalDate end = p.to().isAfter(today) ? today : p.to();
        Params atEnd = new Params(end, null, null, p.branchId(), null, null, p.sector(), null, null);
        Map<String, ReportDocument> docs = new LinkedHashMap<>();
        docs.put("asset-register", register(atEnd, null, "Asset register"));
        docs.put("inventory-by-branch", byLevel(InventoryRules.Level.ORGANISATION, atEnd, "Inventory by branch"));
        docs.put("missing-assets", register(new Params(end, null, null, p.branchId(), null, null, p.sector(), null, List.of("MISSING")),
                null, "Missing assets"));
        docs.put("movements", movementsReport(new Params(end, p.from(), p.to(), p.branchId(), null, null, p.sector(), null, null)));
        docs.put("exits", exitsReport(p.from(), p.to(), p.branchId(), p.sector()));
        docs.put("damage-reports", damageReport(p.from(), p.to(), p.branchId(), p.sector()));
        docs.put("stock-takes", stocktakesReport(p.from(), p.to(), p.branchId()));
        // the finance schedules, which the auditors reconcile to the register (only for who may see the books)
        boolean withFinance = access.can("FINANCE_VIEW");
        Map<String, byte[]> financeFiles = new LinkedHashMap<>();
        if (withFinance) {
            for (String type : List.of("SCHEDULE", "NBV_REGISTER", "DEPRECIATION", "ADDITIONS_DISPOSALS", "CAPITAL_ALLOWANCE", "REVALUATIONS")) {
                financeFiles.put("finance-" + type.toLowerCase(java.util.Locale.ROOT).replace('_', '-'),
                        finance.report(type, "xlsx", null, p.from(), end, p.branchId(), p.sector()).bytes());
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, ReportDocument> e : docs.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey() + ".xlsx"));
                ReportWriter.write(e.getValue(), Format.XLSX, zip);
                zip.closeEntry();
            }
            for (Map.Entry<String, byte[]> e : financeFiles.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey() + ".xlsx"));
                zip.write(e.getValue());
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("README.txt"));
            zip.write(("Audit pack of " + orgName() + " for " + p.from() + " to " + p.to() + ", made " + AppTime.now().toLocalDate()
                    + ".\r\nRegister, inventory and missing assets are as at " + end + "; the rest covers the period.\r\n"
                    + (withFinance ? "The finance schedules (finance-*.xlsx) cover the period up to " + end + ".\r\n"
                    : "The finance schedules are left out: the member who made the pack may not see the finance books.\r\n"))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new File("audit-pack-" + p.from() + "-to-" + p.to() + ".zip", "application/zip", out.toByteArray());
    }

    private ReportDocument exitsReport(LocalDate from, LocalDate to, UUID branchId, String sector) {
        TableBuilder t = new TableBuilder("Exits", ReportLayouts.EXITS);
        all(page -> exits.list(page, null, null, branchId, sector)).stream()
                .filter(x -> within(x.exitDate() != null ? x.exitDate() : x.createdAt().toLocalDate(), from, to))
                .forEach(x -> t.row(x.number(), x.assetCode(), x.assetName(), label(x.type().name()), label(x.status().name()),
                        x.exitDate(), x.proceeds(), x.bookValue(), x.currency(), x.reason()));
        return new ReportDocument("Exits", orgName(), periodFacts(from, to, sector), List.of(t.build()));
    }

    private ReportDocument damageReport(LocalDate from, LocalDate to, UUID branchId, String sector) {
        TableBuilder t = new TableBuilder("Damage", ReportLayouts.DAMAGE);
        all(page -> condition.list(page, null, true, null, branchId, sector)).stream()
                .filter(d -> within(d.occurredOn() != null ? d.occurredOn() : d.createdAt().toLocalDate(), from, to))
                .forEach(d -> t.row(d.assetCode(), d.assetName(), d.occurredOn(), label(d.cause().name()), label(d.severity().name()),
                        label(d.status().name()), d.costEstimate(), d.currency(), d.resolution() == null ? null : label(d.resolution().name()),
                        d.description()));
        return new ReportDocument("Damage reports", orgName(), periodFacts(from, to, sector), List.of(t.build()));
    }

    private ReportDocument stocktakesReport(LocalDate from, LocalDate to, UUID branchId) {
        TableBuilder t = new TableBuilder("Stock-takes", ReportLayouts.STOCKTAKES);
        all(page -> stocktakes.list(page, null, branchId)).stream()
                .filter(s -> s.startedAt() != null && within(s.startedAt().toLocalDate(), from, to))
                .forEach(s -> t.row(s.number(), s.name(), s.branchName(), label(s.status().name()), s.startedAt(), s.closedAt(),
                        count(s.counts(), "FOUND"), count(s.counts(), "WRONG_LOCATION"), count(s.counts(), "UNEXPECTED"),
                        count(s.counts(), "MISSING")));
        return new ReportDocument("Stock-takes", orgName(), List.of(new Fact("Period", from + " to " + to)), List.of(t.build()));
    }

    // ---- helpers

    private static List<Fact> periodFacts(LocalDate from, LocalDate to, String sector) {
        List<Fact> facts = new ArrayList<>();
        facts.add(new Fact("Period", from + " to " + to));
        if (sector != null && !sector.isBlank()) facts.add(new Fact("Sector", sector.strip().toUpperCase(Locale.ROOT)));
        return facts;
    }

    /** Every page of a paged list, at most {@value #MAX_ROWS} items (400 {@code TOO_MANY_ROWS} past it). */
    static <T> List<T> all(Function<PageRequest, PagedResult<T>> pages) {
        List<T> out = new ArrayList<>();
        for (int page = 0; ; page++) {
            PagedResult<T> r = pages.apply(PageRequest.of(page, 100));
            out.addAll(r.pageResult());
            if (out.size() > MAX_ROWS) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "More than " + MAX_ROWS + " rows: narrow the report.", "TOO_MANY_ROWS");
            }
            if (r.pageResult().isEmpty() || page + 1 >= r.totalPages()) return out;
        }
    }

    private static long count(Map<?, Long> counts, String key) {
        if (counts == null) return 0;
        return counts.entrySet().stream().filter(e -> String.valueOf(e.getKey()).equals(key)).mapToLong(Map.Entry::getValue).sum();
    }

    private static boolean within(LocalDate d, LocalDate from, LocalDate to) {
        return d != null && !d.isBefore(from) && !d.isAfter(to);
    }

    private List<Fact> scopeFacts(Params p) {
        List<Fact> facts = new ArrayList<>();
        facts.add(new Fact("As at", p.asAt() == null ? "now (" + AppTime.now().toLocalDate() + ")" : p.asAt().toString()));
        if (p.branchId() != null) facts.add(new Fact("Branch", "selected branch and those below it"));
        if (p.sector() != null) facts.add(new Fact("Sector", p.sector().toUpperCase(Locale.ROOT)));
        facts.add(new Fact("Made", ReportDocument.text(AppTime.now().withOffsetSameInstant(ZoneOffset.UTC)) + " UTC"));
        return facts;
    }

    private String orgName() {
        return organisations.current().getName();
    }

    private static Map<String, BigDecimal> costOf(List<InventoryService.InventoryAsset> assets) {
        Map<String, BigDecimal> out = new TreeMap<>();
        for (InventoryService.InventoryAsset a : assets) {
            if (a.cost() != null && a.currency() != null) out.merge(a.currency(), a.cost(), BigDecimal::add);
        }
        return out;
    }

    /** "GHS 1,200.00; USD 40.00", or "-" for none. */
    static String money(Map<String, BigDecimal> cost) {
        if (cost == null || cost.isEmpty()) return "-";
        StringJoiner j = new StringJoiner("; ");
        new TreeMap<>(cost).forEach((c, v) -> j.add(c + " " + String.format("%,.2f", v)));
        return j.toString();
    }

    /** IN_TRANSIT becomes "In transit". */
    static String label(String code) {
        if (code == null || code.isEmpty()) return code;
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String fileName(Type type, Params p, Format f) {
        String base = type.name().toLowerCase(Locale.ROOT).replace('_', '-');
        String day = p.asAt() != null ? p.asAt().toString() : AppTime.now().toLocalDate().toString();
        return base + "-" + day + "." + f.extension;
    }
}
