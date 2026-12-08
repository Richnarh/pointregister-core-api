package com.pointregister.booking.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.booking.domain.Booking;
import com.pointregister.booking.domain.BookingItem;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * The booking and rental calendar (Phase 9 shared block). A booking reserves assets for a customer (a third party,
 * or a name and phone) or a member over a time window, at a rate per day.
 * <ul>
 *   <li>REQUESTED, then CONFIRMED: the assets are promised, and no two confirmed (or checked-out) bookings of an
 *       asset may overlap.</li>
 *   <li>CHECKED_OUT: the assets go with the customer (held against moves, custody, counts and exits), each inspected
 *       when a checklist is given.</li>
 *   <li>RETURNED: every asset back, with any damage charged; a return inspection when a checklist is given.</li>
 *   <li>CANCELLED: before check-out.</li>
 * </ul>
 * The calendar, availability and utilisation read the same rows.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class BookingService {
    static final String COUNTER = "booking_number";
    static final String HOLD_KIND = "BOOKING";
    static final String CONTEXT = "BOOKING";
    static final ZoneId ZONE = ZoneId.of("Africa/Accra");
    static final int CALENDAR_CAP = 5000;
    private static final List<String> PROMISED = List.of("CONFIRMED", "CHECKED_OUT");

    private final com.pointregister.catalogue.application.SectorFeatures features;
    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final OrgCounters counters;
    private final InspectionService inspections;

    public BookingService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, OrgCounters counters,
                          InspectionService inspections,
            com.pointregister.catalogue.application.SectorFeatures features) {
        this.features = features;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.counters = counters;
        this.inspections = inspections;
    }

    public record ItemIn(UUID assetId, BigDecimal ratePerDay) {
    }

    /** A new booking; {@code confirm}: confirmed at once. */
    public record NewBooking(UUID thirdPartyId, String customerName, String customerPhone, UUID memberId, String purpose, UUID branchId,
                             OffsetDateTime startsAt, OffsetDateTime endsAt, List<ItemIn> items, BigDecimal deposit, String currency, String note,
                             Boolean confirm) {
    }

    /** Only the values sent change; {@code items} replaces the assets. */
    public record BookingChange(Long version, UUID thirdPartyId, String customerName, String customerPhone, UUID memberId, String purpose,
                                OffsetDateTime startsAt, OffsetDateTime endsAt, List<ItemIn> items, BigDecimal deposit, String note) {
    }

    public record Version(Long version) {
    }

    public record CheckOut(Long version, UUID inspectionTemplateId) {
    }

    public record ReturnItem(UUID assetId, BigDecimal damageCharge, String damageNote) {
    }

    /** Assets back; {@code items} null: all of them (no damage). */
    public record Return(Long version, List<ReturnItem> items, UUID inspectionTemplateId, String note) {
    }

    public record Cancel(String note) {
    }

    public record Conflict(UUID assetId, UUID bookingId, String number, OffsetDateTime startsAt, OffsetDateTime endsAt) {
    }

    public record ItemView(UUID assetId, String assetCode, String assetName, BigDecimal ratePerDay, BigDecimal amount, BigDecimal damageCharge,
                           String damageNote, boolean returned) {
    }

    public record BookingView(UUID id, String number, Booking.Status status, UUID branchId, UUID thirdPartyId, String thirdPartyName,
                              String customerName, String customerPhone, UUID memberId, String memberName, String purpose, OffsetDateTime startsAt, OffsetDateTime endsAt, long days,
                              String currency, BigDecimal rentalAmount, BigDecimal deposit, BigDecimal damageCharges, BigDecimal total,
                              List<ItemView> items, List<UUID> inspectionIds, OffsetDateTime confirmedAt, OffsetDateTime checkedOutAt,
                              OffsetDateTime returnedAt, OffsetDateTime cancelledAt, String note, OffsetDateTime createdAt, long version) {
    }

    public record CalendarEntry(UUID bookingId, String number, Booking.Status status, UUID assetId, String assetCode, String assetName,
                                OffsetDateTime startsAt, OffsetDateTime endsAt, String customer) {
    }

    public record Availability(UUID assetId, boolean free, List<Conflict> conflicts) {
    }

    public record Utilisation(UUID assetId, String assetCode, String assetName, long bookings, long bookedHours, BigDecimal percent,
                              BigDecimal rental, String currency) {
    }

    // ---- writing

    /**
     * {@code POST /bookings}. 400 {@code WINDOW_INVALID}, {@code ITEMS_REQUIRED}, {@code CUSTOMER_REQUIRED},
     * {@code AMOUNT_INVALID}, {@code CURRENCY_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND},
     * {@code THIRD_PARTY_NOT_FOUND}, {@code MEMBER_NOT_FOUND}, {@code BRANCH_NOT_FOUND}; 409 {@code ASSET_DISPOSED},
     * {@code BOOKING_CONFLICT} (data: the overlapping bookings), when confirming at once.
     */
    @Transactional
    public BookingView create(NewBooking in) {
        requireFeature();
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the booking.", "ITEMS_REQUIRED");
        BookingRules.window(in.startsAt(), in.endsAt());
        Map<UUID, BigDecimal> rates = items(in.items());
        List<AssetLedger.AssetRef> assets = onRegister(rates.keySet());
        Booking b = new Booking();
        b.setId(JavaUtils.genId());
        b.setOrganisationId(CurrentUser.organisationId());
        customer(b, in.thirdPartyId(), in.customerName(), in.customerPhone(), in.memberId(), true);
        b.setPurpose(text(in.purpose(), 500));
        b.setBranchId(in.branchId() != null ? branches.getReachable(in.branchId()).getId() : assets.getFirst().branchId());
        b.setStartsAt(in.startsAt());
        b.setEndsAt(in.endsAt());
        b.setDeposit(BookingRules.money(in.deposit()));
        b.setCurrency(currency(in.currency()));
        b.setNote(text(in.note(), 2000));
        b.setNumber(BookingRules.number(AppTime.now().atZoneSameInstant(ZONE).getYear(),
                counters.next(CurrentUser.organisationId(), COUNTER + "-" + AppTime.now().atZoneSameInstant(ZONE).getYear())));
        b.setStatus(Booking.Status.REQUESTED);
        b.setRequestedByMembershipId(CurrentUser.membershipId());
        cs.save(b);
        cs.flush();
        setItems(b, rates);
        if (Boolean.TRUE.equals(in.confirm())) promise(b);
        return view(b);
    }

    /** {@code PATCH /bookings/{id}}: before check-out; a confirmed booking is checked again for overlaps. The checks of {@link #create}. */
    @Transactional
    public BookingView update(UUID id, BookingChange in) {
        Booking b = locked(id, in == null ? null : in.version());
        requireStatus(b, EnumSet.of(Booking.Status.REQUESTED, Booking.Status.CONFIRMED));
        OffsetDateTime start = in.startsAt() != null ? in.startsAt() : b.getStartsAt();
        OffsetDateTime end = in.endsAt() != null ? in.endsAt() : b.getEndsAt();
        BookingRules.window(start, end);
        if (in.thirdPartyId() != null || in.customerName() != null || in.customerPhone() != null || in.memberId() != null) {
            customer(b, in.thirdPartyId(), in.customerName(), in.customerPhone(), in.memberId(), true);
        }
        if (in.purpose() != null) b.setPurpose(text(in.purpose(), 500));
        if (in.deposit() != null) b.setDeposit(BookingRules.money(in.deposit()));
        if (in.note() != null) b.setNote(text(in.note(), 2000));
        b.setStartsAt(start);
        b.setEndsAt(end);
        if (in.items() != null) {
            Map<UUID, BigDecimal> rates = items(in.items());
            onRegister(rates.keySet());
            setItems(b, rates);
        } else {
            reprice(b);
        }
        if (b.getStatus() == Booking.Status.CONFIRMED) promise(b);
        cs.save(b);
        cs.flush();
        return view(b);
    }

    /** {@code POST /bookings/{id}/confirm}: the assets promised. 409 {@code BOOKING_CONFLICT}, {@code BOOKING_WRONG_STATUS}, {@code ASSET_DISPOSED}. */
    @Transactional
    public BookingView confirm(UUID id, Version in) {
        Booking b = locked(id, in == null ? null : in.version());
        requireStatus(b, EnumSet.of(Booking.Status.REQUESTED));
        onRegister(assetIds(b));
        promise(b);
        return view(b);
    }

    /**
     * {@code POST /bookings/{id}/check-out}: the assets go with the customer; each inspected against the checklist
     * when one is given (context BOOKING). 409 {@code BOOKING_WRONG_STATUS}, {@code ASSET_IN_CUSTODY},
     * {@code ASSET_HELD} (a movement, count, exit ...), {@code ASSET_DISPOSED}; 404 {@code TEMPLATE_NOT_FOUND}.
     */
    @Transactional
    public BookingView checkOut(UUID id, CheckOut in) {
        Booking b = locked(id, in == null ? null : in.version());
        requireStatus(b, EnumSet.of(Booking.Status.CONFIRMED));
        List<UUID> ids = assetIds(b);
        for (UUID a : ids.stream().sorted().toList()) {
            AssetLedger.AssetRef ref = ledger.lockCurrent(a);
            requireOnRegister(ref);
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, label(ref) + " is held by someone: take it back first.", "ASSET_IN_CUSTODY");
            }
        }
        // a check-out takes the assets off the premises (a move) and to a holder (custody)
        ledger.requireFree(ids, AssetHold.Purpose.MOVE, HOLD_KIND, b.getId());
        ledger.requireFree(ids, AssetHold.Purpose.CUSTODY, HOLD_KIND, b.getId());
        b.setStatus(Booking.Status.CHECKED_OUT);
        b.setCheckedOutAt(AppTime.now());
        b.setCheckedOutByMembershipId(CurrentUser.membershipId());
        cs.save(b);
        cs.flush();
        if (in.inspectionTemplateId() != null) {
            for (UUID a : ids) inspections.start(new InspectionService.StartIn(in.inspectionTemplateId(), a, null, null, CONTEXT, b.getId()));
        }
        return view(b);
    }

    /**
     * {@code POST /bookings/{id}/return}: assets back (all when {@code items} is not given), with any damage charged;
     * the booking is RETURNED once every asset is. 400 {@code ITEM_UNKNOWN}, {@code AMOUNT_INVALID},
     * {@code TEXT_TOO_LONG}; 409 {@code BOOKING_WRONG_STATUS}, {@code ITEM_RETURNED}; 404 {@code TEMPLATE_NOT_FOUND}.
     */
    @Transactional
    public BookingView giveBack(UUID id, Return in) {
        Booking b = locked(id, in == null ? null : in.version());
        requireStatus(b, EnumSet.of(Booking.Status.CHECKED_OUT));
        Map<UUID, BookingItem> items = items(b);
        List<ReturnItem> back = in.items() == null
                ? items.values().stream().filter(i -> !i.isReturned()).map(i -> new ReturnItem(i.getAssetId(), null, null)).toList()
                : in.items().stream().filter(Objects::nonNull).toList();
        Set<UUID> seen = new HashSet<>();
        for (ReturnItem r : back) {
            if (!seen.add(r.assetId())) throw new ApiError(HttpStatus.BAD_REQUEST, "Give each asset once.", "ITEM_DUPLICATE");
            BookingItem item = items.get(r.assetId());
            if (item == null) throw new ApiError(HttpStatus.BAD_REQUEST, "This booking has no such asset.", "ITEM_UNKNOWN");
            if (item.isReturned()) throw new ApiError(HttpStatus.CONFLICT, "That asset is back already.", "ITEM_RETURNED");
            BookingRules.money(r.damageCharge());
            text(r.damageNote(), 1000);
        }
        List<UUID> returned = new ArrayList<>();
        for (ReturnItem r : back) {
            BookingItem item = items.get(r.assetId());
            item.setReturned(true);
            item.setDamageCharge(BookingRules.money(r.damageCharge()));
            item.setDamageNote(text(r.damageNote(), 1000));
            cs.save(item);
            returned.add(item.getAssetId());
        }
        b.setDamageCharges(items.values().stream().map(BookingItem::getDamageCharge).reduce(BigDecimal.ZERO, BigDecimal::add));
        if (items.values().stream().allMatch(BookingItem::isReturned)) {
            b.setStatus(Booking.Status.RETURNED);
            b.setReturnedAt(AppTime.now());
            b.setReturnedByMembershipId(CurrentUser.membershipId());
        }
        String note = text(in.note(), 2000);
        if (note != null) b.setNote(b.getNote() == null ? note : cut(b.getNote() + " | " + note, 2000));
        cs.save(b);
        cs.flush();
        if (in.inspectionTemplateId() != null) {
            for (UUID a : returned) inspections.start(new InspectionService.StartIn(in.inspectionTemplateId(), a, null, null, CONTEXT, b.getId()));
        }
        return view(b);
    }

    /**
     * The work a booking was made for is done (a farm's task, done in the day {@code from}-{@code to}): a booking not
     * yet out closes as RETURNED, its window brought in to that day where it ran later and repriced, so the machine's
     * later days are free again; one checked out has every asset back. A cancelled or returned booking stays as it is.
     */
    @Transactional
    public void finish(UUID id, OffsetDateTime from, OffsetDateTime to, String note) {
        Booking b = lockedAnyVersion(id);
        if (b.getStatus() == Booking.Status.CANCELLED || b.getStatus() == Booking.Status.RETURNED) return;
        if (b.getStatus() != Booking.Status.CHECKED_OUT) {
            if (to.isBefore(b.getEndsAt())) b.setEndsAt(to);
            if (from.isBefore(b.getStartsAt())) b.setStartsAt(from);
            reprice(b);
            b.setCheckedOutAt(AppTime.now());
            b.setCheckedOutByMembershipId(CurrentUser.membershipId());
        }
        for (BookingItem item : items(b).values()) {
            if (item.isReturned()) continue;
            item.setReturned(true);
            cs.save(item);
        }
        b.setStatus(Booking.Status.RETURNED);
        b.setReturnedAt(AppTime.now());
        b.setReturnedByMembershipId(CurrentUser.membershipId());
        String text = text(note, 2000);
        if (text != null) b.setNote(b.getNote() == null ? text : cut(b.getNote() + " | " + text, 2000));
        cs.save(b);
        cs.flush();
    }

    /** {@code POST /bookings/{id}/cancel}: before check-out. 409 {@code BOOKING_WRONG_STATUS}. */
    @Transactional
    public BookingView cancel(UUID id, Cancel in) {
        Booking b = lockedAnyVersion(id);
        requireStatus(b, EnumSet.of(Booking.Status.REQUESTED, Booking.Status.CONFIRMED));
        String note = text(in == null ? null : in.note(), 2000);
        b.setStatus(Booking.Status.CANCELLED);
        b.setCancelledAt(AppTime.now());
        if (note != null) b.setNote(b.getNote() == null ? note : cut(b.getNote() + " | Cancelled: " + note, 2000));
        cs.save(b);
        cs.flush();
        return view(b);
    }

    // ---- reading

    /** One booking. 404 {@code BOOKING_NOT_FOUND} (also when an asset of it is out of reach). */
    public BookingView get(UUID id) {
        return view(booking(id));
    }

    /** {@code GET /bookings}: in reach, by start; by status, an asset, the window overlapping [from, to), the active branch and sector. */
    public PagedResult<BookingView> list(Pageable pageable, Booking.Status status, UUID assetId, OffsetDateTime from, OffsetDateTime to,
                                         UUID branchId, String sector) {
        requireFeature();
        Scope s = scope(branchId, sector);
        StringBuilder sql = new StringBuilder("SELECT b.id FROM booking b WHERE b.deleted_at IS NULL").append(s.bookingWhere())
                .append(" AND NOT EXISTS (SELECT 1 FROM booking_item i JOIN asset a ON a.id = i.asset_id WHERE i.booking_id = b.id")
                .append(" AND i.deleted_at IS NULL AND NOT (").append(s.where()).append("))");
        Map<String, Object> p = new HashMap<>(s.params());
        if (s.narrowed()) {
            sql.append(" AND EXISTS (SELECT 1 FROM booking_item i JOIN asset a ON a.id = i.asset_id WHERE i.booking_id = b.id")
                    .append(" AND i.deleted_at IS NULL AND ").append(s.narrow()).append(")");
        }
        if (status != null) {
            sql.append(" AND b.status = :status");
            p.put("status", status.name());
        }
        if (assetId != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM booking_item i WHERE i.booking_id = b.id AND i.asset_id = :asset AND i.deleted_at IS NULL)");
            p.put("asset", assetId);
        }
        if (from != null) {
            sql.append(" AND b.ends_at > :from");
            p.put("from", from);
        }
        if (to != null) {
            sql.append(" AND b.starts_at < :to");
            p.put("to", to);
        }
        sql.append(" ORDER BY b.starts_at, b.id");
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> (UUID) r.get(0));
        Map<UUID, Booking> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) Booking.query(cs.getEm()).whereIn(Booking._id, ids.pageResult()).list().forEach(x -> byId.put(x.getId(), x));
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).map(x -> view(x, false)).toList());
    }

    /**
     * {@code GET /bookings/calendar?from=&to=}: every asset of every booking (not cancelled) overlapping the period, in
     * reach and the switchers; an asset or a branch narrows it. 400 {@code WINDOW_INVALID}.
     */
    public List<CalendarEntry> calendar(OffsetDateTime from, OffsetDateTime to, UUID assetId, UUID branchId, String sector) {
        requireFeature();
        BookingRules.window(from, to);
        Scope s = scope(branchId, sector);
        Map<String, Object> p = new HashMap<>(s.params());
        p.put("from", from);
        p.put("to", to);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.number, b.status, a.id AS asset, a.code, a.name AS asset_name, b.starts_at, b.ends_at,
                       COALESCE(t.name, b.customer_name, (SELECT COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text) FROM membership m
                                                          JOIN app_user u ON u.id = m.user_id WHERE m.id = b.member_id)) AS customer
                FROM booking b JOIN booking_item i ON i.booking_id = b.id AND i.deleted_at IS NULL JOIN asset a ON a.id = i.asset_id
                LEFT JOIN third_party t ON t.id = b.third_party_id
                WHERE b.deleted_at IS NULL AND b.status <> 'CANCELLED' AND b.starts_at < :to AND b.ends_at > :from AND\s""").append(s.where())
                .append(s.bookingWhere())
                .append(" AND NOT EXISTS (SELECT 1 FROM booking_item i2 JOIN asset a2 ON a2.id = i2.asset_id WHERE i2.booking_id = b.id")
                .append(" AND i2.deleted_at IS NULL AND NOT (").append(s.where().replace("a.", "a2.")).append("))");
        if (s.narrowed()) sql.append(" AND ").append(s.narrow());
        if (assetId != null) {
            sql.append(" AND a.id = :asset");
            p.put("asset", assetId);
        }
        sql.append(" ORDER BY b.starts_at, a.code LIMIT ").append(CALENDAR_CAP);
        return cs.sql(sql.toString()).params(p).list(r -> new CalendarEntry((UUID) r.get(0), r.getString(1), Booking.Status.valueOf(r.getString(2)),
                (UUID) r.get(3), r.getString(4), r.getString(5), offset(r.get(6)), offset(r.get(7)), r.getString(8)));
    }

    /**
     * {@code GET /bookings/availability?assetIds=&from=&to=&excludeBookingId=}: each asset free in the window, or the
     * confirmed or checked-out bookings in the way. 400 {@code WINDOW_INVALID}, {@code ITEMS_REQUIRED}; 404
     * {@code ASSET_NOT_FOUND}.
     */
    public List<Availability> availability(List<UUID> assetIds, OffsetDateTime from, OffsetDateTime to, UUID excludeBookingId) {
        requireFeature();
        BookingRules.window(from, to);
        List<UUID> ids = assetIds == null ? List.of() : assetIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || ids.size() > BookingRules.MAX_ITEMS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give between 1 and " + BookingRules.MAX_ITEMS + " assets.", "ITEMS_REQUIRED");
        }
        ledger.reachable(ids);
        Map<UUID, List<Conflict>> byAsset = new HashMap<>();
        conflicts(ids, from, to, excludeBookingId).forEach(c -> byAsset.computeIfAbsent(c.assetId(), k -> new ArrayList<>()).add(c));
        return ids.stream().map(a -> new Availability(a, !byAsset.containsKey(a), byAsset.getOrDefault(a, List.of()))).toList();
    }

    /**
     * {@code GET /bookings/utilisation?from=&to=}: for every asset booked in the period (in reach and the switchers),
     * its bookings, hours booked (confirmed, out or returned), the share of the period and the rental earned.
     */
    public List<Utilisation> utilisation(OffsetDateTime from, OffsetDateTime to, UUID branchId, String sector) {
        requireFeature();
        BookingRules.window(from, to);
        Scope s = scope(branchId, sector);
        Map<String, Object> p = new HashMap<>(s.params());
        p.put("from", from);
        p.put("to", to);
        record Row(UUID asset, String code, String name, OffsetDateTime start, OffsetDateTime end, BigDecimal amount, String currency) {
        }
        List<Row> rows = cs.sql("""
                        SELECT a.id, a.code, a.name AS asset_name, b.starts_at, b.ends_at, i.amount, b.currency
                        FROM booking b JOIN booking_item i ON i.booking_id = b.id AND i.deleted_at IS NULL JOIN asset a ON a.id = i.asset_id
                        WHERE b.deleted_at IS NULL AND b.status IN ('CONFIRMED', 'CHECKED_OUT', 'RETURNED') AND b.starts_at < :to AND b.ends_at > :from
                          AND\s""" + s.where() + (s.narrowed() ? " AND " + s.narrow() : ""))
                .params(p).list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), offset(r.get(3)), offset(r.get(4)), (BigDecimal) r.get(5),
                        r.getString(6)));
        long period = Duration.between(from, to).getSeconds();
        Map<UUID, long[]> seconds = new LinkedHashMap<>();
        Map<UUID, BigDecimal> rental = new HashMap<>();
        Map<UUID, String[]> labels = new HashMap<>();
        for (Row r : rows) {
            long[] acc = seconds.computeIfAbsent(r.asset(), k -> new long[2]);
            acc[0] += BookingRules.covered(r.start(), r.end(), from, to);
            acc[1]++;
            rental.merge(r.asset(), r.amount(), BigDecimal::add);
            labels.put(r.asset(), new String[]{r.code(), r.name(), r.currency()});
        }
        return seconds.entrySet().stream()
                .map(e -> new Utilisation(e.getKey(), labels.get(e.getKey())[0], labels.get(e.getKey())[1], e.getValue()[1], e.getValue()[0] / 3600,
                        BookingRules.percent(e.getValue()[0], period), rental.get(e.getKey()), labels.get(e.getKey())[2]))
                .sorted(Comparator.comparing(Utilisation::percent).reversed()).toList();
    }

    /** 404 {@code FEATURE_NOT_ENABLED} unless the organisation's sectors include BOOKINGS (rows already made stay readable). */
    private void requireFeature() {
        if (!features.enabled("BOOKINGS")) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (Bookings).", "FEATURE_NOT_ENABLED");
        }
    }

    // ---- helpers

    /** Promised: no other confirmed or checked-out booking of these assets overlaps (the asset rows locked first). */
    private void promise(Booking b) {
        List<UUID> ids = assetIds(b);
        for (UUID a : ids.stream().sorted().toList()) ledger.lockCurrent(a);
        List<Conflict> clash = conflicts(ids, b.getStartsAt(), b.getEndsAt(), b.getId());
        if (!clash.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Booking " + clash.getFirst().number() + " has an asset in that time.", "BOOKING_CONFLICT",
                    Map.of("conflicts", clash));
        }
        if (b.getStatus() == Booking.Status.REQUESTED) {
            b.setStatus(Booking.Status.CONFIRMED);
            b.setConfirmedAt(AppTime.now());
        }
        cs.save(b);
        cs.flush();
    }

    private List<Conflict> conflicts(List<UUID> assetIds, OffsetDateTime from, OffsetDateTime to, UUID exclude) {
        if (assetIds.isEmpty()) return List.of();
        return cs.sql("""
                        SELECT i.asset_id, b.id, b.number, b.starts_at, b.ends_at FROM booking b
                        JOIN booking_item i ON i.booking_id = b.id AND i.deleted_at IS NULL AND NOT i.returned
                        WHERE b.deleted_at IS NULL AND b.status IN (:promised) AND i.asset_id IN (:assets) AND b.id <> :exclude
                          AND b.starts_at < :to AND b.ends_at > :from ORDER BY b.starts_at""")
                .param("promised", PROMISED).param("assets", assetIds).param("exclude", exclude == null ? new UUID(0, 0) : exclude)
                .param("from", from).param("to", to)
                .list(r -> new Conflict((UUID) r.get(0), (UUID) r.get(1), r.getString(2), offset(r.get(3)), offset(r.get(4))));
    }

    private Map<UUID, BigDecimal> items(List<ItemIn> in) {
        List<ItemIn> list = in == null ? List.of() : in.stream().filter(i -> i != null && i.assetId() != null).toList();
        if (list.isEmpty() || list.size() > BookingRules.MAX_ITEMS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Book between 1 and " + BookingRules.MAX_ITEMS + " assets.", "ITEMS_REQUIRED");
        }
        Map<UUID, BigDecimal> out = new LinkedHashMap<>();
        for (ItemIn i : list) out.put(i.assetId(), BookingRules.money(i.ratePerDay()));
        return out;
    }

    private List<AssetLedger.AssetRef> onRegister(Collection<UUID> ids) {
        List<AssetLedger.AssetRef> assets = ledger.reachable(new ArrayList<>(ids));
        assets.forEach(BookingService::requireOnRegister);
        return assets;
    }

    private static void requireOnRegister(AssetLedger.AssetRef a) {
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " has left the register.", "ASSET_DISPOSED");
        }
    }

    private void setItems(Booking b, Map<UUID, BigDecimal> rates) {
        Map<UUID, BookingItem> current = items(b);
        for (BookingItem i : current.values()) {
            if (!rates.containsKey(i.getAssetId())) cs.delete(i);
        }
        cs.flush();
        long days = BookingRules.days(b.getStartsAt(), b.getEndsAt());
        BookingRules.requireTotal(rates.values(), days);
        BigDecimal total = BigDecimal.ZERO;
        for (Map.Entry<UUID, BigDecimal> e : rates.entrySet()) {
            BookingItem i = current.get(e.getKey());
            if (i == null) {
                i = new BookingItem();
                i.setId(JavaUtils.genId());
                i.setOrganisationId(b.getOrganisationId());
                i.setBookingId(b.getId());
                i.setAssetId(e.getKey());
            }
            i.setRatePerDay(e.getValue());
            i.setAmount(e.getValue().multiply(BigDecimal.valueOf(days)));
            total = total.add(i.getAmount());
            cs.save(i);
        }
        b.setRentalAmount(total);
        cs.save(b);
        cs.flush();
    }

    /** The amounts again after the window changed. */
    private void reprice(Booking b) {
        long days = BookingRules.days(b.getStartsAt(), b.getEndsAt());
        BookingRules.requireTotal(items(b).values().stream().map(BookingItem::getRatePerDay).toList(), days);
        BigDecimal total = BigDecimal.ZERO;
        for (BookingItem i : items(b).values()) {
            i.setAmount(i.getRatePerDay().multiply(BigDecimal.valueOf(days)));
            total = total.add(i.getAmount());
            cs.save(i);
        }
        b.setRentalAmount(total);
    }

    private void customer(Booking b, UUID thirdPartyId, String name, String phone, UUID memberId, boolean creating) {
        if (thirdPartyId != null) {
            Long n = cs.sql("SELECT count(*) FROM third_party WHERE id = :id AND deleted_at IS NULL").param("id", thirdPartyId).scalar(Long.class);
            if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Third party not found", "THIRD_PARTY_NOT_FOUND");
            b.setThirdPartyId(thirdPartyId);
        }
        if (memberId != null) {
            Long n = cs.sql("SELECT count(*) FROM membership WHERE id = :id AND organisation_id = :org AND status = 'ACTIVE' AND NOT service")
                    .param("id", memberId).param("org", CurrentUser.organisationId()).scalar(Long.class);
            if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
            b.setMemberId(memberId);
        }
        if (name != null) b.setCustomerName(text(name, 160));
        if (phone != null) b.setCustomerPhone(text(phone, 30));
        if (creating && b.getThirdPartyId() == null && b.getCustomerName() == null && b.getMemberId() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say who the booking is for: a third party, a name or a member.", "CUSTOMER_REQUIRED");
        }
    }

    private Booking booking(UUID id) {
        Booking b = id == null ? null : Booking.query(cs.getEm()).where(Booking._id, id).andWhereIsNull(Booking._deletedAt).execute();
        if (b == null || !reaches(b.getBranchId())) throw notFound();
        List<UUID> ids = assetIds(b);
        try {
            if (!ids.isEmpty()) ledger.reachable(ids);
        } catch (ApiError e) {
            throw notFound();
        }
        return b;
    }

    private boolean reaches(UUID branchId) {
        BranchScope s = access.scope();
        return s.all() || branches.reachableIds(s).contains(branchId);
    }

    private Booking lockedAnyVersion(UUID id) {
        Booking b = booking(id);
        cs.getEm().refresh(b, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return b;
    }

    private Booking locked(UUID id, Long version) {
        Booking b = lockedAnyVersion(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != b.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This booking was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        return b;
    }

    private static void requireStatus(Booking b, Set<Booking.Status> allowed) {
        if (!allowed.contains(b.getStatus())) {
            throw new ApiError(HttpStatus.CONFLICT, "This booking is " + b.getStatus().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                    "BOOKING_WRONG_STATUS");
        }
    }

    private Map<UUID, BookingItem> items(Booking b) {
        Map<UUID, BookingItem> out = new LinkedHashMap<>();
        BookingItem.query(cs.getEm()).where(BookingItem._bookingId, b.getId()).andWhereIsNull(BookingItem._deletedAt)
                .orderByAsc(BookingItem._createdAt).list().forEach(i -> out.put(i.getAssetId(), i));
        return out;
    }

    private List<UUID> assetIds(Booking b) {
        return new ArrayList<>(items(b).keySet());
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Booking not found", "BOOKING_NOT_FOUND");
    }

    private static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }

    private static String currency(String c) {
        if (c == null || c.isBlank()) return "GHS";
        String s = c.strip().toUpperCase(Locale.ROOT);
        if (!s.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Use a 3-letter currency code.", "CURRENCY_INVALID");
        return s;
    }

    private static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static OffsetDateTime offset(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return OffsetDateTime.parse(v.toString());
    }

    private BookingView view(Booking b) {
        return view(b, true);
    }

    private BookingView view(Booking b, boolean full) {
        Map<UUID, BookingItem> items = items(b);
        Map<UUID, Asset> assets = new HashMap<>();
        if (!items.isEmpty()) Asset.query(cs.getEm()).whereIn(Asset._id, new ArrayList<>(items.keySet())).list().forEach(a -> assets.put(a.getId(), a));
        List<ItemView> views = items.values().stream().map(i -> {
            Asset a = assets.get(i.getAssetId());
            return new ItemView(i.getAssetId(), a == null ? null : a.getCode(), a == null ? null : a.getName(), i.getRatePerDay(), i.getAmount(),
                    i.getDamageCharge(), i.getDamageNote(), i.isReturned());
        }).toList();
        List<UUID> inspectionIds = full ? inspections.forContext(CONTEXT, b.getId()).stream().map(InspectionService.InspectionView::id).toList() : List.of();
        String thirdPartyName = b.getThirdPartyId() == null ? null
                : cs.sql("SELECT name FROM third_party WHERE id = :id").param("id", b.getThirdPartyId()).scalar(String.class);
        String memberName = b.getMemberId() == null ? null : access.memberNames(List.of(b.getMemberId())).get(b.getMemberId());
        return new BookingView(b.getId(), b.getNumber(), b.getStatus(), b.getBranchId(), b.getThirdPartyId(), thirdPartyName, b.getCustomerName(),
                b.getCustomerPhone(), b.getMemberId(), memberName, b.getPurpose(), b.getStartsAt(), b.getEndsAt(), BookingRules.days(b.getStartsAt(), b.getEndsAt()), b.getCurrency(),
                b.getRentalAmount(), b.getDeposit(), b.getDamageCharges(), b.getRentalAmount().add(b.getDamageCharges()), views, inspectionIds,
                b.getConfirmedAt(), b.getCheckedOutAt(), b.getReturnedAt(), b.getCancelledAt(), b.getNote(), b.getCreatedAt(), b.getVersion());
    }

    // ---- reach and the switchers, on assets aliased a

    /** {@code where}: reach (every asset); {@code narrow}: the active branch and sector (one asset is enough). */
    record Scope(String where, String narrow, boolean narrowed, Map<String, Object> params, String bookingWhere) {
    }

    private Scope scope(UUID branchId, String sectorIn) {
        List<String> w = new ArrayList<>();
        List<String> n = new ArrayList<>();
        Map<String, Object> p = new HashMap<>();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            p.put("reach", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
            w.add("a.branch_id IN (:reach)");
        }
        SectorScope sectors = access.sectorScope();
        if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
            w.add("a.sector_code IN (:sectors)");
        }
        if (branchId != null) {
            p.put("branchPath", branches.getReachable(branchId).getPath());
            p.put("scopeOrg", CurrentUser.organisationId());
            n.add("a.branch_id IN (SELECT x.id FROM branch x WHERE x.organisation_id = :scopeOrg AND x.path <@ CAST(:branchPath AS ltree))");
        }
        String sector = sectorIn == null || sectorIn.isBlank() ? null : sectorIn.strip().toUpperCase(Locale.ROOT);
        if (sector != null) {
            access.requireSector(sector);
            p.put("sector", sector);
            n.add("a.sector_code = :sector");
        }
        return new Scope(w.isEmpty() ? "true" : String.join(" AND ", w), n.isEmpty() ? "true" : String.join(" AND ", n), !n.isEmpty(), p,
                reach.all() ? "" : " AND b.branch_id IN (:reach)");
    }

    /** A checked-out booking holds its assets against everything else until they are back. */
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
                            SELECT i.asset_id, b.id, b.number FROM booking_item i JOIN booking b ON b.id = i.booking_id
                            WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND NOT i.returned AND b.deleted_at IS NULL
                              AND b.status = 'CHECKED_OUT'""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2)));
        }
    }
}
