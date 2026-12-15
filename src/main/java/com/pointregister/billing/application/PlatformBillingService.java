package com.pointregister.billing.application;

import com.pointregister.billing.domain.Invoice;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.JavaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The platform console's side of billing: tiers, prices, coupons and the billing settings (on the platform
 * connection), every organisation's invoices, and voiding an invoice or giving a credit (done in the organisation, as
 * the system, with the organisation bound). Every change is written to the platform audit log.
 */
@Service
public class PlatformBillingService {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PlatformDb db;
    private final PlatformAudit audit;
    private final CrudService cs;
    private final InvoiceService invoices;
    private final PriceBook book;
    private final TransactionTemplate tx;

    PlatformBillingService(PlatformDb db, PlatformAudit audit, CrudService cs, InvoiceService invoices, PriceBook book,
                           PlatformTransactionManager transactions) {
        this.db = db;
        this.audit = audit;
        this.cs = cs;
        this.invoices = invoices;
        this.book = book;
        this.tx = new TransactionTemplate(transactions);
    }

    // ---- tiers

    /** {@code apiKeyLimit}, {@code webhookEndpointLimit} (0 to 1000; 0: none) and {@code apiRateLimit} (0 to 600 a minute per key). */
    public record TierIn(String code, String name, Integer assetLimit, Boolean noAssetLimit, Long storageMb, List<String> sectorCodes, Boolean free,
                         Integer sortOrder, Boolean active, Long version, Integer apiKeyLimit, Integer webhookEndpointLimit, Integer apiRateLimit,
                         Boolean quoted) {
    }

    public record TierRow(String code, String name, Integer assetLimit, long storageMb, List<String> sectorCodes, boolean free, int sortOrder,
                          boolean active, long version, int apiKeyLimit, int webhookEndpointLimit, int apiRateLimit, boolean quoted) {
    }

    public List<TierRow> tiers() {
        return db.inTransaction(this::tiers);
    }

    private List<TierRow> tiers(JdbcTemplate jdbc) {
        return jdbc.query("SELECT code, name, asset_limit, storage_mb, sector_codes, is_free, sort_order, is_active, version, api_key_limit, "
                        + "webhook_endpoint_limit, api_rate_limit, quoted FROM plan_tier ORDER BY sort_order, code",
                (rs, n) -> new TierRow(rs.getString(1), rs.getString(2), (Integer) rs.getObject(3), rs.getLong(4), strings(rs.getArray(5)),
                        rs.getBoolean(6), rs.getInt(7), rs.getBoolean(8), rs.getLong(9), rs.getInt(10), rs.getInt(11), rs.getInt(12),
                        rs.getBoolean(13)));
    }

