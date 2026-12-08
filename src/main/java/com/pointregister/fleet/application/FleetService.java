package com.pointregister.fleet.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.DamageReport;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.fleet.domain.FleetAccident;
import com.pointregister.fleet.domain.FleetDriver;
import com.pointregister.fleet.domain.FleetFuel;
import com.pointregister.fleet.domain.FleetTrip;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The Fleet and Transport pack's features, each behind its sector feature (404 {@code FEATURE_NOT_ENABLED} otherwise;
 * rows already made stay readable): drivers and their licences (DRIVERS), the fuel log (FUEL_LOG), the trip log
 * (TRIP_LOG), accident reports (ACCIDENT_REPORTS) and tracker positions (TRACKER).
 * <p>
 * A vehicle is any asset in the caller's reach; a driver belongs to a branch in reach. An odometer reading from a fill or
 * a trip is also the vehicle's meter reading ({@code odometer_km}, when its sector has that field), so plans by
 * kilometres follow the fuel and trip logs.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class FleetService {
    static final String ODOMETER = "odometer_km";
    static final String COUNTER = "fleet_accident";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final SectorFeatures features;
    private final ConditionService condition;
    private final OrgCounters counters;
    private final ObjectProvider<com.pointregister.maintenance.application.MeterReadingService> meters;
    private final ObjectProvider<com.pointregister.geo.application.GeoService> geo;
    private final ObjectProvider<com.pointregister.notification.application.NotificationService> notices;

    public FleetService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, SectorFeatures features,
                        ConditionService condition, OrgCounters counters,
                        ObjectProvider<com.pointregister.maintenance.application.MeterReadingService> meters,
                        ObjectProvider<com.pointregister.geo.application.GeoService> geo,
                        ObjectProvider<com.pointregister.notification.application.NotificationService> notices) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.features = features;
        this.condition = condition;
        this.counters = counters;
        this.meters = meters;
        this.geo = geo;
        this.notices = notices;
    }

    // ---- records in and out

    public record DriverIn(Long version, UUID membershipId, Boolean clearMember, String fullName, String phone, UUID branchId,
                           String licenceNumber, List<String> licenceClasses, LocalDate licenceExpiry, LocalDate medicalExpiry,
                           FleetDriver.Status status, String notes, Boolean clearMedicalExpiry) {
    }

    public record DriverView(UUID id, UUID membershipId, String fullName, String phone, UUID branchId, String licenceNumber,
                             List<String> licenceClasses, LocalDate licenceExpiry, FleetRules.LicenceState licenceState, LocalDate medicalExpiry,
                             FleetDriver.Status status, String notes, long version) {
    }

    public record FuelIn(UUID assetId, UUID driverId, OffsetDateTime filledAt, BigDecimal litres, BigDecimal amount, String currency,
                         BigDecimal odometerKm, Boolean fullTank, FleetFuel.FuelType fuelType, FleetFuel.Payment payment, String station,
                         String receiptNumber, String note) {
    }

    public record FuelView(UUID id, UUID assetId, String assetCode, String assetName, UUID driverId, String driverName, OffsetDateTime filledAt,
                           BigDecimal litres, BigDecimal amount, String currency, BigDecimal pricePerLitre, BigDecimal odometerKm, boolean fullTank,
                           FleetFuel.FuelType fuelType, FleetFuel.Payment payment, String station, String receiptNumber, String note,
                           String createdBy, long version) {
    }

    public record TripStart(UUID assetId, UUID driverId, String purpose, String origin, String destination, OffsetDateTime startedAt,
                            BigDecimal startOdometer, String note) {
    }

    public record TripEnd(Long version, OffsetDateTime endedAt, BigDecimal endOdometer, String note) {
    }

    public record TripView(UUID id, UUID assetId, String assetCode, String assetName, UUID driverId, String driverName, String purpose,
                           String origin, String destination, FleetTrip.Status status, OffsetDateTime startedAt, BigDecimal startOdometer,
                           OffsetDateTime endedAt, BigDecimal endOdometer, BigDecimal distanceKm, String note, long version) {
    }

    public record AccidentIn(UUID assetId, UUID driverId, OffsetDateTime occurredAt, String location, String description,
                             DamageReport.Severity severity, BigDecimal costEstimate, Boolean injuries, String injuryNote, String policeStation,
                             String policeReportNumber, String thirdPartyName, String thirdPartyVehicle, String thirdPartyInsurer,
                             String thirdPartyPhone, Boolean outOfService, List<UUID> mediaIds) {
    }

    public record AccidentChange(Long version, FleetAccident.ClaimStatus claimStatus, String claimNumber, BigDecimal claimAmount,
                                 String policeReportNumber, String injuryNote, FleetAccident.Status status, Boolean clearClaimAmount) {
    }

    public record AccidentView(UUID id, String number, UUID assetId, String assetCode, String assetName, UUID driverId, String driverName,
                               OffsetDateTime occurredAt, String location, String description, boolean injuries, String injuryNote,
                               String policeStation, String policeReportNumber, String thirdPartyName, String thirdPartyVehicle,
                               String thirdPartyInsurer, String thirdPartyPhone, UUID damageReportId, DamageReport.Severity severity,
                               BigDecimal costEstimate, String costCurrency, FleetAccident.ClaimStatus claimStatus,
                               String claimNumber, BigDecimal claimAmount, FleetAccident.Status status, String createdBy, long version) {
    }

    /** A tracker's report: the tracker ID (the vehicle's {@code tracker_id} field) and where it was. */
    public record TrackerPosition(String trackerId, BigDecimal lat, BigDecimal lng, BigDecimal accuracyM) {
    }

    public record TrackerResult(int placed, List<String> unknownTrackers) {
    }

    public record VehicleSummary(UUID assetId, String code, String name, BigDecimal litres, BigDecimal fuelCost, BigDecimal distanceKm,
                                 int trips, BigDecimal kmPerLitre, BigDecimal costPerKm, int accidents) {
    }

    public record Summary(LocalDate from, LocalDate to, String currency, BigDecimal litres, BigDecimal fuelCost, BigDecimal distanceKm, int trips,
                          int accidents, int openAccidents, List<DriverView> licencesDue, List<VehicleSummary> vehicles) {
    }

    // ---- drivers

    /** {@code GET /fleet/drivers}: in reach, narrowed to a branch (and those below), a status, a name or licence. */
    public List<DriverView> drivers(UUID branchId, FleetDriver.Status status, String q) {
        require("DRIVERS", "Drivers");
        List<UUID> within = within(branchId);
        String like = q == null || q.isBlank() ? null : q.trim().toLowerCase(Locale.ROOT);
        LocalDate today = AppTime.today();
        return FleetDriver.query(cs.getEm()).whereIsNull(FleetDriver._deletedAt).orderByAsc(FleetDriver._fullName).list().stream()
                .filter(d -> within == null || within.contains(d.getBranchId()))
                .filter(d -> status == null || d.getStatus() == status)
                .filter(d -> like == null || d.getFullName().toLowerCase(Locale.ROOT).contains(like)
                        || d.getLicenceNumber().toLowerCase(Locale.ROOT).contains(like))
                .map(d -> view(d, today)).toList();
    }

    public DriverView driver(UUID id) {
        require("DRIVERS", "Drivers");
        return view(driverInReach(id), AppTime.today());
    }

    /**
     * {@code POST /fleet/drivers}. 400 {@code NAME_REQUIRED}, {@code BRANCH_REQUIRED}, {@code LICENCE_REQUIRED},
     * {@code LICENCE_CLASS_INVALID}, {@code EXPIRY_REQUIRED}; 404 {@code BRANCH_NOT_FOUND}, {@code MEMBER_NOT_FOUND}; 409
     * {@code LICENCE_TAKEN}, {@code MEMBER_IS_DRIVER}.
     */
    @Transactional
    public DriverView createDriver(DriverIn in) {
        require("DRIVERS", "Drivers");
        FleetDriver d = new FleetDriver();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(CurrentUser.organisationId());
        applyDriver(d, in, true);
        cs.save(d);
        cs.flush();
        return view(d, AppTime.today());
    }

    /** {@code PATCH /fleet/drivers/{id}}: as create; a new licence expiry is reminded about afresh. 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public DriverView updateDriver(UUID id, DriverIn in) {
        FleetDriver d = driverInReach(id);
        lock(d, in == null ? null : in.version());
        applyDriver(d, in, false);
        cs.save(d);
        cs.flush();
        return view(d, AppTime.today());
    }

    private void applyDriver(FleetDriver d, DriverIn in, boolean create) {
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the driver.", "NAME_REQUIRED");
        if (create || in.fullName() != null) d.setFullName(FleetRules.required(in.fullName(), 160, "NAME_REQUIRED", "Give the driver's name."));
        if (in.phone() != null) d.setPhone(FleetRules.text(in.phone(), 30, "PHONE_INVALID"));
        if (create || in.branchId() != null) {
            if (in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the driver's branch.", "BRANCH_REQUIRED");
            d.setBranchId(branches.getReachable(in.branchId()).getId());
        }
        if (create || in.licenceNumber() != null) {
            String n = FleetRules.required(in.licenceNumber(), 40, "LICENCE_REQUIRED", "Give the licence number.");
            boolean taken = FleetDriver.query(cs.getEm()).whereIsNull(FleetDriver._deletedAt).list().stream()
                    .anyMatch(x -> !x.getId().equals(d.getId()) && x.getLicenceNumber().equalsIgnoreCase(n));
            if (taken) throw new ApiError(HttpStatus.CONFLICT, "Another driver has this licence number.", "LICENCE_TAKEN");
            d.setLicenceNumber(n);
        }
        if (in.licenceClasses() != null) d.setLicenceClasses(new ArrayList<>(FleetRules.classes(in.licenceClasses())));
        if (create || in.licenceExpiry() != null) {
            if (in.licenceExpiry() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the licence's expiry date.", "EXPIRY_REQUIRED");
            if (!in.licenceExpiry().equals(d.getLicenceExpiry())) d.setLicenceAlertedFor(null);
            d.setLicenceExpiry(in.licenceExpiry());
        }
        if (Boolean.TRUE.equals(in.clearMedicalExpiry())) d.setMedicalExpiry(null);
        else if (in.medicalExpiry() != null) d.setMedicalExpiry(in.medicalExpiry());
        if (in.status() != null) d.setStatus(in.status());
        if (in.notes() != null) d.setNotes(FleetRules.text(in.notes(), 1000, "NOTES_TOO_LONG"));
        if (Boolean.TRUE.equals(in.clearMember())) {
            d.setMembershipId(null);
        } else if (in.membershipId() != null) {
            Long member = cs.sql("SELECT count(*) AS n FROM membership WHERE id = :id AND deleted_at IS NULL AND NOT service").param("id", in.membershipId())
                    .scalar(Long.class);
            if (member == null || member == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
            boolean taken = FleetDriver.query(cs.getEm()).where(FleetDriver._membershipId, in.membershipId()).andWhereIsNull(FleetDriver._deletedAt)
                    .list().stream().anyMatch(x -> !x.getId().equals(d.getId()));
            if (taken) throw new ApiError(HttpStatus.CONFLICT, "This member is a driver already.", "MEMBER_IS_DRIVER");
            d.setMembershipId(in.membershipId());
        }
    }

    // ---- the fuel log

    /** {@code GET /fleet/fuel}: newest first; a vehicle, a period, a branch (and those below). */
    public PagedResult<FuelView> fuel(UUID assetId, UUID driverId, LocalDate from, LocalDate to, UUID branchId, String sector, Pageable pageable) {
        require("FUEL_LOG", "Fuel log");
        Map<String, Object> p = new HashMap<>();
        String where = assetWhere("f", assetId, branchId, sector, p) + period("f.filled_at", from, to, p);
        if (driverId != null) {
            where += " AND f.driver_id = :driver";
            p.put("driver", driverId);
        }
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql("SELECT f.id AS id FROM fleet_fuel f JOIN asset a ON a.id = f.asset_id WHERE f.deleted_at IS NULL"
                + where + " ORDER BY f.filled_at DESC, f.id").params(p), pageable, r -> (UUID) r.get(0));
        return Pagination.withContent(ids, fuelViews(byIds(FleetFuel.class, ids.pageResult())));
    }

    /**
     * {@code POST /fleet/fuel}. 400 {@code LITRES_INVALID}, {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE},
     * {@code CURRENCY_INVALID}; 404 {@code ASSET_NOT_FOUND}, {@code DRIVER_NOT_FOUND}; 409 {@code ODOMETER_BACKWARDS},
     * {@code ASSET_DISPOSED}.
     */
    @Transactional
    public FuelView logFuel(FuelIn in) {
        require("FUEL_LOG", "Fuel log");
        AssetLedger.AssetRef a = vehicle(in.assetId());
        FleetFuel f = new FleetFuel();
        f.setId(JavaUtils.genId());
        f.setOrganisationId(CurrentUser.organisationId());
        f.setAssetId(a.id());
        f.setDriverId(in.driverId() == null ? null : driverInReach(in.driverId()).getId());
        f.setFilledAt(when(in.filledAt()));
        f.setLitres(FleetRules.positive(in.litres(), "LITRES_INVALID", "Give the litres filled."));
        BigDecimal amount = in.amount() == null ? null : FleetRules.notNegative(in.amount(), "AMOUNT_INVALID");
        if (amount == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount paid.", "AMOUNT_INVALID");
        f.setAmount(amount.setScale(2, RoundingMode.HALF_UP));
        f.setCurrency(currency(in.currency()));
        BigDecimal odometer = FleetRules.notNegative(in.odometerKm(), "ODOMETER_INVALID");
        FleetRules.requireForward(odometer, lastOdometer(a.id(), f.getFilledAt()));
        f.setOdometerKm(odometer);
        f.setFullTank(in.fullTank() == null || in.fullTank());
        f.setFuelType(in.fuelType());
        f.setPayment(in.payment());
        f.setStation(FleetRules.text(in.station(), 120, "TEXT_TOO_LONG"));
        f.setReceiptNumber(FleetRules.text(in.receiptNumber(), 60, "TEXT_TOO_LONG"));
        f.setNote(FleetRules.text(in.note(), 500, "TEXT_TOO_LONG"));
        cs.save(f);
        cs.flush();
        odometerReading(a, odometer, f.getFilledAt());
        return fuelViews(List.of(f)).getFirst();
    }

    // ---- the trip log

    /** {@code GET /fleet/trips}: newest first; a vehicle, a driver, a status, a period, a branch (and those below). */
    public PagedResult<TripView> trips(UUID assetId, UUID driverId, FleetTrip.Status status, LocalDate from, LocalDate to, UUID branchId,
                                      String sector, Pageable pageable) {
        require("TRIP_LOG", "Trip log");
        Map<String, Object> p = new HashMap<>();
        StringBuilder where = new StringBuilder(assetWhere("t", assetId, branchId, sector, p)).append(period("t.started_at", from, to, p));
        if (driverId != null) {
            where.append(" AND t.driver_id = :driver");
            p.put("driver", driverId);
        }
        if (status != null) {
            where.append(" AND t.status = :status");
            p.put("status", status.name());
        }
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql("SELECT t.id AS id FROM fleet_trip t JOIN asset a ON a.id = t.asset_id WHERE t.deleted_at IS NULL"
                + where + " ORDER BY t.started_at DESC, t.id").params(p), pageable, r -> (UUID) r.get(0));
        return Pagination.withContent(ids, tripViews(byIds(FleetTrip.class, ids.pageResult())));
    }

    public TripView trip(UUID id) {
        require("TRIP_LOG", "Trip log");
        return tripViews(List.of(tripInReach(id))).getFirst();
    }

    /**
     * {@code POST /fleet/trips}: the vehicle goes out. 400 {@code PURPOSE_REQUIRED}, {@code DATE_IN_FUTURE}; 404
     * {@code ASSET_NOT_FOUND}, {@code DRIVER_NOT_FOUND}; 409 {@code TRIP_OPEN} (the vehicle or the driver is out already),
     * {@code DRIVER_INACTIVE}, {@code LICENCE_EXPIRED}, {@code ODOMETER_BACKWARDS}, {@code ASSET_DISPOSED}.
     */
    @Transactional
    public TripView startTrip(TripStart in) {
        require("TRIP_LOG", "Trip log");
        AssetLedger.AssetRef a = vehicle(in.assetId());
        // one trip at a time: the vehicle's row is locked, so two starts at once see each other
        ledger.lockCurrent(a.id());
        FleetDriver driver = in.driverId() == null ? null : driverInReach(in.driverId());
        OffsetDateTime start = when(in.startedAt());
        if (driver != null) {
            if (driver.getStatus() != FleetDriver.Status.ACTIVE) {
                throw new ApiError(HttpStatus.CONFLICT, "This driver is not active.", "DRIVER_INACTIVE");
            }
            if (FleetRules.licence(driver.getLicenceExpiry(), start.atZoneSameInstant(AppTime.ZONE).toLocalDate()) == FleetRules.LicenceState.EXPIRED) {
                throw new ApiError(HttpStatus.CONFLICT, "This driver's licence has expired.", "LICENCE_EXPIRED");
            }
        }
        boolean open = FleetTrip.query(cs.getEm()).where(FleetTrip._status, FleetTrip.Status.OPEN).andWhereIsNull(FleetTrip._deletedAt).list()
                .stream().anyMatch(t -> t.getAssetId().equals(a.id()) || (driver != null && driver.getId().equals(t.getDriverId())));
        if (open) throw new ApiError(HttpStatus.CONFLICT, "The vehicle or the driver is on a trip already: end it first.", "TRIP_OPEN");
        BigDecimal odometer = FleetRules.notNegative(in.startOdometer(), "ODOMETER_INVALID");
        FleetRules.requireForward(odometer, lastOdometer(a.id(), start));
        FleetTrip t = new FleetTrip();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(CurrentUser.organisationId());
        t.setAssetId(a.id());
        t.setDriverId(driver == null ? null : driver.getId());
        t.setPurpose(FleetRules.required(in.purpose(), 300, "PURPOSE_REQUIRED", "Say what the trip is for."));
        t.setOrigin(FleetRules.text(in.origin(), 200, "TEXT_TOO_LONG"));
        t.setDestination(FleetRules.text(in.destination(), 200, "TEXT_TOO_LONG"));
        t.setStatus(FleetTrip.Status.OPEN);
        t.setStartedAt(start);
        t.setStartOdometer(odometer);
        t.setNote(FleetRules.text(in.note(), 500, "TEXT_TOO_LONG"));
        cs.save(t);
        cs.flush();
        odometerReading(a, odometer, start);
        return tripViews(List.of(t)).getFirst();
    }

    /**
     * {@code POST /fleet/trips/{id}/end}: back, with the end odometer (the distance follows). 400
     * {@code END_BEFORE_START}; 409 {@code TRIP_NOT_OPEN}, {@code ODOMETER_BACKWARDS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public TripView endTrip(UUID id, TripEnd in) {
        FleetTrip t = tripInReach(id);
        lock(t, in == null ? null : in.version());
        if (t.getStatus() != FleetTrip.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This trip has ended.", "TRIP_NOT_OPEN");
        OffsetDateTime end = when(in.endedAt());
        if (end.isBefore(t.getStartedAt())) throw new ApiError(HttpStatus.BAD_REQUEST, "The trip ends after it starts.", "END_BEFORE_START");
        BigDecimal odometer = FleetRules.notNegative(in.endOdometer(), "ODOMETER_INVALID");
        FleetRules.requireForward(odometer, t.getStartOdometer());
        t.setStatus(FleetTrip.Status.CLOSED);
        t.setEndedAt(end);
        t.setEndOdometer(odometer);
        t.setDistanceKm(FleetRules.distance(t.getStartOdometer(), odometer));
        if (in.note() != null) t.setNote(FleetRules.text(in.note(), 500, "TEXT_TOO_LONG"));
        cs.save(t);
        cs.flush();
        odometerReading(ledger.find(t.getAssetId()), odometer, end);
        return tripViews(List.of(t)).getFirst();
    }

    /** {@code POST /fleet/trips/{id}/cancel}: an open trip that did not happen. 409 {@code TRIP_NOT_OPEN}, {@code VERSION_CONFLICT}. */
    @Transactional
    public TripView cancelTrip(UUID id, TripEnd in) {
        FleetTrip t = tripInReach(id);
        lock(t, in == null ? null : in.version());
        if (t.getStatus() != FleetTrip.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This trip has ended.", "TRIP_NOT_OPEN");
        t.setStatus(FleetTrip.Status.CANCELLED);
        if (in != null && in.note() != null) t.setNote(FleetRules.text(in.note(), 500, "TEXT_TOO_LONG"));
        cs.save(t);
        cs.flush();
        return tripViews(List.of(t)).getFirst();
    }

    // ---- accidents

    /** {@code GET /fleet/accidents}: newest first; a vehicle, a status, a period, a branch (and those below). */
    public PagedResult<AccidentView> accidents(UUID assetId, UUID driverId, FleetAccident.Status status, LocalDate from, LocalDate to,
                                              UUID branchId, String sector, Pageable pageable) {
        require("ACCIDENT_REPORTS", "Accident reports");
        Map<String, Object> p = new HashMap<>();
        StringBuilder where = new StringBuilder(assetWhere("x", assetId, branchId, sector, p)).append(period("x.occurred_at", from, to, p));
        if (driverId != null) {
            where.append(" AND x.driver_id = :driver");
            p.put("driver", driverId);
        }
        if (status != null) {
            where.append(" AND x.status = :status");
            p.put("status", status.name());
        }
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql("SELECT x.id AS id FROM fleet_accident x JOIN asset a ON a.id = x.asset_id "
                + "WHERE x.deleted_at IS NULL" + where + " ORDER BY x.occurred_at DESC, x.id").params(p), pageable, r -> (UUID) r.get(0));
        return Pagination.withContent(ids, accidentViews(byIds(FleetAccident.class, ids.pageResult())));
    }

    public AccidentView accident(UUID id) {
        require("ACCIDENT_REPORTS", "Accident reports");
        return accidentViews(List.of(accidentInReach(id))).getFirst();
    }

    /**
     * {@code POST /fleet/accidents}: the accident, and a damage report on the vehicle (cause ACCIDENT; out of service when
     * asked). Fleet managers of the branch are told. 400 {@code LOCATION_REQUIRED}, {@code DESCRIPTION_REQUIRED},
     * {@code SEVERITY_REQUIRED}, {@code DATE_IN_FUTURE}; 404 {@code ASSET_NOT_FOUND}, {@code DRIVER_NOT_FOUND}; then the
     * damage report's checks (its evidence rules).
     */
    @Transactional
    public AccidentView reportAccident(AccidentIn in) {
        require("ACCIDENT_REPORTS", "Accident reports");
        AssetLedger.AssetRef a = vehicle(in.assetId());
        FleetDriver driver = in.driverId() == null ? null : driverInReach(in.driverId());
        String location = FleetRules.required(in.location(), 300, "LOCATION_REQUIRED", "Say where it happened.");
        String description = FleetRules.required(in.description(), 1500, "DESCRIPTION_REQUIRED", "Say what happened.");
        if (in.severity() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say how bad the damage is.", "SEVERITY_REQUIRED");
        OffsetDateTime at = when(in.occurredAt());
        ConditionService.DamageView damage = condition.reportDamage(a.id(), new ConditionService.NewDamage(a.version(),
                at.atZoneSameInstant(AppTime.ZONE).toLocalDate(), DamageReport.Cause.ACCIDENT, in.severity(),
                "Accident at " + location + ": " + description, in.costEstimate(), null, driver == null ? null : driver.getMembershipId(),
                driver == null || driver.getMembershipId() != null ? null : driver.getFullName(), FleetRules.text(in.policeReportNumber(), 60, "TEXT_TOO_LONG"),
                null, Boolean.TRUE.equals(in.outOfService()) ? Asset.Status.UNDER_REPAIR : null, in.mediaIds() == null ? List.of() : in.mediaIds(), true));
        FleetAccident x = new FleetAccident();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setNumber(FleetRules.accidentNumber(AppTime.today().getYear(), counters.next(CurrentUser.organisationId(), COUNTER + "-" + AppTime.today().getYear())));
        x.setAssetId(a.id());
        x.setDriverId(driver == null ? null : driver.getId());
        x.setOccurredAt(at);
        x.setLocation(location);
        x.setDescription(description);
        x.setInjuries(Boolean.TRUE.equals(in.injuries()));
        x.setInjuryNote(FleetRules.text(in.injuryNote(), 1000, "TEXT_TOO_LONG"));
        x.setPoliceStation(FleetRules.text(in.policeStation(), 120, "TEXT_TOO_LONG"));
        x.setPoliceReportNumber(FleetRules.text(in.policeReportNumber(), 60, "TEXT_TOO_LONG"));
        x.setThirdPartyName(FleetRules.text(in.thirdPartyName(), 160, "TEXT_TOO_LONG"));
        x.setThirdPartyVehicle(FleetRules.text(in.thirdPartyVehicle(), 30, "TEXT_TOO_LONG"));
        x.setThirdPartyInsurer(FleetRules.text(in.thirdPartyInsurer(), 120, "TEXT_TOO_LONG"));
        x.setThirdPartyPhone(FleetRules.text(in.thirdPartyPhone(), 30, "TEXT_TOO_LONG"));
        x.setDamageReportId(damage.id());
        cs.save(x);
        cs.flush();
        tell(x, a);
        return accidentViews(List.of(x)).getFirst();
    }

    /**
     * {@code PATCH /fleet/accidents/{id}}: the claim as it goes (FILED, APPROVED, SETTLED, REJECTED), the police report
     * number, closing. 409 {@code VERSION_CONFLICT}; 400 {@code AMOUNT_INVALID}.
     */
    @Transactional
    public AccidentView updateAccident(UUID id, AccidentChange in) {
        FleetAccident x = accidentInReach(id);
        lock(x, in == null ? null : in.version());
        if (in.claimStatus() != null) x.setClaimStatus(in.claimStatus());
        if (in.claimNumber() != null) x.setClaimNumber(FleetRules.text(in.claimNumber(), 60, "TEXT_TOO_LONG"));
        if (Boolean.TRUE.equals(in.clearClaimAmount())) x.setClaimAmount(null);
        else if (in.claimAmount() != null) x.setClaimAmount(FleetRules.notNegative(in.claimAmount(), "AMOUNT_INVALID").setScale(2, RoundingMode.HALF_UP));
        if (in.policeReportNumber() != null) x.setPoliceReportNumber(FleetRules.text(in.policeReportNumber(), 60, "TEXT_TOO_LONG"));
        if (in.injuryNote() != null) x.setInjuryNote(FleetRules.text(in.injuryNote(), 1000, "TEXT_TOO_LONG"));
        if (in.status() != null) x.setStatus(in.status());
        cs.save(x);
        cs.flush();
        return accidentViews(List.of(x)).getFirst();
    }

    // ---- trackers

    /**
     * {@code POST /fleet/tracker-positions}: positions from the tracker provider's export, each matched to the vehicle whose
     * {@code tracker_id} field holds the tracker's ID (in reach). Unknown trackers are listed back. 400
     * {@code POSITIONS_REQUIRED}, {@code TOO_MANY_POSITIONS}, then the map's checks of each point.
     */
    @Transactional
    public TrackerResult trackerPositions(List<TrackerPosition> in) {
        require("TRACKER", "Trackers");
        if (in == null || in.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send at least one position.", "POSITIONS_REQUIRED");
        if (in.size() > 500) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 500 positions at once.", "TOO_MANY_POSITIONS");
        var map = geo.getIfAvailable();
        if (map == null) throw new ApiError(HttpStatus.NOT_FOUND, "The map is not available.", "FEATURE_NOT_ENABLED");
        Map<String, UUID> byTracker = new HashMap<>();
        cs.sql("""
                        SELECT upper(attributes ->> 'tracker_id') AS tracker, id FROM asset
                        WHERE deleted_at IS NULL AND attributes ->> 'tracker_id' IS NOT NULL""")
                .list(r -> byTracker.put(r.getString(0), (UUID) r.get(1)));
        int placed = 0;
        List<String> unknown = new ArrayList<>();
        for (TrackerPosition p : in) {
            String key = p.trackerId() == null ? "" : p.trackerId().trim().toUpperCase(Locale.ROOT);
            UUID asset = byTracker.get(key);
            if (asset == null || !inReach(asset)) {
                if (!unknown.contains(p.trackerId())) unknown.add(p.trackerId());
                continue;
            }
            map.seen(asset, p.lat(), p.lng(), p.accuracyM(), com.pointregister.geo.domain.AssetPosition.Source.IMPORT);
            placed++;
        }
        return new TrackerResult(placed, unknown);
    }

    // ---- the summary

    /** {@code GET /fleet/summary}: fuel, distance, trips and accidents per vehicle over a period (a month back by default). */
    public Summary summary(LocalDate from, LocalDate to, UUID branchId, String sector) {
        if (!features.enabled("FUEL_LOG") && !features.enabled("TRIP_LOG") && !features.enabled("ACCIDENT_REPORTS")) {
            require("FUEL_LOG", "Fleet summary");
        }
        LocalDate end = to == null ? AppTime.today() : to;
        LocalDate start = from == null ? end.minusMonths(1) : from;
        Map<String, Object> p = new HashMap<>();
        String where = assetWhere("x", null, branchId, sector, p);
        p.put("from", start.atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        p.put("to", end.plusDays(1).atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        Map<UUID, BigDecimal[]> fuel = new HashMap<>();
        cs.sql("SELECT x.asset_id AS asset, sum(x.litres) AS litres, sum(x.amount) AS amount FROM fleet_fuel x JOIN asset a ON a.id = x.asset_id "
                        + "WHERE x.deleted_at IS NULL AND x.filled_at >= :from AND x.filled_at < :to" + where + " GROUP BY x.asset_id")
                .params(p).list(r -> fuel.put((UUID) r.get(0), new BigDecimal[]{(BigDecimal) r.get(1), (BigDecimal) r.get(2)}));
        Map<UUID, Object[]> trips = new HashMap<>();
        cs.sql("SELECT x.asset_id AS asset, count(*) AS trips, coalesce(sum(x.distance_km), 0) AS km FROM fleet_trip x JOIN asset a ON a.id = x.asset_id "
                        + "WHERE x.deleted_at IS NULL AND x.status = 'CLOSED' AND x.started_at >= :from AND x.started_at < :to" + where
                        + " GROUP BY x.asset_id")
                .params(p).list(r -> trips.put((UUID) r.get(0), new Object[]{((Number) r.get(1)).intValue(), r.get(2)}));
        Map<UUID, Integer> accidents = new HashMap<>();
        cs.sql("SELECT x.asset_id AS asset, count(*) AS n FROM fleet_accident x JOIN asset a ON a.id = x.asset_id "
                        + "WHERE x.deleted_at IS NULL AND x.occurred_at >= :from AND x.occurred_at < :to" + where + " GROUP BY x.asset_id")
                .params(p).list(r -> accidents.put((UUID) r.get(0), ((Number) r.get(1)).intValue()));
        Set<UUID> assets = new TreeSet<>();
        assets.addAll(fuel.keySet());
        assets.addAll(trips.keySet());
        assets.addAll(accidents.keySet());
        Map<UUID, AssetLedger.AssetRef> refs = new HashMap<>();
        if (!assets.isEmpty()) ledger.reachable(assets).forEach(r -> refs.put(r.id(), r));
        List<VehicleSummary> vehicles = new ArrayList<>();
        BigDecimal litres = BigDecimal.ZERO, cost = BigDecimal.ZERO, km = BigDecimal.ZERO;
        int tripCount = 0, accidentCount = 0;
        for (UUID id : assets) {
            AssetLedger.AssetRef r = refs.get(id);
            if (r == null) continue;
            BigDecimal[] f = fuel.getOrDefault(id, new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
            Object[] t = trips.getOrDefault(id, new Object[]{0, BigDecimal.ZERO});
            BigDecimal distance = (BigDecimal) t[1];
            List<FleetRules.Fill> fills = FleetFuel.query(cs.getEm()).where(FleetFuel._assetId, id).andWhereIsNull(FleetFuel._deletedAt)
                    .orderByAsc(FleetFuel._filledAt).list().stream()
                    .filter(x -> !x.getFilledAt().isBefore((OffsetDateTime) p.get("from")) && x.getFilledAt().isBefore((OffsetDateTime) p.get("to")))
                    .map(x -> new FleetRules.Fill(x.getOdometerKm(), x.getLitres(), x.isFullTank())).toList();
            BigDecimal perKm = distance.signum() > 0 ? f[1].divide(distance, 2, RoundingMode.HALF_UP) : null;
            int n = accidents.getOrDefault(id, 0);
            vehicles.add(new VehicleSummary(id, r.code(), r.name(), f[0], f[1], distance, (int) t[0], FleetRules.kmPerLitre(fills), perKm, n));
            litres = litres.add(f[0]);
            cost = cost.add(f[1]);
            km = km.add(distance);
            tripCount += (int) t[0];
            accidentCount += n;
        }
        vehicles.sort(Comparator.comparing(VehicleSummary::fuelCost).reversed());
        long open = !features.enabled("ACCIDENT_REPORTS") ? 0
                : accidents(null, null, FleetAccident.Status.OPEN, null, null, branchId, sector, org.springframework.data.domain.PageRequest.of(0, 1)).count();
        List<DriverView> due = !features.enabled("DRIVERS") ? List.of() : drivers(branchId, FleetDriver.Status.ACTIVE, null).stream()
                .filter(d -> d.licenceState() != FleetRules.LicenceState.VALID).toList();
        String currency = cs.sql("SELECT x.currency AS currency, count(*) AS n FROM fleet_fuel x JOIN asset a ON a.id = x.asset_id "
                        + "WHERE x.deleted_at IS NULL AND x.filled_at >= :from AND x.filled_at < :to" + where + " GROUP BY x.currency ORDER BY n DESC, x.currency LIMIT 1")
                .params(p).list(r -> r.getString(0)).stream().findFirst().orElse("GHS");
        return new Summary(start, end, currency, litres, cost, km, tripCount, accidentCount, (int) open, due, vehicles);
    }

    // ---- helpers

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    /** A vehicle in reach and on the register. */
    private AssetLedger.AssetRef vehicle(UUID assetId) {
        if (assetId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the vehicle.", "ASSET_REQUIRED");
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, "This vehicle has left the register.", "ASSET_DISPOSED");
        }
        return a;
    }

    private boolean inReach(UUID assetId) {
        try {
            ledger.reachable(assetId);
            return true;
        } catch (ApiError e) {
            return false;
        }
    }

    private FleetDriver driverInReach(UUID id) {
        FleetDriver d = id == null ? null : FleetDriver.query(cs.getEm()).where(FleetDriver._id, id).andWhereIsNull(FleetDriver._deletedAt).execute();
        List<UUID> reach = within(null);
        if (d == null || (reach != null && !reach.contains(d.getBranchId()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Driver not found", "DRIVER_NOT_FOUND");
        }
        return d;
    }

    private FleetTrip tripInReach(UUID id) {
        FleetTrip t = id == null ? null : FleetTrip.query(cs.getEm()).where(FleetTrip._id, id).andWhereIsNull(FleetTrip._deletedAt).execute();
        if (t == null || !inReach(t.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Trip not found", "TRIP_NOT_FOUND");
        return t;
    }

    private FleetAccident accidentInReach(UUID id) {
        FleetAccident x = id == null ? null : FleetAccident.query(cs.getEm()).where(FleetAccident._id, id).andWhereIsNull(FleetAccident._deletedAt).execute();
        if (x == null || !inReach(x.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Accident not found", "ACCIDENT_NOT_FOUND");
        return x;
    }

    /** Locks the row and checks the version the caller read: 400 {@code VERSION_REQUIRED}, 409 {@code VERSION_CONFLICT}. */
    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    /** The branches in reach, narrowed to a branch and those below it; null for every branch. */
    private List<UUID> within(UUID branchId) {
        BranchScope scope = access.scope();
        List<UUID> reach = scope.all() ? null : branches.reachableIds(scope);
        if (branchId == null) return reach;
        String path = branches.getReachable(branchId).getPath();
        List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
        return reach == null ? subtree : subtree.stream().filter(reach::contains).toList();
    }

    /** The asset filter of a list: the vehicle, the branches in reach (narrowed to a branch), the sectors in reach. */
    private String assetWhere(String alias, UUID assetId, UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        if (assetId != null) {
            w.append(" AND ").append(alias).append(".asset_id = :asset");
            p.put("asset", assetId);
        }
        List<UUID> within = within(branchId);
        if (within != null) {
            if (within.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.sector_code IN (:sectors)");
            p.put("sectors", List.copyOf(sectors.codes()));
        }
        if (sector != null && !sector.isBlank()) {
            access.requireSector(sector);
            w.append(" AND a.sector_code = :sector");
            p.put("sector", sector);
        }
        return w.toString();
    }

    private static String period(String column, LocalDate from, LocalDate to, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        if (from != null) {
            w.append(" AND ").append(column).append(" >= :from");
            p.put("from", from.atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        }
        if (to != null) {
            w.append(" AND ").append(column).append(" < :to");
            p.put("to", to.plusDays(1).atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        }
        return w.toString();
    }

    private static OffsetDateTime when(OffsetDateTime at) {
        OffsetDateTime now = AppTime.now();
        if (at == null) return now;
        if (at.isAfter(now.plusMinutes(5))) throw new ApiError(HttpStatus.BAD_REQUEST, "The time cannot be in the future.", "DATE_IN_FUTURE");
        return at;
    }

    private static String currency(String c) {
        if (c == null || c.isBlank()) return "GHS";
        String k = c.trim().toUpperCase(Locale.ROOT);
        if (!k.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is three letters, like GHS.", "CURRENCY_INVALID");
        return k;
    }

    /** The vehicle's last odometer reading before {@code at}: from its fills, trips and meter readings. */
    private BigDecimal lastOdometer(UUID assetId, OffsetDateTime at) {
        return cs.sql("""
                        SELECT max(v) AS v FROM (
                            SELECT odometer_km AS v FROM fleet_fuel WHERE asset_id = :a AND deleted_at IS NULL AND filled_at <= :at
                            UNION ALL SELECT start_odometer FROM fleet_trip WHERE asset_id = :a AND deleted_at IS NULL AND started_at <= :at
                            UNION ALL SELECT end_odometer FROM fleet_trip WHERE asset_id = :a AND deleted_at IS NULL AND ended_at <= :at
                            UNION ALL SELECT value FROM meter_reading WHERE asset_id = :a AND field_key = :key AND deleted_at IS NULL AND read_at <= :at
                        ) r""")
                .param("a", assetId).param("at", at).param("key", ODOMETER).scalar(BigDecimal.class);
    }

    /**
     * The reading as the vehicle's meter reading too (the plans by kilometres follow it), when its sector has the
     * {@code odometer_km} field and the reading is the latest; otherwise the fleet log keeps it alone.
     */
    private void odometerReading(AssetLedger.AssetRef a, BigDecimal value, OffsetDateTime at) {
        var service = meters.getIfAvailable();
        if (value == null || service == null) return;
        Long field = cs.sql("""
                        SELECT count(*) AS n FROM field_definition WHERE sector_code = :sector AND field_key = :key
                        AND field_type IN ('INTEGER', 'DECIMAL') AND deleted_at IS NULL""")
                .param("sector", a.sectorCode()).param("key", ODOMETER).scalar(Long.class);
        if (field == null || field == 0) return;
        Object[] last = cs.sql("""
                        SELECT value AS v, read_at AS at FROM meter_reading WHERE asset_id = :a AND field_key = :key AND deleted_at IS NULL
                        ORDER BY read_at DESC LIMIT 1""")
                .param("a", a.id()).param("key", ODOMETER)
                .list(r -> new Object[]{r.get(0), r.get(1)}).stream().findFirst().orElse(null);
        if (last != null && (((BigDecimal) last[0]).compareTo(value) > 0 || !at.isAfter(toOffset(last[1])))) return;
        service.add(a.id(), new com.pointregister.maintenance.application.MeterReadingService.ReadingIn(ODOMETER, value, at, false, null,
                com.pointregister.maintenance.domain.MeterReading.Source.WEB));
    }

    private static OffsetDateTime toOffset(Object o) {
        if (o instanceof OffsetDateTime t) return t;
        if (o instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        if (o instanceof java.sql.Timestamp ts) return ts.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return OffsetDateTime.parse(String.valueOf(o));
    }

    /** The fleet managers of the vehicle's branch are told of the accident. */
    private void tell(FleetAccident x, AssetLedger.AssetRef a) {
        var service = notices.getIfAvailable();
        if (service == null) return;
        List<UUID> to = access.recipients(x.getOrganisationId(), "FLEET_MANAGE", List.of(a.branchId()), List.of(a.sectorCode()), List.of())
                .stream().map(AccessService.Recipient::membershipId).toList();
        String what = a.code() == null ? a.name() : a.name() + " (" + a.code() + ")";
        service.publish(com.pointregister.notification.application.NotificationService.Event.of("FLEET_ACCIDENT", x.getOrganisationId(), to,
                        "Accident " + x.getNumber() + ": " + what,
                        what + " was in an accident at " + x.getLocation() + (x.isInjuries() ? ", with injuries" : "") + ". " + x.getDescription())
                .about("fleet_accident", x.getId(), "/fleet/accidents/" + x.getId()).branch(a.branchId()));
    }

    private <T extends com.pointregister.entities.BaseModel> List<T> byIds(Class<T> type, List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        Map<UUID, T> byId = new HashMap<>();
        for (T row : new com.pointregister.factory.QueryBuilder<>(cs.getEm(), type).whereIn(com.pointregister.entities.BaseModel._id, ids).list()) {
            byId.put(row.getId(), row);
        }
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    private Map<UUID, String> driverNames(Collection<UUID> ids) {
        Map<UUID, String> out = new HashMap<>();
        List<UUID> list = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (list.isEmpty()) return out;
        FleetDriver.query(cs.getEm()).whereIn(FleetDriver._id, list).list().forEach(d -> out.put(d.getId(), d.getFullName()));
        return out;
    }

    private Map<UUID, AssetLedger.AssetRef> assets(Collection<UUID> ids) {
        Map<UUID, AssetLedger.AssetRef> out = new HashMap<>();
        for (UUID id : ids.stream().distinct().toList()) {
            try {
                out.put(id, ledger.find(id));
            } catch (ApiError e) {
                // gone: shown without its name
            }
        }
        return out;
    }

    private static DriverView view(FleetDriver d, LocalDate today) {
        return new DriverView(d.getId(), d.getMembershipId(), d.getFullName(), d.getPhone(), d.getBranchId(), d.getLicenceNumber(),
                List.copyOf(d.getLicenceClasses()), d.getLicenceExpiry(), FleetRules.licence(d.getLicenceExpiry(), today), d.getMedicalExpiry(),
                d.getStatus(), d.getNotes(), d.getVersion());
    }

    private List<FuelView> fuelViews(List<FleetFuel> rows) {
        Map<UUID, AssetLedger.AssetRef> a = assets(rows.stream().map(FleetFuel::getAssetId).toList());
        Map<UUID, String> drivers = driverNames(rows.stream().map(FleetFuel::getDriverId).toList());
        return rows.stream().map(f -> {
            AssetLedger.AssetRef r = a.get(f.getAssetId());
            BigDecimal price = f.getLitres().signum() > 0 ? f.getAmount().divide(f.getLitres(), 2, RoundingMode.HALF_UP) : null;
            return new FuelView(f.getId(), f.getAssetId(), r == null ? null : r.code(), r == null ? null : r.name(), f.getDriverId(),
                    drivers.get(f.getDriverId()), f.getFilledAt(), f.getLitres(), f.getAmount(), f.getCurrency(), price, f.getOdometerKm(),
                    f.isFullTank(), f.getFuelType(), f.getPayment(), f.getStation(), f.getReceiptNumber(), f.getNote(), f.getCreatedBy(), f.getVersion());
        }).toList();
    }

    private List<TripView> tripViews(List<FleetTrip> rows) {
        Map<UUID, AssetLedger.AssetRef> a = assets(rows.stream().map(FleetTrip::getAssetId).toList());
        Map<UUID, String> drivers = driverNames(rows.stream().map(FleetTrip::getDriverId).toList());
        return rows.stream().map(t -> {
            AssetLedger.AssetRef r = a.get(t.getAssetId());
            return new TripView(t.getId(), t.getAssetId(), r == null ? null : r.code(), r == null ? null : r.name(), t.getDriverId(),
                    drivers.get(t.getDriverId()), t.getPurpose(), t.getOrigin(), t.getDestination(), t.getStatus(), t.getStartedAt(),
                    t.getStartOdometer(), t.getEndedAt(), t.getEndOdometer(), t.getDistanceKm(), t.getNote(), t.getVersion());
        }).toList();
    }

    private List<AccidentView> accidentViews(List<FleetAccident> rows) {
        Map<UUID, AssetLedger.AssetRef> a = assets(rows.stream().map(FleetAccident::getAssetId).toList());
        Map<UUID, String> drivers = driverNames(rows.stream().map(FleetAccident::getDriverId).toList());
        List<UUID> reportIds = rows.stream().map(FleetAccident::getDamageReportId).filter(java.util.Objects::nonNull).toList();
        Map<UUID, DamageReport> damage = new HashMap<>();
        if (!reportIds.isEmpty()) {
            DamageReport.query(cs.getEm()).whereIn(DamageReport._id, reportIds).list().forEach(d -> damage.put(d.getId(), d));
        }
        return rows.stream().map(x -> {
            AssetLedger.AssetRef r = a.get(x.getAssetId());
            DamageReport dr = x.getDamageReportId() == null ? null : damage.get(x.getDamageReportId());
            return new AccidentView(x.getId(), x.getNumber(), x.getAssetId(), r == null ? null : r.code(), r == null ? null : r.name(),
                    x.getDriverId(), drivers.get(x.getDriverId()), x.getOccurredAt(), x.getLocation(), x.getDescription(), x.isInjuries(),
                    x.getInjuryNote(), x.getPoliceStation(), x.getPoliceReportNumber(), x.getThirdPartyName(), x.getThirdPartyVehicle(),
                    x.getThirdPartyInsurer(), x.getThirdPartyPhone(), x.getDamageReportId(), dr == null ? null : dr.getSeverity(),
                    dr == null ? null : dr.getCostEstimate(), dr == null ? null : dr.getCurrency(), x.getClaimStatus(), x.getClaimNumber(),
                    x.getClaimAmount(), x.getStatus(), x.getCreatedBy(), x.getVersion());
        }).toList();
    }
}
