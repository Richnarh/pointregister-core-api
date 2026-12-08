package com.pointregister.banking.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.banking.domain.DataWipe;
import com.pointregister.banking.domain.LicenceSeat;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.media.application.MediaService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.report.application.ReportWriter;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * The Banking and Finance pack (Phase 9): the IT inventory with its flags (IT_ASSETS), software licences and who holds
 * their seats (LICENCES), the Bank of Ghana CISD inventory report (CISD_REPORT) and the data wipe of a device with its
 * certificate (DATA_WIPE; a device holding customer or internal data cannot leave before it: {@link DataWipeHold}).
 * Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class BankingService {
    static final String SECTOR = "BANKING";
    public static final String MEDIA_TARGET = "data_wipe";
    private static final int MAX_ROWS = 5000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final String IT_HARDWARE = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'BANKING' AND top.code = 'IT_HARDWARE' AND top.deleted_at IS NULL)";
    private static final String SOFTWARE = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'BANKING' AND top.code = 'SOFTWARE' AND top.deleted_at IS NULL)";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final CategoryService categories;
    private final MediaService media;
    private final OrgCounters counters;
    private final OrganisationService organisations;

    public BankingService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger,
                          CategoryService categories, MediaService media, OrgCounters counters, OrganisationService organisations) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.categories = categories;
        this.media = media;
        this.counters = counters;
        this.organisations = organisations;
    }

    // ---- views and requests

    public record ItAsset(UUID assetId, String code, String name, String kind, String category, UUID branchId, String branchName,
                          UUID custodianMembershipId, String custodianName, String status, String serialNumber, String hostname, String ipAddress,
                          String macAddress, String operatingSystem, Boolean encrypted, String dataHeld, LocalDate supportExpiry,
                          LocalDate warrantyExpiry, boolean wiped, List<BankingRules.Flag> flags) {
    }

    public record ItInventory(int devices, Map<BankingRules.Flag, Integer> flagged, PagedResult<ItAsset> page) {
    }

    public record LicenceLine(UUID licenceId, String code, String name, String reference, UUID branchId, String branchName, Integer seats,
                              int used, Integer free, LocalDate expiry, BankingRules.LicenceState state) {
    }

    public record SeatLine(UUID id, UUID assetId, String assetCode, String assetName, UUID membershipId, String memberName,
                           OffsetDateTime assignedAt, String note, long version) {
    }

    public record LicenceDetail(LicenceLine licence, List<SeatLine> seats) {
    }

    public record SeatIn(UUID assetId, UUID membershipId, String note) {
    }

    public record WipeIn(UUID assetId, LocalDate wipedOn, DataWipe.Method method, String standard, String tool, String mediaSerial,
                         String performedBy, String witnessedBy, Boolean verified, String notes, List<UUID> mediaIds) {
    }

    public record WipeView(UUID id, String number, UUID assetId, String assetCode, String assetName, String serialNumber, String dataHeld,
                           LocalDate wipedOn, DataWipe.Method method, String standard, String tool, String mediaSerial, String performedBy,
                           String witnessedBy, boolean verified, String notes, List<UUID> mediaIds, String createdBy, OffsetDateTime createdAt,
                           long version) {
    }

    public record Document(String fileName, String contentType, byte[] bytes) {
    }

    // ---- the IT inventory

    /**
     * {@code GET /banking/it-assets}: the IT hardware in reach with its IT fields and its flags (unencrypted with customer
     * or internal data, no data class, support ended, no one holding a laptop in use, no hostname, a hostname or IP
     * shared with another device), with how many have each flag. Filtered by a flag and a search (code, name,
     * hostname, IP, serial).
     */
    public ItInventory itAssets(UUID branchId, String sector, BankingRules.Flag flag, String q, Pageable pageable) {
        require("IT_ASSETS", "IT assets");
        List<ItAsset> all = devices(branchId, sector);
        Map<BankingRules.Flag, Integer> flagged = new EnumMap<>(BankingRules.Flag.class);
        for (ItAsset a : all) a.flags().forEach(f -> flagged.merge(f, 1, Integer::sum));
        String like = q == null || q.isBlank() ? null : q.strip().toLowerCase(Locale.ROOT);
        List<ItAsset> shown = all.stream()
                .filter(a -> flag == null || a.flags().contains(flag))
                .filter(a -> like == null || java.util.stream.Stream.of(a.code(), a.name(), a.hostname(), a.ipAddress(), a.serialNumber())
                        .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains(like)))
                .toList();
        return new ItInventory(all.size(), flagged, Pagination.page(shown, pageable));
    }

    private List<ItAsset> devices(UUID branchId, String sector) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        LocalDate today = AppTime.today();
        record Row(UUID id, String code, String name, String kind, String category, UUID branch, String branchName, UUID custodian, String status,
                   String serial, String hostname, String ip, String mac, String os, String encryption, String data, LocalDate support,
                   LocalDate warranty, boolean wiped) {
        }
        List<Row> rows = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, COALESCE(c.template_code, c.code) AS kind, c.name AS category,
                               a.branch_id AS branch, b.name AS branch_name, a.custodian_membership_id AS custodian, a.status AS status,
                               a.attributes ->> 'serial_number' AS serial, a.attributes ->> 'hostname' AS hostname, a.attributes ->> 'ip_address' AS ip,
                               a.attributes ->> 'mac_address' AS mac, a.attributes ->> 'operating_system' AS os, a.attributes ->> 'encryption' AS enc,
                               a.attributes ->> 'data_classification' AS data, a.attributes ->> 'support_expiry' AS support,
                               a.attributes ->> 'warranty_expiry' AS warranty,
                               EXISTS (SELECT 1 FROM data_wipe w WHERE w.asset_id = a.id AND w.deleted_at IS NULL) AS wiped
                        FROM asset a JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN\s""" + IT_HARDWARE + where
                        + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4), (UUID) r.get(5), r.getString(6),
                        (UUID) r.get(7), r.getString(8), r.getString(9), r.getString(10), r.getString(11), r.getString(12), r.getString(13),
                        r.getString(14), r.getString(15), BankingRules.date(r.getString(16)), BankingRules.date(r.getString(17)), Boolean.TRUE.equals(r.get(18))));
        Set<String> dupIp = BankingRules.duplicates(rows.stream().map(Row::ip).toList());
        Set<String> dupHost = BankingRules.duplicates(rows.stream().map(Row::hostname).toList());
        Map<UUID, String> names = access.memberNames(rows.stream().map(Row::custodian).filter(Objects::nonNull).distinct().toList());
        return rows.stream().map(r -> {
            BankingRules.Device d = new BankingRules.Device(r.kind(), r.status(), r.custodian() != null, r.hostname(), r.ip(), r.data(), r.encryption(),
                    r.support());
            List<BankingRules.Flag> flags = BankingRules.flags(d, today, dupIp.contains(BankingRules.key(r.ip())),
                    dupHost.contains(BankingRules.key(r.hostname())));
            return new ItAsset(r.id(), r.code(), r.name(), r.kind(), r.category(), r.branch(), r.branchName(), r.custodian(),
                    r.custodian() == null ? null : names.get(r.custodian()), r.status(), r.serial(), r.hostname(), r.ip(), r.mac(), r.os(),
                    r.encryption() == null ? null : "true".equalsIgnoreCase(r.encryption()), r.data(), r.support(), r.warranty(), r.wiped(), flags);
        }).toList();
    }

    // ---- licences

    /** {@code GET /banking/licences}: the software licences in reach: seats, in use, free, expiry and its state; soonest expiring first. */
    public List<LicenceLine> licences(UUID branchId, String sector, BankingRules.LicenceState state) {
        require("LICENCES", "Licences");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        return licenceLines(where, p).stream().filter(l -> state == null || l.state() == state)
                .sorted(Comparator.comparing(LicenceLine::expiry, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(LicenceLine::code, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /** {@code GET /banking/licences/{id}}: a licence and who holds its seats. */
    public LicenceDetail licence(UUID id) {
        require("LICENCES", "Licences");
        AssetLedger.AssetRef l = licenceRef(id);
        Map<String, Object> p = new HashMap<>();
        p.put("licence", l.id());
        LicenceLine line = licenceLines(" AND a.id = :licence", p).stream().findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND"));
        List<LicenceSeat> seats = LicenceSeat.query(cs.getEm()).where(LicenceSeat._licenceId, l.id()).andWhereIsNull(LicenceSeat._releasedAt)
                .andWhereIsNull(LicenceSeat._deletedAt).orderByAsc(LicenceSeat._assignedAt).list();
        Map<UUID, String[]> devices = new HashMap<>();
        List<UUID> deviceIds = seats.stream().map(LicenceSeat::getAssetId).filter(Objects::nonNull).distinct().toList();
        if (!deviceIds.isEmpty()) {
            cs.sql("SELECT id, code, name FROM asset WHERE id IN (:ids)").param("ids", deviceIds)
                    .list(r -> devices.put((UUID) r.get(0), new String[]{r.getString(1), r.getString(2)}));
        }
        Map<UUID, String> people = access.memberNames(seats.stream().map(LicenceSeat::getMembershipId).filter(Objects::nonNull).distinct().toList());
        List<SeatLine> lines = seats.stream().map(s -> {
            String[] dv = s.getAssetId() == null ? null : devices.get(s.getAssetId());
            return new SeatLine(s.getId(), s.getAssetId(), dv == null ? null : dv[0], dv == null ? null : dv[1], s.getMembershipId(),
                    s.getMembershipId() == null ? null : people.get(s.getMembershipId()), s.getAssignedAt(), s.getNote(), s.getVersion());
        }).toList();
        return new LicenceDetail(line, lines);
    }

    /**
     * {@code POST /banking/licences/{id}/seats}: a seat to a device or a person (one of them). 400
     * {@code HOLDER_REQUIRED}; 404; 409 {@code NO_FREE_SEAT} (all the licence's seats are taken), {@code SEAT_HELD} (that
     * device or person has one already).
     */
    @Transactional
    public LicenceDetail assignSeat(UUID id, SeatIn in) {
        require("LICENCES", "Licences");
        AssetLedger.AssetRef l = licenceRef(id);
        cs.sql("SELECT id FROM asset WHERE id = :id FOR UPDATE").param("id", l.id()).list(r -> r.get(0));
        if (in == null || (in.assetId() == null) == (in.membershipId() == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the seat to a device or to a person.", "HOLDER_REQUIRED");
        }
        UUID device = null;
        if (in.assetId() != null) device = ledger.reachable(in.assetId()).id();
        if (in.membershipId() != null) {
            Long member = cs.sql("SELECT count(*) FROM membership WHERE id = :id AND deleted_at IS NULL AND status = 'ACTIVE' AND NOT service")
                    .param("id", in.membershipId()).scalar(Long.class);
            if (member == null || member == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        }
        var open = LicenceSeat.query(cs.getEm()).where(LicenceSeat._licenceId, l.id()).andWhereIsNull(LicenceSeat._releasedAt)
                .andWhereIsNull(LicenceSeat._deletedAt).list();
        UUID d = device;
        if (open.stream().anyMatch(s -> (d != null && d.equals(s.getAssetId())) || (in.membershipId() != null && in.membershipId().equals(s.getMembershipId())))) {
            throw new ApiError(HttpStatus.CONFLICT, "They hold a seat of this licence already.", "SEAT_HELD");
        }
        Integer seats = BankingRules.integer(cs.sql("SELECT attributes ->> 'licence_seats' FROM asset WHERE id = :id").param("id", l.id()).scalar(String.class));
        if (seats != null && open.size() >= seats) {
            throw new ApiError(HttpStatus.CONFLICT, "All " + seats + " seats are taken: free one first, or raise the licence's seats.", "NO_FREE_SEAT");
        }
        LicenceSeat s = new LicenceSeat();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        s.setLicenceId(l.id());
        s.setAssetId(device);
        s.setMembershipId(in.membershipId());
        s.setAssignedAt(AppTime.now());
        s.setNote(BankingRules.text(in.note(), 500, "TEXT_TOO_LONG"));
        cs.save(s);
        cs.flush();
        return licence(l.id());
    }

    /** {@code DELETE /banking/licences/{id}/seats/{seatId}?version=}: the seat is free again. */
    @Transactional
    public LicenceDetail releaseSeat(UUID id, UUID seatId, Long version) {
        require("LICENCES", "Licences");
        AssetLedger.AssetRef l = licenceRef(id);
        LicenceSeat s = seatId == null ? null : LicenceSeat.query(cs.getEm()).where(LicenceSeat._id, seatId).andWhere(LicenceSeat._licenceId, l.id())
                .andWhereIsNull(LicenceSeat._releasedAt).andWhereIsNull(LicenceSeat._deletedAt).execute();
        if (s == null) throw new ApiError(HttpStatus.NOT_FOUND, "Seat not found", "SEAT_NOT_FOUND");
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(s, LockModeType.PESSIMISTIC_WRITE);
        if (version != s.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
        s.setReleasedAt(AppTime.now());
        cs.save(s);
        cs.flush();
        return licence(l.id());
    }

    private List<LicenceLine> licenceLines(String where, Map<String, Object> p) {
        LocalDate today = AppTime.today();
        return cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.attributes ->> 'licence_key' AS ref, a.branch_id AS branch, b.name AS branch_name,
                               a.attributes ->> 'licence_seats' AS seats, a.attributes ->> 'licence_expiry' AS expiry,
                               (SELECT count(*) FROM licence_seat s WHERE s.licence_id = a.id AND s.released_at IS NULL AND s.deleted_at IS NULL) AS used
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN\s""" + SOFTWARE + where
                        + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    Integer seats = BankingRules.integer(r.getString(6));
                    int used = ((Number) r.get(8)).intValue();
                    LocalDate expiry = BankingRules.date(r.getString(7));
                    return new LicenceLine((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5), seats, used,
                            BankingRules.free(seats, used), expiry, BankingRules.licence(expiry, today));
                });
    }

    // ---- data wipes

    /** {@code GET /banking/data-wipes}: the wipes in reach, newest first (?assetId=&branchId=). */
    public PagedResult<WipeView> wipes(UUID assetId, UUID branchId, String sector, Pageable pageable) {
        require("DATA_WIPE", "Data wipe");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p).replace("a.sector_code = 'BANKING'", "true");
        if (assetId != null) {
            where += " AND w.asset_id = :asset";
            p.put("asset", assetId);
        }
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql("SELECT w.id AS id FROM data_wipe w JOIN asset a ON a.id = w.asset_id WHERE w.deleted_at IS NULL"
                + where + " ORDER BY w.wiped_on DESC, w.number DESC").params(p), pageable, r -> (UUID) r.get(0));
        return Pagination.withContent(ids, ids.pageResult().stream().map(this::wipeView).toList());
    }

    /** {@code GET /banking/data-wipes/{id}}. */
    public WipeView wipe(UUID id) {
        require("DATA_WIPE", "Data wipe");
        return wipeView(wipeInReach(id).getId());
    }

    /**
     * {@code POST /banking/data-wipes}: a device's data wiped, numbered WIPE-yyyy-nnnnn, with its evidence (files
     * uploaded first). Once recorded, a device holding customer or internal data may leave. 400 {@code ASSET_REQUIRED},
     * {@code METHOD_REQUIRED}, {@code PERFORMED_BY_REQUIRED}, {@code DATE_IN_FUTURE}; 404.
     */
    @Transactional
    public WipeView recordWipe(WipeIn in) {
        require("DATA_WIPE", "Data wipe");
        if (in == null || in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the device.", "ASSET_REQUIRED");
        AssetLedger.AssetRef a = ledger.reachable(in.assetId());
        if (in.method() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose how it was wiped: clear, purge or destroy.", "METHOD_REQUIRED");
        LocalDate on = in.wipedOn() == null ? AppTime.today() : in.wipedOn();
        if (on.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Not in the future.", "DATE_IN_FUTURE");
        DataWipe w = new DataWipe();
        w.setId(JavaUtils.genId());
        w.setOrganisationId(CurrentUser.organisationId());
        w.setAssetId(a.id());
        w.setNumber(BankingRules.wipeNumber(on.getYear(), counters.next(CurrentUser.organisationId(), "DATA_WIPE-" + on.getYear())));
        w.setWipedOn(on);
        w.setMethod(in.method());
        String standard = BankingRules.text(in.standard(), 80, "TEXT_TOO_LONG");
        w.setStandard(standard == null ? "NIST SP 800-88" : standard);
        w.setTool(BankingRules.text(in.tool(), 120, "TEXT_TOO_LONG"));
        w.setMediaSerial(BankingRules.text(in.mediaSerial(), 120, "TEXT_TOO_LONG"));
        w.setPerformedBy(BankingRules.required(in.performedBy(), 160, "PERFORMED_BY_REQUIRED", "Say who wiped it."));
        w.setWitnessedBy(BankingRules.text(in.witnessedBy(), 160, "TEXT_TOO_LONG"));
        w.setVerified(Boolean.TRUE.equals(in.verified()));
        w.setNotes(BankingRules.text(in.notes(), 2000, "TEXT_TOO_LONG"));
        cs.save(w);
        cs.flush();
        if (in.mediaIds() != null) in.mediaIds().stream().filter(Objects::nonNull).distinct().forEach(m -> media.attach(m, MEDIA_TARGET, w.getId(), true));
        return wipeView(w.getId());
    }

    /** {@code GET /banking/data-wipes/{id}/certificate}: the data-wipe certificate (PDF), with lines to sign. */
    public Document certificate(UUID id) {
        require("DATA_WIPE", "Data wipe");
        WipeView w = wipeView(wipeInReach(id).getId());
        List<ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new ReportDocument.Fact("Certificate", w.number()));
        facts.add(new ReportDocument.Fact("Date", DAY.format(w.wipedOn())));
        facts.add(new ReportDocument.Fact("Device", w.assetCode() + " " + w.assetName()));
        if (w.serialNumber() != null) facts.add(new ReportDocument.Fact("Serial number", w.serialNumber()));
        ReportDocument.TableBuilder t = new ReportDocument.TableBuilder("Particulars of the wipe", ReportLayouts.BANK_WIPE_CERTIFICATE);
        t.row("Data held", w.dataHeld() == null ? "Not recorded" : w.dataHeld());
        t.row("Method", switch (w.method()) {
            case CLEAR -> "Clear: every block overwritten";
            case PURGE -> "Purge: cryptographic or firmware erase";
            case DESTROY -> "Destroy: the media shredded, crushed or degaussed";
        });
        t.row("Standard", w.standard());
        if (w.tool() != null) t.row("Tool", w.tool());
        if (w.mediaSerial() != null) t.row("Storage media serial", w.mediaSerial());
        t.row("Performed by", w.performedBy());
        if (w.witnessedBy() != null) t.row("Witnessed by", w.witnessedBy());
        t.row("Verified", w.verified() ? "Yes: the media was read back and no data remained" : "No");
        t.row("Evidence files", String.valueOf(w.mediaIds().size()));
        if (w.notes() != null) t.row("Notes", w.notes());
        List<String> signatures = new ArrayList<>(List.of("Performed by: " + w.performedBy()));
        if (w.witnessedBy() != null) signatures.add("Witnessed by: " + w.witnessedBy());
        signatures.add("Information security officer");
        ReportDocument doc = new ReportDocument("Data wipe certificate", organisations.current().getName(), facts, List.of(t.build()), null, null, true,
                signatures);
        return new Document(w.number() + ".pdf", ReportWriter.Format.PDF.contentType, ReportWriter.write(doc, ReportWriter.Format.PDF));
    }

    // ---- the CISD report

    /**
     * {@code GET /banking/cisd-report}: the Bank of Ghana Cyber and Information Security Directive inventory of
     * information assets: every IT device with its custodian, network names, data held, encryption and support; the
     * software licences with their seats and expiry; the data wipes of the last 12 months; and the totals the
     * directive asks about (devices with customer data, unencrypted, out of support). PDF or Excel.
     */
    public Document cisdReport(UUID branchId, String sector, ReportWriter.Format format) {
        require("CISD_REPORT", "CISD inventory report");
        List<ItAsset> devices = devices(branchId, sector);
        Map<String, Object> p = new HashMap<>();
        List<LicenceLine> licences = licenceLines(scope(branchId, sector, p), p);
        Map<String, Object> wp = new HashMap<>();
        String where = scope(branchId, sector, wp).replace("a.sector_code = 'BANKING'", "true");
        wp.put("since", AppTime.today().minusMonths(12));
        List<Object[]> wipes = cs.sql("""
                        SELECT w.number AS number, w.wiped_on AS wiped_on, a.code AS code, a.name AS name, w.method AS method, w.performed_by AS by_name,
                               w.verified AS verified
                        FROM data_wipe w JOIN asset a ON a.id = w.asset_id WHERE w.deleted_at IS NULL AND w.wiped_on >= :since""" + where
                        + " ORDER BY w.wiped_on DESC LIMIT " + MAX_ROWS).params(wp)
                .list(r -> new Object[]{r.getString(0), r.get(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.get(6)});
        long customer = devices.stream().filter(d -> "Customer data".equals(d.dataHeld())).count();
        long unencrypted = devices.stream().filter(d -> d.flags().contains(BankingRules.Flag.UNENCRYPTED_DATA)).count();
        long outOfSupport = devices.stream().filter(d -> d.flags().contains(BankingRules.Flag.SUPPORT_EXPIRED)).count();
        long unclassified = devices.stream().filter(d -> d.flags().contains(BankingRules.Flag.NO_CLASSIFICATION)).count();
        List<ReportDocument.Fact> facts = List.of(new ReportDocument.Fact("As at", DAY.format(AppTime.today())),
                new ReportDocument.Fact("Scope", branchId == null ? "All branches in reach" : branches.getReachable(branchId).getName()),
                new ReportDocument.Fact("IT devices", String.valueOf(devices.size())),
                new ReportDocument.Fact("Holding customer data", String.valueOf(customer)),
                new ReportDocument.Fact("Unencrypted with customer or internal data", String.valueOf(unencrypted)),
                new ReportDocument.Fact("Out of support", String.valueOf(outOfSupport)),
                new ReportDocument.Fact("Data held not recorded", String.valueOf(unclassified)),
                new ReportDocument.Fact("Software licences", String.valueOf(licences.size())),
                new ReportDocument.Fact("Data wipes (12 months)", String.valueOf(wipes.size())));
        ReportDocument.TableBuilder assets = new ReportDocument.TableBuilder("Information assets", ReportLayouts.BANK_CISD_ASSETS);
        for (ItAsset d : devices) {
            assets.row(d.code(), d.name(), d.category(), d.branchName(), d.custodianName(), d.hostname(), d.ipAddress(), d.dataHeld(),
                    d.encrypted() == null ? "" : d.encrypted() ? "Yes" : "No", d.supportExpiry() == null ? "" : DAY.format(d.supportExpiry()));
        }
        ReportDocument.TableBuilder lic = new ReportDocument.TableBuilder("Software licences", ReportLayouts.BANK_CISD_LICENCES);
        for (LicenceLine l : licences) {
            lic.row(l.name(), l.reference(), l.seats(), l.used(), l.free(), l.expiry() == null ? "" : DAY.format(l.expiry()), label(l.state().name()),
                    l.branchName());
        }
        ReportDocument.TableBuilder wt = new ReportDocument.TableBuilder("Data wipes (last 12 months)", ReportLayouts.BANK_CISD_WIPES);
        for (Object[] w : wipes) {
            LocalDate on = w[1] instanceof java.sql.Date sd ? sd.toLocalDate() : (LocalDate) w[1];
            wt.row(w[0], on == null ? "" : DAY.format(on), w[2], w[3], label((String) w[4]), w[5], Boolean.TRUE.equals(w[6]) ? "Yes" : "No");
        }
        ReportDocument doc = new ReportDocument("CISD inventory of information assets", organisations.current().getName(), facts,
                List.of(assets.build(), lic.build(), wt.build()));
        ReportWriter.Format f = format == null ? ReportWriter.Format.PDF : format;
        return new Document("cisd-inventory-" + AppTime.today() + "." + f.extension, f.contentType, ReportWriter.write(doc, f));
    }

    // ---- helpers

    /** For the media hook: whether the signed-in person can see this wipe (its device in reach). */
    public boolean canSeeWipe(UUID id) {
        try {
            wipeInReach(id);
            return true;
        } catch (ApiError e) {
            return false;
        }
    }

    private DataWipe wipeInReach(UUID id) {
        DataWipe w = id == null ? null : DataWipe.query(cs.getEm()).where(DataWipe._id, id).andWhereIsNull(DataWipe._deletedAt).execute();
        if (w == null || !inReach(w.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Data wipe not found", "DATA_WIPE_NOT_FOUND");
        return w;
    }

    private boolean inReach(UUID asset) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(null, null, p).replace("a.sector_code = 'BANKING'", "true");
        p.put("id", asset);
        Long n = cs.sql("SELECT count(*) FROM asset a WHERE a.id = :id" + where).params(p).scalar(Long.class);
        return n != null && n > 0;
    }

    private WipeView wipeView(UUID id) {
        DataWipe w = cs.findById(DataWipe.class, id).orElseThrow();
        Object[] a = cs.sql("SELECT code AS code, name AS name, attributes ->> 'serial_number' AS serial, attributes ->> 'data_classification' AS data FROM asset WHERE id = :id")
                .param("id", w.getAssetId()).list(r -> new Object[]{r.getString(0), r.getString(1), r.getString(2), r.getString(3)})
                .stream().findFirst().orElse(new Object[4]);
        List<UUID> files = media.listFor(MEDIA_TARGET, w.getId()).stream().map(MediaService.MediaView::id).toList();
        return new WipeView(w.getId(), w.getNumber(), w.getAssetId(), (String) a[0], (String) a[1], (String) a[2], (String) a[3], w.getWipedOn(),
                w.getMethod(), w.getStandard(), w.getTool(), w.getMediaSerial(), w.getPerformedBy(), w.getWitnessedBy(), w.isVerified(), w.getNotes(),
                files, w.getCreatedBy(), w.getCreatedAt(), w.getVersion());
    }

    /** The licence in reach (404), an asset of the pack's Software category (400 {@code NOT_A_LICENCE}). */
    private AssetLedger.AssetRef licenceRef(UUID id) {
        AssetLedger.AssetRef l = ledger.reachable(id);
        boolean software = categories.fields(l.sectorCode(), l.categoryId()).stream().anyMatch(f -> "licence_seats".equals(f.key()));
        if (!software) throw new ApiError(HttpStatus.BAD_REQUEST, "This is not a software licence.", "NOT_A_LICENCE");
        return l;
    }

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    /** The asset filter (on {@code a}): the BANKING sector, the branches in reach (narrowed to a branch), the sector reach and switcher. */
    private String scope(UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'BANKING'");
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
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.sector_code IN (:reachSectors)");
            p.put("reachSectors", List.copyOf(sectors.codes()));
        }
        if (sector != null && !sector.isBlank()) {
            String code = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(code);
            w.append(" AND a.sector_code = :sector");
            p.put("sector", code);
        }
        return w.toString();
    }

    private static String label(String code) {
        if (code == null) return "";
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
