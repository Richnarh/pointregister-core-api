package com.pointregister.rental.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetService;
import com.pointregister.booking.application.BookingService;
import com.pointregister.booking.domain.Booking;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.rental.domain.RentalCharge;
import com.pointregister.rental.domain.RentalReturn;
import com.pointregister.rental.domain.ReturnLine;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The Rental and Events pack's own features, on the shared bookings block (a booking hires out whole assets; a lot of
 * 200 chairs is one asset with its {@code quantity}):
 * <ul>
 *   <li>RETURN_INSPECTION: the returns due and overdue; a return inspection counts each asset's pieces back, damaged
 *       and missing, notes its condition, takes the missing pieces off a lot's quantity and gives the assets back on
 *       the booking (with a checklist inspection of each when one is given).</li>
 *   <li>DAMAGE_CHARGES: what the hirer is charged: damaged pieces (half the replacement cost by default), missing ones
 *       (the replacement cost), a late return (the day rates for each day late), cleaning and others; invoiced, taken
 *       from the deposit, paid or waived; the booking's settlement against its deposit.</li>
 *   <li>UTILISATION: how much of the time each rental asset was out, what it earned, what stood idle; by category and
 *       month.</li>
 * </ul>
 * The views keep to bookings with RENTAL_EVENTS assets, in the branches in reach (the branch asked for and those below)
 * and the RENTAL_EVENTS sector in reach.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class RentalService {
    public static final int MAX_ROWS = 5000;
    private static final String SECTOR = "RENTAL_EVENTS";
    private static final int MAX_LINES = 200;

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final BookingService bookings;
    private final AssetService assets;
    private final OrgCounters counters;

    public RentalService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, BookingService bookings,
                         AssetService assets, OrgCounters counters) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.bookings = bookings;
        this.assets = assets;
        this.counters = counters;
    }

    // ---- views and requests

    public record DueReturn(UUID bookingId, String number, String customer, String customerPhone, UUID branchId, String branchName,
                            OffsetDateTime startsAt, OffsetDateTime endsAt, int daysOverdue, int items, int pieces, BigDecimal deposit, String currency,
                            long version) {
    }

    /** Checked-out bookings, the latest due first: {@code overdue} past their end, {@code dueToday}, {@code dueSoon} within seven days. */
    public record ReturnsDue(int out, int overdue, int dueToday, int dueSoon, boolean truncated, List<DueReturn> list) {
    }

    /**
     * An asset's count on its return. {@code returned} defaults to what went out less {@code missing}; what went out is
     * a lot's {@code quantity} (1 for a single item). {@code damagedEach} and {@code missingEach} override the charge
     * per piece (half the replacement cost, and the replacement cost).
     */
    public record ReturnLineIn(UUID assetId, Integer returned, Integer damaged, Integer missing, ReturnLine.Condition condition,
                               BigDecimal damagedEach, BigDecimal missingEach, String note) {
    }

    /**
     * {@code version}: the booking's. {@code returnedAt} defaults to now. {@code chargeLate} false: no late-return
     * charge. Assets not listed stay out (a part return).
     */
    public record ReturnIn(Long version, OffsetDateTime returnedAt, List<ReturnLineIn> lines, UUID inspectionTemplateId, Boolean chargeLate, String note) {
    }

    public record ReturnLineView(UUID assetId, String assetCode, String assetName, int quantityOut, int returned, int damaged, int missing,
                                 ReturnLine.Condition condition, UUID inspectionId, String note) {
    }

    public record ReturnView(UUID id, String number, UUID bookingId, String bookingNumber, String customer, UUID branchId, String branchName, OffsetDateTime returnedAt,
                             int daysLate, int piecesOut, int piecesBack, int piecesDamaged, int piecesMissing, BigDecimal charged, String currency,
                             String note, String createdBy, List<ReturnLineView> lines, List<ChargeView> charges) {
    }

    /** A return in a list: its lines and charges left out ({@code charged}: their total). */
    public record ReturnSummary(UUID id, String number, UUID bookingId, String bookingNumber, String customer, UUID branchId, String branchName, OffsetDateTime returnedAt,
                                int daysLate, int piecesOut, int piecesBack, int piecesDamaged, int piecesMissing, BigDecimal charged, String currency,
                                String createdBy) {
    }

    public record Returns(int returns, int late, int piecesMissing, int piecesDamaged, boolean truncated, List<ReturnSummary> list) {
    }

    public record ChargeIn(UUID bookingId, UUID assetId, RentalCharge.Kind kind, Integer quantity, BigDecimal unitAmount, String description,
                           String note) {
    }

    /** Only the values sent change; "" empties the receipt reference or the note. {@code unitAmount} while the charge is open. */
    public record ChargeChange(Long version, RentalCharge.Status status, LocalDate invoicedOn, LocalDate settledOn, String receiptReference,
                               String reason, BigDecimal unitAmount, Integer quantity, String note) {
    }

    /** {@code raisedOn}: the earliest day it can be invoiced or settled (a return's charges: the day of the return). */
    public record ChargeView(UUID id, String number, UUID bookingId, String bookingNumber, String customer, UUID branchId, UUID returnId,
                             String returnNumber, UUID assetId, String assetCode, String assetName, RentalCharge.Kind kind, int quantity,
                             BigDecimal unitAmount, BigDecimal amount, String currency, String description, RentalCharge.Status status,
                             LocalDate invoicedOn, LocalDate settledOn, String receiptReference, String waivedReason, String note, String createdBy,
                             OffsetDateTime createdAt, long version, LocalDate raisedOn) {
    }

    /** Of every status and kind (the other filters kept), whatever the status and kind asked for. */
    public record ChargeTotals(int count, Map<RentalCharge.Status, Integer> byStatus, Map<RentalCharge.Status, BigDecimal> amounts,
                               Map<RentalCharge.Kind, BigDecimal> byKind, String currency, Map<String, CurrencyTotals> byCurrency) {
    }

    /** One currency's charges: amounts by status, and by kind (not waived). */
    public record CurrencyTotals(int count, Map<RentalCharge.Status, BigDecimal> amounts, Map<RentalCharge.Kind, BigDecimal> byKind) {
    }

    public record Charges(ChargeTotals totals, boolean truncated, List<ChargeView> list) {
    }

    /**
     * A booking against its deposit: {@code charged} every charge not waived; {@code deducted} taken from the deposit;
     * {@code paid} paid apart; {@code owed} open or invoiced; {@code depositLeft} what is left of the deposit to refund.
     */
    public record Settlement(UUID bookingId, String number, Booking.Status status, String currency, BigDecimal rental, BigDecimal deposit,
                             BigDecimal charged, BigDecimal deducted, BigDecimal paid, BigDecimal owed, BigDecimal waived, BigDecimal depositLeft,
                             List<ChargeView> charges) {
    }

    /** {@code currency}: of its revenue, null when it earned in more than one (see the utilisation's {@code revenueByCurrency}). */
    public record AssetUse(UUID assetId, String code, String name, UUID categoryId, String categoryName, Integer quantity, int bookings, int daysOut,
                           BigDecimal utilisationPercent, BigDecimal revenue, String currency, LocalDate lastBackOn, Integer idleDays) {
    }

    /** {@code revenue}: in the utilisation's {@code currency}; when that is null the bookings were in several and it is a mixed sum. */
    public record CategoryUse(UUID categoryId, String categoryName, int assets, int bookings, int daysOut, BigDecimal utilisationPercent,
                              BigDecimal revenue) {
    }

    /** {@code revenue}: as in {@link CategoryUse}. */
    public record MonthUse(LocalDate month, int bookings, int daysOut, BigDecimal revenue) {
    }

    /**
     * Rental assets in [from, to]: days out (from check-out to return, or to today while out), bookings and revenue
     * (bookings starting in the window); {@code idle}: assets with no booking in it, longest idle first. The revenue
     * figures are in {@code currency} when every booking was in one; otherwise {@code currency} is null and
     * {@code revenueByCurrency} has the split.
     */
    public record Utilisation(LocalDate from, LocalDate to, int days, int assets, int idle, BigDecimal utilisationPercent, BigDecimal revenue,
                              String currency, Map<String, BigDecimal> revenueByCurrency,
                              List<CategoryUse> byCategory, List<MonthUse> byMonth, boolean truncated, List<AssetUse> list, List<AssetUse> idleList) {
    }

    /** A rental booking to pick (a charge's booking): newest first. */
    public record BookingPick(UUID bookingId, String number, String customer, Booking.Status status, UUID branchId, String branchName,
                              OffsetDateTime startsAt, OffsetDateTime endsAt, String currency, BigDecimal deposit) {
    }

    /**
     * An asset on a rental booking, for the return form: {@code quantity} the lot's pieces (null: a single item),
     * {@code replacementCost} a piece (null when none or out of range), {@code ratePerDay} on the booking.
     */
    public record RentalItem(UUID assetId, String code, String name, String sectorCode, Integer quantity, BigDecimal replacementCost,
                             BigDecimal ratePerDay, boolean returned) {
    }

    /** A rental booking's assets; answered only for a booking with a RENTAL_EVENTS asset (else 404), so it also says "rental". */
    public record RentalItems(UUID bookingId, String number, Booking.Status status, String currency, BigDecimal deposit, OffsetDateTime endsAt,
                              long version, List<RentalItem> items) {
    }

    // ---- rental bookings

    /**
     * {@code GET /rental/bookings}: rental bookings in reach (?q= number or hirer; ?status=, default checked out and
     * returned; ?branchId=), newest first, at most 50.
     */
    public List<BookingPick> bookings(String q, Booking.Status status, UUID branchId) {
        if (!features.enabled("RETURN_INSPECTION") && !features.enabled("DAMAGE_CHARGES")) require("DAMAGE_CHARGES", "Damage charges");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(bookingScope(branchId, p));
        if (status != null) {
            w.append(" AND k.status = :status");
            p.put("status", status.name());
        } else {
            w.append(" AND k.status IN ('CHECKED_OUT', 'RETURNED')");
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "").replace("%", "").replace("_", "") + "%";
            w.append(" AND (lower(k.number) LIKE :q OR lower(coalesce(k.customer_name, '')) LIKE :q OR lower(coalesce(k.customer_phone, '')) LIKE :q"
                    + " OR EXISTS (SELECT 1 FROM third_party t WHERE t.id = k.third_party_id AND lower(t.name) LIKE :q))");
            p.put("q", like);
        }
        return cs.sql("""
                        SELECT k.id AS c0, k.number AS c1, coalesce(k.customer_name, (SELECT t.name FROM third_party t WHERE t.id = k.third_party_id),
                                   (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = k.member_id)) AS c2,
                               k.status AS c3, k.branch_id AS c4, (SELECT b.name FROM branch b WHERE b.id = k.branch_id) AS c5, k.starts_at AS c6,
                               k.ends_at AS c7, k.currency AS c8, k.deposit AS c9
                        FROM booking k WHERE k.deleted_at IS NULL""" + w + " ORDER BY k.starts_at DESC, k.number DESC LIMIT 50")
                .params(p)
                .list(r -> new BookingPick((UUID) r.get(0), r.getString(1), r.getString(2), Booking.Status.valueOf(r.getString(3)), (UUID) r.get(4),
                        r.getString(5), offset(r.get(6)), offset(r.get(7)), r.getString(8), (BigDecimal) r.get(9)));
    }

    /** {@code GET /rental/bookings/{id}/items}: a rental booking's assets with their lot sizes and replacement costs. 404 {@code BOOKING_NOT_FOUND}. */
    public RentalItems items(UUID bookingId) {
        if (!features.enabled("RETURN_INSPECTION") && !features.enabled("DAMAGE_CHARGES")) require("RETURN_INSPECTION", "Return inspection");
        BookingService.BookingView b = rentalBooking(bookingId);
        List<RentalItem> items = cs.sql("""
                        SELECT i.asset_id AS c0, a.code AS c1, a.name AS c2, a.sector_code AS c3, a.attributes ->> 'quantity' AS c4,
                               a.attributes ->> 'replacement_cost' AS c5, i.rate_per_day AS c6, i.returned AS c7
                        FROM booking_item i JOIN asset a ON a.id = i.asset_id
                        WHERE i.booking_id = :b AND i.deleted_at IS NULL ORDER BY a.code, a.id""")
                .param("b", b.id())
                .list(r -> {
                    BigDecimal cost = RentalRules.decimal(r.getString(5));
                    if (cost != null && (cost.signum() < 0 || cost.compareTo(new BigDecimal("1000000000")) >= 0)) cost = null;
                    return new RentalItem((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), integer(r.getString(4)),
                            cost == null ? null : cost.setScale(2, java.math.RoundingMode.HALF_UP), (BigDecimal) r.get(6), Boolean.TRUE.equals(r.get(7)));
                });
        return new RentalItems(b.id(), b.number(), b.status(), b.currency(), b.deposit(), b.endsAt(), b.version(), items);
    }

    // ---- returns (RETURN_INSPECTION)

    /** {@code GET /rental/returns/due}: the checked-out rental bookings in reach, the latest due first. */
    public ReturnsDue returnsDue(UUID branchId) {
        require("RETURN_INSPECTION", "Return inspection");
        Map<String, Object> p = new HashMap<>();
        String scope = bookingScope(branchId, p);
        OffsetDateTime now = AppTime.now();
        LocalDate today = AppTime.today();
        List<DueReturn> rows = cs.sql("""
                        SELECT k.id AS c0, k.number AS c1, coalesce(k.customer_name, (SELECT t.name FROM third_party t WHERE t.id = k.third_party_id),
                                   (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = k.member_id)) AS c2,
                               k.customer_phone AS c3, k.branch_id AS c4, (SELECT b.name FROM branch b WHERE b.id = k.branch_id) AS c5,
                               k.starts_at AS c6, k.ends_at AS c7,
                               (SELECT count(*) FROM booking_item i WHERE i.booking_id = k.id AND i.deleted_at IS NULL AND NOT i.returned) AS c8,
                               (SELECT coalesce(sum(coalesce(CASE WHEN a.attributes ->> 'quantity' ~ '^[0-9]+$' THEN (a.attributes ->> 'quantity')::int END, 1)), 0)
                                FROM booking_item i JOIN asset a ON a.id = i.asset_id WHERE i.booking_id = k.id AND i.deleted_at IS NULL AND NOT i.returned) AS c9,
                               k.deposit AS c10, k.currency AS c11, k.version AS c12
                        FROM booking k
                        WHERE k.deleted_at IS NULL AND k.status = 'CHECKED_OUT'""" + scope + " ORDER BY k.ends_at, k.number LIMIT " + (MAX_ROWS + 1))
                .params(p)
                .list(r -> {
                    OffsetDateTime ends = offset(r.get(7));
                    int over = ends.plus(RentalRules.GRACE).isBefore(now) ? (int) Math.max(0, ChronoUnit.DAYS.between(localDay(ends), today)) : 0;
                    return new DueReturn((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5),
                            offset(r.get(6)), ends, over, ((Number) r.get(8)).intValue(), ((Number) r.get(9)).intValue(), (BigDecimal) r.get(10),
                            r.getString(11), ((Number) r.get(12)).longValue());
                });
        boolean truncated = rows.size() > MAX_ROWS;
        if (truncated) rows = rows.subList(0, MAX_ROWS);
        int overdue = 0;
        int dueToday = 0;
        int dueSoon = 0;
        for (DueReturn d : rows) {
            LocalDate day = localDay(d.endsAt());
            if (d.endsAt().plus(RentalRules.GRACE).isBefore(now)) overdue++;
            else if (day.equals(today)) dueToday++;
            else if (!day.isAfter(today.plusDays(7))) dueSoon++;
        }
        return new ReturnsDue(rows.size(), overdue, dueToday, dueSoon, truncated, rows);
    }

    /**
     * {@code POST /rental/bookings/{id}/returns}: what came back of a checked-out booking, counted; missing pieces come
     * off a lot's quantity, damaged and missing pieces and a late return are charged, and the assets go back on the
     * booking. 404 {@code BOOKING_NOT_FOUND}; 400 {@code VERSION_REQUIRED}, {@code LINES_REQUIRED}, {@code TOO_MANY_LINES},
     * {@code ITEM_DUPLICATE}, {@code ITEM_UNKNOWN}, {@code COUNT_INVALID}, {@code AMOUNT_REQUIRED} (no replacement cost),
     * {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}, {@code TEXT_TOO_LONG}; 409
     * {@code BOOKING_WRONG_STATUS}, {@code ITEM_RETURNED}, {@code VERSION_CONFLICT}; and the booking's own.
     */
    @Transactional
    public ReturnView recordReturn(UUID bookingId, ReturnIn in) {
        require("RETURN_INSPECTION", "Return inspection");
        BookingService.BookingView b = rentalBooking(bookingId);
        if (b.status() != Booking.Status.CHECKED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, "This booking is " + b.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                    "BOOKING_WRONG_STATUS");
        }
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.version() != b.version()) {
            throw new ApiError(HttpStatus.CONFLICT, "This booking was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        List<ReturnLineIn> lines = in.lines() == null ? List.of() : in.lines().stream().filter(Objects::nonNull).toList();
        if (lines.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Count at least one asset back.", "LINES_REQUIRED");
        if (lines.size() > MAX_LINES) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + MAX_LINES + " assets at a time.", "TOO_MANY_LINES");
        Map<UUID, BookingService.ItemView> items = new HashMap<>();
        b.items().forEach(i -> items.put(i.assetId(), i));
        OffsetDateTime now = AppTime.now();
        OffsetDateTime at = in.returnedAt() != null ? in.returnedAt() : now;
        if (at.isAfter(now.plusMinutes(5))) throw new ApiError(HttpStatus.BAD_REQUEST, "That time has not come yet.", "DATE_IN_FUTURE");
        if (b.checkedOutAt() != null && at.isBefore(b.checkedOutAt())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Back before it went out?", "DATE_INVALID");
        }
        String note = RentalRules.text(in.note(), 1000);
        // each line: its counts and its charges, checked before anything is written
        record Counted(ReturnLineIn in, AssetService.AssetView asset, boolean lot, int out, int back, int damaged, int missing,
                       BigDecimal damagedEach, BigDecimal missingEach) {
        }
        List<Counted> counted = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (ReturnLineIn l : lines) {
            if (l.assetId() == null || !items.containsKey(l.assetId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "That asset is not on this booking.", "ITEM_UNKNOWN", Map.of("assetId", String.valueOf(l.assetId())));
            }
            if (!seen.add(l.assetId())) throw new ApiError(HttpStatus.BAD_REQUEST, "Count each asset once.", "ITEM_DUPLICATE");
            if (items.get(l.assetId()).returned()) {
                throw new ApiError(HttpStatus.CONFLICT, "That asset is back already.", "ITEM_RETURNED", Map.of("assetId", l.assetId()));
            }
            AssetService.AssetView a = assets.get(l.assetId());
            Integer quantity = integer(attr(a.attributes(), "quantity"));
            boolean lot = quantity != null;
            int out = lot ? Math.max(1, quantity) : 1;
            int missing = l.missing() == null ? 0 : l.missing();
            int back = l.returned() != null ? l.returned() : out - missing;
            int damaged = l.damaged() == null ? 0 : l.damaged();
            RentalRules.counts(out, back, damaged, missing);
            RentalRules.text(l.note(), 500);
            if (out > 100_000) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 100,000 pieces in a lot.", "QUANTITY_INVALID");
            // the replacement cost only when a charge needs it (one out of range counts as none)
            BigDecimal replacement = damaged > 0 && l.damagedEach() == null || missing > 0 && l.missingEach() == null
                    ? replacementCost(a.attributes()) : null;
            BigDecimal damagedEach = l.damagedEach() != null ? RentalRules.money(l.damagedEach()) : RentalRules.damagedEach(replacement);
            BigDecimal missingEach = l.missingEach() != null ? RentalRules.money(l.missingEach()) : replacement;
            if (damaged > 0 && damagedEach == null || missing > 0 && missingEach == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, a.name() + " has no usable replacement cost: give the charge per piece.", "AMOUNT_REQUIRED",
                        Map.of("assetId", l.assetId()));
            }
            counted.add(new Counted(l, a, lot, out, back, damaged, missing, damagedEach, missingEach));
        }
        int late = RentalRules.daysLate(b.endsAt(), at);
        int year = localDay(at).getYear();
        RentalReturn r = new RentalReturn();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setNumber(RentalRules.number("RI", year, counters.next(CurrentUser.organisationId(), "rental_return-" + year)));
        r.setBookingId(b.id());
        r.setReturnedAt(at);
        r.setInspectorMembershipId(CurrentUser.membershipId());
        r.setDaysLate(late);
        r.setNote(note);
        for (Counted c : counted) {
            r.setPiecesOut(r.getPiecesOut() + c.out());
            r.setPiecesBack(r.getPiecesBack() + c.back());
            r.setPiecesDamaged(r.getPiecesDamaged() + c.damaged());
            r.setPiecesMissing(r.getPiecesMissing() + c.missing());
        }
        cs.save(r);
        cs.flush();
        // the charges, and each asset's share for the booking's own damage column
        for (Counted c : counted) {
            if (c.damaged() > 0 && c.damagedEach().signum() > 0) {
                newCharge(b, r.getId(), c.asset().id(), RentalCharge.Kind.DAMAGED, c.damaged(), c.damagedEach(),
                        c.damaged() + " " + (c.lot() ? (c.damaged() == 1 ? "piece of " : "pieces of ") : "") + c.asset().name() + " damaged", year);
            }
            if (c.missing() > 0 && c.missingEach().signum() > 0) {
                newCharge(b, r.getId(), c.asset().id(), RentalCharge.Kind.MISSING, c.missing(), c.missingEach(),
                        c.missing() + " " + (c.lot() ? (c.missing() == 1 ? "piece of " : "pieces of ") : "") + c.asset().name() + " not returned", year);
            }
        }
        if (late > 0 && !Boolean.FALSE.equals(in.chargeLate())) {
            BigDecimal perDay = counted.stream().map(c -> items.get(c.asset().id()).ratePerDay()).filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (perDay.signum() > 0) newCharge(b, r.getId(), null, RentalCharge.Kind.LATE_RETURN, late, perDay, "Returned " + late + " day"
                    + (late == 1 ? "" : "s") + " late", year);
        }
        // back on the booking (its checklist inspections when a checklist is given); the charges stay here, not in the
        // booking's own damage column, so a waived or changed charge never leaves the booking's total out of step
        bookings.giveBack(b.id(), new BookingService.Return(b.version(), counted.stream().map(c -> new BookingService.ReturnItem(c.asset().id(),
                null, RentalRules.text(c.in().note(), 1000))).toList(), in.inspectionTemplateId(), note));
        for (Counted c : counted) {
            ReturnLine line = new ReturnLine();
            line.setId(JavaUtils.genId());
            line.setOrganisationId(r.getOrganisationId());
            line.setReturnId(r.getId());
            line.setAssetId(c.asset().id());
            line.setQuantityOut(c.out());
            line.setReturned(c.back());
            line.setDamaged(c.damaged());
            line.setMissing(c.missing());
            line.setCondition(c.in().condition());
            line.setNote(RentalRules.text(c.in().note(), 500));
            if (in.inspectionTemplateId() != null) {
                line.setInspectionId(cs.sql("""
                                SELECT id FROM inspection WHERE context_type = 'BOOKING' AND context_id = :booking AND asset_id = :asset AND deleted_at IS NULL
                                ORDER BY started_at DESC LIMIT 1""")
                        .param("booking", b.id()).param("asset", c.asset().id()).scalar(UUID.class));
            }
            cs.save(line);
            // missing pieces come off a lot's count (a whole lot or a single item stays for the missing report)
            if (c.lot() && c.missing() > 0 && c.out() - c.missing() >= 1) setQuantity(c.asset().id(), c.out() - c.missing());
        }
        cs.flush();
        return returnView(r);
    }

    /** {@code GET /rental/returns}: return inspections in reach (?bookingId=&branchId=&from=&to=, default the last 90 days), newest first. */
    public Returns returns(UUID bookingId, UUID branchId, LocalDate from, LocalDate to) {
        require("RETURN_INSPECTION", "Return inspection");
        LocalDate u = to != null ? to : AppTime.today();
        LocalDate f = from != null ? from : u.minusDays(89);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(bookingScope(branchId, p));
        w.append(" AND r.returned_at >= :since AND r.returned_at < :until");
        p.put("since", AppTime.startOf(f));
        p.put("until", AppTime.startOf(u.plusDays(1)));
        if (bookingId != null) {
            w.append(" AND r.booking_id = :booking");
            p.put("booking", bookingId);
        }
        List<ReturnSummary> rows = summaries(w.toString(), p, MAX_ROWS + 1);
        boolean truncated = rows.size() > MAX_ROWS;
        if (truncated) rows = rows.subList(0, MAX_ROWS);
        int late = 0;
        int missing = 0;
        int damaged = 0;
        for (ReturnSummary s : rows) {
            if (s.daysLate() > 0) late++;
            missing += s.piecesMissing();
            damaged += s.piecesDamaged();
        }
        return new Returns(rows.size(), late, missing, damaged, truncated, rows);
    }

    /** {@code GET /rental/returns/{id}}: a return inspection with its lines and charges. 404 {@code RETURN_NOT_FOUND}. */
    public ReturnView returnInspection(UUID id) {
        require("RETURN_INSPECTION", "Return inspection");
        RentalReturn r = id == null ? null : RentalReturn.query(cs.getEm()).where(RentalReturn._id, id).andWhereIsNull(RentalReturn._deletedAt).execute();
        if (r == null || !bookingVisible(r.getBookingId())) throw new ApiError(HttpStatus.NOT_FOUND, "Return not found", "RETURN_NOT_FOUND");
        return returnView(r);
    }

    // ---- charges (DAMAGE_CHARGES)

    /** {@code GET /rental/charges}: charges in reach (?status=&kind=&bookingId=&branchId=&from=&to=&number=), newest first, with totals. */
    @SuppressWarnings("unchecked")
    public Charges charges(RentalCharge.Status status, RentalCharge.Kind kind, UUID bookingId, UUID branchId, LocalDate from, LocalDate to,
                           String number) {
        require("DAMAGE_CHARGES", "Damage charges");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(bookingScope(branchId, p));
        if (bookingId != null) {
            w.append(" AND x.booking_id = :booking");
            p.put("booking", bookingId);
        }
        if (from != null) {
            w.append(" AND x.created_at >= :since");
            p.put("since", AppTime.startOf(from));
        }
        if (to != null) {
            w.append(" AND x.created_at < :until");
            p.put("until", AppTime.startOf(to.plusDays(1)));
        }
        if (number != null && !number.isBlank()) {
            w.append(" AND upper(x.number) = upper(:number)");
            p.put("number", number.strip());
        }
        List<ChargeView> all = chargeViews(w.toString(), p, MAX_ROWS + 1);
        boolean truncated = all.size() > MAX_ROWS;
        if (truncated) all = all.subList(0, MAX_ROWS);
        Map<RentalCharge.Status, Integer> byStatus = new EnumMap<>(RentalCharge.Status.class);
        Map<RentalCharge.Status, BigDecimal> amounts = new EnumMap<>(RentalCharge.Status.class);
        Map<RentalCharge.Kind, BigDecimal> byKind = new EnumMap<>(RentalCharge.Kind.class);
        Map<String, Object[]> currencies = new TreeMap<>();
        List<ChargeView> list = new ArrayList<>();
        for (ChargeView c : all) {
            byStatus.merge(c.status(), 1, Integer::sum);
            amounts.merge(c.status(), c.amount(), BigDecimal::add);
            if (c.status() != RentalCharge.Status.WAIVED) byKind.merge(c.kind(), c.amount(), BigDecimal::add);
            Object[] t = currencies.computeIfAbsent(c.currency(), k -> new Object[]{new int[1], new EnumMap<RentalCharge.Status, BigDecimal>(RentalCharge.Status.class),
                    new EnumMap<RentalCharge.Kind, BigDecimal>(RentalCharge.Kind.class)});
            ((int[]) t[0])[0]++;
            ((Map<RentalCharge.Status, BigDecimal>) t[1]).merge(c.status(), c.amount(), BigDecimal::add);
            if (c.status() != RentalCharge.Status.WAIVED) ((Map<RentalCharge.Kind, BigDecimal>) t[2]).merge(c.kind(), c.amount(), BigDecimal::add);
            if (status != null && c.status() != status) continue;
            if (kind != null && c.kind() != kind) continue;
            list.add(c);
        }
        Map<String, CurrencyTotals> byCurrency = new LinkedHashMap<>();
        currencies.forEach((k, t) -> byCurrency.put(k, new CurrencyTotals(((int[]) t[0])[0], (Map<RentalCharge.Status, BigDecimal>) t[1],
                (Map<RentalCharge.Kind, BigDecimal>) t[2])));
        return new Charges(new ChargeTotals(all.size(), byStatus, amounts, byKind, byCurrency.size() == 1 ? byCurrency.keySet().iterator().next() : null,
                byCurrency), truncated, list);
    }

    /** {@code GET /rental/charges/{id}}. 404 {@code CHARGE_NOT_FOUND}. */
    public ChargeView charge(UUID id) {
        require("DAMAGE_CHARGES", "Damage charges");
        return chargeView(chargeInReach(id).getId());
    }

    /**
     * {@code POST /rental/charges}: a charge raised by hand (cleaning, a late return, anything the return did not
     * catch) on a checked-out or returned booking. 404 {@code BOOKING_NOT_FOUND}; 400 {@code KIND_REQUIRED},
     * {@code AMOUNT_REQUIRED}, {@code AMOUNT_INVALID}, {@code QUANTITY_INVALID}, {@code DESCRIPTION_REQUIRED},
     * {@code ITEM_UNKNOWN}, {@code TEXT_TOO_LONG}; 409 {@code BOOKING_WRONG_STATUS}.
     */
    @Transactional
    public ChargeView createCharge(ChargeIn in) {
        require("DAMAGE_CHARGES", "Damage charges");
        BookingService.BookingView b = rentalBooking(in == null ? null : in.bookingId());
        if (b.status() != Booking.Status.CHECKED_OUT && b.status() != Booking.Status.RETURNED) {
            throw new ApiError(HttpStatus.CONFLICT, "Charge a booking once it has gone out.", "BOOKING_WRONG_STATUS");
        }
        if (in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the charge is for.", "KIND_REQUIRED");
        if (in.unitAmount() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount.", "AMOUNT_REQUIRED");
        BigDecimal unit = RentalRules.money(in.unitAmount());
        int quantity = quantity(in.quantity());
        String description = RentalRules.text(in.description(), 500);
        if (description == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Describe the charge.", "DESCRIPTION_REQUIRED");
        if (in.assetId() != null && b.items().stream().noneMatch(i -> i.assetId().equals(in.assetId()))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That asset is not on this booking.", "ITEM_UNKNOWN");
        }
        String note = RentalRules.text(in.note(), 1000);
        int year = AppTime.today().getYear();
        RentalCharge x = newCharge(b, null, in.assetId(), in.kind(), quantity, unit, description, year);
        x.setNote(note);
        cs.save(x);
        cs.flush();
        return chargeView(x.getId());
    }

    /**
     * {@code PATCH /rental/charges/{id}}: INVOICED (invoicedOn), DEDUCTED from the deposit or PAID (settledOn,
     * receiptReference), WAIVED (reason); the amount while open; a note. 404 {@code CHARGE_NOT_FOUND}; 400
     * {@code VERSION_REQUIRED}, {@code REASON_REQUIRED}, {@code DATE_IN_FUTURE}, {@code AMOUNT_INVALID},
     * {@code QUANTITY_INVALID}, {@code TEXT_TOO_LONG}; 409 {@code STATUS_INVALID}, {@code CHARGE_SETTLED} (the amount once
     * not open), {@code DEPOSIT_EXHAUSTED}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public ChargeView updateCharge(UUID id, ChargeChange in) {
        require("DAMAGE_CHARGES", "Damage charges");
        RentalCharge x = chargeInReach(id);
        lock(x, in == null ? null : in.version());
        LocalDate today = AppTime.today();
        if (in.unitAmount() != null || in.quantity() != null) {
            if (x.getStatus() != RentalCharge.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "Only an open charge's amount changes.", "CHARGE_SETTLED");
            if (in.unitAmount() != null) x.setUnitAmount(RentalRules.money(in.unitAmount()));
            if (in.quantity() != null) x.setQuantity(quantity(in.quantity()));
            x.setAmount(RentalRules.charge(x.getUnitAmount(), x.getQuantity()));
        }
        if (in.note() != null) x.setNote(RentalRules.text(in.note(), 1000));
        if (in.receiptReference() != null) x.setReceiptReference(RentalRules.text(in.receiptReference(), 60));
        if (in.status() != null && in.status() != x.getStatus()) {
            RentalRules.requireStep(x.getStatus(), in.status());
            switch (in.status()) {
                case INVOICED -> x.setInvoicedOn(notBefore(past(in.invoicedOn(), today), raisedOn(x), "the charge was raised"));
                case DEDUCTED -> {
                    // the deposit is locked, so two deductions at once cannot both take its last cedis
                    BookingService.BookingView b = bookings.get(x.getBookingId());
                    cs.sql("SELECT id FROM booking WHERE id = :id FOR UPDATE").param("id", b.id()).list(r -> r.get(0));
                    BigDecimal taken = cs.sql("""
                                    SELECT coalesce(sum(amount), 0) FROM rnt_charge WHERE booking_id = :b AND status = 'DEDUCTED' AND deleted_at IS NULL
                                      AND id <> :id""")
                            .param("b", b.id()).param("id", x.getId()).scalar(BigDecimal.class);
                    BigDecimal left = b.deposit().subtract(taken == null ? BigDecimal.ZERO : taken);
                    if (left.compareTo(x.getAmount()) < 0) {
                        throw new ApiError(HttpStatus.CONFLICT, "Only " + left.max(BigDecimal.ZERO) + " of the deposit is left.", "DEPOSIT_EXHAUSTED",
                                Map.of("depositLeft", left.max(BigDecimal.ZERO)));
                    }
                    x.setSettledOn(notBefore(past(in.settledOn(), today), raisedOn(x), "the charge was raised"));
                }
                case PAID -> x.setSettledOn(notBefore(past(in.settledOn(), today), x.getInvoicedOn() != null ? x.getInvoicedOn() : raisedOn(x),
                        "it was invoiced"));
                case WAIVED -> {
                    String reason = RentalRules.text(in.reason(), 500);
                    if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the charge is waived.", "REASON_REQUIRED");
                    x.setWaivedReason(reason);
                }
                default -> {
                }
            }
            x.setStatus(in.status());
        }
        cs.save(x);
        cs.flush();
        return chargeView(x.getId());
    }

    /** {@code GET /rental/bookings/{id}/settlement}: a rental booking's charges against its deposit. 404 {@code BOOKING_NOT_FOUND}. */
    public Settlement settlement(UUID bookingId) {
        require("DAMAGE_CHARGES", "Damage charges");
        BookingService.BookingView b = rentalBooking(bookingId);
        Map<String, Object> p = new HashMap<>();
        p.put("booking", b.id());
        List<ChargeView> charges = chargeViews(" AND x.booking_id = :booking", p, MAX_ROWS);
        BigDecimal charged = BigDecimal.ZERO;
        BigDecimal deducted = BigDecimal.ZERO;
        BigDecimal paid = BigDecimal.ZERO;
        BigDecimal owed = BigDecimal.ZERO;
        BigDecimal waived = BigDecimal.ZERO;
        for (ChargeView c : charges) {
            switch (c.status()) {
                case WAIVED -> waived = waived.add(c.amount());
                case DEDUCTED -> deducted = deducted.add(c.amount());
                case PAID -> paid = paid.add(c.amount());
                default -> owed = owed.add(c.amount());
            }
            if (c.status() != RentalCharge.Status.WAIVED) charged = charged.add(c.amount());
        }
        return new Settlement(b.id(), b.number(), b.status(), b.currency(), b.rentalAmount(), b.deposit(), charged, deducted, paid, owed, waived,
                b.deposit().subtract(deducted).max(BigDecimal.ZERO), charges);
    }

    // ---- utilisation (UTILISATION)

    /** {@code GET /rental/utilisation}: rental assets in reach in [from, to] (default the last 90 days, at most 366). */
    public Utilisation utilisation(UUID branchId, UUID categoryId, LocalDate from, LocalDate to) {
        require("UTILISATION", "Utilisation");
        LocalDate today = AppTime.today();
        LocalDate u = to != null ? to : today;
        LocalDate f = from != null ? from : u.minusDays(89);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        int days = (int) ChronoUnit.DAYS.between(f, u) + 1;
        if (days > 366) throw new ApiError(HttpStatus.BAD_REQUEST, "At most a year at a time.", "WINDOW_TOO_LONG");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(assetScope(branchId, p));
        if (categoryId != null) {
            w.append(" AND a.category_id IN (SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path WHERE top.id = :category)");
            p.put("category", categoryId);
        }
        String assetsSql = "FROM asset a WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.sector_code = 'RENTAL_EVENTS'" + w;
        record A(UUID id, String code, String name, UUID category, String categoryName, Integer quantity) {
        }
        List<A> list = cs.sql("SELECT a.id AS c0, a.code AS c1, a.name AS c2, a.category_id AS c3, (SELECT c.name FROM asset_category c WHERE c.id = a.category_id) AS c4,"
                        + " a.attributes ->> 'quantity' AS c5 " + assetsSql + " ORDER BY a.code, a.id LIMIT " + (MAX_ROWS + 1))
                .params(p)
                .list(r -> new A((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4), integer(r.getString(5))));
        boolean truncated = list.size() > MAX_ROWS;
        if (truncated) list = list.subList(0, MAX_ROWS);
        Set<UUID> ids = new HashSet<>();
        list.forEach(a -> ids.add(a.id()));
        // the bookings out in the window (and those starting in it, for the revenue)
        Map<UUID, int[]> use = new HashMap<>();
        Map<UUID, BigDecimal> revenue = new HashMap<>();
        Map<String, BigDecimal> revenueByCurrency = new TreeMap<>();
        Map<UUID, String> assetCurrency = new HashMap<>();
        Map<LocalDate, int[]> months = new TreeMap<>();
        Map<LocalDate, BigDecimal> monthRevenue = new TreeMap<>();
        Map<UUID, LocalDate> lastBack = new HashMap<>();
        OffsetDateTime now = AppTime.now();
        if (!list.isEmpty()) {
            OffsetDateTime since0 = AppTime.startOf(f).atOffset(ZoneOffset.UTC);
            Map<String, Object> pp = new HashMap<>(p);
            pp.put("since", AppTime.startOf(f));
            pp.put("until", AppTime.startOf(u.plusDays(1)));
            cs.sql("""
                            SELECT i.asset_id AS c0, k.status AS c1, k.starts_at AS c2, k.ends_at AS c3, k.checked_out_at AS c4,
                                   coalesce((SELECT max(rr.returned_at) FROM rnt_return rr JOIN rnt_return_line rl ON rl.return_id = rr.id
                                             WHERE rr.booking_id = k.id AND rl.asset_id = i.asset_id AND rr.deleted_at IS NULL),
                                            CASE WHEN i.returned THEN k.returned_at END) AS c5,
                                   i.amount AS c6, k.currency AS c7
                            FROM booking_item i JOIN booking k ON k.id = i.booking_id
                            WHERE i.deleted_at IS NULL AND k.deleted_at IS NULL AND k.status IN ('CHECKED_OUT', 'RETURNED')
                              AND coalesce(k.checked_out_at, k.starts_at) < :until AND (k.status = 'CHECKED_OUT' OR k.returned_at >= :since)
                              AND i.asset_id IN (SELECT a.id\s""" + assetsSql + ")")
                    .params(pp)
                    .list(r -> {
                        UUID asset = (UUID) r.get(0);
                        if (!ids.contains(asset)) return null;
                        OffsetDateTime out = r.get(4) != null ? offset(r.get(4)) : offset(r.get(2));
                        OffsetDateTime back = r.get(5) != null ? offset(r.get(5)) : "CHECKED_OUT".equals(r.getString(1)) ? now : offset(r.get(3));
                        if (back.isBefore(since0)) return null;
                        LocalDate start = localDay(out);
                        LocalDate end = localDay(back);
                        int d = RentalRules.overlapDays(start, end, f, u);
                        int[] c = use.computeIfAbsent(asset, k -> new int[2]);
                        c[0]++;
                        c[1] += d;
                        for (LocalDate m = start.withDayOfMonth(1); !m.isAfter(end); m = m.plusMonths(1)) {
                            int md = RentalRules.overlapDays(start, end, m.isBefore(f) ? f : m, m.plusMonths(1).minusDays(1).isAfter(u) ? u
                                    : m.plusMonths(1).minusDays(1));
                            if (md > 0) months.computeIfAbsent(m, k -> new int[2])[1] += md;
                        }
                        LocalDate starts = localDay(offset(r.get(2)));
                        if (!starts.isBefore(f) && !starts.isAfter(u)) {
                            BigDecimal amount = (BigDecimal) r.get(6);
                            revenue.merge(asset, amount, BigDecimal::add);
                            String cur = r.getString(7);
                            revenueByCurrency.merge(cur, amount, BigDecimal::add);
                            assetCurrency.merge(asset, cur, (x, y) -> x.equals(y) ? x : "*");
                            monthRevenue.merge(starts.withDayOfMonth(1), amount, BigDecimal::add);
                            months.computeIfAbsent(starts.withDayOfMonth(1), k -> new int[2])[0]++;
                        }
                        return null;
                    });
            cs.sql("""
                            SELECT i.asset_id AS c0, max(coalesce((SELECT max(rr.returned_at) FROM rnt_return rr JOIN rnt_return_line rl ON rl.return_id = rr.id
                                                                   WHERE rr.booking_id = k.id AND rl.asset_id = i.asset_id AND rr.deleted_at IS NULL), k.returned_at)) AS c1
                            FROM booking_item i JOIN booking k ON k.id = i.booking_id
                            WHERE i.deleted_at IS NULL AND k.deleted_at IS NULL AND i.returned AND i.asset_id IN (SELECT a.id\s"""
                            + assetsSql + ") GROUP BY i.asset_id")
                    .params(p)
                    .list(r -> lastBack.put((UUID) r.get(0), localDay(offset(r.get(1)))));
        }
        List<AssetUse> uses = new ArrayList<>();
        Map<UUID, Object[]> categories = new LinkedHashMap<>();
        long daysOut = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (A a : list) {
            int[] c = use.getOrDefault(a.id(), new int[2]);
            BigDecimal earned = revenue.getOrDefault(a.id(), BigDecimal.ZERO);
            LocalDate back = lastBack.get(a.id());
            Integer idle = c[0] == 0 && back != null ? (int) ChronoUnit.DAYS.between(back, today) : null;
            uses.add(new AssetUse(a.id(), a.code(), a.name(), a.category(), a.categoryName(), a.quantity(), c[0], c[1], RentalRules.percent(c[1], days),
                    earned, "*".equals(assetCurrency.get(a.id())) ? null : assetCurrency.get(a.id()), back, idle));
            daysOut += c[1];
            total = total.add(earned);
            Object[] k = categories.computeIfAbsent(a.category(), x -> new Object[]{a.categoryName(), 0, 0, 0, BigDecimal.ZERO});
            k[1] = (int) k[1] + 1;
            k[2] = (int) k[2] + c[0];
            k[3] = (int) k[3] + c[1];
            k[4] = ((BigDecimal) k[4]).add(earned);
        }
        List<CategoryUse> byCategory = categories.entrySet().stream().map(e -> {
            Object[] k = e.getValue();
            return new CategoryUse(e.getKey(), (String) k[0], (int) k[1], (int) k[2], (int) k[3], RentalRules.percent((int) k[3], (long) (int) k[1] * days),
                    (BigDecimal) k[4]);
        }).sorted(Comparator.comparing(CategoryUse::categoryName, Comparator.nullsLast(String::compareTo))).toList();
        List<MonthUse> byMonth = months.entrySet().stream()
                .map(e -> new MonthUse(e.getKey(), e.getValue()[0], e.getValue()[1], monthRevenue.getOrDefault(e.getKey(), BigDecimal.ZERO))).toList();
        List<AssetUse> idle = uses.stream().filter(x -> x.bookings() == 0)
                .sorted(Comparator.comparing((AssetUse x) -> x.idleDays() == null ? Integer.MAX_VALUE : x.idleDays()).reversed()).toList();
        return new Utilisation(f, u, days, uses.size(), idle.size(), RentalRules.percent(daysOut, (long) uses.size() * days), total,
                revenueByCurrency.size() == 1 ? revenueByCurrency.keySet().iterator().next() : null, revenueByCurrency, byCategory, byMonth,
                truncated, uses, idle);
    }

    // ---- reading

    private ReturnView returnView(RentalReturn r) {
        Map<String, Object> p = new HashMap<>();
        p.put("id", r.getId());
        ReturnSummary s = summaries(" AND r.id = :id", p, 1).getFirst();
        List<ReturnLineView> lines = cs.sql("""
                        SELECT l.asset_id AS c0, a.code AS c1, a.name AS c2, l.quantity_out AS c3, l.returned AS c4, l.damaged AS c5, l.missing AS c6,
                               l.condition AS c7, l.inspection_id AS c8, l.note AS c9
                        FROM rnt_return_line l JOIN asset a ON a.id = l.asset_id WHERE l.return_id = :id AND l.deleted_at IS NULL ORDER BY a.code""")
                .param("id", r.getId())
                .list(x -> new ReturnLineView((UUID) x.get(0), x.getString(1), x.getString(2), ((Number) x.get(3)).intValue(), ((Number) x.get(4)).intValue(),
                        ((Number) x.get(5)).intValue(), ((Number) x.get(6)).intValue(), x.get(7) == null ? null : ReturnLine.Condition.valueOf(x.getString(7)),
                        (UUID) x.get(8), x.getString(9)));
        List<ChargeView> charges = chargeViews(" AND x.return_id = :id", p, MAX_ROWS);
        return new ReturnView(s.id(), s.number(), s.bookingId(), s.bookingNumber(), s.customer(), s.branchId(), s.branchName(), s.returnedAt(), s.daysLate(), s.piecesOut(),
                s.piecesBack(), s.piecesDamaged(), s.piecesMissing(), s.charged(), s.currency(), r.getNote(), s.createdBy(), lines, charges);
    }

    private List<ReturnSummary> summaries(String where, Map<String, Object> p, int limit) {
        return cs.sql("""
                        SELECT r.id AS c0, r.number AS c1, r.booking_id AS c2, k.number AS c3,
                               coalesce(k.customer_name, (SELECT t.name FROM third_party t WHERE t.id = k.third_party_id),
                                   (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = k.member_id)) AS c4,
                               k.branch_id AS c5, r.returned_at AS c6, r.days_late AS c7, r.pieces_out AS c8, r.pieces_back AS c9, r.pieces_damaged AS c10,
                               r.pieces_missing AS c11,
                               (SELECT coalesce(sum(x.amount), 0) FROM rnt_charge x WHERE x.return_id = r.id AND x.deleted_at IS NULL AND x.status <> 'WAIVED') AS c12,
                               k.currency AS c13, r.created_by AS c14, (SELECT br.name FROM branch br WHERE br.id = k.branch_id) AS c15
                        FROM rnt_return r JOIN booking k ON k.id = r.booking_id
                        WHERE r.deleted_at IS NULL AND k.deleted_at IS NULL""" + where + " ORDER BY r.returned_at DESC, r.number DESC LIMIT " + limit)
                .params(p)
                .list(r -> new ReturnSummary((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), (UUID) r.get(5), r.getString(15),
                        offset(r.get(6)),
                        ((Number) r.get(7)).intValue(), ((Number) r.get(8)).intValue(), ((Number) r.get(9)).intValue(), ((Number) r.get(10)).intValue(),
                        ((Number) r.get(11)).intValue(), (BigDecimal) r.get(12), r.getString(13), r.getString(14)));
    }

    private ChargeView chargeView(UUID id) {
        Map<String, Object> p = new HashMap<>();
        p.put("id", id);
        return chargeViews(" AND x.id = :id", p, 1).getFirst();
    }

    private List<ChargeView> chargeViews(String where, Map<String, Object> p, int limit) {
        return cs.sql("""
                        SELECT x.id AS c0, x.number AS c1, x.booking_id AS c2, k.number AS c3,
                               coalesce(k.customer_name, (SELECT t.name FROM third_party t WHERE t.id = k.third_party_id),
                                   (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = k.member_id)) AS c4,
                               k.branch_id AS c5, x.return_id AS c6, (SELECT r.number FROM rnt_return r WHERE r.id = x.return_id) AS c7, x.asset_id AS c8,
                               a.code AS c9, a.name AS c10, x.kind AS c11, x.quantity AS c12, x.unit_amount AS c13, x.amount AS c14, x.currency AS c15,
                               x.description AS c16, x.status AS c17, x.invoiced_on AS c18, x.settled_on AS c19, x.receipt_reference AS c20,
                               x.waived_reason AS c21, x.note AS c22, x.created_by AS c23, x.created_at AS c24, x.version AS c25,
                               (SELECT r.returned_at FROM rnt_return r WHERE r.id = x.return_id) AS c26
                        FROM rnt_charge x JOIN booking k ON k.id = x.booking_id LEFT JOIN asset a ON a.id = x.asset_id
                        WHERE x.deleted_at IS NULL AND k.deleted_at IS NULL""" + where + " ORDER BY x.created_at DESC, x.number DESC LIMIT " + limit)
                .params(p)
                .list(r -> new ChargeView((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), (UUID) r.get(5), (UUID) r.get(6),
                        r.getString(7), (UUID) r.get(8), r.getString(9), r.getString(10), RentalCharge.Kind.valueOf(r.getString(11)),
                        ((Number) r.get(12)).intValue(), (BigDecimal) r.get(13), (BigDecimal) r.get(14), r.getString(15), r.getString(16),
                        RentalCharge.Status.valueOf(r.getString(17)), date(r.get(18)), date(r.get(19)), r.getString(20), r.getString(21), r.getString(22),
                        r.getString(23), offset(r.get(24)), ((Number) r.get(25)).longValue(),
                        localDay(r.get(26) != null ? offset(r.get(26)) : offset(r.get(24)))));
    }

    private RentalCharge newCharge(BookingService.BookingView b, UUID returnId, UUID assetId, RentalCharge.Kind kind, int quantity, BigDecimal unit,
                                   String description, int year) {
        RentalCharge x = new RentalCharge();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setNumber(RentalRules.number("RC", year, counters.next(CurrentUser.organisationId(), "rental_charge-" + year)));
        x.setBookingId(b.id());
        x.setReturnId(returnId);
        x.setAssetId(assetId);
        x.setKind(kind);
        x.setQuantity(quantity);
        x.setUnitAmount(unit.setScale(2, java.math.RoundingMode.HALF_UP));
        x.setAmount(RentalRules.charge(unit, quantity));
        x.setCurrency(b.currency() == null ? "GHS" : b.currency());
        x.setDescription(description.length() > 500 ? description.substring(0, 500) : description);
        x.setStatus(RentalCharge.Status.OPEN);
        cs.save(x);
        return x;
    }

    /** A booking in reach (the bookings block's 404) with a RENTAL_EVENTS asset on it, the sector in reach. */
    private BookingService.BookingView rentalBooking(UUID id) {
        if (id == null) throw new ApiError(HttpStatus.NOT_FOUND, "Booking not found", "BOOKING_NOT_FOUND");
        BookingService.BookingView b = bookings.get(id);
        if (!bookingVisible(b.id())) throw new ApiError(HttpStatus.NOT_FOUND, "Booking not found", "BOOKING_NOT_FOUND");
        return b;
    }

    private boolean bookingVisible(UUID bookingId) {
        Map<String, Object> p = new HashMap<>();
        p.put("one", bookingId);
        return cs.sql("SELECT k.id FROM booking k WHERE k.id = :one AND k.deleted_at IS NULL" + bookingScope(null, p)).params(p).count() > 0;
    }

    private RentalCharge chargeInReach(UUID id) {
        RentalCharge x = id == null ? null : RentalCharge.query(cs.getEm()).where(RentalCharge._id, id).andWhereIsNull(RentalCharge._deletedAt).execute();
        if (x == null || !bookingVisible(x.getBookingId())) throw new ApiError(HttpStatus.NOT_FOUND, "Charge not found", "CHARGE_NOT_FOUND");
        return x;
    }

    private void setQuantity(UUID assetId, int quantity) {
        AssetService.AssetView now = assets.get(assetId);
        ObjectNode attrs = now.attributes() instanceof ObjectNode o ? o.deepCopy() : JsonNodeFactory.instance.objectNode();
        attrs.put("quantity", quantity);
        assets.update(assetId, new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    // ---- scope

    /**
     * The booking filter (on {@code k}): the branches in reach (narrowed to a branch and those below), a RENTAL_EVENTS
     * asset on it, every asset on it in the viewer's branches, and the RENTAL_EVENTS sector in reach.
     */
    private String bookingScope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND EXISTS (SELECT 1 FROM booking_item ri JOIN asset ra ON ra.id = ri.asset_id"
                + " WHERE ri.booking_id = k.id AND ri.deleted_at IS NULL AND ra.sector_code = 'RENTAL_EVENTS')");
        if (!sectorSeen()) return w.append(" AND false").toString();
        List<UUID> in = within(branchId);
        if (in != null) {
            if (in.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND k.branch_id IN (:branches)");
            p.put("branches", in);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            p.put("assetSectors", List.copyOf(sectors.codes()));
            w.append(" AND NOT EXISTS (SELECT 1 FROM booking_item si JOIN asset sa ON sa.id = si.asset_id WHERE si.booking_id = k.id"
                    + " AND si.deleted_at IS NULL AND (sa.sector_code IS NULL OR sa.sector_code NOT IN (:assetSectors)))");
        }
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            p.put("assetBranches", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
            w.append(" AND NOT EXISTS (SELECT 1 FROM booking_item oi JOIN asset oa ON oa.id = oi.asset_id WHERE oi.booking_id = k.id"
                    + " AND oi.deleted_at IS NULL AND oa.branch_id NOT IN (:assetBranches))");
        }
        return w.toString();
    }

    /** The asset filter (on {@code a}): the branches in reach (narrowed to a branch and those below) and the sector in reach. */
    private String assetScope(UUID branchId, Map<String, Object> p) {
        if (!sectorSeen()) return " AND false";
        List<UUID> in = within(branchId);
        if (in == null) return "";
        if (in.isEmpty()) return " AND false";
        p.put("branches", in);
        return " AND a.branch_id IN (:branches)";
    }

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

    private boolean sectorSeen() {
        var sectors = access.sectorScope();
        return sectors.all() || sectors.codes().contains(SECTOR);
    }

    // ---- helpers

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private static int quantity(Integer q) {
        int v = q == null ? 1 : q;
        if (v < 1 || v > 100_000) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 1 and 100,000.", "QUANTITY_INVALID");
        return v;
    }

    /** The day a charge was raised: a return's charges on the day of the return (which may be back-dated), others when made. */
    private LocalDate raisedOn(RentalCharge x) {
        if (x.getReturnId() != null) {
            Object at = cs.sql("SELECT returned_at FROM rnt_return WHERE id = :id").param("id", x.getReturnId()).scalar(Object.class);
            if (at != null) return localDay(offset(at));
        }
        return x.getCreatedAt() == null ? null : localDay(x.getCreatedAt());
    }

    /** 400 {@code DATE_INVALID} when {@code on} comes before {@code first}. */
    private static LocalDate notBefore(LocalDate on, LocalDate first, String what) {
        if (first != null && on.isBefore(first)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That day comes before " + what + " (" + first + ").", "DATE_INVALID");
        }
        return on;
    }

    private static LocalDate past(LocalDate on, LocalDate today) {
        if (on == null) return today;
        if (on.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "That day has not come yet.", "DATE_IN_FUTURE");
        return on;
    }

    private static String attr(JsonNode attrs, String key) {
        return attrs == null || attrs.path(key).isMissingNode() || attrs.path(key).isNull() ? null : attrs.path(key).asString(null);
    }

    /** A lot's quantity: whole digits only, as the due list reads it; anything else is no quantity (a single item). */
    private static Integer integer(String v) {
        if (v == null || !v.strip().matches("[0-9]{1,9}")) return null;
        return Integer.parseInt(v.strip());
    }

    /** The asset's replacement cost a piece, to two decimals; null when absent or out of range. */
    private static BigDecimal replacementCost(JsonNode attrs) {
        BigDecimal v = RentalRules.decimal(attr(attrs, "replacement_cost"));
        if (v == null || v.signum() < 0 || v.compareTo(new BigDecimal("1000000000")) >= 0) return null;
        return v.setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private static LocalDate localDay(OffsetDateTime t) {
        return t.atZoneSameInstant(AppTime.ZONE).toLocalDate();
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
}
