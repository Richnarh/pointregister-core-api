package com.pointregister.agriculture.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.agriculture.domain.Season;
import com.pointregister.agriculture.domain.SeasonTask;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.booking.application.BookingService;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.maintenance.application.MeterReadingService;
import com.pointregister.maintenance.domain.MeterReading;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * The Agriculture pack's own features: seasonal plans (a field's season, its tasks on a work calendar) and shared
 * equipment (machines booked for the tasks or lent to partner farms, and what each partner used and owes). The
 * biological assets (IAS 41) are the shared block in {@code biological}.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class AgricultureService {
    public static final int MAX_ROWS = 5000;
    private static final String SECTOR = "AGRICULTURE";
    /** The customer of a machine's booking for the farm's own work. */
    public static final String OWN_USE = "Own use";
    private static final String FIELDS = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'AGRICULTURE' AND top.code = 'LAND_FIELDS' AND top.deleted_at IS NULL)";
    private static final String MACHINES = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'AGRICULTURE' AND top.code IN ('MACHINERY', 'IRRIGATION') AND top.deleted_at IS NULL)";
    /** A machine's day on a task: from six in the morning to six in the evening. */
    private static final LocalTime DAY_START = LocalTime.of(6, 0);
    private static final LocalTime DAY_END = LocalTime.of(18, 0);

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final BookingService bookings;
    private final MeterReadingService meters;
    private final CategoryService categories;

    public AgricultureService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger,
                              AssetService assets, BookingService bookings, MeterReadingService meters, CategoryService categories) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.assets = assets;
        this.bookings = bookings;
        this.meters = meters;
        this.categories = categories;
    }

    // ---- views and requests

    public record SeasonIn(UUID fieldId, String name, String crop, BigDecimal areaHectares, LocalDate plantOn, LocalDate harvestOn,
                           BigDecimal expectedYieldT, String note) {
    }

    public record SeasonChange(Long version, Season.Status status, LocalDate plantOn, LocalDate harvestOn, LocalDate plantedOn, LocalDate harvestedOn,
                               BigDecimal expectedYieldT, BigDecimal actualYieldT, String note, Boolean clearExpectedYield) {
    }

    public record TaskIn(SeasonTask.Task task, LocalDate plannedOn, Integer days, UUID machineId, String partner, BigDecimal ratePerDay, String note) {
    }

    public record TaskChange(Long version, SeasonTask.Status status, LocalDate doneOn, BigDecimal hours, String note) {
    }

    public record TaskView(UUID id, UUID seasonId, String seasonName, UUID fieldId, String fieldCode, String fieldName, SeasonTask.Task task,
                           LocalDate plannedOn, int days, LocalDate endsOn, SeasonTask.Status status, LocalDate doneOn, UUID machineId,
                           String machineCode, String machineName, UUID bookingId, String bookingNumber, String bookingStatus, String partner,
                           BigDecimal ratePerDay, BigDecimal charge, BigDecimal hours, String note, boolean overdue, long version) {
    }

    public record SeasonView(UUID id, UUID fieldId, String fieldCode, String fieldName, UUID branchId, String branchName, String name, String crop,
                             BigDecimal areaHectares, LocalDate plantOn, LocalDate harvestOn, Season.Status status, LocalDate plantedOn,
                             LocalDate harvestedOn, BigDecimal expectedYieldT, BigDecimal actualYieldT, BigDecimal expectedPerHectare,
                             BigDecimal actualPerHectare, String note, Set<AgricultureRules.SeasonFlag> flags, int tasksDone, int tasksOpen,
                             List<TaskView> tasks, String createdBy, long version) {
    }

    public record Seasons(int seasons, BigDecimal hectares, BigDecimal expectedT, BigDecimal actualT, Map<Season.Status, Integer> byStatus,
                          Map<AgricultureRules.SeasonFlag, Integer> flagged, List<SeasonView> list) {
    }

    public record NextUse(UUID bookingId, String number, OffsetDateTime startsAt, OffsetDateTime endsAt, String customer, String purpose) {
    }

    public record PartnerUse(String partner, int bookings, int days, BigDecimal charges) {
    }

    public record MachineLine(UUID assetId, String code, String name, String category, UUID branchId, String branchName, String sharedWith,
                              BigDecimal engineHours, int bookings, int bookedDays, BigDecimal utilisationPercent, NextUse next, List<PartnerUse> partners) {
    }

    public record Equipment(LocalDate from, LocalDate to, int machines, int bookedDays, BigDecimal utilisationPercent, List<PartnerUse> partners,
                            List<MachineLine> list) {
    }

    // ---- seasons

    /** {@code GET /agriculture/seasons}: the seasons of the fields in reach (?status=&year=&fieldId=&branchId=), latest planting first. */
    public Seasons seasons(Season.Status status, Integer year, UUID fieldId, UUID branchId) {
        require("SEASONAL_PLANS", "Seasonal plans");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(scope(branchId, p));
        if (year != null) {
            w.append(" AND (EXTRACT(YEAR FROM s.plant_on) = :year OR EXTRACT(YEAR FROM s.harvest_on) = :year)");
            p.put("year", year);
        }
        if (fieldId != null) {
            w.append(" AND s.field_id = :field");
            p.put("field", fieldId);
        }
        // the counts by status are of every status (the other filters kept), so a list of one status still shows them all
        List<SeasonView> all = seasonViews(w.toString(), p);
        Map<Season.Status, Integer> byStatus = new EnumMap<>(Season.Status.class);
        all.forEach(s -> byStatus.merge(s.status(), 1, Integer::sum));
        List<SeasonView> list = status == null ? all : all.stream().filter(s -> s.status() == status).toList();
        Map<AgricultureRules.SeasonFlag, Integer> flagged = new EnumMap<>(AgricultureRules.SeasonFlag.class);
        BigDecimal ha = BigDecimal.ZERO, expected = BigDecimal.ZERO, actual = BigDecimal.ZERO;
        for (SeasonView s : list) {
            s.flags().forEach(f -> flagged.merge(f, 1, Integer::sum));
            if (s.status() != Season.Status.ABANDONED) {
                ha = ha.add(AgricultureRules.nz(s.areaHectares()));
                expected = expected.add(AgricultureRules.nz(s.expectedYieldT()));
            }
            actual = actual.add(AgricultureRules.nz(s.actualYieldT()));
        }
        return new Seasons(list.size(), ha, expected, actual, byStatus, flagged, list);
    }

    /** {@code GET /agriculture/seasons/{id}}: a season with its tasks. 404 {@code SEASON_NOT_FOUND}. */
    public SeasonView season(UUID id) {
        require("SEASONAL_PLANS", "Seasonal plans");
        return view(seasonInReach(id).getId());
    }

    /**
     * {@code POST /agriculture/seasons}: a field's season (crop and area default to the field's). 400 {@code FIELD_REQUIRED},
     * {@code NOT_A_FIELD}, {@code NAME_REQUIRED}, {@code DATES_REQUIRED}, {@code DATES_INVALID}, {@code AMOUNT_INVALID}.
     */
    @Transactional
    public SeasonView createSeason(SeasonIn in) {
        require("SEASONAL_PLANS", "Seasonal plans");
        if (in == null || in.fieldId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the field.", "FIELD_REQUIRED");
        AssetLedger.AssetRef field = field(in.fieldId());
        String name = AgricultureRules.required(in.name(), 120, "NAME_REQUIRED", "Name the season, such as Major season 2027.");
        if (in.plantOn() == null || in.harvestOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the planting and harvest dates.", "DATES_REQUIRED");
        if (!in.harvestOn().isAfter(in.plantOn())) throw new ApiError(HttpStatus.BAD_REQUEST, "The harvest comes after the planting.", "DATES_INVALID");
        ObjectNode attrs = attributes(field.id());
        Season s = new Season();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        s.setFieldId(field.id());
        s.setName(name);
        String crop = AgricultureRules.text(in.crop(), 60, "TEXT_TOO_LONG");
        s.setCrop(crop != null ? crop : AgricultureRules.text(attrs.path("crop").asString(null), 60, "TEXT_TOO_LONG"));
        BigDecimal area = in.areaHectares() != null ? amount(in.areaHectares()) : AgricultureRules.decimal(attrs.path("area_hectares").asString(null));
        s.setAreaHectares(area);
        s.setPlantOn(in.plantOn());
        s.setHarvestOn(in.harvestOn());
        s.setExpectedYieldT(amount(in.expectedYieldT()));
        s.setNote(AgricultureRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        cs.save(s);
        cs.flush();
        return view(s.getId());
    }

    /**
     * {@code PATCH /agriculture/seasons/{id}}: dates and yields; a step PLANNED → PLANTED (the field's crop follows) →
     * HARVESTED (the actual yield given), or ABANDONED. 400 {@code DATES_INVALID}, {@code YIELD_REQUIRED},
     * {@code DATE_IN_FUTURE}; 409 {@code STATUS_INVALID}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public SeasonView updateSeason(UUID id, SeasonChange in) {
        require("SEASONAL_PLANS", "Seasonal plans");
        Season s = seasonInReach(id);
        lock(s, in == null ? null : in.version());
        LocalDate today = AppTime.today();
        if (in.plantOn() != null) s.setPlantOn(in.plantOn());
        if (in.harvestOn() != null) s.setHarvestOn(in.harvestOn());
        if (!s.getHarvestOn().isAfter(s.getPlantOn())) throw new ApiError(HttpStatus.BAD_REQUEST, "The harvest comes after the planting.", "DATES_INVALID");
        if (in.expectedYieldT() != null) s.setExpectedYieldT(amount(in.expectedYieldT()));
        else if (Boolean.TRUE.equals(in.clearExpectedYield())) s.setExpectedYieldT(null);
        if (in.note() != null) s.setNote(AgricultureRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        if (in.actualYieldT() != null) {
            if (s.getStatus() != Season.Status.HARVESTED && in.status() != Season.Status.HARVESTED) {
                throw new ApiError(HttpStatus.CONFLICT, "The yield is given at the harvest.", "STATUS_INVALID");
            }
            s.setActualYieldT(amount(in.actualYieldT()));
        }
        if (in.status() != null && in.status() != s.getStatus()) {
            AgricultureRules.requireStep(s.getStatus(), in.status());
            switch (in.status()) {
                case PLANTED -> {
                    LocalDate on = past(in.plantedOn(), today);
                    s.setPlantedOn(on);
                    if (s.getCrop() != null) {
                        ObjectNode attrs = attributes(s.getFieldId());
                        if (!s.getCrop().equals(attrs.path("crop").asString(null))) {
                            attrs.put("crop", s.getCrop());
                            saveAttributes(s.getFieldId(), attrs);
                        }
                    }
                }
                case HARVESTED -> {
                    if (in.actualYieldT() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the yield in tonnes.", "YIELD_REQUIRED");
                    LocalDate on = past(in.harvestedOn(), today);
                    if (s.getPlantedOn() != null && on.isBefore(s.getPlantedOn())) {
                        throw new ApiError(HttpStatus.BAD_REQUEST, "The harvest comes after the planting (" + s.getPlantedOn() + ").", "DATES_INVALID");
                    }
                    s.setHarvestedOn(on);
                }
                case ABANDONED -> cancelOpenTasks(s.getId());
                default -> {
                }
            }
            s.setStatus(in.status());
        } else {
            if (in.plantedOn() != null && s.getStatus() != Season.Status.PLANNED) s.setPlantedOn(past(in.plantedOn(), today));
            if (in.harvestedOn() != null && s.getStatus() == Season.Status.HARVESTED) s.setHarvestedOn(past(in.harvestedOn(), today));
        }
        cs.save(s);
        cs.flush();
        return view(s.getId());
    }

    // ---- tasks

    /**
     * {@code POST /agriculture/seasons/{id}/tasks}: a task of the season on a day (for {@code days}); with a machine, the
     * machine is booked for those days on the shared calendar, for the farm or lent to a {@code partner} at
     * {@code ratePerDay}. 400 {@code TASK_REQUIRED}, {@code DATE_REQUIRED}, {@code DAYS_INVALID}, {@code NOT_A_MACHINE};
     * 403 {@code BOOKING_MANAGE_REQUIRED}; 409 {@code SEASON_CLOSED} and the booking's own (a clash: {@code BOOKING_CONFLICT}).
     */
    @Transactional
    public SeasonView addTask(UUID seasonId, TaskIn in) {
        require("SEASONAL_PLANS", "Seasonal plans");
        Season s = seasonInReach(seasonId);
        if (s.getStatus() == Season.Status.HARVESTED || s.getStatus() == Season.Status.ABANDONED) {
            throw new ApiError(HttpStatus.CONFLICT, "This season is " + s.getStatus().name().toLowerCase(Locale.ROOT) + ".", "SEASON_CLOSED");
        }
        if (in == null || in.task() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the task.", "TASK_REQUIRED");
        if (in.plannedOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day.", "DATE_REQUIRED");
        int days = in.days() == null ? 1 : in.days();
        if (days < 1 || days > 60) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 1 and 60 days.", "DAYS_INVALID");
        String partner = AgricultureRules.text(in.partner(), 160, "TEXT_TOO_LONG");
        BigDecimal rate = amount(in.ratePerDay());
        SeasonTask t = new SeasonTask();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(CurrentUser.organisationId());
        t.setSeasonId(s.getId());
        t.setTask(in.task());
        t.setPlannedOn(in.plannedOn());
        t.setDays(days);
        t.setNote(AgricultureRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        if (in.machineId() != null) {
            require("SHARED_EQUIPMENT", "Shared equipment");
            if (!access.can("BOOKING_MANAGE")) {
                throw new ApiError(HttpStatus.FORBIDDEN, "Booking a machine needs the right to manage bookings.", "BOOKING_MANAGE_REQUIRED");
            }
            AssetLedger.AssetRef m = machine(in.machineId());
            AssetLedger.AssetRef f = ledger.reachable(s.getFieldId());
            String purpose = label(in.task().name()) + ": " + f.name() + " (" + s.getName() + ")";
            BookingService.BookingView b = bookings.create(new BookingService.NewBooking(null, partner != null ? partner : OWN_USE, null, null,
                    purpose, m.branchId(), start(in.plannedOn()), end(in.plannedOn(), days),
                    List.of(new BookingService.ItemIn(m.id(), partner != null && rate != null ? rate : BigDecimal.ZERO)), BigDecimal.ZERO, null,
                    t.getNote(), true));
            t.setMachineId(m.id());
            t.setBookingId(b.id());
            t.setPartner(partner);
            t.setRatePerDay(partner != null ? rate : null);
        } else if (partner != null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A partner borrows a machine: choose it.", "MACHINE_REQUIRED");
        }
        cs.save(t);
        cs.flush();
        return view(s.getId());
    }

    /**
     * {@code PATCH /agriculture/tasks/{id}}: DONE (on a day, with the machine's hours, which go on its engine hours;
     * its booking closes, brought in to that day when the work ended early),
     * CANCELLED (its booking cancelled), or a note. 400 {@code DATE_IN_FUTURE}, {@code AMOUNT_INVALID}; 409
     * {@code TASK_CLOSED}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public TaskView updateTask(UUID id, TaskChange in) {
        require("SEASONAL_PLANS", "Seasonal plans");
        SeasonTask t = id == null ? null : SeasonTask.query(cs.getEm()).where(SeasonTask._id, id).andWhereIsNull(SeasonTask._deletedAt).execute();
        if (t == null || !inReach(t.getSeasonId())) throw new ApiError(HttpStatus.NOT_FOUND, "Task not found", "TASK_NOT_FOUND");
        lock(t, in == null ? null : in.version());
        if (in.note() != null) t.setNote(AgricultureRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        if (in.status() != null && in.status() != t.getStatus()) {
            if (t.getStatus() != SeasonTask.Status.PLANNED || in.status() == SeasonTask.Status.PLANNED) {
                throw new ApiError(HttpStatus.CONFLICT, "This task is " + t.getStatus().name().toLowerCase(Locale.ROOT) + ".", "TASK_CLOSED");
            }
            if (in.status() == SeasonTask.Status.DONE) {
                t.setDoneOn(past(in.doneOn(), AppTime.today()));
                BigDecimal hours = amount(in.hours());
                if (hours != null) {
                    t.setHours(hours);
                    if (t.getMachineId() != null && hours.signum() > 0) addEngineHours(t.getMachineId(), hours);
                }
                if (t.getBookingId() != null) {
                    bookings.finish(t.getBookingId(), start(t.getDoneOn()), end(t.getDoneOn(), 1),
                            "The " + label(t.getTask().name()).toLowerCase(Locale.ROOT) + " task was done.");
                }
            } else {
                cancelBooking(t);
            }
            t.setStatus(in.status());
        }
        cs.save(t);
        cs.flush();
        return taskViews(" AND t.id = :task", Map.of("task", t.getId())).getFirst();
    }

    /** {@code GET /agriculture/tasks}: the work calendar (?from=&to=&status=&machineId=&branchId=): tasks in the days, by day. */
    public List<TaskView> tasks(LocalDate from, LocalDate to, SeasonTask.Status status, UUID machineId, UUID branchId) {
        require("SEASONAL_PLANS", "Seasonal plans");
        LocalDate f = from != null ? from : AppTime.today().minusDays(7);
        LocalDate u = to != null ? to : f.plusDays(42);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(scope(branchId, p));
        w.append(" AND t.planned_on <= :to AND t.planned_on + (t.days - 1) >= :from");
        p.put("from", f);
        p.put("to", u);
        if (status != null) {
            w.append(" AND t.status = :tstatus");
            p.put("tstatus", status.name());
        }
        if (machineId != null) {
            w.append(" AND t.machine_id = :machine");
            p.put("machine", machineId);
        }
        return taskViews(w.toString(), p);
    }

    // ---- shared equipment

    /**
     * {@code GET /agriculture/equipment}: the machines and pumps in reach (?from=&to=&branchId=, default this season's
     * 90 days): who shares them, their engine hours, the days booked and their share of the window, the next use, and
     * what each partner used and owes; with the totals by partner.
     */
    public Equipment equipment(LocalDate from, LocalDate to, UUID branchId) {
        require("SHARED_EQUIPMENT", "Shared equipment");
        LocalDate f = from != null ? from : AppTime.today().minusDays(60);
        LocalDate u = to != null ? to : f.plusDays(89);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        int windowDays = (int) (u.toEpochDay() - f.toEpochDay() + 1);
        Map<String, Object> p = new HashMap<>();
        String where = assetScope(branchId, p);
        List<Object[]> machines = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, c.name AS category, a.branch_id AS branch, b.name AS branch_name,
                               a.attributes ->> 'shared_with' AS shared,
                               COALESCE(CAST((SELECT r.value FROM meter_reading r WHERE r.asset_id = a.id AND r.field_key = 'engine_hours'
                                   AND r.deleted_at IS NULL ORDER BY r.read_at DESC LIMIT 1) AS text), a.attributes ->> 'engine_hours') AS hours
                        FROM asset a JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN\s""" + MACHINES
                        + where + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new Object[]{r.get(0), r.getString(1), r.getString(2), r.getString(3), r.get(4), r.getString(5), r.getString(6), r.getString(7)});
        if (machines.isEmpty()) return new Equipment(f, u, 0, 0, AgricultureRules.percent(0, 0), List.of(), List.of());
        List<UUID> ids = machines.stream().map(m -> (UUID) m[0]).toList();
        // the bookings of the window (and the next one), by machine
        Map<UUID, List<Object[]>> uses = new HashMap<>();
        cs.sql("""
                        SELECT i.asset_id AS asset, k.id AS booking, k.number AS number, k.starts_at AS starts, k.ends_at AS ends,
                               COALESCE(k.customer_name, :own) AS customer, k.purpose AS purpose, i.amount AS amount, k.status AS status
                        FROM booking_item i JOIN booking k ON k.id = i.booking_id
                        WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND k.deleted_at IS NULL
                          AND k.status IN ('CONFIRMED', 'CHECKED_OUT', 'RETURNED')
                          AND (k.ends_at >= :from AND k.starts_at < :to OR k.starts_at >= :now)
                        ORDER BY k.starts_at""")
                .param("ids", ids).param("own", OWN_USE).param("from", start(f)).param("to", start(u.plusDays(1))).param("now", AppTime.now())
                .list(r -> uses.computeIfAbsent((UUID) r.get(0), k -> new ArrayList<>())
                        .add(new Object[]{r.get(1), r.getString(2), offset(r.get(3)), offset(r.get(4)), r.getString(5), r.getString(6),
                                r.get(7), r.getString(8)}));
        Map<String, int[]> partnerCounts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, BigDecimal> partnerCharges = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        OffsetDateTime now = AppTime.now();
        List<MachineLine> lines = new ArrayList<>();
        int totalDays = 0;
        for (Object[] m : machines) {
            UUID id = (UUID) m[0];
            int count = 0, booked = 0;
            NextUse next = null;
            Map<String, int[]> mine = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            Map<String, BigDecimal> mineCharges = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Object[] b : uses.getOrDefault(id, List.of())) {
                OffsetDateTime s = (OffsetDateTime) b[2], e = (OffsetDateTime) b[3];
                if (next == null && !"RETURNED".equals(b[7]) && e.isAfter(now)) {
                    next = new NextUse((UUID) b[0], (String) b[1], s, e, (String) b[4], (String) b[5]);
                }
                int d = AgricultureRules.overlapDays(s.toLocalDate(), e.toLocalDate(), f, u);
                if (d == 0) continue;
                count++;
                booked += d;
                String who = (String) b[4];
                // the farm's own use is in the machine's bookings and days, not among the partners
                if (OWN_USE.equalsIgnoreCase(who)) continue;
                int[] c = mine.computeIfAbsent(who, k -> new int[2]);
                c[0]++;
                c[1] += d;
                BigDecimal amt = b[6] == null ? BigDecimal.ZERO : (BigDecimal) b[6];
                mineCharges.merge(who, amt, BigDecimal::add);
                int[] pc = partnerCounts.computeIfAbsent(who, k -> new int[2]);
                pc[0]++;
                pc[1] += d;
                partnerCharges.merge(who, amt, BigDecimal::add);
            }
            booked = Math.min(booked, windowDays);
            totalDays += booked;
            List<PartnerUse> partners = mine.entrySet().stream()
                    .map(x -> new PartnerUse(x.getKey(), x.getValue()[0], x.getValue()[1], mineCharges.get(x.getKey()))).toList();
            lines.add(new MachineLine(id, (String) m[1], (String) m[2], (String) m[3], (UUID) m[4], (String) m[5], (String) m[6],
                    AgricultureRules.decimal((String) m[7]), count, booked, AgricultureRules.percent(booked, windowDays), next, partners));
        }
        List<PartnerUse> partners = partnerCounts.entrySet().stream()
                .map(x -> new PartnerUse(x.getKey(), x.getValue()[0], x.getValue()[1], partnerCharges.get(x.getKey()))).toList();
        return new Equipment(f, u, lines.size(), totalDays, AgricultureRules.percent(totalDays, (long) windowDays * lines.size()), partners, lines);
    }

    // ---- reading

    private List<SeasonView> seasonViews(String where, Map<String, Object> p) {
        List<Object[]> rows = cs.sql("""
                        SELECT s.id AS id, s.field_id AS field, a.code AS code, a.name AS fname, a.branch_id AS branch, b.name AS bname
                        FROM agr_season s JOIN asset a ON a.id = s.field_id JOIN branch b ON b.id = a.branch_id
                        WHERE s.deleted_at IS NULL""" + where + " ORDER BY s.plant_on DESC, a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new Object[]{r.get(0), r.get(1), r.getString(2), r.getString(3), r.get(4), r.getString(5)});
        if (rows.isEmpty()) return List.of();
        List<UUID> ids = rows.stream().map(r -> (UUID) r[0]).toList();
        Map<UUID, Season> seasons = new HashMap<>();
        Season.query(cs.getEm()).whereIn(Season._id, ids).list().forEach(s -> seasons.put(s.getId(), s));
        Map<UUID, List<TaskView>> tasks = new HashMap<>();
        taskViews(" AND t.season_id IN (:seasons)", Map.of("seasons", ids)).forEach(t -> tasks.computeIfAbsent(t.seasonId(), k -> new ArrayList<>()).add(t));
        LocalDate today = AppTime.today();
        List<SeasonView> out = new ArrayList<>();
        for (Object[] r : rows) {
            Season s = seasons.get((UUID) r[0]);
            List<TaskView> ts = tasks.getOrDefault(s.getId(), List.of());
            boolean overdue = ts.stream().anyMatch(TaskView::overdue);
            int done = (int) ts.stream().filter(t -> t.status() == SeasonTask.Status.DONE).count();
            int open = (int) ts.stream().filter(t -> t.status() == SeasonTask.Status.PLANNED).count();
            out.add(new SeasonView(s.getId(), s.getFieldId(), (String) r[2], (String) r[3], (UUID) r[4], (String) r[5], s.getName(), s.getCrop(),
                    s.getAreaHectares(), s.getPlantOn(), s.getHarvestOn(), s.getStatus(), s.getPlantedOn(), s.getHarvestedOn(), s.getExpectedYieldT(),
                    s.getActualYieldT(), AgricultureRules.perHectare(s.getExpectedYieldT(), s.getAreaHectares()),
                    AgricultureRules.perHectare(s.getActualYieldT(), s.getAreaHectares()), s.getNote(),
                    AgricultureRules.seasonFlags(s.getStatus(), s.getPlantOn(), s.getHarvestOn(), overdue, today), done, open, ts, s.getCreatedBy(),
                    s.getVersion()));
        }
        return out;
    }

    private SeasonView view(UUID seasonId) {
        return seasonViews(" AND s.id = :season", Map.of("season", seasonId)).getFirst();
    }

    private List<TaskView> taskViews(String where, Map<String, Object> p) {
        LocalDate today = AppTime.today();
        return cs.sql("""
                        SELECT t.id AS id, t.season_id AS season, s.name AS sname, s.field_id AS field, a.code AS fcode, a.name AS fname, t.task AS task,
                               t.planned_on AS planned, t.days AS days, t.status AS status, t.done_on AS done, t.machine_id AS machine,
                               m.code AS mcode, m.name AS mname, t.booking_id AS booking, k.number AS bnumber, k.status AS bstatus, t.partner AS partner,
                               t.rate_per_day AS rate, t.hours AS hours, t.note AS note, t.version AS version
                        FROM agr_season_task t JOIN agr_season s ON s.id = t.season_id JOIN asset a ON a.id = s.field_id
                             LEFT JOIN asset m ON m.id = t.machine_id LEFT JOIN booking k ON k.id = t.booking_id
                        WHERE t.deleted_at IS NULL AND s.deleted_at IS NULL""" + where + " ORDER BY t.planned_on, a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    LocalDate planned = AgricultureRules.date(String.valueOf(r.get(7)));
                    int days = ((Number) r.get(8)).intValue();
                    LocalDate ends = planned.plusDays(days - 1L);
                    SeasonTask.Status st = SeasonTask.Status.valueOf(r.getString(9));
                    BigDecimal rate = (BigDecimal) r.get(18);
                    return new TaskView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), (UUID) r.get(3), r.getString(4), r.getString(5),
                            SeasonTask.Task.valueOf(r.getString(6)), planned, days, ends, st, AgricultureRules.date(r.getString(10)),
                            (UUID) r.get(11), r.getString(12), r.getString(13), (UUID) r.get(14), r.getString(15), r.getString(16), r.getString(17),
                            rate, rate == null ? null : rate.multiply(BigDecimal.valueOf(days)), (BigDecimal) r.get(19), r.getString(20),
                            st == SeasonTask.Status.PLANNED && ends.isBefore(today), ((Number) r.get(21)).longValue());
                });
    }

    // ---- helpers

    private Season seasonInReach(UUID id) {
        Season s = id == null ? null : Season.query(cs.getEm()).where(Season._id, id).andWhereIsNull(Season._deletedAt).execute();
        if (s == null || !inReach(s.getId())) throw new ApiError(HttpStatus.NOT_FOUND, "Season not found", "SEASON_NOT_FOUND");
        return s;
    }

    /** The season's field is in branch and sector reach. */
    private boolean inReach(UUID seasonId) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(null, p);
        p.put("season", seasonId);
        return cs.sql("SELECT count(*) FROM agr_season s JOIN asset a ON a.id = s.field_id WHERE s.id = :season AND s.deleted_at IS NULL" + where)
                .params(p).count() > 0;
    }

    private AssetLedger.AssetRef field(UUID id) {
        AssetLedger.AssetRef a = ledger.reachable(id);
        Boolean ok = cs.sql("SELECT a.category_id IN " + FIELDS + " FROM asset a WHERE a.id = :id").param("id", a.id()).scalar(Boolean.class);
        if (!Boolean.TRUE.equals(ok) || !sectorSeen()) throw new ApiError(HttpStatus.BAD_REQUEST, a.name() + " is not a field.", "NOT_A_FIELD");
        return a;
    }

    private AssetLedger.AssetRef machine(UUID id) {
        AssetLedger.AssetRef a = ledger.reachable(id);
        Boolean ok = cs.sql("SELECT a.category_id IN " + MACHINES + " FROM asset a WHERE a.id = :id").param("id", a.id()).scalar(Boolean.class);
        if (!Boolean.TRUE.equals(ok)) throw new ApiError(HttpStatus.BAD_REQUEST, a.name() + " is not a farm machine or pump.", "NOT_A_MACHINE");
        return a;
    }

    private ObjectNode attributes(UUID assetId) {
        var a = assets.get(assetId);
        return a.attributes() instanceof ObjectNode o ? o.deepCopy() : tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    }

    private void saveAttributes(UUID assetId, ObjectNode attrs) {
        var now = assets.get(assetId);
        assets.update(assetId, new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    /** The hours of a task on the machine's engine-hours meter (when it has one), so its hour-based service follows. */
    private void addEngineHours(UUID machineId, BigDecimal hours) {
        var a = assets.get(machineId);
        boolean metered = categories.fields(a.sectorCode(), a.categoryId()).stream().anyMatch(fv -> "engine_hours".equals(fv.key()));
        if (!metered) return;
        BigDecimal last = cs.sql("SELECT value FROM meter_reading WHERE asset_id = :a AND field_key = 'engine_hours' AND deleted_at IS NULL"
                + " ORDER BY read_at DESC LIMIT 1").param("a", machineId).scalar(BigDecimal.class);
        BigDecimal now = last != null ? last
                : AgricultureRules.nz(AgricultureRules.decimal(a.attributes() == null ? null : a.attributes().path("engine_hours").asString(null)));
        meters.add(machineId, new MeterReadingService.ReadingIn("engine_hours", now.add(hours), AppTime.now(), false, null, MeterReading.Source.WEB));
    }

    private void cancelBooking(SeasonTask t) {
        if (t.getBookingId() == null) return;
        BookingService.BookingView b = bookings.get(t.getBookingId());
        if (b.status() == com.pointregister.booking.domain.Booking.Status.REQUESTED || b.status() == com.pointregister.booking.domain.Booking.Status.CONFIRMED) {
            bookings.cancel(b.id(), new BookingService.Cancel("The " + label(t.getTask().name()).toLowerCase(Locale.ROOT) + " task was cancelled."));
        }
    }

    private void cancelOpenTasks(UUID seasonId) {
        for (SeasonTask t : SeasonTask.query(cs.getEm()).where(SeasonTask._seasonId, seasonId).andWhere(SeasonTask._status, SeasonTask.Status.PLANNED)
                .andWhereIsNull(SeasonTask._deletedAt).list()) {
            cancelBooking(t);
            t.setStatus(SeasonTask.Status.CANCELLED);
            cs.save(t);
        }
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

    private static LocalDate past(LocalDate on, LocalDate today) {
        if (on == null) return today;
        if (on.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "That day has not come yet.", "DATE_IN_FUTURE");
        return on;
    }

    private static BigDecimal amount(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Not below zero.", "AMOUNT_INVALID");
        return v;
    }

    private static OffsetDateTime start(LocalDate day) {
        return OffsetDateTime.of(day, DAY_START, ZoneOffset.UTC);
    }

    private static OffsetDateTime end(LocalDate day, int days) {
        return OffsetDateTime.of(day.plusDays(days - 1L), DAY_END, ZoneOffset.UTC);
    }

    private static OffsetDateTime offset(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.time.Instant i) return i.atOffset(ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant().atOffset(ZoneOffset.UTC);
        return OffsetDateTime.parse(String.valueOf(v));
    }

    private boolean sectorSeen() {
        var sectors = access.sectorScope();
        return sectors.all() || sectors.codes().contains(SECTOR);
    }

    /** The season filter (on {@code s} and its field {@code a}). */
    private String scope(UUID branchId, Map<String, Object> p) {
        return assetScope(branchId, p);
    }

    /** The asset filter (on {@code a}): the AGRICULTURE sector, the branches in reach (narrowed to a branch and those below), the sector reach. */
    private String assetScope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'AGRICULTURE'");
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
        if (!sectorSeen()) w.append(" AND false");
        return w.toString();
    }

    private static String label(String code) {
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
