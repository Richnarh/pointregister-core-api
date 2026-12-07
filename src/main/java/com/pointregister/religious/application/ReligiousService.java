package com.pointregister.religious.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.booking.application.BookingService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.api.BranchDTO;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.religious.domain.*;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.report.application.ReportWriter;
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
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * The Religious Organisations pack (Phase 9): the faith body's tree with its levels (FAITH_TREE), the donation register
 * and letters of appreciation (DONATIONS), the hire of chairs and canopies priced, paid and receipted (RENTALS, on the
 * bookings), the handover of a minister's items at a posting (CLERGY_POSTINGS) and the trustees' resolutions on the
 * property vested in them (TRUSTEE_APPROVALS: such property does not leave without one, {@link TrusteeHold}). Each
 * answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ReligiousService {
    private static final int MAX_ROWS = 5000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
    private static final String RENTABLE = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'RELIGIOUS' AND top.code = 'RENTABLE' AND top.deleted_at IS NULL)";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final CustodyService custody;
    private final OrgCounters counters;
    private final OrganisationService organisations;
    private final BookingService bookings;

    public ReligiousService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger, AssetService assets,
                            CustodyService custody, OrgCounters counters, OrganisationService organisations,
                            BookingService bookings) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.assets = assets;
        this.custody = custody;
        this.counters = counters;
        this.organisations = organisations;
        this.bookings = bookings;
    }

    // ---- views and requests

    public record TreeNode(UUID branchId, UUID parentId, String name, String code, int depth, String level, int assets, BigDecimal value, int donated,
                           int children) {
    }

    public record NodesIn(UUID parentId, String level, List<String> names) {
    }

    public record LevelIn(String level) {
    }

    public record DonatedItem(UUID assetId, String code, String name, UUID branchId, String branchName, String donor, LocalDate donatedOn, BigDecimal value,
                              String letterNumber) {
    }

    public record DonorTotal(String donor, int items, BigDecimal value, int thanked) {
    }

    public record Donations(int items, BigDecimal value, List<DonorTotal> donors, List<DonatedItem> list) {
    }

    public record LetterIn(String donor, List<UUID> assetIds, String signedBy, String message, LocalDate issuedOn) {
    }

    public record LetterView(UUID id, String number, String donor, List<UUID> assetIds, LocalDate issuedOn, String signedBy, String message, String createdBy) {
    }

    public record QuoteItem(UUID assetId, Integer quantity) {
    }

    public record QuoteIn(List<QuoteItem> items, OffsetDateTime from, OffsetDateTime to) {
    }

    /** {@code lotPerDay}: the day rate times the quantity, the booking item's {@code ratePerDay}. */
    /** {@code free}: no confirmed or checked-out booking holds the item in the window; {@code conflicts}: those that do. */
    public record QuoteLine(UUID assetId, String code, String name, BigDecimal ratePerDay, int quantity, BigDecimal lotPerDay, int days, BigDecimal amount,
                            boolean free, List<BookingService.Conflict> conflicts) {
    }

    public record Quote(int days, List<QuoteLine> lines, BigDecimal total) {
    }

    public record RentalLine(UUID bookingId, String number, String customer, OffsetDateTime startsAt, OffsetDateTime endsAt, String status, String currency,
                             BigDecimal rental, BigDecimal damage, BigDecimal deposit, BigDecimal due, BigDecimal paid, BigDecimal balance) {
    }

    public record Rentals(int bookings, BigDecimal due, BigDecimal paid, BigDecimal balance, Map<String, BigDecimal> paidByMonth, List<RentalLine> list) {
    }

    public record PaymentIn(BigDecimal amount, LocalDate paidOn, RentalPayment.Method method, String payer, String reference) {
    }

    public record PaymentView(UUID id, UUID bookingId, String bookingNumber, String receiptNumber, BigDecimal amount, LocalDate paidOn,
                              RentalPayment.Method method, String payer, String reference, String createdBy) {
    }

    public record PostingIn(UUID outgoingMembershipId, UUID incomingMembershipId, UUID branchId, UUID toBranchId, LocalDate effectiveOn, String note,
                            List<UUID> assetIds) {
    }

    public record PostingView(UUID id, String number, UUID outgoingMembershipId, String outgoingName, UUID incomingMembershipId, String incomingName,
                              UUID branchId, String branchName, UUID toBranchId, String toBranchName, LocalDate effectiveOn, String note,
                              List<HandedOver> items, String createdBy) {
    }

    public record HandedOver(UUID assetId, String code, String name) {
    }

    public record TrusteeIn(UUID membershipId, LocalDate appointedOn) {
    }

    public record TrusteeView(UUID id, UUID membershipId, String name, LocalDate appointedOn) {
    }

    public record ResolutionIn(Resolution.Action action, List<UUID> assetIds, String reason) {
    }

    public record VoteIn(Long version, Boolean approve, String note) {
    }

    public record VoteView(UUID membershipId, String name, boolean approve, String note, OffsetDateTime at) {
    }

    public record ResolutionView(UUID id, String number, Resolution.Action action, List<HandedOver> assets, String reason, int quorum, int trustees,
                                 Resolution.Status status, OffsetDateTime decidedAt, List<VoteView> votes, boolean myVote, String createdBy,
                                 String createdByName, OffsetDateTime createdAt, long version) {
    }

    public record Document(String fileName, String contentType, byte[] bytes) {
    }

    // ---- the faith tree

    /** {@code GET /religious/tree}: the branches in reach as the faith body's tree, each with its level and what it holds. */
    public List<TreeNode> tree() {
        require("FAITH_TREE", "Faith tree");
        List<UUID> within = reachIds(null);
        Map<UUID, String> levels = new HashMap<>();
        BranchLevel.query(cs.getEm()).whereIsNull(BranchLevel._deletedAt).list().forEach(l -> levels.put(l.getBranchId(), l.getLevel()));
        return cs.sql("""
                        SELECT b.id AS id, b.parent_id AS parent, b.name AS name, b.code AS code, b.depth AS depth,
                               (SELECT count(*) FROM asset a WHERE a.branch_id = b.id AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')) AS n,
                               (SELECT COALESCE(sum(a.acquisition_cost), 0) FROM asset a WHERE a.branch_id = b.id AND a.deleted_at IS NULL
                                    AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')) AS value,
                               (SELECT count(*) FROM asset a WHERE a.branch_id = b.id AND a.deleted_at IS NULL AND a.attributes ->> 'acquired_by' = 'Donated') AS donated,
                               (SELECT count(*) FROM branch c WHERE c.parent_id = b.id AND c.deleted_at IS NULL) AS children
                        FROM branch b WHERE b.deleted_at IS NULL AND b.status = 'ACTIVE' ORDER BY b.path""")
                .list(r -> new TreeNode((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), ((Number) r.get(4)).intValue(),
                        levels.get((UUID) r.get(0)), ((Number) r.get(5)).intValue(), (BigDecimal) r.get(6), ((Number) r.get(7)).intValue(),
                        ((Number) r.get(8)).intValue()))
                .stream().filter(n -> within == null || within.contains(n.branchId())).toList();
    }

    /**
     * {@code POST /religious/tree/nodes}: a level of the tree at once: branches named under a parent (an area's districts,
     * a district's local assemblies), each recorded at the level given. 400 {@code NAMES_REQUIRED}, {@code LEVEL_REQUIRED}.
     */
    @Transactional
    public List<TreeNode> addNodes(NodesIn in) {
        require("FAITH_TREE", "Faith tree");
        if (in == null || in.parentId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the parent branch.", "PARENT_REQUIRED");
        String level = ReligiousRules.required(in.level(), 40, "LEVEL_REQUIRED", "Name the level, like District or Local assembly.");
        List<String> names = in.names() == null ? List.of() : in.names().stream().map(n -> ReligiousRules.text(n, 120, "TEXT_TOO_LONG"))
                .filter(Objects::nonNull).distinct().toList();
        if (names.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Name at least one branch.", "NAMES_REQUIRED");
        if (names.size() > 100) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 100 at once.", "TOO_MANY_NAMES");
        Branch parent = branches.getReachable(in.parentId());
        for (String name : names) {
            BranchDTO dto = new BranchDTO();
            dto.setParentId(parent.getId());
            dto.setName(name);
            dto.setType(Branch.Type.BRANCH);
            dto.setRegionCode(parent.getRegionCode());
            dto.setCity(parent.getCity());
            BranchDTO made = branches.create(dto);
            saveLevel(made.getId(), level);
        }
        cs.flush();
        return tree();
    }

    /** {@code PUT /religious/tree/{branchId}/level}: a branch's level. */
    @Transactional
    public List<TreeNode> setLevel(UUID branchId, LevelIn in) {
        require("FAITH_TREE", "Faith tree");
        Branch b = branches.getReachable(branchId);
        saveLevel(b.getId(), ReligiousRules.required(in == null ? null : in.level(), 40, "LEVEL_REQUIRED", "Name the level."));
        cs.flush();
        return tree();
    }

    private void saveLevel(UUID branch, String level) {
        BranchLevel l = BranchLevel.query(cs.getEm()).where(BranchLevel._branchId, branch).andWhereIsNull(BranchLevel._deletedAt).execute();
        if (l == null) {
            l = new BranchLevel();
            l.setId(JavaUtils.genId());
            l.setOrganisationId(CurrentUser.organisationId());
            l.setBranchId(branch);
        }
        l.setLevel(level);
        cs.save(l);
    }

    // ---- donations

    /**
     * {@code GET /religious/donations}: the items given to the body (How acquired: Donated) in reach (?donor=&from=&to=
     * &branchId=), with each donor's items, value and how many are thanked by letter.
     */
    public Donations donations(String donor, LocalDate from, LocalDate to, UUID branchId) {
        require("DONATIONS", "Donations");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, p);
        List<DonatedItem> items = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.branch_id AS branch, b.name AS branch_name, a.attributes ->> 'donor_name' AS donor,
                               COALESCE(a.attributes ->> 'donation_date', CAST(a.acquisition_date AS text)) AS on_day, a.acquisition_cost AS value,
                               (SELECT l.number FROM rel_letter l WHERE a.id = ANY (l.asset_ids) AND l.deleted_at IS NULL ORDER BY l.issued_on DESC LIMIT 1) AS letter
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.attributes ->> 'acquired_by' = 'Donated'""" + where + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new DonatedItem((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4),
                        r.getString(5) == null || r.getString(5).isBlank() ? "Anonymous" : r.getString(5).strip(), date(r.getString(6)), (BigDecimal) r.get(7),
                        r.getString(8)))
                .stream()
                .filter(i -> donor == null || donor.isBlank() || i.donor().equalsIgnoreCase(donor.strip()))
                .filter(i -> from == null || (i.donatedOn() != null && !i.donatedOn().isBefore(from)))
                .filter(i -> to == null || (i.donatedOn() != null && !i.donatedOn().isAfter(to)))
                .toList();
        Map<String, Object[]> byDonor = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (DonatedItem i : items) {
            Object[] t = byDonor.computeIfAbsent(i.donor(), k -> new Object[]{0, BigDecimal.ZERO, 0});
            t[0] = (int) t[0] + 1;
            t[1] = ((BigDecimal) t[1]).add(i.value() == null ? BigDecimal.ZERO : i.value());
            if (i.letterNumber() != null) t[2] = (int) t[2] + 1;
        }
        List<DonorTotal> donors = new ArrayList<>();
        byDonor.forEach((k, t) -> donors.add(new DonorTotal(k, (int) t[0], (BigDecimal) t[1], (int) t[2])));
        BigDecimal value = items.stream().map(DonatedItem::value).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Donations(items.size(), value, donors, items);
    }

    /**
     * {@code POST /religious/donations/letters}: a letter of appreciation to a donor (THX-yyyy-nnnnn) for the items named,
     * or for every item of theirs not yet thanked. 400 {@code DONOR_REQUIRED}, {@code NOTHING_TO_THANK}.
     */
    @Transactional
    public LetterView issueLetter(LetterIn in) {
        require("DONATIONS", "Donations");
        String donor = ReligiousRules.required(in == null ? null : in.donor(), 160, "DONOR_REQUIRED", "Name the donor.");
        List<DonatedItem> theirs = donations(donor, null, null, null).list();
        List<UUID> ids;
        if (in.assetIds() != null && !in.assetIds().isEmpty()) {
            Set<UUID> mine = new HashSet<>(theirs.stream().map(DonatedItem::assetId).toList());
            ids = in.assetIds().stream().distinct().filter(mine::contains).toList();
        } else {
            ids = theirs.stream().filter(i -> i.letterNumber() == null).map(DonatedItem::assetId).toList();
        }
        if (ids.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "There is no gift of theirs to thank them for.", "NOTHING_TO_THANK");
        LocalDate on = in.issuedOn() == null ? AppTime.today() : in.issuedOn();
        DonorLetter l = new DonorLetter();
        l.setId(JavaUtils.genId());
        l.setOrganisationId(CurrentUser.organisationId());
        l.setNumber(ReligiousRules.number("THX", on.getYear(), counters.next(CurrentUser.organisationId(), "REL_LETTER-" + on.getYear())));
        l.setDonor(donor);
        l.setAssetIds(new ArrayList<>(ids));
        l.setIssuedOn(on);
        l.setSignedBy(ReligiousRules.text(in.signedBy(), 160, "TEXT_TOO_LONG"));
        l.setMessage(ReligiousRules.text(in.message(), 2000, "TEXT_TOO_LONG"));
        cs.save(l);
        cs.flush();
        return letterView(l);
    }

    /**
     * {@code GET /religious/donations/letters}: the letters, latest first; only those whose every item is in reach
     * (?branchId= narrows to a branch and those below), so a donor's gifts elsewhere stay out of sight.
     */
    public List<LetterView> letters(String donor, UUID branchId) {
        require("DONATIONS", "Donations");
        List<DonorLetter> all = DonorLetter.query(cs.getEm()).whereIsNull(DonorLetter._deletedAt).orderByDesc(DonorLetter._issuedOn).list().stream()
                .filter(l -> donor == null || donor.isBlank() || l.getDonor().equalsIgnoreCase(donor.strip())).toList();
        Set<UUID> seen = inReach(all.stream().flatMap(l -> l.getAssetIds().stream()).collect(java.util.stream.Collectors.toSet()), branchId);
        return all.stream().filter(l -> seen.containsAll(l.getAssetIds())).map(this::letterView).toList();
    }

    /** Of these assets, those in reach (branch, sector), deleted ones included: a letter stays readable after a disposal. */
    private Set<UUID> inReach(Collection<UUID> ids, UUID branchId) {
        if (ids.isEmpty()) return Set.of();
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, p);
        p.put("ids", ids);
        return new HashSet<>(cs.sql("SELECT a.id FROM asset a WHERE a.id IN (:ids)" + where).params(p).list(r -> (UUID) r.get(0)));
    }

    /** {@code GET /religious/donations/letters/{id}/pdf}: the letter of appreciation, to sign. */
    public Document letterPdf(UUID id) {
        require("DONATIONS", "Donations");
        DonorLetter l = DonorLetter.query(cs.getEm()).where(DonorLetter._id, id).andWhereIsNull(DonorLetter._deletedAt).execute();
        if (l == null || !inReach(l.getAssetIds(), null).containsAll(l.getAssetIds())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Letter not found", "LETTER_NOT_FOUND");
        }
        String org = organisations.current().getName();
        ReportDocument.TableBuilder t = new ReportDocument.TableBuilder("Your gift", ReportLayouts.REL_LETTER_ITEMS);
        cs.sql("SELECT a.name AS name, a.code AS code, COALESCE(a.attributes ->> 'donation_date', CAST(a.acquisition_date AS text)) AS on_day,"
                        + " a.acquisition_cost AS value FROM asset a WHERE a.id IN (:ids) ORDER BY a.code").param("ids", l.getAssetIds())
                .list(r -> {
                    LocalDate on = date(r.getString(2));
                    t.row(r.getString(0), r.getString(1), on == null ? "" : DAY.format(on), r.get(3));
                    return null;
                });
        String message = l.getMessage() != null ? l.getMessage()
                : "On behalf of " + org + ", we thank you most sincerely for your generous gift. It has been received, recorded in our register and "
                + "put to use in the service of God and the congregation. May the Lord bless you abundantly.";
        List<ReportDocument.Fact> facts = List.of(new ReportDocument.Fact("Our reference", l.getNumber()), new ReportDocument.Fact("Date", DAY.format(l.getIssuedOn())),
                new ReportDocument.Fact("To", l.getDonor()), new ReportDocument.Fact("Dear " + l.getDonor(), message));
        List<String> signatures = new ArrayList<>();
        signatures.add(l.getSignedBy() != null ? l.getSignedBy() : "For " + org);
        ReportDocument doc = new ReportDocument("Letter of appreciation", org, facts, List.of(t.build()), null, null, true, signatures);
        return new Document(l.getNumber() + ".pdf", ReportWriter.Format.PDF.contentType, ReportWriter.write(doc, ReportWriter.Format.PDF));
    }

    private LetterView letterView(DonorLetter l) {
        return new LetterView(l.getId(), l.getNumber(), l.getDonor(), List.copyOf(l.getAssetIds()), l.getIssuedOn(), l.getSignedBy(), l.getMessage(),
                l.getCreatedBy());
    }

    // ---- rentals

    /**
     * {@code POST /religious/rentals/quote}: what a hire of items for hire costs: each item's day rate times its quantity
     * (default: the lot's Quantity field) times the days (every started 24 hours). 400 {@code ITEMS_REQUIRED},
     * {@code NOT_FOR_HIRE}.
     */
    public Quote quote(QuoteIn in) {
        require("RENTALS", "Rentals");
        if (in == null || in.items() == null || in.items().isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the items.", "ITEMS_REQUIRED");
        int days = ReligiousRules.days(in.from(), in.to());
        List<QuoteLine> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (QuoteItem i : in.items()) {
            if (i == null || i.assetId() == null) continue;
            AssetLedger.AssetRef a = ledger.reachable(i.assetId());
            Object[] f = cs.sql("SELECT a.attributes ->> 'rental_rate' AS rate, a.attributes ->> 'quantity' AS qty, a.category_id IN " + RENTABLE
                    + " AS rentable FROM asset a WHERE a.id = :id").param("id", a.id())
                    .list(r -> new Object[]{r.getString(0), r.getString(1), r.get(2)}).getFirst();
            if (!Boolean.TRUE.equals(f[2])) throw new ApiError(HttpStatus.BAD_REQUEST, a.name() + " is not an item for hire.", "NOT_FOR_HIRE");
            BigDecimal rate = ReligiousRules.decimal((String) f[0]);
            Integer lot = ReligiousRules.integer((String) f[1]);
            int qty = i.quantity() != null ? i.quantity() : lot == null ? 1 : lot;
            if (lot != null && qty > lot) throw new ApiError(HttpStatus.BAD_REQUEST, "Only " + lot + " of " + a.name() + ".", "QUANTITY_INVALID");
            BigDecimal amount = ReligiousRules.charge(rate, qty, days);
            lines.add(new QuoteLine(a.id(), a.code(), a.name(), rate, qty, ReligiousRules.charge(rate, qty, 1), days, amount, true, List.of()));
            total = total.add(amount);
        }
        // already booked for those days: said on the quote, before the booking is made
        if (!lines.isEmpty() && in.from() != null && in.to() != null && in.to().isAfter(in.from())) {
            Map<UUID, BookingService.Availability> free = new HashMap<>();
            bookings.availability(lines.stream().map(QuoteLine::assetId).distinct().toList(), in.from(), in.to(), null)
                    .forEach(x -> free.put(x.assetId(), x));
            lines.replaceAll(l -> {
                BookingService.Availability x = free.get(l.assetId());
                return x == null ? l : new QuoteLine(l.assetId(), l.code(), l.name(), l.ratePerDay(), l.quantity(), l.lotPerDay(), l.days(), l.amount(),
                        x.free(), x.conflicts());
            });
        }
        return new Quote(days, lines, total);
    }

    /**
     * {@code GET /religious/rentals}: the hires (bookings with an item for hire or a hire charge) in reach (?from=&to=
     * &status=&branchId=): what is due (hire and damage), paid and owed; the totals and what came in each month.
     */
    public Rentals rentals(LocalDate from, LocalDate to, String status, UUID branchId) {
        require("RENTALS", "Rentals");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder();
        List<UUID> within = reachIds(branchId);
        if (within != null) {
            if (within.isEmpty()) w.append(" AND false");
            else {
                w.append(" AND k.branch_id IN (:branches)");
                p.put("branches", within);
            }
        }
        if (from != null) {
            w.append(" AND k.ends_at >= :from");
            p.put("from", from.atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        }
        if (to != null) {
            w.append(" AND k.starts_at < :to");
            p.put("to", to.plusDays(1).atStartOfDay(AppTime.ZONE).toOffsetDateTime());
        }
        if (status != null && !status.isBlank()) {
            w.append(" AND k.status = :status");
            p.put("status", status.strip().toUpperCase(Locale.ROOT));
        }
        List<RentalLine> list = cs.sql("""
                        SELECT k.id AS id, k.number AS number, COALESCE(k.customer_name, t.name) AS customer, k.starts_at AS starts, k.ends_at AS ends, k.status AS status,
                               k.currency AS currency, k.rental_amount AS rental, k.damage_charges AS damage, k.deposit AS deposit,
                               COALESCE((SELECT sum(x.amount) FROM rel_rental_payment x WHERE x.booking_id = k.id AND x.deleted_at IS NULL), 0) AS paid
                        FROM booking k LEFT JOIN third_party t ON t.id = k.third_party_id
                        WHERE k.deleted_at IS NULL AND k.status <> 'CANCELLED'
                          AND (k.rental_amount > 0 OR EXISTS (SELECT 1 FROM booking_item i JOIN asset a ON a.id = i.asset_id WHERE i.booking_id = k.id
                                                            AND i.deleted_at IS NULL AND a.category_id IN\s""" + RENTABLE + "))" + w
                        + " ORDER BY k.starts_at DESC LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    BigDecimal due = ((BigDecimal) r.get(7)).add((BigDecimal) r.get(8));
                    BigDecimal paid = (BigDecimal) r.get(10);
                    return new RentalLine((UUID) r.get(0), r.getString(1), r.getString(2), offset(r.get(3)), offset(r.get(4)), r.getString(5), r.getString(6),
                            (BigDecimal) r.get(7), (BigDecimal) r.get(8), (BigDecimal) r.get(9), due, paid, due.subtract(paid).max(BigDecimal.ZERO));
                });
        Map<String, BigDecimal> byMonth = new TreeMap<>();
        if (!list.isEmpty()) {
            cs.sql("SELECT to_char(x.paid_on, 'YYYY-MM') AS month, sum(x.amount) AS amount FROM rel_rental_payment x WHERE x.deleted_at IS NULL"
                            + " AND x.booking_id IN (:ids) GROUP BY 1").param("ids", list.stream().map(RentalLine::bookingId).toList())
                    .list(r -> byMonth.put(r.getString(0), (BigDecimal) r.get(1)));
        }
        BigDecimal due = list.stream().map(RentalLine::due).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal paid = list.stream().map(RentalLine::paid).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Rentals(list.size(), due, paid, due.subtract(paid).max(BigDecimal.ZERO), byMonth, list);
    }

    /**
     * {@code POST /religious/rentals/{bookingId}/payments}: a payment for a hire, receipted RCT-yyyy-nnnnn. 400
     * {@code AMOUNT_INVALID}, {@code METHOD_REQUIRED}, {@code DATE_IN_FUTURE}; 409 {@code OVERPAYMENT}, {@code BOOKING_CANCELLED}.
     */
    @Transactional
    public PaymentView pay(UUID bookingId, PaymentIn in) {
        require("RENTALS", "Rentals");
        RentalLine b = rentalInReach(bookingId);
        if ("CANCELLED".equals(b.status())) throw new ApiError(HttpStatus.CONFLICT, "This booking is cancelled.", "BOOKING_CANCELLED");
        if (in == null || in.method() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "How was it paid?", "METHOD_REQUIRED");
        cs.sql("SELECT id FROM booking WHERE id = :id FOR UPDATE").param("id", b.bookingId()).list(r -> r.get(0));
        BigDecimal amount = ReligiousRules.payment(in.amount(), rentalInReach(bookingId).balance());
        LocalDate on = in.paidOn() == null ? AppTime.today() : in.paidOn();
        if (on.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Not in the future.", "DATE_IN_FUTURE");
        RentalPayment x = new RentalPayment();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setBookingId(b.bookingId());
        x.setReceiptNumber(ReligiousRules.number("RCT", on.getYear(), counters.next(CurrentUser.organisationId(), "REL_RECEIPT-" + on.getYear())));
        x.setAmount(amount);
        x.setPaidOn(on);
        x.setMethod(in.method());
        x.setPayer(ReligiousRules.text(in.payer(), 160, "TEXT_TOO_LONG"));
        x.setReference(ReligiousRules.text(in.reference(), 100, "TEXT_TOO_LONG"));
        cs.save(x);
        cs.flush();
        return paymentView(x, b.number());
    }

    /** {@code GET /religious/rentals/{bookingId}/payments}: a hire's payments. */
    public List<PaymentView> payments(UUID bookingId) {
        require("RENTALS", "Rentals");
        RentalLine b = rentalInReach(bookingId);
        return RentalPayment.query(cs.getEm()).where(RentalPayment._bookingId, b.bookingId()).andWhereIsNull(RentalPayment._deletedAt)
                .orderByAsc(RentalPayment._paidOn).list().stream().map(x -> paymentView(x, b.number())).toList();
    }

    /** {@code GET /religious/rentals/payments/{id}/receipt}: the receipt (PDF). */
    public Document receipt(UUID paymentId) {
        require("RENTALS", "Rentals");
        RentalPayment x = RentalPayment.query(cs.getEm()).where(RentalPayment._id, paymentId).andWhereIsNull(RentalPayment._deletedAt).execute();
        if (x == null) throw new ApiError(HttpStatus.NOT_FOUND, "Payment not found", "PAYMENT_NOT_FOUND");
        RentalLine b = rentalInReach(x.getBookingId());
        ReportDocument.TableBuilder t = new ReportDocument.TableBuilder("Received", ReportLayouts.REL_RECEIPT);
        t.row("Hire " + b.number() + (b.startsAt() == null ? "" : " (" + DAY.format(b.startsAt().atZoneSameInstant(AppTime.ZONE)) + ")"), x.getAmount());
        t.row("Total due for the hire", b.due());
        t.row("Paid to date", b.paid());
        t.row("Balance", b.balance());
        List<ReportDocument.Fact> facts = List.of(new ReportDocument.Fact("Receipt", x.getReceiptNumber()),
                new ReportDocument.Fact("Date", DAY.format(x.getPaidOn())), new ReportDocument.Fact("Received from", x.getPayer() != null ? x.getPayer() : b.customer()),
                new ReportDocument.Fact("Paid by", label(x.getMethod().name()) + (x.getReference() == null ? "" : " (" + x.getReference() + ")")));
        ReportDocument doc = new ReportDocument("Receipt", organisations.current().getName(), facts, List.of(t.build()), null, null, true,
                List.of("Received by"));
        return new Document(x.getReceiptNumber() + ".pdf", ReportWriter.Format.PDF.contentType, ReportWriter.write(doc, ReportWriter.Format.PDF));
    }

    private RentalLine rentalInReach(UUID bookingId) {
        if (bookingId == null) throw new ApiError(HttpStatus.NOT_FOUND, "Booking not found", "BOOKING_NOT_FOUND");
        return rentals(null, null, null, null).list().stream().filter(l -> l.bookingId().equals(bookingId)).findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Booking not found", "BOOKING_NOT_FOUND"));
    }

    private PaymentView paymentView(RentalPayment x, String number) {
        return new PaymentView(x.getId(), x.getBookingId(), number, x.getReceiptNumber(), x.getAmount(), x.getPaidOn(), x.getMethod(), x.getPayer(),
                x.getReference(), x.getCreatedBy());
    }

    // ---- clergy postings

    /**
     * {@code POST /religious/postings}: a minister posted out of an assembly: the items in their care there (or those
     * named) handed over to their successor (returned from the one, held by the other), and the assembly's mission house
     * shows the successor as its resident minister. 400 {@code SAME_PERSON}, {@code NOTHING_TO_HAND_OVER}; 404.
     */
    @Transactional
    public PostingView post(PostingIn in) {
        require("CLERGY_POSTINGS", "Clergy postings");
        if (in == null || in.outgoingMembershipId() == null || in.incomingMembershipId() == null || in.branchId() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the minister leaving, the successor and the assembly.", "POSTING_INCOMPLETE");
        }
        if (in.outgoingMembershipId().equals(in.incomingMembershipId())) throw new ApiError(HttpStatus.BAD_REQUEST, "The successor is someone else.", "SAME_PERSON");
        Branch branch = branches.getReachable(in.branchId());
        UUID toBranch = in.toBranchId() == null ? null : branches.getReachable(in.toBranchId()).getId();
        Map<UUID, String> names = access.memberNames(List.of(in.outgoingMembershipId(), in.incomingMembershipId()));
        if (!names.containsKey(in.outgoingMembershipId()) || !names.containsKey(in.incomingMembershipId())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        }
        List<UUID> items;
        if (in.assetIds() != null && !in.assetIds().isEmpty()) {
            items = in.assetIds().stream().distinct().toList();
        } else {
            items = held(in.outgoingMembershipId(), branch.getId()).stream().map(HandedOver::assetId).toList();
        }
        if (items.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "The minister holds nothing at this assembly to hand over.", "NOTHING_TO_HAND_OVER");
        LocalDate on = in.effectiveOn() == null ? AppTime.today() : in.effectiveOn();
        Posting ps = new Posting();
        ps.setId(JavaUtils.genId());
        ps.setOrganisationId(CurrentUser.organisationId());
        ps.setNumber(ReligiousRules.number("POST", on.getYear(), counters.next(CurrentUser.organisationId(), "REL_POSTING-" + on.getYear())));
        ps.setOutgoingMembershipId(in.outgoingMembershipId());
        ps.setIncomingMembershipId(in.incomingMembershipId());
        ps.setBranchId(branch.getId());
        ps.setToBranchId(toBranch);
        ps.setEffectiveOn(on);
        ps.setNote(ReligiousRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        cs.save(ps);
        cs.flush();
        for (UUID id : items) {
            AssetService.AssetView a = assets.get(id);
            if (in.outgoingMembershipId().equals(a.custodianMembershipId())) {
                custody.returnAsset(id, new CustodyService.TakeBack(a.version(), null, null, "Handed over at posting " + ps.getNumber(), null));
                a = assets.get(id);
            }
            custody.assign(id, new CustodyService.HandOut(a.version(), in.incomingMembershipId(), null, null,
                    "Taken over at posting " + ps.getNumber(), null));
            PostingItem pi = new PostingItem();
            pi.setId(JavaUtils.genId());
            pi.setOrganisationId(CurrentUser.organisationId());
            pi.setPostingId(ps.getId());
            pi.setAssetId(id);
            cs.save(pi);
        }
        // the assembly's mission house: its resident minister
        Map<String, Object> p = new HashMap<>();
        String where = scope(branch.getId(), p);
        List<UUID> houses = cs.sql("""
                        SELECT a.id FROM asset a JOIN asset_category c ON c.id = a.category_id
                        WHERE a.deleted_at IS NULL AND a.branch_id = :branch AND COALESCE(c.template_code, c.code) = 'MISSION_HOUSES'""" + where)
                .params(withBranch(p, branch.getId())).list(r -> (UUID) r.get(0));
        for (UUID h : houses) {
            AssetService.AssetView now = assets.get(h);
            ObjectNode attrs = ((ObjectNode) now.attributes()).deepCopy();
            attrs.put("resident_minister", names.get(in.incomingMembershipId()));
            assets.update(h, new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, attrs, null));
        }
        cs.flush();
        return postingView(ps);
    }

    /**
     * {@code GET /religious/postings/holdings?membershipId=&branchId=}: what this person holds at this assembly and those
     * below it, as a posting hands it over when no items are named.
     */
    public List<HandedOver> holdings(UUID membershipId, UUID branchId) {
        require("CLERGY_POSTINGS", "Clergy postings");
        if (membershipId == null || branchId == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the minister and the assembly.", "POSTING_INCOMPLETE");
        }
        UUID branch = branches.getReachable(branchId).getId();
        if (!access.memberNames(List.of(membershipId)).containsKey(membershipId)) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        return held(membershipId, branch);
    }

    /** The assets in custody of this person at this branch and those below it (any sector), in reach. */
    private List<HandedOver> held(UUID membershipId, UUID branchId) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, p).replace(" AND a.sector_code = 'RELIGIOUS'", "");
        p.put("who", membershipId);
        return cs.sql("SELECT a.id AS id, a.code AS code, a.name AS name FROM asset a WHERE a.deleted_at IS NULL AND a.custodian_membership_id = :who"
                        + where + " ORDER BY a.code")
                .params(p).list(r -> new HandedOver((UUID) r.get(0), r.getString(1), r.getString(2)));
    }

    /** {@code GET /religious/postings}: the postings in reach (?branchId=), latest first. */
    public List<PostingView> postings(UUID branchId) {
        require("CLERGY_POSTINGS", "Clergy postings");
        List<UUID> within = reachIds(branchId);
        return Posting.query(cs.getEm()).whereIsNull(Posting._deletedAt).orderByDesc(Posting._effectiveOn).list().stream()
                .filter(x -> within == null || within.contains(x.getBranchId())).map(this::postingView).toList();
    }

    /** {@code GET /religious/postings/{id}/handover}: the handover note (PDF) for both ministers to sign. */
    public Document handover(UUID id) {
        require("CLERGY_POSTINGS", "Clergy postings");
        Posting ps = Posting.query(cs.getEm()).where(Posting._id, id).andWhereIsNull(Posting._deletedAt).execute();
        List<UUID> within = reachIds(null);
        if (ps == null || (within != null && !within.contains(ps.getBranchId()))) throw new ApiError(HttpStatus.NOT_FOUND, "Posting not found", "POSTING_NOT_FOUND");
        PostingView v = postingView(ps);
        ReportDocument.TableBuilder t = new ReportDocument.TableBuilder("Items handed over", ReportLayouts.REL_POSTING_ITEMS);
        v.items().forEach(i -> t.row(i.code(), i.name(), v.outgoingName(), v.incomingName()));
        List<ReportDocument.Fact> facts = new ArrayList<>(List.of(new ReportDocument.Fact("Posting", v.number()),
                new ReportDocument.Fact("Assembly", v.branchName()), new ReportDocument.Fact("Effective", DAY.format(v.effectiveOn())),
                new ReportDocument.Fact("Outgoing minister", v.outgoingName()), new ReportDocument.Fact("Incoming minister", v.incomingName())));
        if (v.toBranchName() != null) facts.add(new ReportDocument.Fact("Posted to", v.toBranchName()));
        ReportDocument doc = new ReportDocument("Handover at a posting", organisations.current().getName(), facts, List.of(t.build()), null, null, true,
                List.of("Outgoing: " + v.outgoingName(), "Incoming: " + v.incomingName(), "Witness"));
        return new Document(v.number() + ".pdf", ReportWriter.Format.PDF.contentType, ReportWriter.write(doc, ReportWriter.Format.PDF));
    }

    private PostingView postingView(Posting ps) {
        Map<UUID, String> names = access.memberNames(List.of(ps.getOutgoingMembershipId(), ps.getIncomingMembershipId()));
        List<HandedOver> items = cs.sql("SELECT a.id AS id, a.code AS code, a.name AS name FROM rel_posting_item i JOIN asset a ON a.id = i.asset_id"
                        + " WHERE i.posting_id = :p AND i.deleted_at IS NULL ORDER BY a.code").param("p", ps.getId())
                .list(r -> new HandedOver((UUID) r.get(0), r.getString(1), r.getString(2)));
        String branchName = cs.sql("SELECT name FROM branch WHERE id = :id").param("id", ps.getBranchId()).scalar(String.class);
        String toName = ps.getToBranchId() == null ? null : cs.sql("SELECT name FROM branch WHERE id = :id").param("id", ps.getToBranchId()).scalar(String.class);
        return new PostingView(ps.getId(), ps.getNumber(), ps.getOutgoingMembershipId(), names.get(ps.getOutgoingMembershipId()), ps.getIncomingMembershipId(),
                names.get(ps.getIncomingMembershipId()), ps.getBranchId(), branchName, ps.getToBranchId(), toName, ps.getEffectiveOn(), ps.getNote(), items,
                ps.getCreatedBy());
    }

    // ---- trustees and their resolutions

    /** {@code GET /religious/trustees}: the trustees serving. */
    public List<TrusteeView> trustees() {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        List<Trustee> rows = Trustee.query(cs.getEm()).where(Trustee._active, true).andWhereIsNull(Trustee._deletedAt).orderByAsc(Trustee._appointedOn).list();
        Map<UUID, String> names = access.memberNames(rows.stream().map(Trustee::getMembershipId).toList());
        return rows.stream().map(t -> new TrusteeView(t.getId(), t.getMembershipId(), names.get(t.getMembershipId()), t.getAppointedOn())).toList();
    }

    /** {@code POST /religious/trustees}: a member appointed trustee. 409 {@code ALREADY_TRUSTEE}; 404. */
    @Transactional
    public List<TrusteeView> appoint(TrusteeIn in) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        if (in == null || in.membershipId() == null || access.memberNames(List.of(in.membershipId())).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        }
        boolean already = Trustee.query(cs.getEm()).where(Trustee._membershipId, in.membershipId()).andWhere(Trustee._active, true)
                .andWhereIsNull(Trustee._deletedAt).count() > 0;
        if (already) throw new ApiError(HttpStatus.CONFLICT, "Already a trustee.", "ALREADY_TRUSTEE");
        Trustee t = new Trustee();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(CurrentUser.organisationId());
        t.setMembershipId(in.membershipId());
        t.setAppointedOn(in.appointedOn() == null ? AppTime.today() : in.appointedOn());
        cs.save(t);
        cs.flush();
        return trustees();
    }

    /** {@code DELETE /religious/trustees/{id}}: a trustee stands down. */
    @Transactional
    public List<TrusteeView> standDown(UUID id) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        Trustee t = id == null ? null : Trustee.query(cs.getEm()).where(Trustee._id, id).andWhereIsNull(Trustee._deletedAt).execute();
        if (t == null) throw new ApiError(HttpStatus.NOT_FOUND, "Trustee not found", "TRUSTEE_NOT_FOUND");
        t.setActive(false);
        cs.save(t);
        cs.flush();
        return trustees();
    }

    /** {@code GET /religious/resolutions?status=}: the resolutions put to the trustees, latest first. */
    public List<ResolutionView> resolutions(Resolution.Status status) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        return Resolution.query(cs.getEm()).whereIsNull(Resolution._deletedAt).orderByDesc(Resolution._createdAt).list().stream()
                .filter(r -> status == null || r.getStatus() == status).map(this::resolutionView).toList();
    }

    /**
     * {@code POST /religious/resolutions}: a resolution put to the trustees on property vested in them (TR-yyyy-nnnnn);
     * carried by a simple majority of the trustees serving. 400 {@code ASSETS_REQUIRED}, {@code NOT_VESTED},
     * {@code REASON_REQUIRED}; 409 {@code NO_TRUSTEES}.
     */
    @Transactional
    public ResolutionView propose(ResolutionIn in) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        if (in == null || in.action() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the trustees are asked to approve.", "ACTION_REQUIRED");
        if (in.assetIds() == null || in.assetIds().isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the property.", "ASSETS_REQUIRED");
        for (UUID a : in.assetIds()) {
            ledger.reachable(a);
            String vested = cs.sql("SELECT attributes ->> 'trustees_vested' FROM asset WHERE id = :id").param("id", a).scalar(String.class);
            if (!"true".equalsIgnoreCase(vested)) throw new ApiError(HttpStatus.BAD_REQUEST, "Only property vested in the trustees goes to them.", "NOT_VESTED");
        }
        int serving = trustees().size();
        if (serving == 0) throw new ApiError(HttpStatus.CONFLICT, "Appoint the trustees first.", "NO_TRUSTEES");
        Resolution r = new Resolution();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setNumber(ReligiousRules.number("TR", AppTime.today().getYear(), counters.next(CurrentUser.organisationId(), "REL_RESOLUTION-" + AppTime.today().getYear())));
        r.setAction(in.action());
        r.setAssetIds(new ArrayList<>(in.assetIds().stream().distinct().toList()));
        r.setReason(ReligiousRules.required(in.reason(), 2000, "REASON_REQUIRED", "Give the reason."));
        r.setQuorum(ReligiousRules.quorum(serving));
        cs.save(r);
        cs.flush();
        return resolutionView(r);
    }

    /**
     * {@code POST /religious/resolutions/{id}/vote} {version, approve, note}: a trustee's vote (once each); carried at
     * the quorum, lost once it can no longer be reached. 403-free: 409 {@code NOT_A_TRUSTEE}, {@code ALREADY_VOTED},
     * {@code RESOLUTION_DECIDED}.
     */
    @Transactional
    public ResolutionView vote(UUID id, VoteIn in) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        Resolution r = resolution(id);
        lock(r, in == null ? null : in.version());
        if (r.getStatus() != Resolution.Status.PENDING) throw new ApiError(HttpStatus.CONFLICT, "This resolution is decided.", "RESOLUTION_DECIDED");
        UUID me = CurrentUser.membershipId();
        boolean trustee = Trustee.query(cs.getEm()).where(Trustee._membershipId, me).andWhere(Trustee._active, true).andWhereIsNull(Trustee._deletedAt).count() > 0;
        if (!trustee) throw new ApiError(HttpStatus.CONFLICT, "Only a trustee votes.", "NOT_A_TRUSTEE");
        boolean voted = ResolutionVote.query(cs.getEm()).where(ResolutionVote._resolutionId, r.getId()).andWhere(ResolutionVote._membershipId, me)
                .andWhereIsNull(ResolutionVote._deletedAt).count() > 0;
        if (voted) throw new ApiError(HttpStatus.CONFLICT, "You have voted on this resolution.", "ALREADY_VOTED");
        if (in.approve() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "For or against?", "VOTE_REQUIRED");
        ResolutionVote v = new ResolutionVote();
        v.setId(JavaUtils.genId());
        v.setOrganisationId(CurrentUser.organisationId());
        v.setResolutionId(r.getId());
        v.setMembershipId(me);
        v.setApprove(in.approve());
        v.setNote(ReligiousRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        cs.save(v);
        cs.flush();
        List<ResolutionVote> votes = votes(r.getId());
        int approve = (int) votes.stream().filter(ResolutionVote::isApprove).count();
        Resolution.Status s = ReligiousRules.outcome(approve, votes.size() - approve, trustees().size(), r.getQuorum());
        if (s != Resolution.Status.PENDING) {
            r.setStatus(s);
            r.setDecidedAt(AppTime.now());
            cs.save(r);
            cs.flush();
        }
        return resolutionView(r);
    }

    /** {@code POST /religious/resolutions/{id}/withdraw} {version}: a pending resolution withdrawn. */
    @Transactional
    public ResolutionView withdraw(UUID id, VoteIn in) {
        require("TRUSTEE_APPROVALS", "Trustee approvals");
        Resolution r = resolution(id);
        lock(r, in == null ? null : in.version());
        if (r.getStatus() != Resolution.Status.PENDING) throw new ApiError(HttpStatus.CONFLICT, "This resolution is decided.", "RESOLUTION_DECIDED");
        r.setStatus(Resolution.Status.WITHDRAWN);
        r.setDecidedAt(AppTime.now());
        cs.save(r);
        cs.flush();
        return resolutionView(r);
    }

    private Resolution resolution(UUID id) {
        Resolution r = id == null ? null : Resolution.query(cs.getEm()).where(Resolution._id, id).andWhereIsNull(Resolution._deletedAt).execute();
        if (r == null) throw new ApiError(HttpStatus.NOT_FOUND, "Resolution not found", "RESOLUTION_NOT_FOUND");
        return r;
    }

    private List<ResolutionVote> votes(UUID resolution) {
        return ResolutionVote.query(cs.getEm()).where(ResolutionVote._resolutionId, resolution).andWhereIsNull(ResolutionVote._deletedAt)
                .orderByAsc(ResolutionVote._createdAt).list();
    }

    private ResolutionView resolutionView(Resolution r) {
        List<ResolutionVote> votes = votes(r.getId());
        Map<UUID, String> names = access.memberNames(votes.stream().map(ResolutionVote::getMembershipId).toList());
        List<HandedOver> items = cs.sql("SELECT a.id AS id, a.code AS code, a.name AS name FROM asset a WHERE a.id IN (:ids) ORDER BY a.code")
                .param("ids", r.getAssetIds()).list(x -> new HandedOver((UUID) x.get(0), x.getString(1), x.getString(2)));
        UUID me = CurrentUser.membershipId();
        return new ResolutionView(r.getId(), r.getNumber(), r.getAction(), items, r.getReason(), r.getQuorum(), trustees().size(), r.getStatus(), r.getDecidedAt(),
                votes.stream().map(v -> new VoteView(v.getMembershipId(), names.get(v.getMembershipId()), v.isApprove(), v.getNote(), v.getCreatedAt())).toList(),
                votes.stream().anyMatch(v -> v.getMembershipId().equals(me)), r.getCreatedBy(), personName(r.getCreatedBy()), r.getCreatedAt(), r.getVersion());
    }

    // ---- helpers

    /** The name of the member of this organisation with this email (the email when they have no name or left). */
    private String personName(String email) {
        if (email == null) return null;
        String name = cs.sql("""
                        SELECT COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text) FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.organisation_id = :org AND lower(u.email::text) = lower(:email) LIMIT 1""")
                .param("org", CurrentUser.organisationId()).param("email", email).scalar(String.class);
        return name == null ? email : name;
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

    private List<UUID> reachIds(UUID branchId) {
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId == null) return within;
        String path = branches.getReachable(branchId).getPath();
        List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
        return within == null ? subtree : subtree.stream().filter(within::contains).toList();
    }

    /** The asset filter (on {@code a}): the RELIGIOUS sector, the branches in reach (narrowed to a branch and those below), the sector reach. */
    private String scope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'RELIGIOUS'");
        List<UUID> within = reachIds(branchId);
        if (within != null) {
            if (within.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all() && !sectors.codes().contains("RELIGIOUS")) w.append(" AND false");
        return w.toString();
    }

    private static Map<String, Object> withBranch(Map<String, Object> p, UUID branch) {
        Map<String, Object> q = new HashMap<>(p);
        q.put("branch", branch);
        return q;
    }

    private static String label(String code) {
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static LocalDate date(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return LocalDate.parse(v.strip().substring(0, Math.min(10, v.strip().length())));
        } catch (RuntimeException e) {
            return null;
        }
    }

    static OffsetDateTime offset(Object v) {
        return switch (v) {
            case null -> null;
            case OffsetDateTime o -> o;
            case java.time.Instant i -> i.atOffset(java.time.ZoneOffset.UTC);
            case java.sql.Timestamp t -> t.toInstant().atOffset(java.time.ZoneOffset.UTC);
            case java.time.ZonedDateTime z -> z.toOffsetDateTime();
            default -> OffsetDateTime.parse(v.toString());
        };
    }
}