    /**
     * Adds a tier, or changes one ({@code version} sent: 409 {@code VERSION_CONFLICT}). 400 {@code TIER_INVALID}. A
     * tier's code never changes; a tier is retired with {@code active: false}, never deleted.
     */
    public List<TierRow> saveTier(PlatformAdmin admin, TierIn in, HttpServletRequest http) {
        if (in == null || in.code() == null || !in.code().strip().toUpperCase(Locale.ROOT).matches("^[A-Z][A-Z0-9_]{1,29}$")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A tier code is 2-30 capital letters, digits or _.", "TIER_INVALID");
        }
        String code = in.code().strip().toUpperCase(Locale.ROOT);
        String name = BillingRules.text(in.name(), 60, "The name");
        if (in.assetLimit() != null && in.assetLimit() < 0) throw new ApiError(HttpStatus.BAD_REQUEST, "The asset limit can't be negative.", "TIER_INVALID");
        if (in.storageMb() != null && in.storageMb() < 0) throw new ApiError(HttpStatus.BAD_REQUEST, "The storage can't be negative.", "TIER_INVALID");
        List<String> sectors = sectorCodes(in.sectorCodes());
        BillingRules.apiAllowance(in.apiKeyLimit(), 1000, "The API key limit");
        BillingRules.apiAllowance(in.webhookEndpointLimit(), 1000, "The webhook endpoint limit");
        BillingRules.apiAllowance(in.apiRateLimit(), 600, "The rate limit");
        return db.inTransaction(jdbc -> {
            TierRow before = tiers(jdbc).stream().filter(t -> t.code().equals(code)).findFirst().orElse(null);
            if (before == null) {
                if (name == null || in.storageMb() == null) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "A new tier needs a name and its storage.", "TIER_INVALID");
                }
                jdbc.update("""
                                INSERT INTO plan_tier (code, name, asset_limit, storage_mb, sector_codes, is_free, sort_order, is_active, created_by,
                                                       api_key_limit, webhook_endpoint_limit, api_rate_limit, quoted)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        code, name, Boolean.TRUE.equals(in.noAssetLimit()) ? null : in.assetLimit(), in.storageMb(), array(jdbc, sectors),
                        Boolean.TRUE.equals(in.free()), in.sortOrder() == null ? 100 : in.sortOrder(), in.active() == null || in.active(),
                        "platform:" + admin.email(), in.apiKeyLimit() == null ? 0 : in.apiKeyLimit(),
                        in.webhookEndpointLimit() == null ? 0 : in.webhookEndpointLimit(), in.apiRateLimit() == null ? 0 : in.apiRateLimit(),
                        Boolean.TRUE.equals(in.quoted()));
            } else {
                if (in.version() == null || in.version() != before.version()) {
                    throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
                }
                Integer limit = Boolean.TRUE.equals(in.noAssetLimit()) ? null : in.assetLimit() != null ? in.assetLimit() : before.assetLimit();
                jdbc.update("""
                                UPDATE plan_tier SET name = ?, asset_limit = ?, storage_mb = ?, sector_codes = ?, is_free = ?, sort_order = ?,
                                       is_active = ?, version = version + 1, updated_at = now(), updated_by = ?, api_key_limit = ?,
                                       webhook_endpoint_limit = ?, api_rate_limit = ?, quoted = ? WHERE code = ?""",
                        name == null ? before.name() : name, limit, in.storageMb() == null ? before.storageMb() : in.storageMb(),
                        array(jdbc, in.sectorCodes() == null ? before.sectorCodes() : sectors), in.free() == null ? before.free() : in.free(),
                        in.sortOrder() == null ? before.sortOrder() : in.sortOrder(), in.active() == null ? before.active() : in.active(),
                        "platform:" + admin.email(), in.apiKeyLimit() == null ? before.apiKeyLimit() : in.apiKeyLimit(),
                        in.webhookEndpointLimit() == null ? before.webhookEndpointLimit() : in.webhookEndpointLimit(),
                        in.apiRateLimit() == null ? before.apiRateLimit() : in.apiRateLimit(),
                        in.quoted() == null ? before.quoted() : in.quoted(), code);
            }
            audit.write(jdbc, admin.id(), "BILLING_TIER_SAVED", null, Map.of("code", code), http);
            return tiers(jdbc);
        });
    }

    // ---- prices

    public record PriceIn(String sectorCode, String tierCode, String interval, BigDecimal amount, String currency) {
    }

    public record PriceRow(UUID id, String sectorCode, String tierCode, String interval, BigDecimal amount, String currency, boolean active,
                           OffsetDateTime createdAt, String createdBy) {
    }

    /** The prices; with {@code all}, the retired ones too. */
    public List<PriceRow> prices(boolean all) {
        return db.inTransaction(jdbc -> prices(jdbc, all));
    }

    private List<PriceRow> prices(JdbcTemplate jdbc, boolean all) {
        return jdbc.query("SELECT id, sector_code, tier_code, billing_interval, amount, currency, is_active, created_at, created_by FROM price "
                        + (all ? "" : "WHERE is_active ") + "ORDER BY sector_code, tier_code, billing_interval, currency, created_at DESC",
                (rs, n) -> new PriceRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5),
                        rs.getString(6), rs.getBoolean(7), rs.getObject(8, OffsetDateTime.class), rs.getString(9)));
    }

    /**
     * Sets a sector's price on a tier for an interval: it replaces the one in force (kept, retired), and is billed from
     * each line's next renewal (a change mid-cycle prices only what is billed after it). 400 {@code PRICE_INVALID},
     * {@code SECTOR_UNKNOWN}, {@code TIER_UNKNOWN}.
     */
    public List<PriceRow> setPrice(PlatformAdmin admin, PriceIn in, HttpServletRequest http) {
        if (in == null || in.amount() == null || in.amount().signum() < 0 || in.amount().scale() > 2
                || in.amount().compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A price is zero or more, with at most two decimals.", "PRICE_INVALID");
        }
        String interval = in.interval() == null ? "" : in.interval().strip().toUpperCase(Locale.ROOT);
        if (!interval.equals("MONTHLY") && !interval.equals("YEARLY")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The interval is MONTHLY or YEARLY.", "PRICE_INVALID");
        }
        String currency = in.currency() == null ? "GHS" : in.currency().strip().toUpperCase(Locale.ROOT);
        if (!currency.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is three letters.", "PRICE_INVALID");
        String sector = in.sectorCode() == null ? "" : in.sectorCode().strip().toUpperCase(Locale.ROOT);
        String tier = in.tierCode() == null ? "" : in.tierCode().strip().toUpperCase(Locale.ROOT);
        return db.inTransaction(jdbc -> {
            Integer s = jdbc.queryForObject("SELECT count(*) FROM sector WHERE code = ?", Integer.class, sector);
            if (s == null || s == 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown sector: " + sector, "SECTOR_UNKNOWN");
            TierRow t = tiers(jdbc).stream().filter(x -> x.code().equals(tier)).findFirst()
                    .orElseThrow(() -> new ApiError(HttpStatus.BAD_REQUEST, "Unknown tier: " + tier, "TIER_UNKNOWN"));
            if (!t.sectorCodes().isEmpty() && !t.sectorCodes().contains(sector)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The " + t.name() + " tier is not open to this sector.", "TIER_NOT_OPEN");
            }
            jdbc.update("""
                            UPDATE price SET is_active = false, version = version + 1, updated_at = now(), updated_by = ?
                            WHERE sector_code = ? AND tier_code = ? AND billing_interval = ? AND currency = ? AND is_active""",
                    "platform:" + admin.email(), sector, tier, interval, currency);
            jdbc.update("""
                            INSERT INTO price (id, sector_code, tier_code, billing_interval, amount, currency, is_active, created_by)
                            VALUES (?, ?, ?, ?, ?, ?, true, ?)""",
                    JavaUtils.genId(), sector, tier, interval, in.amount(), currency, "platform:" + admin.email());
            audit.write(jdbc, admin.id(), "BILLING_PRICE_SET", null,
                    Map.of("sector", sector, "tier", tier, "interval", interval, "amount", in.amount(), "currency", currency), http);
            return prices(jdbc, false);
        });
    }

    /** Retires a price: the sector can't be put on that tier and interval until a new one is set (lines on it renew at it no more). */
    public List<PriceRow> retirePrice(PlatformAdmin admin, UUID id, HttpServletRequest http) {
        return db.inTransaction(jdbc -> {
            int n = jdbc.update("UPDATE price SET is_active = false, version = version + 1, updated_at = now(), updated_by = ? WHERE id = ? AND is_active",
                    "platform:" + admin.email(), id);
            if (n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Price not found", "PRICE_NOT_FOUND");
            audit.write(jdbc, admin.id(), "BILLING_PRICE_RETIRED", null, Map.of("priceId", id), http);
            return prices(jdbc, false);
        });
    }

    // ---- coupons

    public record CouponIn(String code, String description, BigDecimal percentOff, BigDecimal amountOff, String currency, String duration,
                           Integer durationCycles, List<String> sectorCodes, Integer maxRedemptions, LocalDate redeemBy, Boolean active,
                           Long version, Boolean platformOnly) {
    }

    public record CouponRow(UUID id, String code, String description, BigDecimal percentOff, BigDecimal amountOff, String currency, String duration,
                            Integer durationCycles, List<String> sectorCodes, Integer maxRedemptions, LocalDate redeemBy, boolean active,
                            long redemptions, long version, boolean platformOnly) {
    }

    public List<CouponRow> coupons() {
        return db.inTransaction(this::coupons);
    }

    private List<CouponRow> coupons(JdbcTemplate jdbc) {
        return jdbc.query("""
                        SELECT c.id, c.code, c.description, c.percent_off, c.amount_off, c.currency, c.duration, c.duration_cycles, c.sector_codes,
                               c.max_redemptions, c.redeem_by, c.is_active,
                               (SELECT count(*) FROM coupon_redemption r WHERE r.coupon_id = c.id AND r.deleted_at IS NULL), c.version, c.platform_only
                        FROM coupon c ORDER BY c.created_at DESC""",
                (rs, n) -> new CouponRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getBigDecimal(5),
                        rs.getString(6), rs.getString(7), (Integer) rs.getObject(8), strings(rs.getArray(9)), (Integer) rs.getObject(10),
                        rs.getObject(11, LocalDate.class), rs.getBoolean(12), rs.getLong(13), rs.getLong(14), rs.getBoolean(15)));
    }

    /**
     * Creates a coupon, or changes one ({@code version}: its description, last day, maximum, sectors and whether it is
     * active; what it takes off never changes once made). 400 {@code COUPON_INVALID}; 409 {@code COUPON_EXISTS},
     * {@code VERSION_CONFLICT}.
     */
    public List<CouponRow> saveCoupon(PlatformAdmin admin, UUID id, CouponIn in, HttpServletRequest http) {
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the coupon.", "COUPON_INVALID");
        String description = BillingRules.text(in.description(), 200, "The description");
        List<String> sectors = sectorCodes(in.sectorCodes());
        if (in.maxRedemptions() != null && in.maxRedemptions() < 1) throw new ApiError(HttpStatus.BAD_REQUEST, "The maximum is at least 1.", "COUPON_INVALID");
        return db.inTransaction(jdbc -> {
            if (id == null) {
                String code = in.code() == null ? "" : in.code().strip().toUpperCase(Locale.ROOT);
                if (!code.matches("^[A-Z0-9][A-Z0-9_-]{2,39}$")) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "A code is 3-40 capital letters, digits, - or _.", "COUPON_INVALID");
                }
                boolean percent = in.percentOff() != null;
                if (percent == (in.amountOff() != null)) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "A coupon takes off a percent or an amount, not both.", "COUPON_INVALID");
                }
                if (percent && (in.percentOff().signum() <= 0 || in.percentOff().compareTo(BigDecimal.valueOf(100)) > 0)) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "The percent is more than 0 and at most 100.", "COUPON_INVALID");
                }
                if (!percent && (in.amountOff().signum() <= 0 || in.currency() == null || !in.currency().strip().toUpperCase(Locale.ROOT).matches("^[A-Z]{3}$"))) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "An amount off is more than 0, with its currency.", "COUPON_INVALID");
                }
                String duration = in.duration() == null ? "" : in.duration().strip().toUpperCase(Locale.ROOT);
                if (!Set.of("ONCE", "REPEATING", "FOREVER").contains(duration)
                        || (duration.equals("REPEATING") != (in.durationCycles() != null))
                        || (in.durationCycles() != null && (in.durationCycles() < 1 || in.durationCycles() > 60))) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "The duration is ONCE, FOREVER, or REPEATING with 1-60 cycles.", "COUPON_INVALID");
                }
                Integer taken = jdbc.queryForObject("SELECT count(*) FROM coupon WHERE upper(code) = ?", Integer.class, code);
                if (taken != null && taken > 0) throw new ApiError(HttpStatus.CONFLICT, "A coupon with this code exists.", "COUPON_EXISTS");
                jdbc.update("""
                                INSERT INTO coupon (id, code, description, percent_off, amount_off, currency, duration, duration_cycles, sector_codes,
                                                    max_redemptions, redeem_by, is_active, created_by, platform_only)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        JavaUtils.genId(), code, description, in.percentOff(), in.amountOff(),
                        percent ? null : in.currency().strip().toUpperCase(Locale.ROOT), duration, in.durationCycles(), array(jdbc, sectors),
                        in.maxRedemptions(), in.redeemBy(), in.active() == null || in.active(), "platform:" + admin.email(),
                        Boolean.TRUE.equals(in.platformOnly()));
                audit.write(jdbc, admin.id(), "BILLING_COUPON_CREATED", null, Map.of("code", code), http);
            } else {
                CouponRow before = coupons(jdbc).stream().filter(c -> c.id().equals(id)).findFirst()
                        .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Coupon not found", "COUPON_NOT_FOUND"));
                if (in.version() == null || in.version() != before.version()) {
                    throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
                }
                jdbc.update("""
                                UPDATE coupon SET description = ?, sector_codes = ?, max_redemptions = ?, redeem_by = ?, is_active = ?, platform_only = ?,
                                       version = version + 1, updated_at = now(), updated_by = ? WHERE id = ?""",
                        description != null ? description : before.description(), array(jdbc, in.sectorCodes() == null ? before.sectorCodes() : sectors),
                        in.maxRedemptions() != null ? in.maxRedemptions() : before.maxRedemptions(),
                        in.redeemBy() != null ? in.redeemBy() : before.redeemBy(), in.active() == null ? before.active() : in.active(),
                        in.platformOnly() == null ? before.platformOnly() : in.platformOnly(),
                        "platform:" + admin.email(), id);
                audit.write(jdbc, admin.id(), "BILLING_COUPON_CHANGED", null, Map.of("code", before.code()), http);
            }
            return coupons(jdbc);
        });
    }

    // ---- settings

    public record SettingsIn(String discountSteps, Integer graceDays, Boolean vatEnabled, List<TaxIn> taxes, String bankDetails, String tin,
                             Integer assetGracePercent) {
    }

    public record TaxIn(String name, BigDecimal rate) {
    }

    public record Settings(List<BigDecimal> discountSteps, int graceDays, boolean vatEnabled, List<TaxIn> taxes, String bankDetails, String tin,
                           int assetGracePercent) {
    }

    public Settings settings() {
        return db.inTransaction(this::settings);
    }

    private Settings settings(JdbcTemplate jdbc) {
        Map<String, String> s = new HashMap<>();
        jdbc.query("SELECT key, value FROM platform_setting WHERE key LIKE 'billing.%'", (ResultSet rs) -> {
            s.put(rs.getString(1), rs.getString(2));
        });
        List<TaxIn> taxes = book.parseTaxes(s.get(PriceBook.TAXES)).stream().map(t -> new TaxIn(t.name(), t.rate())).toList();
        int grace;
        try {
            grace = Integer.parseInt(s.getOrDefault(PriceBook.GRACE_DAYS, String.valueOf(PriceBook.DEFAULT_GRACE_DAYS)));
        } catch (NumberFormatException e) {
            grace = PriceBook.DEFAULT_GRACE_DAYS;
        }
        return new Settings(BillingRules.steps(s.get(PriceBook.DISCOUNT_STEPS)), grace, "true".equalsIgnoreCase(s.get(PriceBook.VAT_ENABLED)), taxes,
                s.get(PriceBook.BANK_DETAILS), s.get(PriceBook.TIN), assetGrace(s.get(PriceBook.ASSET_GRACE_PERCENT)));
    }

    private static int assetGrace(String v) {
        try {
            return v == null ? 10 : Integer.parseInt(v.strip());
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    /**
     * Changes the billing settings (only what is sent). 400 {@code DISCOUNT_STEPS_INVALID}, {@code GRACE_DAYS_INVALID},
     * {@code TAX_INVALID}, {@code FIELD_TOO_LONG}.
     */
    public Settings saveSettings(PlatformAdmin admin, SettingsIn in, HttpServletRequest http) {
        Map<String, String> put = new LinkedHashMap<>();
        if (in.discountSteps() != null) {
            List<BigDecimal> steps = BillingRules.steps(in.discountSteps());
            put.put(PriceBook.DISCOUNT_STEPS, String.join(",", steps.stream().map(BigDecimal::toPlainString).toList()));
        }
        if (in.graceDays() != null) {
            if (in.graceDays() < 0 || in.graceDays() > 90) throw new ApiError(HttpStatus.BAD_REQUEST, "Grace is 0-90 days.", "GRACE_DAYS_INVALID");
            put.put(PriceBook.GRACE_DAYS, String.valueOf(in.graceDays()));
        }
        if (in.assetGracePercent() != null) {
            if (in.assetGracePercent() < 0 || in.assetGracePercent() > 100) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The asset grace is 0-100%.", "ASSET_GRACE_INVALID");
            }
            put.put(PriceBook.ASSET_GRACE_PERCENT, String.valueOf(in.assetGracePercent()));
        }
        if (in.vatEnabled() != null) put.put(PriceBook.VAT_ENABLED, String.valueOf(in.vatEnabled()));
        if (in.taxes() != null) {
            List<Map<String, Object>> taxes = new ArrayList<>();
            for (TaxIn t : in.taxes()) {
                String name = BillingRules.text(t.name(), 40, "A tax name");
                if (name == null || t.rate() == null || t.rate().signum() < 0 || t.rate().compareTo(BigDecimal.valueOf(100)) > 0) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "Each tax has a name and a rate of 0-100%.", "TAX_INVALID");
                }
                taxes.add(Map.of("name", name, "rate", t.rate().stripTrailingZeros().toPlainString()));
            }
            if (taxes.size() > 6) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 6 taxes.", "TAX_INVALID");
            put.put(PriceBook.TAXES, JSON.writeValueAsString(taxes));
        }
        if (in.bankDetails() != null) put.put(PriceBook.BANK_DETAILS, BillingRules.text(in.bankDetails(), 400, "The bank details"));
        if (in.tin() != null) put.put(PriceBook.TIN, BillingRules.text(in.tin(), 40, "The TIN"));
        return db.inTransaction(jdbc -> {
            for (var e : put.entrySet()) {
                if (e.getValue() == null) {
                    jdbc.update("DELETE FROM platform_setting WHERE key = ?", e.getKey());
                } else {
                    jdbc.update("""
                                    INSERT INTO platform_setting (key, value, updated_at, updated_by) VALUES (?, ?, now(), ?)
                                    ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now(), updated_by = EXCLUDED.updated_by""",
                            e.getKey(), e.getValue(), "platform:" + admin.email());
                }
            }
            audit.write(jdbc, admin.id(), "BILLING_SETTINGS_SAVED", null, Map.of("keys", put.keySet()), http);
            return settings(jdbc);
        });
    }

    // ---- invoices

    public record InvoiceRow(UUID id, UUID organisationId, String organisationName, String number, String kind, String status, boolean overdue,
                             LocalDate periodStart, LocalDate periodEnd, String currency, BigDecimal total, BigDecimal amountDue, LocalDate issuedOn,
                             LocalDate dueOn, OffsetDateTime paidAt) {
    }

    /** Every organisation's invoices (?status=&organisationId=), newest first, at most 500. */
    public List<InvoiceRow> invoices(String status, UUID organisationId) {
        String st = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        if (st != null && Arrays.stream(Invoice.Status.values()).noneMatch(x -> x.name().equals(st))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown status: " + status, "STATUS_INVALID");
        }
        return db.inTransaction(jdbc -> jdbc.query("""
                        SELECT i.id, i.organisation_id, o.name, i.number, i.kind, i.status, i.status = 'OPEN' AND i.due_on < current_date,
                               i.period_start, i.period_end, i.currency, i.total, i.amount_due, i.issued_on, i.due_on, i.paid_at
                        FROM invoice i JOIN organisation o ON o.id = i.organisation_id
                        WHERE i.deleted_at IS NULL AND (CAST(? AS text) IS NULL OR i.status = ?) AND (CAST(? AS uuid) IS NULL OR i.organisation_id = ?)
                        ORDER BY i.issued_on DESC, i.number DESC LIMIT 500""",
                (rs, n) -> new InvoiceRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getBoolean(7), rs.getObject(8, LocalDate.class), rs.getObject(9, LocalDate.class), rs.getString(10),
                        rs.getBigDecimal(11), rs.getBigDecimal(12), rs.getObject(13, LocalDate.class), rs.getObject(14, LocalDate.class),
                        rs.getObject(15, OffsetDateTime.class)),
                st, st, organisationId, organisationId));
    }

    /** The organisation of an invoice. 404 {@code INVOICE_NOT_FOUND}. */
    public UUID organisationOf(UUID invoiceId) {
        List<UUID> org = db.inTransaction(jdbc -> jdbc.query("SELECT organisation_id FROM invoice WHERE id = ? AND deleted_at IS NULL",
                (rs, n) -> rs.getObject(1, UUID.class), invoiceId));
        if (org.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
        return org.getFirst();
    }

    /** Runs work in the invoice's organisation, as the system with the organisation bound. */
    public <T> T inOrganisationOf(UUID invoiceId, java.util.function.Function<UUID, T> work) {
        UUID org = organisationOf(invoiceId);
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            return work.apply(org);
        }));
    }

    public InvoiceService.InvoiceView invoice(UUID id) {
        return inOrganisationOf(id, org -> invoices.getAny(org, id));
    }

    public InvoiceService.InvoiceView voidInvoice(PlatformAdmin admin, UUID id, String reason, HttpServletRequest http) {
        InvoiceService.InvoiceView v = inOrganisationOf(id, org -> invoices.voidInvoice(org, id, reason, "platform:" + admin.email()));
        UUID org = organisationOf(id);
        db.inTransaction(jdbc -> {
            audit.write(jdbc, admin.id(), "BILLING_INVOICE_VOIDED", org, Map.of("invoice", v.number(), "reason", v.voidReason()), http);
            return null;
        });
        return v;
    }

    public InvoiceService.CreditNoteView creditNote(PlatformAdmin admin, UUID id, BigDecimal amount, String reason, HttpServletRequest http) {
        InvoiceService.CreditNoteView n = inOrganisationOf(id, org -> invoices.creditNote(org, id, amount, reason, "platform:" + admin.email()));
        UUID org = organisationOf(id);
        db.inTransaction(jdbc -> {
            audit.write(jdbc, admin.id(), "BILLING_CREDIT_NOTE", org, Map.of("creditNote", n.number(), "amount", n.amount(), "currency", n.currency()), http);
            return null;
        });
        return n;
    }

    // ---- helpers

    private List<String> sectorCodes(List<String> codes) {
        if (codes == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String c : codes) {
            if (c == null || c.isBlank()) continue;
            String code = c.strip().toUpperCase(Locale.ROOT);
            Long n = cs.readAsSystem(em -> ((Number) em.createNativeQuery("SELECT count(*) FROM sector WHERE code = :c").setParameter("c", code)
                    .getSingleResult()).longValue());
            if (n == null || n == 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown sector: " + code, "SECTOR_UNKNOWN");
            if (!out.contains(code)) out.add(code);
        }
        return out;
    }

    private static Array array(JdbcTemplate jdbc, List<String> values) {
        return jdbc.execute((java.sql.Connection c) -> c.createArrayOf("text", values.toArray()));
    }

    private static List<String> strings(Array a) throws SQLException {
        return a == null ? List.of() : List.of((String[]) a.getArray());
    }
}
