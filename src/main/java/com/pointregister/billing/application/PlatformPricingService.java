package com.pointregister.billing.application;

import com.pointregister.billing.domain.Invoice;
import com.pointregister.billing.domain.InvoiceLine;
import com.pointregister.billing.domain.PriceAgreement;
import com.pointregister.billing.domain.Subscription;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.Mailer;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;

/**
 * The platform console's side of the pricing changes: the one-off charge catalogue, an organisation's agreed prices,
 * manual invoices for one-off charges (made as drafts, then sent), applying a coupon (FOUNDING30) and moving a sector to
 * a quoted tier (Enterprise). Catalogue changes run on the platform connection; everything in an organisation runs as
 * the system with the organisation bound. Every change is written to the platform audit log.
 */
@Service
public class PlatformPricingService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK);
    private static final Set<String> UNITS = Set.of("EACH", "DAY", "FIXED");
    private static final int MAX_LINES = 50;

    private final PlatformDb db;
    private final PlatformAudit audit;
    private final CrudService cs;
    private final PriceBook book;
    private final BillingCore core;
    private final SubscriptionService subscriptions;
    private final InvoiceService invoices;
    private final BillingNotices notices;
    private final Mailer mailer;
    private final TransactionTemplate tx;

    PlatformPricingService(PlatformDb db, PlatformAudit audit, CrudService cs, PriceBook book, BillingCore core, SubscriptionService subscriptions,
                           InvoiceService invoices, BillingNotices notices, Mailer mailer, PlatformTransactionManager transactions) {
        this.db = db;
        this.audit = audit;
        this.cs = cs;
        this.book = book;
        this.core = core;
        this.subscriptions = subscriptions;
        this.invoices = invoices;
        this.notices = notices;
        this.mailer = mailer;
        this.tx = new TransactionTemplate(transactions);
    }

    // ---- the one-off charge catalogue

    /** {@code defaultUnitPrice} null: quoted each time ({@code clearPrice: true} on a change makes it quoted again). */
    public record ChargeIn(String code, String name, String description, String unit, BigDecimal defaultUnitPrice, Boolean clearPrice,
                           String currency, Boolean taxable, Boolean active, Long version) {
    }

    public record ChargeRow(String code, String name, String description, String unit, BigDecimal defaultUnitPrice, String currency,
                            boolean taxable, boolean active, long version) {
    }

    public List<ChargeRow> charges() {
        return db.inTransaction(this::charges);
    }

    private List<ChargeRow> charges(JdbcTemplate jdbc) {
        return jdbc.query("""
                        SELECT code, name, description, unit, default_unit_price, currency, taxable, is_active, version
                        FROM one_off_charge ORDER BY is_active DESC, name""",
                (rs, n) -> new ChargeRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5),
                        rs.getString(6), rs.getBoolean(7), rs.getBoolean(8), rs.getLong(9)));
    }

    /** Adds a charge. 400 {@code CHARGE_INVALID}; 409 {@code CHARGE_EXISTS}. */
    public List<ChargeRow> createCharge(PlatformAdmin admin, ChargeIn in, HttpServletRequest http) {
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the charge.", "CHARGE_INVALID");
        String code = in.code() == null ? "" : in.code().strip().toUpperCase(Locale.ROOT);
        if (!code.matches("^[A-Z][A-Z0-9_]{1,39}$")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A code is 2-40 capital letters, digits or _.", "CHARGE_INVALID");
        }
        String name = BillingRules.text(in.name(), 120, "The name");
        if (name == null) throw new ApiError(HttpStatus.BAD_REQUEST, "A charge needs a name.", "CHARGE_INVALID");
        String description = BillingRules.text(in.description(), 500, "The description");
        String unit = unit(in.unit() == null ? "FIXED" : in.unit());
        BigDecimal price = price(in.defaultUnitPrice());
        String currency = currency(in.currency() == null ? "GHS" : in.currency());
        return db.inTransaction(jdbc -> {
            Integer taken = jdbc.queryForObject("SELECT count(*) FROM one_off_charge WHERE code = ?", Integer.class, code);
            if (taken != null && taken > 0) throw new ApiError(HttpStatus.CONFLICT, "A charge with this code exists.", "CHARGE_EXISTS");
            jdbc.update("""
                            INSERT INTO one_off_charge (code, name, description, unit, default_unit_price, currency, taxable, is_active, created_by)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    code, name, description, unit, price, currency, in.taxable() == null || in.taxable(), in.active() == null || in.active(),
                    "platform:" + admin.email());
            audit.write(jdbc, admin.id(), "BILLING_CHARGE_CREATED", null, Map.of("code", code), http);
            return charges(jdbc);
        });
    }

    /** Changes a charge (only what is sent; its code never changes). 404 {@code CHARGE_NOT_FOUND}; 409 {@code VERSION_CONFLICT}. */
    public List<ChargeRow> updateCharge(PlatformAdmin admin, String code, ChargeIn in, HttpServletRequest http) {
        String c = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        return db.inTransaction(jdbc -> {
            ChargeRow before = charges(jdbc).stream().filter(r -> r.code().equals(c)).findFirst()
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Charge not found", "CHARGE_NOT_FOUND"));
            if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the charge.", "CHARGE_INVALID");
            if (in.version() == null || in.version() != before.version()) {
                throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
            }
            String name = BillingRules.text(in.name(), 120, "The name");
            String description = BillingRules.text(in.description(), 500, "The description");
            BigDecimal price = Boolean.TRUE.equals(in.clearPrice()) ? null
                    : in.defaultUnitPrice() != null ? price(in.defaultUnitPrice()) : before.defaultUnitPrice();
            jdbc.update("""
                            UPDATE one_off_charge SET name = ?, description = ?, unit = ?, default_unit_price = ?, currency = ?, taxable = ?,
                                   is_active = ?, version = version + 1, updated_at = now(), updated_by = ? WHERE code = ?""",
                    name == null ? before.name() : name, in.description() == null ? before.description() : description,
                    in.unit() == null ? before.unit() : unit(in.unit()), price,
                    in.currency() == null ? before.currency() : currency(in.currency()), in.taxable() == null ? before.taxable() : in.taxable(),
                    in.active() == null ? before.active() : in.active(), "platform:" + admin.email(), c);
            audit.write(jdbc, admin.id(), "BILLING_CHARGE_CHANGED", null, Map.of("code", c), http);
            return charges(jdbc);
        });
    }

    private static String unit(String unit) {
        String u = unit.strip().toUpperCase(Locale.ROOT);
        if (!UNITS.contains(u)) throw new ApiError(HttpStatus.BAD_REQUEST, "The unit is EACH, DAY or FIXED.", "CHARGE_INVALID");
        return u;
    }

    private static BigDecimal price(BigDecimal p) {
        if (p == null) return null;
        if (p.signum() < 0 || p.compareTo(new BigDecimal("9999999999")) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A price is 0 or more.", "CHARGE_INVALID");
        }
        return BillingRules.money(p);
    }

    private static String currency(String c) {
        String v = c.strip().toUpperCase(Locale.ROOT);
        if (!v.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is 3 capital letters.", "CURRENCY_INVALID");
        return v;
    }

    // ---- in an organisation

    /** Runs work in the organisation, as the system with it bound. 404 {@code ORGANISATION_NOT_FOUND}. */
    <T> T inOrganisation(UUID org, Function<UUID, T> work) {
        // asset_platform reads only some of organisation's columns (V7, V14), not deleted_at: like the console's other
        // organisation lookups, this checks the id alone
        Integer n = db.inTransaction(jdbc -> jdbc.queryForObject("SELECT count(*) FROM organisation WHERE id = ?", Integer.class, org));
        if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Organisation not found", "ORGANISATION_NOT_FOUND");
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            return work.apply(org);
        }));
    }

    private void audit(PlatformAdmin admin, String action, UUID org, Map<String, ?> details, HttpServletRequest http) {
        db.inTransaction(jdbc -> {
            audit.write(jdbc, admin.id(), action, org, details, http);
            return null;
        });
    }

    // ---- agreed prices

    /** {@code sectorCode} null: every sector on the tier; {@code endsOn} null: open-ended; {@code currency} default GHS. */
    public record AgreementIn(String sectorCode, String tierCode, String interval, BigDecimal amount, String currency, LocalDate startsOn,
                              LocalDate endsOn, Boolean allowDiscounts, String reference, String note) {
    }

    /** {@code inForce}: it prices the organisation's lines today. */
    public record AgreementRow(UUID id, String sectorCode, String tierCode, Subscription.Interval interval, BigDecimal amount, String currency,
                               LocalDate startsOn, LocalDate endsOn, boolean allowDiscounts, String reference, String note, OffsetDateTime endedEarlyAt,
                               boolean inForce, String createdBy, OffsetDateTime createdAt, long version) {
    }

    public record EndAgreement(String reason) {
    }

    /** {@code GET /platform/organisations/{id}/price-agreements}: newest first. */
    public List<AgreementRow> agreements(UUID org) {
        return inOrganisation(org, this::agreementRows);
    }

    private List<AgreementRow> agreementRows(UUID org) {
        LocalDate today = AppTime.today();
        return PriceAgreement.query(cs.getEm()).where(PriceAgreement._organisationId, org).andWhereIsNull(PriceAgreement._deletedAt)
                .orderByDesc(PriceAgreement._startsOn).list().stream()
                .map(a -> new AgreementRow(a.getId(), a.getSectorCode(), a.getTierCode(), a.getBillingInterval(), a.getAmount(), a.getCurrency(),
                        a.getStartsOn(), a.getEndsOn(), a.isAllowDiscounts(), a.getReference(), a.getNote(), a.getEndedEarlyAt(),
                        !a.getStartsOn().isAfter(today) && (a.getEndsOn() == null || !a.getEndsOn().isBefore(today)), a.getCreatedBy(),
                        a.getCreatedAt(), a.getVersion()))
                .toList();
    }

    /**
     * {@code POST /platform/organisations/{id}/price-agreements}: agrees a price. The renewal made ahead is issued again at
     * it. 400 {@code AGREEMENT_INVALID}, {@code TIER_UNKNOWN}, {@code SECTOR_NOT_FOUND}; 404 {@code ORGANISATION_NOT_FOUND};
     * 409 {@code AGREEMENT_OVERLAP} (another agreement for the sector, tier and interval shares a day).
     */
    public List<AgreementRow> createAgreement(PlatformAdmin admin, UUID org, AgreementIn in, HttpServletRequest http) {
        Map<String, Object> details = new LinkedHashMap<>();
        List<AgreementRow> rows = inOrganisation(org, o -> {
            if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the agreement.", "AGREEMENT_INVALID");
            PriceBook.Tier tier = book.requireTier(in.tierCode());
            if (tier.free()) throw new ApiError(HttpStatus.BAD_REQUEST, "A free tier has no price to agree.", "AGREEMENT_INVALID");
            Subscription.Interval interval;
            try {
                interval = Subscription.Interval.valueOf(in.interval() == null ? "" : in.interval().strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The interval is MONTHLY or YEARLY.", "AGREEMENT_INVALID");
            }
            if (in.amount() == null || in.amount().signum() < 0 || in.amount().compareTo(new BigDecimal("9999999999")) > 0) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The amount is 0 or more.", "AGREEMENT_INVALID");
            }
            if (in.startsOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say when the agreement starts.", "AGREEMENT_INVALID");
            if (in.endsOn() != null && in.endsOn().isBefore(in.startsOn())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The agreement ends on or after its first day.", "AGREEMENT_INVALID");
            }
            String sector = in.sectorCode() == null || in.sectorCode().isBlank() ? null : in.sectorCode().strip().toUpperCase(Locale.ROOT);
            if (sector != null) {
                Long has = cs.sql("SELECT count(*) FROM organisation_sector WHERE organisation_id = :org AND sector_code = :s AND deleted_at IS NULL")
                        .param("org", o).param("s", sector).scalar(Long.class);
                if (has == null || has == 0) throw new ApiError(HttpStatus.BAD_REQUEST, "The organisation has no such sector.", "SECTOR_NOT_FOUND");
                if (!tier.openTo(sector)) throw new ApiError(HttpStatus.BAD_REQUEST, "The tier is not open to this sector.", "TIER_NOT_OPEN");
            }
            Subscription s = core.find(o) == null ? null : core.lock(o);
            String currency = currency(in.currency() == null ? (s == null ? "GHS" : s.getCurrency()) : in.currency());
            if (s != null && !currency.equals(s.getCurrency())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The organisation is billed in " + s.getCurrency() + ": agree the price in it.",
                        "CURRENCY_MISMATCH");
            }
            String reference = BillingRules.text(in.reference(), 60, "The reference");
            String note = BillingRules.text(in.note(), 500, "The note");
            for (PriceAgreement a : PriceAgreement.query(cs.getEm()).where(PriceAgreement._organisationId, o)
                    .andWhere(PriceAgreement._tierCode, tier.code()).andWhere(PriceAgreement._billingInterval, interval)
                    .andWhereIsNull(PriceAgreement._deletedAt).list()) {
                boolean sameSector = a.getSectorCode() == null || sector == null || a.getSectorCode().equals(sector);
                if (sameSector && BillingRules.overlaps(a.getStartsOn(), a.getEndsOn(), in.startsOn(), in.endsOn())) {
                    throw new ApiError(HttpStatus.CONFLICT, "Another agreement for this tier covers some of these days"
                            + (a.getReference() == null ? "" : " (ref " + a.getReference() + ")") + ". End it first.", "AGREEMENT_OVERLAP");
                }
            }
            PriceAgreement a = new PriceAgreement();
            a.setId(JavaUtils.genId());
            a.setOrganisationId(o);
            a.setSectorCode(sector);
            a.setTierCode(tier.code());
            a.setBillingInterval(interval);
            a.setAmount(BillingRules.money(in.amount()));
            a.setCurrency(currency);
            a.setStartsOn(in.startsOn());
            a.setEndsOn(in.endsOn());
            a.setAllowDiscounts(Boolean.TRUE.equals(in.allowDiscounts()));
            a.setReference(reference);
            a.setNote(note);
            a.setCreatedBy("platform:" + admin.email());
            cs.save(a);
            // the next cycle's renewal, made ahead, is issued again at the agreed price
            if (s != null) core.replacePendingRenewal(o, s);
            List<AgreementRow> all = agreementRows(o);
            all.stream().filter(r -> r.id().equals(a.getId())).findFirst().ifPresent(r -> details.putAll(details(r)));
            return all;
        });
        audit(admin, "PRICE_AGREEMENT_CREATED", org, details, http);
        return rows;
    }

    /**
     * {@code POST /platform/price-agreements/{id}/end}: the agreement prices nothing from today (it ends yesterday, so a
     * replacement can start today; one starting today or later is withdrawn); the next renewal is at the list price. 404 {@code AGREEMENT_NOT_FOUND}; 409 {@code AGREEMENT_ENDED}.
     */
    public List<AgreementRow> endAgreement(PlatformAdmin admin, UUID id, EndAgreement in, HttpServletRequest http) {
        List<UUID> found = db.inTransaction(jdbc -> jdbc.query("SELECT organisation_id FROM price_agreement WHERE id = ? AND deleted_at IS NULL",
                (rs, n) -> rs.getObject(1, UUID.class), id));
        if (found.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Agreement not found", "AGREEMENT_NOT_FOUND");
        UUID org = found.getFirst();
        String reason = BillingRules.text(in == null ? null : in.reason(), 500, "The reason");
        Map<String, Object> details = new LinkedHashMap<>();
        List<AgreementRow> rows = inOrganisation(org, o -> {
            Subscription s = core.find(o) == null ? null : core.lock(o);
            PriceAgreement a = PriceAgreement.query(cs.getEm()).where(PriceAgreement._organisationId, o).andWhere(PriceAgreement._id, id)
                    .andWhereIsNull(PriceAgreement._deletedAt).execute();
            if (a == null) throw new ApiError(HttpStatus.NOT_FOUND, "Agreement not found", "AGREEMENT_NOT_FOUND");
            cs.getEm().refresh(a, LockModeType.PESSIMISTIC_WRITE);
            LocalDate today = AppTime.today();
            if (a.getEndsOn() != null && a.getEndsOn().isBefore(today)) {
                // ended already (on its day, or early)
                throw new ApiError(HttpStatus.CONFLICT, "This agreement has ended already.", "AGREEMENT_ENDED");
            }
            details.put("reference", a.getReference());
            details.put("tier", a.getTierCode());
            // it prices nothing from today (a replacement can start today); one starting today or later is withdrawn
            if (!a.getStartsOn().isBefore(today)) {
                a.setDeletedAt(AppTime.now());
                details.put("withdrawn", true);
            } else {
                a.setEndsOn(today.minusDays(1));
                details.put("endsOn", today.minusDays(1).toString());
            }
            a.setEndedEarlyAt(AppTime.now());
            if (reason != null) a.setNote(BillingRules.text((a.getNote() == null ? "" : a.getNote() + "\n") + "Ended: " + reason, 500, "The note"));
            cs.save(a);
            if (s != null) core.replacePendingRenewal(o, s);
            return agreementRows(o);
        });
        if (reason != null) details.put("reason", reason);
        audit(admin, "PRICE_AGREEMENT_ENDED", org, details, http);
        return rows;
    }

    private static Map<String, Object> details(AgreementRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tier", r.tierCode());
        m.put("interval", r.interval().name());
        m.put("amount", r.amount().toPlainString());
        m.put("currency", r.currency());
        m.put("startsOn", r.startsOn().toString());
        if (r.sectorCode() != null) m.put("sector", r.sectorCode());
        if (r.endsOn() != null) m.put("endsOn", r.endsOn().toString());
        if (r.reference() != null) m.put("reference", r.reference());
        return m;
    }

    // ---- manual invoices

    /**
     * {@code unitPrice}: the catalogue's when left out (a quoted charge needs one); {@code quantity} default 1. No
     * {@code chargeCode}: a free-text line, with its description and unit price (taxable unless {@code taxable: false}).
     */
    public record ManualLineIn(String chargeCode, String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal lineDiscount,
                               Boolean taxable) {
        public ManualLineIn(String chargeCode, String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal lineDiscount) {
            this(chargeCode, description, quantity, unitPrice, lineDiscount, null);
        }
    }

    public record ManualInvoiceIn(List<ManualLineIn> lines) {
    }

    /**
     * {@code POST /platform/organisations/{id}/invoices}: a manual invoice of one-off charges, made as a DRAFT the owner
     * does not see until it is sent. VAT on the taxable lines only; no coupon, no multi-sector discount, no credit.
     * 400 {@code CHARGE_UNKNOWN}, {@code PRICE_REQUIRED}, {@code INVOICE_INVALID}, {@code CURRENCY_MISMATCH};
     * 404 {@code ORGANISATION_NOT_FOUND}.
     */
    public InvoiceService.InvoiceView createManualInvoice(PlatformAdmin admin, UUID org, ManualInvoiceIn in, HttpServletRequest http) {
        InvoiceService.InvoiceView v = draftManualInvoice(org, in);
        audit(admin, "BILLING_MANUAL_INVOICE_CREATED", org, Map.of("invoice", v.id().toString(), "total", v.total().toPlainString(),
                "currency", v.currency()), http);
        return v;
    }

    /** The draft itself, with no platform audit (the console's call audits it; the demo data calls this). */
    public InvoiceService.InvoiceView draftManualInvoice(UUID org, ManualInvoiceIn in) {
        return inOrganisation(org, o -> {
            if (in == null || in.lines() == null || in.lines().isEmpty() || in.lines().size() > MAX_LINES) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "An invoice has 1 to " + MAX_LINES + " lines.", "INVOICE_INVALID");
            }
            Subscription s = core.lock(o);
            List<BillingRules.ManualLine> lines = new ArrayList<>();
            for (ManualLineIn l : in.lines()) lines.add(manualLine(l, s.getCurrency()));
            BillingRules.PricedManual p = BillingRules.priceManual(lines, book.taxes());
            LocalDate today = AppTime.today();
            Invoice inv = new Invoice();
            inv.setId(JavaUtils.genId());
            inv.setOrganisationId(o);
            inv.setSubscriptionId(s.getId());
            // the number is given when it is sent: drafts leave no gaps in the numbering
            inv.setNumber("DRAFT-" + inv.getId());
            inv.setKind(Invoice.Kind.MANUAL);
            inv.setStatus(Invoice.Status.DRAFT);
            inv.setBillingInterval(s.getBillingInterval());
            inv.setPeriodStart(today);
            inv.setPeriodEnd(today);
            inv.setCurrency(s.getCurrency());
            inv.setIssuedOn(today);
            inv.setDueOn(today.plusDays(BillingRules.BANK_TRANSFER_DAYS));
            inv.setAttempts(0);
            inv.setCreditApplied(BigDecimal.ZERO.setScale(2));
            inv.setBilledTo(JSON.writeValueAsString(Map.of()));
            setTotals(inv, p);
            cs.save(inv);
            int n = 0;
            for (BillingRules.ManualLine l : lines) {
                InvoiceLine line = new InvoiceLine();
                line.setId(JavaUtils.genId());
                line.setOrganisationId(o);
                line.setInvoiceId(inv.getId());
                line.setOneOffChargeCode(l.chargeCode());
                line.setDescription(l.description());
                line.setQuantity(l.quantity());
                line.setUnitPrice(l.unitPrice());
                line.setLineDiscount(BillingRules.money(l.lineDiscount()));
                line.setTaxable(l.taxable());
                line.setPeriodStart(today);
                line.setPeriodEnd(today);
                line.setListAmount(l.gross());
                line.setDays(1);
                line.setPeriodDays(1);
                line.setDiscountPercent(BigDecimal.ZERO);
                line.setDiscount(BillingRules.money(l.lineDiscount()));
                line.setCouponDiscount(BigDecimal.ZERO.setScale(2));
                line.setAmount(l.amount());
                line.setSortOrder(n++);
                cs.save(line);
            }
            return invoices.view(inv, true);
        });
    }

    private BillingRules.ManualLine manualLine(ManualLineIn l, String currency) {
        if (l == null) throw new ApiError(HttpStatus.BAD_REQUEST, "A line is missing.", "INVOICE_INVALID");
        String code = l.chargeCode() == null || l.chargeCode().isBlank() ? null : l.chargeCode().strip().toUpperCase(Locale.ROOT);
        Object[] c;
        if (code == null) {
            // a free-text line: its own description and price
            String text = BillingRules.text(l.description(), 300, "A line's description");
            if (text == null) throw new ApiError(HttpStatus.BAD_REQUEST, "A line without a charge needs its description.", "INVOICE_INVALID");
            c = new Object[]{text, null, currency, l.taxable() == null || l.taxable()};
        } else {
            List<Object[]> found = cs.sql("SELECT name, default_unit_price, currency, taxable FROM one_off_charge WHERE code = :c AND is_active")
                    .param("c", code).list(r -> new Object[]{r.getString(0), r.getBigDecimal(1), r.getString(2), r.bool(3)});
            if (found.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown charge: " + l.chargeCode(), "CHARGE_UNKNOWN");
            c = found.getFirst();
        }
        BigDecimal unitPrice = l.unitPrice() != null ? l.unitPrice() : (BigDecimal) c[1];
        if (unitPrice == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, code == null ? "A line without a charge needs its unit price."
                    : "The " + c[0] + " charge is quoted: send its unit price.", "PRICE_REQUIRED");
        }
        if (unitPrice.signum() < 0 || unitPrice.compareTo(new BigDecimal("9999999999")) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A unit price is 0 or more.", "INVOICE_INVALID");
        }
        if (l.unitPrice() == null && !c[2].equals(currency)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The " + c[0] + " charge is priced in " + c[2] + "; send a unit price in " + currency + ".",
                    "CURRENCY_MISMATCH");
        }
        BigDecimal quantity = l.quantity() == null ? BigDecimal.ONE : l.quantity();
        if (quantity.signum() <= 0 || quantity.compareTo(BigDecimal.valueOf(100000)) > 0 || quantity.scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A quantity is more than 0, with at most 2 decimals.", "INVOICE_INVALID");
        }
        BigDecimal discount = l.lineDiscount() == null ? BigDecimal.ZERO : l.lineDiscount();
        String description = BillingRules.text(l.description(), 300, "A line's description");
        BillingRules.ManualLine line = new BillingRules.ManualLine(code, description == null ? (String) c[0] : description, quantity,
                BillingRules.money(unitPrice), BillingRules.money(discount), (Boolean) c[3]);
        if (discount.signum() < 0 || discount.compareTo(line.gross()) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A line's discount is 0 up to the line's amount.", "INVOICE_INVALID");
        }
        return line;
    }

    private static void setTotals(Invoice inv, BillingRules.PricedManual p) {
        inv.setSubtotal(p.subtotal());
        inv.setDiscountTotal(p.discountTotal());
        inv.setCouponTotal(BigDecimal.ZERO.setScale(2));
        inv.setTaxTotal(p.taxTotal());
        inv.setTotal(p.total());
        inv.setAmountDue(p.total());
        List<Map<String, Object>> taxes = new ArrayList<>();
        for (BillingRules.TaxLine t : p.taxes()) taxes.add(Map.of("name", t.name(), "rate", t.rate(), "amount", t.amount()));
        inv.setTaxes(JSON.writeValueAsString(taxes));
    }

    /**
     * {@code POST /platform/billing/invoices/{id}/send}: the draft gets its number and the taxes in force, becomes OPEN,
     * due in {@value BillingRules#BANK_TRANSFER_DAYS} days (PAID at once when nothing is due), and the owner and billing
     * managers are told (the billing email too). It never makes a sector read only. 404 {@code INVOICE_NOT_FOUND};
     * 409 {@code INVOICE_NOT_DRAFT}.
     */
    public InvoiceService.InvoiceView sendInvoice(PlatformAdmin admin, UUID id, HttpServletRequest http) {
        InvoiceService.InvoiceView v = issueManualInvoice(id);
        audit(admin, "BILLING_MANUAL_INVOICE_SENT", organisationOf(id), Map.of("invoice", v.number(), "amountDue", v.amountDue().toPlainString(),
                "currency", v.currency()), http);
        return v;
    }

    /** Sends the draft, with no platform audit (the console's call audits it; the demo data calls this). */
    public InvoiceService.InvoiceView issueManualInvoice(UUID id) {
        UUID org = organisationOf(id);
        return inOrganisation(org, o -> {
            Subscription s = core.lock(o);
            Invoice inv = Invoice.query(cs.getEm()).where(Invoice._organisationId, o).andWhere(Invoice._id, id).andWhereIsNull(Invoice._deletedAt)
                    .execute();
            if (inv == null) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
            cs.getEm().refresh(inv, LockModeType.PESSIMISTIC_WRITE);
            if (inv.getStatus() != Invoice.Status.DRAFT) throw new ApiError(HttpStatus.CONFLICT, "Only a draft can be sent.", "INVOICE_NOT_DRAFT");
            List<BillingRules.ManualLine> lines = InvoiceLine.query(cs.getEm()).where(InvoiceLine._invoiceId, inv.getId())
                    .andWhereIsNull(InvoiceLine._deletedAt).orderByAsc(InvoiceLine._sortOrder).list().stream()
                    .map(l -> new BillingRules.ManualLine(l.getOneOffChargeCode(), l.getDescription(), l.getQuantity(),
                            l.getUnitPrice() == null ? l.getListAmount() : l.getUnitPrice(), l.getLineDiscount(), l.isTaxable()))
                    .toList();
            BillingRules.PricedManual p = BillingRules.priceManual(lines, book.taxes());
            LocalDate today = AppTime.today();
            setTotals(inv, p);
            inv.setNumber(core.nextNumber("INVOICE", "PR-INV-", today.getYear()));
            inv.setIssuedOn(today);
            inv.setPeriodStart(today);
            inv.setPeriodEnd(today);
            inv.setDueOn(today.plusDays(BillingRules.BANK_TRANSFER_DAYS));
            inv.setBilledTo(JSON.writeValueAsString(core.billedTo(o, s)));
            boolean nothingDue = p.total().signum() == 0;
            inv.setStatus(nothingDue ? Invoice.Status.PAID : Invoice.Status.OPEN);
            if (nothingDue) inv.setPaidAt(AppTime.now());
            cs.save(inv);
            String amount = inv.getCurrency() + " " + inv.getAmountDue().toPlainString();
            notices.tell(o, "BILLING_INVOICE", "Invoice " + inv.getNumber() + " issued",
                    "An invoice for one-off charges (" + amount + ") is due by " + DATE.format(inv.getDueOn()) + ". See it and pay it in Billing.",
                    "BILLING_INVOICE:" + inv.getId(), inv.getId());
            mailer.sendPlain(s.getBillingEmail(), "Point Register invoice " + inv.getNumber(),
                    "Hello,\n\nInvoice " + inv.getNumber() + " for one-off charges (" + amount + ") is due by " + DATE.format(inv.getDueOn())
                            + ".\n\nSee it and pay it in Billing in Point Register, by card, mobile money or bank transfer.\n\nPoint Register");
            return invoices.view(inv, true);
        });
    }

    private UUID organisationOf(UUID invoiceId) {
        List<UUID> org = db.inTransaction(jdbc -> jdbc.query("SELECT organisation_id FROM invoice WHERE id = ? AND deleted_at IS NULL",
                (rs, n) -> rs.getObject(1, UUID.class), invoiceId));
        if (org.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
        return org.getFirst();
    }

    // ---- coupons and tiers

    /**
     * {@code GET /platform/organisations/{id}/billing}: the organisation's subscription as its Billing page shows it
     * (lines with their versions, coupon, interval). No sector enabled yet: an empty view ({@code id} null, no lines).
     * 404 {@code ORGANISATION_NOT_FOUND}.
     */
    public SubscriptionService.BillingView billing(UUID org) {
        return inOrganisation(org, subscriptions::get);
    }

    public record CouponApply(String code) {
    }

    /**
     * {@code POST /platform/organisations/{id}/coupon}: applies a coupon (a platform-only one too, FOUNDING30) to the
     * organisation's next invoices. 404 {@code ORGANISATION_NOT_FOUND}; 409 {@code COUPON_INVALID}, {@code COUPON_USED_UP}.
     */
    public SubscriptionService.BillingView applyCoupon(PlatformAdmin admin, UUID org, CouponApply in, HttpServletRequest http) {
        String code = in == null ? null : in.code();
        SubscriptionService.BillingView v = inOrganisation(org, o -> {
            core.subscription(o);
            return subscriptions.applyCouponForPlatform(o, new SubscriptionService.CouponIn(code));
        });
        audit(admin, "BILLING_COUPON_APPLIED", org, Map.of("code", v.coupon() == null ? String.valueOf(code) : v.coupon().code()), http);
        return v;
    }

    /**
     * {@code POST /platform/organisations/{id}/items/{sector}/tier}: moves a sector to a tier, a quoted one (Enterprise)
     * too, as the owner's change otherwise. 404 {@code ORGANISATION_NOT_FOUND}, {@code SECTOR_NOT_FOUND}.
     */
    public SubscriptionService.BillingView setTier(PlatformAdmin admin, UUID org, String sector, SubscriptionService.TierChange in,
                                                   HttpServletRequest http) {
        SubscriptionService.BillingView v = inOrganisation(org, o -> {
            core.subscription(o);
            return subscriptions.changeTierForPlatform(o, sector, in);
        });
        audit(admin, "BILLING_TIER_SET", org, Map.of("sector", String.valueOf(sector), "tier", String.valueOf(in == null ? null : in.tier())), http);
        return v;
    }
}
