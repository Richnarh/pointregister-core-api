package com.pointregister.hospitality.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.domain.DamageReport;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.hospitality.domain.GuestDamage;
import com.pointregister.hospitality.domain.HotelRoom;
import com.pointregister.hospitality.domain.StockEntry;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.location.application.LocationService;
import com.pointregister.location.domain.Location;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * The Hospitality pack's own features: guest rooms and their checklists (ROOM_CHECKLISTS; a checklist is an inspection
 * of the room's location, kind ROOM, through the shared inspections block), damage a guest did and its charge to the
 * guest (GUEST_DAMAGE; on an item of the room, the item's damage report), and the linen against its par levels
 * (PAR_STOCK: counts, discards, purchases and linen a guest damaged, each setting the lot's quantity).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class HospitalityService {
    public static final int MAX_ROWS = 5000;
    public static final String CONTEXT = "HOSPITALITY_ROOM";
    private static final String SECTOR = "HOSPITALITY";
    private static final String LINEN = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'HOSPITALITY' AND top.code = 'LINEN' AND top.deleted_at IS NULL)";
    private static final String COUNTER = "guest_damage";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final ConditionService conditions;
    private final InspectionService inspections;
    private final LocationService locations;
    private final OrgCounters counters;

    public HospitalityService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger,
                              AssetService assets, ConditionService conditions, InspectionService inspections, LocationService locations,
                              OrgCounters counters) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.assets = assets;
        this.conditions = conditions;
        this.inspections = inspections;
        this.locations = locations;
        this.counters = counters;
    }

    // ---- views and requests

    public record RoomIn(UUID locationId, String roomNumber, HotelRoom.RoomType roomType, Integer beds, Integer checklistDays, String note) {
    }

    public record RoomChange(Long version, String roomNumber, HotelRoom.RoomType roomType, Integer beds, Integer checklistDays, String note) {
    }

    public record ChecklistIn(UUID templateId) {
    }

    public record LastChecklist(UUID inspectionId, String number, OffsetDateTime completedAt, String result) {
    }

    /**
     * {@code parentId}/{@code parentName}: the location the room is in (a floor, a wing). {@code damageOwed} adds every
     * currency; {@code damageOwedByCurrency} keeps them apart.
     */
    public record RoomView(UUID id, UUID locationId, String locationName, String locationCode, UUID parentId, String parentName, UUID branchId,
                           String branchName, String roomNumber, HotelRoom.RoomType roomType, int beds, int checklistDays, String note, int items,
                           int itemsBroken, LastChecklist lastChecklist, UUID openChecklistId, LocalDate checklistDue, int damageOpen,
                           BigDecimal damageOwed, Map<String, BigDecimal> damageOwedByCurrency, Set<HospitalityRules.RoomFlag> flags, long version) {
    }

    /** {@code byType} and {@code flagged} count every room in reach (the branch kept), whatever the type and flag asked for. */
    public record Rooms(int rooms, int beds, Map<HotelRoom.RoomType, Integer> byType, Map<HospitalityRules.RoomFlag, Integer> flagged,
                        boolean truncated, List<RoomView> list) {
    }

    /** {@code linen}: a linen lot (damage to it is so many pieces off its count, with no damage report). */
    public record RoomItem(UUID assetId, String code, String name, String categoryName, String status, String condition, BigDecimal guestCharge,
                           String currency, Integer parLevel, boolean linen) {
    }

    public record ChecklistLine(UUID inspectionId, String number, String templateName, String status, String result, int passed, int failed,
                                OffsetDateTime startedAt, OffsetDateTime completedAt, String inspectorName) {
    }

    public record RoomDetail(RoomView room, List<RoomItem> items, List<ChecklistLine> checklists, List<DamageView> damage) {
    }

    public record DamageIn(UUID roomId, UUID assetId, Integer quantity, String guestName, String stayReference, LocalDate foundOn,
                           String description, BigDecimal amount, String currency, DamageReport.Severity severity, List<UUID> mediaIds) {
    }

    public record DamageChange(Long version, GuestDamage.Status status, LocalDate chargedOn, LocalDate paidOn, String receiptReference,
                               String reason, BigDecimal amount, String note) {
    }

    public record DamageView(UUID id, String number, UUID roomId, String roomNumber, UUID branchId, String branchName, UUID assetId, String assetCode,
                             String assetName, UUID damageReportId, Integer quantity, String guestName, String stayReference, LocalDate foundOn,
                             String description, BigDecimal amount, String currency, GuestDamage.Status status, LocalDate chargedOn,
                             LocalDate paidOn, String receiptReference, String waivedReason, String note, String createdBy, long version) {
    }

    /**
     * Of every status (the other filters kept), whatever the status asked for. {@code amounts} adds every currency;
     * {@code byCurrency} keeps them apart.
     */
    public record DamageTotals(int count, Map<GuestDamage.Status, Integer> byStatus, Map<GuestDamage.Status, BigDecimal> amounts,
                               Map<GuestDamage.Status, Map<String, BigDecimal>> byCurrency) {
    }

    public record Damages(DamageTotals totals, boolean truncated, List<DamageView> list) {
    }

    public record StockLine(UUID assetId, StockEntry.Kind kind, Integer quantity, String note) {
    }

    public record StockIn(LocalDate entryOn, List<StockLine> lines) {
    }

    public record ParLine(UUID assetId, String code, String name, UUID branchId, String branchName, UUID locationId, String locationName,
                          int quantity, Integer parLevel, int shortfall, BigDecimal parPercent, BigDecimal guestCharge, String currency, LocalDate lastCountedOn,
                          int discarded90, int damaged90, int purchased90, long version) {
    }

    public record LocationPar(UUID locationId, String locationName, UUID branchId, int lots, int quantity, int par, int shortfall) {
    }

    public record ParStock(int lots, int quantity, int par, int shortfall, int below, boolean truncated, List<LocationPar> byLocation, List<ParLine> list) {
    }

    public record EntryView(UUID id, UUID assetId, String assetCode, String assetName, StockEntry.Kind kind, LocalDate entryOn, int quantityBefore,
                            int quantityAfter, int change, UUID damageId, String damageNumber, String note, String createdBy) {
    }

    // ---- rooms

    /** {@code GET /hospitality/rooms}: the guest rooms in reach (?branchId=&roomType=&flag=), by room number, with their flags. */
    public Rooms rooms(UUID branchId, HotelRoom.RoomType roomType, HospitalityRules.RoomFlag flag) {
        requireAny();
        Map<String, Object> p = new HashMap<>();
        List<RoomView> all = roomViews(roomScope(branchId, p), p);
        Map<HotelRoom.RoomType, Integer> byType = new EnumMap<>(HotelRoom.RoomType.class);
        Map<HospitalityRules.RoomFlag, Integer> flagged = new EnumMap<>(HospitalityRules.RoomFlag.class);
        for (RoomView r : all) {
            byType.merge(r.roomType(), 1, Integer::sum);
            r.flags().forEach(f -> flagged.merge(f, 1, Integer::sum));
        }
        List<RoomView> list = all.stream().filter(r -> (roomType == null || r.roomType() == roomType) && (flag == null || r.flags().contains(flag))).toList();
        int beds = list.stream().mapToInt(RoomView::beds).sum();
        return new Rooms(list.size(), beds, byType, flagged, all.size() >= MAX_ROWS, list);
    }

    /** {@code GET /hospitality/rooms/{id}}: a room with what is in it, its checklists (newest first) and its guests' damage. */
    public RoomDetail room(UUID id) {
        requireAny();
        HotelRoom r = roomInReach(id);
        RoomView v = roomView(r.getId());
        List<RoomItem> items = cs.sql("""
                        SELECT a.id AS c0, a.code AS c1, a.name AS c2, c.name AS c3, a.status AS c4, a.current_condition AS c5, a.attributes ->> 'guest_charge' AS c6,
                               a.attributes ->> 'par_level' AS c7, a.currency AS c8, (a.sector_code = 'HOSPITALITY' AND a.category_id IN {LINEN}) AS c9
                        FROM asset a JOIN asset_category c ON c.id = a.category_id
                        WHERE a.location_id = :loc AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')
                        ORDER BY c.name, a.name LIMIT 500""".replace("{LINEN}", LINEN))
                .param("loc", r.getLocationId())
                .list(x -> new RoomItem((UUID) x.get(0), x.getString(1), x.getString(2), x.getString(3), x.getString(4), x.getString(5),
                        HospitalityRules.decimal(x.getString(6)), x.getString(8), HospitalityRules.integer(x.getString(7)), Boolean.TRUE.equals(x.getBoolean(9))));
        List<UUID> checkIds = !features.enabled("ROOM_CHECKLISTS") ? List.of() : cs.sql("""
                        SELECT i.id FROM inspection i WHERE i.context_type = :ctx AND i.context_id = :room AND i.deleted_at IS NULL
                        ORDER BY i.started_at DESC LIMIT 50""")
                .param("ctx", CONTEXT).param("room", r.getId()).list(x -> (UUID) x.get(0));
        List<ChecklistLine> counted = new ArrayList<>();
        for (UUID c : checkIds) {
            InspectionService.InspectionView iv = inspections.get(c);
            counted.add(new ChecklistLine(iv.id(), iv.number(), iv.templateName(), iv.status().name(), iv.result() == null ? null : iv.result().name(),
                    iv.passed(), iv.failed(), iv.startedAt(), iv.completedAt(), iv.inspectorName()));
        }
        Map<String, Object> p = new HashMap<>();
        p.put("room", r.getId());
        List<DamageView> damage = features.enabled("GUEST_DAMAGE") ? damageViews(" AND d.room_id = :room", p) : List.of();
        return new RoomDetail(v, items, counted, damage);
    }

    /**
     * {@code POST /hospitality/rooms}: a ROOM location made a guest room. 400 {@code LOCATION_REQUIRED}, {@code NOT_A_ROOM},
     * {@code ROOM_NUMBER_REQUIRED}, {@code BEDS_INVALID}, {@code DAYS_INVALID}; 404 {@code LOCATION_NOT_FOUND}; 409
     * {@code ROOM_EXISTS}, {@code LOCATION_CLOSED}.
     */
    @Transactional
    public RoomView createRoom(RoomIn in) {
        require("ROOM_CHECKLISTS", "Room checklists");
        if (in == null || in.locationId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the room.", "LOCATION_REQUIRED");
        if (!sectorSeen()) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
        LocationService.LocationRef loc = locations.requireReachable(in.locationId());
        if (loc.type() != Location.Type.ROOM) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a room, not a site, building or floor.", "NOT_A_ROOM");
        if (!loc.active()) throw new ApiError(HttpStatus.CONFLICT, "This room is closed.", "LOCATION_CLOSED");
        boolean exists = HotelRoom.query(cs.getEm()).where(HotelRoom._locationId, loc.id()).andWhereIsNull(HotelRoom._deletedAt).count() > 0;
        if (exists) throw new ApiError(HttpStatus.CONFLICT, "This room is already a guest room.", "ROOM_EXISTS");
        HotelRoom r = new HotelRoom();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setLocationId(loc.id());
        r.setRoomNumber(HospitalityRules.required(in.roomNumber(), 20, "ROOM_NUMBER_REQUIRED", "Give the room number."));
        if (in.roomType() != null) r.setRoomType(in.roomType());
        if (in.beds() != null) r.setBeds(beds(in.beds()));
        if (in.checklistDays() != null) r.setChecklistDays(days(in.checklistDays()));
        r.setNote(HospitalityRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        cs.save(r);
        cs.flush();
        return roomView(r.getId());
    }

    /** {@code PATCH /hospitality/rooms/{id}}: its number, type, beds, how often it is checked, its note. 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public RoomView updateRoom(UUID id, RoomChange in) {
        require("ROOM_CHECKLISTS", "Room checklists");
        HotelRoom r = roomInReach(id);
        lock(r, in == null ? null : in.version());
        if (in.roomNumber() != null) r.setRoomNumber(HospitalityRules.required(in.roomNumber(), 20, "ROOM_NUMBER_REQUIRED", "Give the room number."));
        if (in.roomType() != null) r.setRoomType(in.roomType());
        if (in.beds() != null) r.setBeds(beds(in.beds()));
        if (in.checklistDays() != null) r.setChecklistDays(days(in.checklistDays()));
        if (in.note() != null) r.setNote(HospitalityRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        cs.save(r);
        cs.flush();
        return roomView(r.getId());
    }

    /**
     * {@code POST /hospitality/rooms/{id}/checklists}: begins the room's checklist, an inspection of its location (kind
     * ROOM), answered and completed under {@code /inspections}. Without a template, the newest active ROOM checklist (the
     * Hospitality one first). 400 {@code CHECKLIST_REQUIRED} (none made yet); 409 {@code CHECKLIST_OPEN} (one is under
     * way: {@code data.inspectionId}); and the inspection's own.
     */
    @Transactional
    public InspectionService.InspectionView startChecklist(UUID id, ChecklistIn in) {
        require("ROOM_CHECKLISTS", "Room checklists");
        HotelRoom r = roomInReach(id);
        UUID open = cs.sql("SELECT id FROM inspection WHERE context_type = :ctx AND context_id = :room AND status = 'IN_PROGRESS' AND deleted_at IS NULL LIMIT 1")
                .param("ctx", CONTEXT).param("room", r.getId()).scalar(UUID.class);
        if (open != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This room's checklist is under way. Finish it first.", "CHECKLIST_OPEN", Map.of("inspectionId", open));
        }
        UUID template = in == null ? null : in.templateId();
        if (template == null) {
            template = inspections.templates("ROOM", true).stream()
                    .sorted(Comparator.comparing((InspectionService.TemplateView t) -> !SECTOR.equals(t.sectorCode())))
                    .map(InspectionService.TemplateView::id).findFirst()
                    .orElseThrow(() -> new ApiError(HttpStatus.BAD_REQUEST, "Make a room checklist first (an inspection checklist of kind ROOM).",
                            "CHECKLIST_REQUIRED"));
        }
        return inspections.start(new InspectionService.StartIn(template, null, r.getLocationId(), null, CONTEXT, r.getId()));
    }

    // ---- guest damage

    /**
     * {@code GET /hospitality/damage}: the guests' damage charges in reach (?status=&branchId=&roomId=&from=&to=&number=),
     * newest first, with totals of every status.
     */
    public Damages damage(GuestDamage.Status status, UUID branchId, UUID roomId, LocalDate from, LocalDate to, String number) {
        require("GUEST_DAMAGE", "Guest damage");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(roomScope(branchId, p));
        String n = HospitalityRules.text(number, 40, "TEXT_TOO_LONG");
        if (n != null) {
            w.append(" AND upper(d.number) = :number");
            p.put("number", n.toUpperCase(Locale.ROOT));
        }
        if (roomId != null) {
            w.append(" AND d.room_id = :room");
            p.put("room", roomId);
        }
        if (from != null) {
            w.append(" AND d.found_on >= :from");
            p.put("from", from);
        }
        if (to != null) {
            w.append(" AND d.found_on <= :to");
            p.put("to", to);
        }
        List<DamageView> all = damageViews(w.toString(), p);
        Map<GuestDamage.Status, Integer> byStatus = new EnumMap<>(GuestDamage.Status.class);
        Map<GuestDamage.Status, BigDecimal> amounts = new EnumMap<>(GuestDamage.Status.class);
        Map<GuestDamage.Status, Map<String, BigDecimal>> byCurrency = new EnumMap<>(GuestDamage.Status.class);
        for (DamageView d : all) {
            byStatus.merge(d.status(), 1, Integer::sum);
            amounts.merge(d.status(), d.amount(), BigDecimal::add);
            byCurrency.computeIfAbsent(d.status(), k -> new TreeMap<>()).merge(d.currency(), d.amount(), BigDecimal::add);
        }
        List<DamageView> list = status == null ? all : all.stream().filter(d -> d.status() == status).toList();
        return new Damages(new DamageTotals(all.size(), byStatus, amounts, byCurrency), all.size() >= MAX_ROWS, list);
    }

    /** {@code GET /hospitality/damage/{id}}: one charge. 404 {@code DAMAGE_NOT_FOUND}. */
    public DamageView damageCharge(UUID id) {
        require("GUEST_DAMAGE", "Guest damage");
        GuestDamage g = id == null ? null : GuestDamage.query(cs.getEm()).where(GuestDamage._id, id).andWhereIsNull(GuestDamage._deletedAt).execute();
        if (g == null || !roomReached(g.getRoomId())) throw new ApiError(HttpStatus.NOT_FOUND, "Damage charge not found", "DAMAGE_NOT_FOUND");
        return damageView(g.getId());
    }

    /**
     * {@code POST /hospitality/damage}: damage a guest did in a room, to charge to the guest. On linen (a lot), the pieces
     * are taken off the lot's count; on another item of the room, the item's damage report is made with the evidence
     * (needs CONDITION_REPORT). The amount defaults to the item's guest charge (times the pieces). 400
     * {@code ROOM_REQUIRED}, {@code GUEST_REQUIRED}, {@code DESCRIPTION_REQUIRED}, {@code AMOUNT_REQUIRED},
     * {@code AMOUNT_INVALID}, {@code QUANTITY_INVALID}, {@code NOT_IN_ROOM}, {@code CURRENCY_INVALID},
     * {@code DATE_IN_FUTURE}; 403 {@code CONDITION_REPORT_REQUIRED}; 404 {@code ROOM_NOT_FOUND}, {@code ASSET_NOT_FOUND};
     * and the damage report's own ({@code EVIDENCE_REQUIRED} ...).
     */
    @Transactional
    public DamageView reportDamage(DamageIn in) {
        require("GUEST_DAMAGE", "Guest damage");
        if (in == null || in.roomId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the room.", "ROOM_REQUIRED");
        HotelRoom room = roomInReach(in.roomId());
        String guest = HospitalityRules.required(in.guestName(), 160, "GUEST_REQUIRED", "Give the guest's name.");
        String description = HospitalityRules.required(in.description(), 1000, "DESCRIPTION_REQUIRED", "Say what was damaged.");
        String stay = HospitalityRules.text(in.stayReference(), 60, "TEXT_TOO_LONG");
        LocalDate on = past(in.foundOn(), AppTime.today());
        BigDecimal amount = amount(in.amount());
        String currency = currency(in.currency());

        GuestDamage g = new GuestDamage();
        g.setId(JavaUtils.genId());
        g.setOrganisationId(CurrentUser.organisationId());
        g.setRoomId(room.getId());
        g.setGuestName(guest);
        g.setStayReference(stay);
        g.setFoundOn(on);
        g.setDescription(description);
        StockEntry entry = null;
        if (in.assetId() != null) {
            AssetLedger.AssetRef a = ledger.reachable(in.assetId());
            AssetService.AssetView av = assets.get(a.id());
            g.setAssetId(a.id());
            if (currency == null) currency = av.currency();
            BigDecimal each = HospitalityRules.decimal(attr(av, "guest_charge"));
            if (isLinen(a.id())) {
                int n = in.quantity() == null ? 1 : in.quantity();
                int before = quantity(av);
                if (n < 1 || n >= before) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "Between 1 and " + Math.max(1, before - 1) + " pieces of " + av.name() + ".", "QUANTITY_INVALID");
                }
                g.setQuantity(n);
                if (amount == null) amount = HospitalityRules.charge(each, n);
                entry = newEntry(a.id(), StockEntry.Kind.DAMAGED, on, before, before - n, "Damaged by " + guest);
                setQuantity(av, before - n);
            } else {
                if (!room.getLocationId().equals(a.locationId())) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, av.name() + " is not in room " + room.getRoomNumber() + ".", "NOT_IN_ROOM");
                }
                if (!access.can("CONDITION_REPORT")) {
                    throw new ApiError(HttpStatus.FORBIDDEN, "Charging damage to an item needs the right to report its condition.", "CONDITION_REPORT_REQUIRED");
                }
                if (amount == null) amount = each;
                if (amount == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount to charge.", "AMOUNT_REQUIRED");
                ConditionService.DamageView report = conditions.reportDamage(a.id(), new ConditionService.NewDamage(av.version(), on,
                        DamageReport.Cause.MISUSE, in.severity() != null ? in.severity() : DamageReport.Severity.MINOR, description, amount,
                        currency, null, "Guest: " + guest, null, null, null, in.mediaIds(), true));
                g.setDamageReportId(report.id());
            }
        }
        if (amount == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount to charge.", "AMOUNT_REQUIRED");
        g.setAmount(amount);
        g.setCurrency(currency != null ? currency : "GHS");
        int year = on.getYear();
        g.setNumber(HospitalityRules.number(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        cs.save(g);
        cs.flush();
        if (entry != null) {
            entry.setDamageId(g.getId());
            cs.save(entry);
            cs.flush();
        }
        return damageView(g.getId());
    }

    /**
     * {@code PATCH /hospitality/damage/{id}}: CHARGED (on the guest's bill), PAID (with the receipt), WAIVED (with the
     * reason); the amount while open; the note. 400 {@code REASON_REQUIRED}, {@code DATE_IN_FUTURE}, {@code AMOUNT_INVALID};
     * 404 {@code DAMAGE_NOT_FOUND}; 409 {@code STATUS_INVALID}, {@code DAMAGE_CHARGED}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public DamageView updateDamage(UUID id, DamageChange in) {
        require("GUEST_DAMAGE", "Guest damage");
        GuestDamage g = id == null ? null : GuestDamage.query(cs.getEm()).where(GuestDamage._id, id).andWhereIsNull(GuestDamage._deletedAt).execute();
        if (g == null || !roomReached(g.getRoomId())) throw new ApiError(HttpStatus.NOT_FOUND, "Damage charge not found", "DAMAGE_NOT_FOUND");
        lock(g, in == null ? null : in.version());
        LocalDate today = AppTime.today();
        if (in.amount() != null) {
            if (g.getStatus() != GuestDamage.Status.OPEN) {
                throw new ApiError(HttpStatus.CONFLICT, "The charge is on the guest's bill already.", "DAMAGE_CHARGED");
            }
            BigDecimal a = amount(in.amount());
            g.setAmount(a);
        }
        if (in.note() != null) g.setNote(HospitalityRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        if (in.receiptReference() != null) g.setReceiptReference(HospitalityRules.text(in.receiptReference(), 60, "TEXT_TOO_LONG"));
        if (in.status() != null && in.status() != g.getStatus()) {
            HospitalityRules.requireStep(g.getStatus(), in.status());
            switch (in.status()) {
                case CHARGED -> g.setChargedOn(notBefore(past(in.chargedOn(), today), g.getFoundOn()));
                case PAID -> g.setPaidOn(notBefore(past(in.paidOn(), today), g.getChargedOn()));
                case WAIVED -> g.setWaivedReason(HospitalityRules.required(in.reason(), 500, "REASON_REQUIRED", "Say why the charge is waived."));
                default -> {
                }
            }
            g.setStatus(in.status());
        }
        cs.save(g);
        cs.flush();
        return damageView(g.getId());
    }

    // ---- par stock

    /** {@code GET /hospitality/par-stock}: the linen lots in reach (?branchId=&locationId=&below=true) against their par levels, by location. */
    public ParStock parStock(UUID branchId, UUID locationId, Boolean below) {
        require("PAR_STOCK", "Par stock");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(assetScope(branchId, p));
        w.append(" AND a.category_id IN ").append(LINEN);
        if (locationId != null) {
            w.append(" AND a.location_id = :loc");
            p.put("loc", locationId);
        }
        List<ParLine> lines = parLines(w.toString(), p);
        int all = lines.size();
        if (Boolean.TRUE.equals(below)) lines = lines.stream().filter(l -> l.shortfall() > 0).toList();
        Map<UUID, LocationPar> by = new LinkedHashMap<>();
        int qty = 0, par = 0, short_ = 0, belowCount = 0;
        for (ParLine l : lines) {
            qty += l.quantity();
            par += l.parLevel() == null ? 0 : l.parLevel();
            short_ += l.shortfall();
            if (l.shortfall() > 0) belowCount++;
            UUID key = l.locationId() != null ? l.locationId() : l.branchId();
            LocationPar was = by.get(key);
            by.put(key, new LocationPar(l.locationId(), l.locationName() != null ? l.locationName() : l.branchName(), l.branchId(),
                    (was == null ? 0 : was.lots()) + 1, (was == null ? 0 : was.quantity()) + l.quantity(),
                    (was == null ? 0 : was.par()) + (l.parLevel() == null ? 0 : l.parLevel()), (was == null ? 0 : was.shortfall()) + l.shortfall()));
        }
        return new ParStock(lines.size(), qty, par, short_, belowCount, all >= MAX_ROWS, new ArrayList<>(by.values()), lines);
    }

    /** {@code GET /hospitality/par-stock/entries}: the linen's counts, discards, purchases and damage (?assetId=&branchId=&from=&to=), newest first. */
    public List<EntryView> entries(UUID assetId, UUID branchId, LocalDate from, LocalDate to) {
        require("PAR_STOCK", "Par stock");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(assetScope(branchId, p));
        if (assetId != null) {
            w.append(" AND e.asset_id = :asset");
            p.put("asset", assetId);
        }
        LocalDate f = from != null ? from : AppTime.today().minusDays(90);
        w.append(" AND e.entry_on >= :from");
        p.put("from", f);
        if (to != null) {
            w.append(" AND e.entry_on <= :to");
            p.put("to", to);
        }
        return cs.sql("""
                        SELECT e.id AS c0, e.asset_id AS c1, a.code AS c2, a.name AS c3, e.kind AS c4, e.entry_on AS c5, e.quantity_before AS c6, e.quantity_after AS c7, e.damage_id AS c8, d.number AS c9, e.note AS c10, e.created_by AS c11
                        FROM htl_stock_entry e JOIN asset a ON a.id = e.asset_id LEFT JOIN htl_damage d ON d.id = e.damage_id
                        WHERE e.deleted_at IS NULL""" + w + " ORDER BY e.entry_on DESC, e.created_at DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(x -> {
                    int before = ((Number) x.get(6)).intValue(), after = ((Number) x.get(7)).intValue();
                    return new EntryView((UUID) x.get(0), (UUID) x.get(1), x.getString(2), x.getString(3), StockEntry.Kind.valueOf(x.getString(4)),
                            LocalDate.parse(String.valueOf(x.get(5))), before, after, after - before, (UUID) x.get(8), x.getString(9), x.getString(10),
                            x.getString(11));
                });
    }

    /**
     * {@code POST /hospitality/par-stock/entries}: a count of the linen (the quantity found), linen discarded (worn out)
     * or bought, each setting its lot's quantity. 400 {@code LINES_REQUIRED}, {@code LINES_INVALID} (a lot twice, more
     * than 200), {@code KIND_REQUIRED}, {@code QUANTITY_INVALID}, {@code NOT_LINEN}, {@code DATE_IN_FUTURE}; 404
     * {@code ASSET_NOT_FOUND}.
     */
    @Transactional
    public List<ParLine> recordStock(StockIn in) {
        require("PAR_STOCK", "Par stock");
        if (in == null || in.lines() == null || in.lines().isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the linen counted, discarded or bought.", "LINES_REQUIRED");
        }
        if (in.lines().size() > 200 || in.lines().stream().map(StockLine::assetId).distinct().count() != in.lines().size()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Each lot once, at most 200.", "LINES_INVALID");
        }
        LocalDate on = past(in.entryOn(), AppTime.today());
        List<UUID> touched = new ArrayList<>();
        for (StockLine l : in.lines()) {
            if (l.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the linen.", "LINES_INVALID");
            AssetLedger.AssetRef a = ledger.reachable(l.assetId());
            if (!isLinen(a.id())) throw new ApiError(HttpStatus.BAD_REQUEST, a.name() + " is not linen.", "NOT_LINEN");
            if (l.kind() == null || l.kind() == StockEntry.Kind.DAMAGED) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Say whether it is a count, a discard or a purchase.", "KIND_REQUIRED");
            }
            AssetService.AssetView av = assets.get(a.id());
            int before = quantity(av);
            int n = l.quantity() == null ? -1 : l.quantity();
            int after = switch (l.kind()) {
                case COUNT -> n;
                case DISCARD -> before - n;
                case PURCHASE -> before + n;
                case DAMAGED -> before;
            };
            boolean ok = switch (l.kind()) {
                case COUNT -> n >= 1 && n <= 1_000_000;
                case DISCARD -> n >= 1 && after >= 1;
                case PURCHASE -> n >= 1 && after <= 1_000_000;
                case DAMAGED -> false;
            };
            if (!ok) {
                throw new ApiError(HttpStatus.BAD_REQUEST, l.kind() == StockEntry.Kind.DISCARD
                        ? "At most " + Math.max(0, before - 1) + " of " + av.name() + " (a lot with none left is disposed of)."
                        : "A quantity of 1 or more for " + av.name() + ".", "QUANTITY_INVALID");
            }
            StockEntry e = newEntry(a.id(), l.kind(), on, before, after, HospitalityRules.text(l.note(), 500, "TEXT_TOO_LONG"));
            cs.save(e);
            if (after != before) setQuantity(av, after);
            touched.add(a.id());
        }
        cs.flush();
        Map<String, Object> p = new HashMap<>();
        p.put("assets", touched);
        return parLines(" AND a.id IN (:assets)", p);
    }

    // ---- reading

    private List<RoomView> roomViews(String where, Map<String, Object> p) {
        LocalDate today = AppTime.today();
        Map<String, Object> q = new HashMap<>(p);
        q.put("ctx", CONTEXT);
        List<RoomView> rows = cs.sql("""
                        SELECT r.id AS c0, r.location_id AS c1, l.name AS c2, l.code AS c3, l.branch_id AS c4, b.name AS c5, r.room_number AS c6, r.room_type AS c7, r.beds AS c8, r.checklist_days AS c9, r.note AS c10, r.version AS c11,
                          (SELECT count(*) FROM asset a WHERE a.location_id = r.location_id AND a.deleted_at IS NULL
                             AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')) AS c12,
                          (SELECT count(*) FROM asset a WHERE a.location_id = r.location_id AND a.deleted_at IS NULL
                             AND (a.current_condition IN ('POOR', 'BROKEN') OR a.status = 'UNDER_REPAIR')) AS c13,
                          last.id AS c14, last.number AS c15, last.completed_at AS c16, last.result AS c17,
                          (SELECT i.id FROM inspection i WHERE i.context_type = :ctx AND i.context_id = r.id AND i.status = 'IN_PROGRESS'
                             AND i.deleted_at IS NULL LIMIT 1) AS c18,
                          (SELECT count(*) FROM htl_damage d WHERE d.room_id = r.id AND d.status IN ('OPEN', 'CHARGED') AND d.deleted_at IS NULL) AS c19,
                          (SELECT coalesce(sum(d.amount), 0) FROM htl_damage d WHERE d.room_id = r.id AND d.status IN ('OPEN', 'CHARGED')
                             AND d.deleted_at IS NULL) AS c20, pl.id AS c21, pl.name AS c22
                        FROM htl_room r JOIN location l ON l.id = r.location_id JOIN branch b ON b.id = l.branch_id
                          LEFT JOIN location pl ON pl.id = l.parent_id
                          LEFT JOIN LATERAL (SELECT i.id, i.number, i.completed_at, i.result FROM inspection i
                             WHERE i.context_type = :ctx AND i.context_id = r.id AND i.status = 'COMPLETED' AND i.deleted_at IS NULL
                             ORDER BY i.completed_at DESC LIMIT 1) last ON true
                        WHERE r.deleted_at IS NULL""" + where + " ORDER BY b.name, r.room_number LIMIT " + MAX_ROWS)
                .params(q)
                .list(x -> {
                    int every = ((Number) x.get(9)).intValue();
                    int items = ((Number) x.get(12)).intValue();
                    int broken = ((Number) x.get(13)).intValue();
                    OffsetDateTime completed = x.get(16) == null ? null : offset(x.get(16));
                    LocalDate lastOn = completed == null ? null : completed.toLocalDate();
                    String result = x.getString(17);
                    LastChecklist last = x.get(14) == null ? null : new LastChecklist((UUID) x.get(14), x.getString(15), completed, result);
                    int dmg = ((Number) x.get(19)).intValue();
                    return new RoomView((UUID) x.get(0), (UUID) x.get(1), x.getString(2), x.getString(3), (UUID) x.get(21), x.getString(22),
                            (UUID) x.get(4), x.getString(5), x.getString(6), HotelRoom.RoomType.valueOf(x.getString(7)), ((Number) x.get(8)).intValue(),
                            every, x.getString(10), items, broken, last, (UUID) x.get(18), HospitalityRules.checklistDue(lastOn, every, today), dmg,
                            (BigDecimal) x.get(20), Map.of(), HospitalityRules.roomFlags(lastOn, "FAIL".equals(result), every, dmg, broken, today),
                            ((Number) x.get(11)).longValue());
                });
        if (rows.isEmpty()) return rows;
        // what each room's guests owe, by currency
        Map<UUID, Map<String, BigDecimal>> owed = new HashMap<>();
        cs.sql("""
                        SELECT d.room_id AS room, d.currency AS currency, sum(d.amount) AS owed FROM htl_damage d
                        WHERE d.room_id IN (:rooms) AND d.status IN ('OPEN', 'CHARGED') AND d.deleted_at IS NULL GROUP BY d.room_id, d.currency""")
                .param("rooms", rows.stream().map(RoomView::id).toList())
                .list(x -> owed.computeIfAbsent((UUID) x.get(0), k -> new TreeMap<>()).put(x.getString(1), (BigDecimal) x.get(2)));
        return rows.stream().map(v -> new RoomView(v.id(), v.locationId(), v.locationName(), v.locationCode(), v.parentId(), v.parentName(), v.branchId(),
                v.branchName(), v.roomNumber(), v.roomType(), v.beds(), v.checklistDays(), v.note(), v.items(), v.itemsBroken(), v.lastChecklist(),
                v.openChecklistId(), v.checklistDue(), v.damageOpen(), v.damageOwed(), owed.getOrDefault(v.id(), Map.of()), v.flags(), v.version()))
                .toList();
    }

    private RoomView roomView(UUID id) {
        return roomViews(" AND r.id = :id", Map.of("id", id)).getFirst();
    }

    private List<DamageView> damageViews(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT d.id AS c0, d.number AS c1, d.room_id AS c2, r.room_number AS c3, l.branch_id AS c4, b.name AS c5, d.asset_id AS c6, a.code AS c7, a.name AS c8, d.damage_report_id AS c9, d.quantity AS c10,
                               d.guest_name AS c11, d.stay_reference AS c12, d.found_on AS c13, d.description AS c14, d.amount AS c15, d.currency AS c16, d.status AS c17, d.charged_on AS c18, d.paid_on AS c19,
                               d.receipt_reference AS c20, d.waived_reason AS c21, d.note AS c22, d.created_by AS c23, d.version AS c24
                        FROM htl_damage d JOIN htl_room r ON r.id = d.room_id JOIN location l ON l.id = r.location_id JOIN branch b ON b.id = l.branch_id
                             LEFT JOIN asset a ON a.id = d.asset_id
                        WHERE d.deleted_at IS NULL""" + where + " ORDER BY d.found_on DESC, d.number DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(x -> new DamageView((UUID) x.get(0), x.getString(1), (UUID) x.get(2), x.getString(3), (UUID) x.get(4), x.getString(5),
                        (UUID) x.get(6), x.getString(7), x.getString(8), (UUID) x.get(9), x.get(10) == null ? null : ((Number) x.get(10)).intValue(),
                        x.getString(11), x.getString(12), date(x.get(13)), x.getString(14), (BigDecimal) x.get(15), x.getString(16),
                        GuestDamage.Status.valueOf(x.getString(17)), date(x.get(18)), date(x.get(19)), x.getString(20), x.getString(21), x.getString(22),
                        x.getString(23), ((Number) x.get(24)).longValue()));
    }

    private DamageView damageView(UUID id) {
        Map<String, Object> p = new HashMap<>();
        p.put("id", id);
        return damageViews(" AND d.id = :id", p).getFirst();
    }

    private List<ParLine> parLines(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT a.id AS c0, a.code AS c1, a.name AS c2, a.branch_id AS c3, b.name AS c4, a.location_id AS c5, l.name AS c6, a.attributes ->> 'quantity' AS c7, a.attributes ->> 'par_level' AS c8,
                               a.attributes ->> 'guest_charge' AS c9,
                               (SELECT max(e.entry_on) FROM htl_stock_entry e WHERE e.asset_id = a.id AND e.kind = 'COUNT' AND e.deleted_at IS NULL) AS c10,
                               (SELECT coalesce(sum(e.quantity_before - e.quantity_after), 0) FROM htl_stock_entry e WHERE e.asset_id = a.id
                                  AND e.kind = 'DISCARD' AND e.entry_on > CURRENT_DATE - 90 AND e.deleted_at IS NULL) AS c11,
                               (SELECT coalesce(sum(e.quantity_before - e.quantity_after), 0) FROM htl_stock_entry e WHERE e.asset_id = a.id
                                  AND e.kind = 'DAMAGED' AND e.entry_on > CURRENT_DATE - 90 AND e.deleted_at IS NULL) AS c12,
                               (SELECT coalesce(sum(e.quantity_after - e.quantity_before), 0) FROM htl_stock_entry e WHERE e.asset_id = a.id
                                  AND e.kind = 'PURCHASE' AND e.entry_on > CURRENT_DATE - 90 AND e.deleted_at IS NULL) AS c13,
                               a.version AS c14, a.currency AS c15
                        FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN location l ON l.id = a.location_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""" + where
                        + " ORDER BY b.name, l.name NULLS FIRST, a.name LIMIT " + MAX_ROWS)
                .params(p)
                .list(x -> {
                    Integer q = HospitalityRules.integer(x.getString(7));
                    int quantity = q == null ? 0 : q;
                    Integer par = HospitalityRules.integer(x.getString(8));
                    return new ParLine((UUID) x.get(0), x.getString(1), x.getString(2), (UUID) x.get(3), x.getString(4), (UUID) x.get(5), x.getString(6),
                            quantity, par, HospitalityRules.shortfall(quantity, par), HospitalityRules.parPercent(quantity, par),
                            HospitalityRules.decimal(x.getString(9)), x.getString(15), x.get(10) == null ? null : date(x.get(10)), ((Number) x.get(11)).intValue(),
                            ((Number) x.get(12)).intValue(), ((Number) x.get(13)).intValue(), ((Number) x.get(14)).longValue());
                });
    }

    // ---- helpers

    private HotelRoom roomInReach(UUID id) {
        HotelRoom r = id == null ? null : HotelRoom.query(cs.getEm()).where(HotelRoom._id, id).andWhereIsNull(HotelRoom._deletedAt).execute();
        if (r == null || !roomReached(r.getId())) throw new ApiError(HttpStatus.NOT_FOUND, "Room not found", "ROOM_NOT_FOUND");
        return r;
    }

    private boolean roomReached(UUID roomId) {
        Map<String, Object> p = new HashMap<>();
        String where = roomScope(null, p);
        p.put("room", roomId);
        return cs.sql("SELECT count(*) FROM htl_room r JOIN location l ON l.id = r.location_id WHERE r.id = :room AND r.deleted_at IS NULL" + where)
                .params(p).count() > 0;
    }

    private boolean isLinen(UUID assetId) {
        Boolean ok = cs.sql("SELECT a.sector_code = 'HOSPITALITY' AND a.category_id IN " + LINEN + " FROM asset a WHERE a.id = :id")
                .param("id", assetId).scalar(Boolean.class);
        return Boolean.TRUE.equals(ok);
    }

    private static String attr(AssetService.AssetView a, String key) {
        return a.attributes() == null || a.attributes().path(key).isMissingNode() || a.attributes().path(key).isNull() ? null
                : a.attributes().path(key).asString(null);
    }

    private static int quantity(AssetService.AssetView a) {
        Integer q = HospitalityRules.integer(attr(a, "quantity"));
        return q == null ? 0 : q;
    }

    private void setQuantity(AssetService.AssetView a, int quantity) {
        ObjectNode attrs = a.attributes() instanceof ObjectNode o ? o.deepCopy() : JsonNodeFactory.instance.objectNode();
        attrs.put("quantity", quantity);
        AssetService.AssetView now = assets.get(a.id());
        assets.update(a.id(), new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    private static StockEntry newEntry(UUID assetId, StockEntry.Kind kind, LocalDate on, int before, int after, String note) {
        StockEntry e = new StockEntry();
        e.setId(JavaUtils.genId());
        e.setOrganisationId(CurrentUser.organisationId());
        e.setAssetId(assetId);
        e.setKind(kind);
        e.setEntryOn(on);
        e.setQuantityBefore(before);
        e.setQuantityAfter(after);
        e.setNote(note);
        return e;
    }

    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    /** The rooms serve both the checklists and the damage charges: either feature opens them. */
    private void requireAny() {
        if (!features.enabled("ROOM_CHECKLISTS") && !features.enabled("GUEST_DAMAGE")) require("ROOM_CHECKLISTS", "Room checklists");
    }

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    private static int beds(int beds) {
        if (beds < 1 || beds > 10) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 1 and 10 beds.", "BEDS_INVALID");
        return beds;
    }

    private static int days(int days) {
        if (days < 1 || days > 90) throw new ApiError(HttpStatus.BAD_REQUEST, "Checked every 1 to 90 days.", "DAYS_INVALID");
        return days;
    }

    private static LocalDate past(LocalDate on, LocalDate today) {
        if (on == null) return today;
        if (on.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "That day has not come yet.", "DATE_IN_FUTURE");
        return on;
    }

    private static LocalDate notBefore(LocalDate on, LocalDate earliest) {
        if (earliest != null && on.isBefore(earliest)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Not before " + earliest + ".", "DATE_INVALID");
        }
        return on;
    }

    private static BigDecimal amount(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.compareTo(new BigDecimal("1000000000")) >= 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Not below zero.", "AMOUNT_INVALID");
        return v;
    }

    private static String currency(String c) {
        if (c == null || c.isBlank()) return null;
        String s = c.strip().toUpperCase(Locale.ROOT);
        if (!s.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency code such as GHS.", "CURRENCY_INVALID");
        return s;
    }

    private static LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(String.valueOf(v));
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

    /** The branches in reach, narrowed to a branch and those below; null for all of them. */
    private List<UUID> within(UUID branchId) {
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path = branches.getReachable(branchId).getPath();
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            within = within == null ? subtree : subtree.stream().filter(within::contains).toList();
        }
        return within;
    }

    /** The room filter (on {@code r} and its location {@code l}): the branches in reach and the HOSPITALITY sector in reach. */
    private String roomScope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        List<UUID> in = within(branchId);
        if (in != null) {
            if (in.isEmpty()) return " AND false";
            w.append(" AND l.branch_id IN (:branches)");
            p.put("branches", in);
        }
        if (!sectorSeen()) w.append(" AND false");
        return w.toString();
    }

    /** The asset filter (on {@code a}): the HOSPITALITY sector, the branches in reach, the sector reach. */
    private String assetScope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'HOSPITALITY'");
        List<UUID> in = within(branchId);
        if (in != null) {
            if (in.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", in);
        }
        if (!sectorSeen()) w.append(" AND false");
        return w.toString();
    }
}
