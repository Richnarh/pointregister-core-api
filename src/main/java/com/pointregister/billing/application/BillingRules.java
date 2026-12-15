package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The billing arithmetic, free of the database: periods, proration, the multi-sector discount, coupons and VAT.
 * <p>
 * Order on an invoice: each line's prorated price, then its multi-sector discount, then the coupon (a percent coupon on
 * each line it covers, an amount coupon on what is left of the invoice), then the taxes on the result, then the
 * organisation's credit. Every amount is rounded to the pesewa, half up, where it is worked out.
 */
public final class BillingRules {
    /** A trial runs with this tier's limits, whatever tier is chosen for after it. */
    public static final String TRIAL_TIER = "GROWTH";
    /** The tier a new line starts on. */
    public static final String DEFAULT_TIER = "GROWTH";
    /** The RENEWAL invoice is made this many days before the cycle ends. */
    public static final int INVOICE_DAYS_AHEAD = 3;
    /** Bank transfer invoices are due this many days after the cycle starts. */
    public static final int BANK_TRANSFER_DAYS = 14;
    /** A failed card charge is tried again this many days after the due date. */
    public static final List<Integer> RETRY_DAYS = List.of(1, 3, 5);
    /** Usage at or above this share of a limit is warned about. */
    public static final int WARN_PERCENT = 90;

    // ---- API keys and webhooks on the plan

    /** 400 {@code TIER_INVALID} unless null (unchanged) or 0 to {@code max}. */
    public static void apiAllowance(Integer value, int max, String what) {
        if (value != null && (value < 0 || value > max)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, what + " is 0 to " + max + ".", "TIER_INVALID");
        }
    }

    /** What the organisation's plan allows: the most any of its sectors' tiers in use allows, for each. */
    public record ApiAllowance(int apiKeys, int webhookEndpoints, int rateLimit) {
        public static final ApiAllowance NONE = new ApiAllowance(0, 0, 0);
    }

    /** The best of the tiers in use (each limit on its own); none in use: nothing allowed. */
    public static ApiAllowance apiAllowance(Collection<PriceBook.Tier> inUse) {
        int keys = 0, endpoints = 0, rate = 0;
        for (PriceBook.Tier t : inUse) {
            keys = Math.max(keys, t.apiKeyLimit());
            endpoints = Math.max(endpoints, t.webhookEndpointLimit());
            rate = Math.max(rate, t.apiRateLimit());
        }
        return new ApiAllowance(keys, endpoints, rate);
    }

    /** The first active tier, in order, that allows more than {@code needed} by {@code limit}; null when none does. */
    public static String tierAllowing(List<PriceBook.Tier> tiers, java.util.function.ToIntFunction<PriceBook.Tier> limit, int needed) {
        return tiers.stream().filter(PriceBook.Tier::active).filter(t -> limit.applyAsInt(t) >= needed)
                .sorted(Comparator.comparingInt(PriceBook.Tier::sortOrder)).map(PriceBook.Tier::code).findFirst().orElse(null);
    }
    public static final List<Integer> TRIAL_REMINDER_DAYS = List.of(7, 1);

    private BillingRules() {
    }

    public static BigDecimal money(BigDecimal v) {
        return v == null ? BigDecimal.ZERO.setScale(2) : v.setScale(2, RoundingMode.HALF_UP);
    }

    /** The day a cycle that starts on {@code start} ends (the next one's first day). */
    public static LocalDate periodEnd(LocalDate start, Subscription.Interval interval) {
        return interval == Subscription.Interval.YEARLY ? start.plusYears(1) : start.plusMonths(1);
    }

    public static int days(LocalDate from, LocalDate to) {
        return (int) Math.max(0, ChronoUnit.DAYS.between(from, to));
    }

    /** The part of a period's price for {@code days} of its {@code periodDays}. */
    public static BigDecimal prorate(BigDecimal fullPrice, int days, int periodDays) {
        if (periodDays <= 0) throw new IllegalArgumentException("periodDays");
        if (days >= periodDays) return money(fullPrice);
        if (days <= 0) return money(BigDecimal.ZERO);
        return fullPrice.multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(periodDays), 2, RoundingMode.HALF_UP);
    }

    /** The multi-sector discount of the line at {@code rank} (0: the dearest paid line, which pays in full). */
    public static BigDecimal discountPercent(int rank, List<BigDecimal> steps) {
        if (rank <= 0 || steps == null || steps.isEmpty()) return BigDecimal.ZERO;
        return steps.get(Math.min(rank, steps.size()) - 1);
    }

    public static BigDecimal percentOf(BigDecimal amount, BigDecimal percent) {
        if (percent == null || percent.signum() == 0) return money(BigDecimal.ZERO);
        return amount.multiply(percent).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    /** "10,15,20" → [10, 15, 20]; each 0-100, rising or level. 400 {@code DISCOUNT_STEPS_INVALID}. */
    public static List<BigDecimal> steps(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<BigDecimal> out = new ArrayList<>();
        try {
            for (String s : text.split(",")) {
                BigDecimal v = new BigDecimal(s.strip());
                if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) throw new NumberFormatException();
                out.add(v.stripTrailingZeros().scale() < 0 ? v.setScale(0) : v.stripTrailingZeros());
            }
        } catch (NumberFormatException e) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Discount steps are percents between 0 and 100, like 10,15,20.", "DISCOUNT_STEPS_INVALID");
        }
        if (out.size() > 10) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 10 discount steps.", "DISCOUNT_STEPS_INVALID");
        return List.copyOf(out);
    }

    /**
     * The rank of each paid line for the multi-sector discount: dearest first (by its price for a whole cycle), then
     * by sector code. Lines not in {@code paid} have no rank.
     */
    public static Map<String, Integer> ranks(Map<String, BigDecimal> paidLinePrices) {
        List<Map.Entry<String, BigDecimal>> list = new ArrayList<>(paidLinePrices.entrySet());
        list.sort(Comparator.<Map.Entry<String, BigDecimal>, BigDecimal>comparing(Map.Entry::getValue).reversed()
                .thenComparing(Map.Entry::getKey));
        Map<String, Integer> out = new HashMap<>();
        for (int i = 0; i < list.size(); i++) out.put(list.get(i).getKey(), i);
        return out;
    }

    /** A coupon as it applies to an invoice. {@code sectors} empty: every line. */
    public record CouponTerms(String code, BigDecimal percentOff, BigDecimal amountOff, Set<String> sectors) {
        boolean covers(String sector) {
            return sectors == null || sectors.isEmpty() || (sector != null && sectors.contains(sector));
        }
    }

    public record Tax(String name, BigDecimal rate) {
    }

    /**
     * A line to price. {@code fullPrice}: the price of the whole period; {@code credit}: a credit for unused days (its
     * amount goes negative, and the coupon is not applied to it); {@code noCoupon}: an agreed price that takes no
     * coupon (its discount percent is already zero unless the agreement allows discounts).
     */
    public record LineDraft(UUID itemId, String sectorCode, String tierCode, String description, LocalDate from, LocalDate to,
                            BigDecimal fullPrice, int days, int periodDays, BigDecimal discountPercent, boolean credit, boolean noCoupon) {
        public LineDraft(UUID itemId, String sectorCode, String tierCode, String description, LocalDate from, LocalDate to,
                         BigDecimal fullPrice, int days, int periodDays, BigDecimal discountPercent, boolean credit) {
            this(itemId, sectorCode, tierCode, description, from, to, fullPrice, days, periodDays, discountPercent, credit, false);
        }

        boolean couponApplies(CouponTerms coupon) {
            return !credit && !noCoupon && coupon != null && coupon.covers(sectorCode);
        }
    }

    public record PricedLine(LineDraft draft, BigDecimal listAmount, BigDecimal prorated, BigDecimal discount, BigDecimal couponDiscount,
                             BigDecimal amount) {
    }

    public record TaxLine(String name, BigDecimal rate, BigDecimal amount) {
    }

    public record Priced(List<PricedLine> lines, BigDecimal subtotal, BigDecimal discountTotal, BigDecimal couponTotal, List<TaxLine> taxes,
                         BigDecimal taxTotal, BigDecimal total, BigDecimal creditApplied, BigDecimal amountDue) {
    }

    /** Prices an invoice: lines, discounts, the coupon (may be null), taxes (none when VAT is off), then the credit. */
    public static Priced price(List<LineDraft> drafts, CouponTerms coupon, List<Tax> taxes, BigDecimal creditBalance) {
        List<PricedLine> lines = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO.setScale(2);
        BigDecimal discounts = BigDecimal.ZERO.setScale(2);
        BigDecimal coupons = BigDecimal.ZERO.setScale(2);
        for (LineDraft d : drafts) {
            BigDecimal prorated = prorate(d.fullPrice(), d.days(), d.periodDays());
            BigDecimal discount = percentOf(prorated, d.discountPercent());
            BigDecimal net = prorated.subtract(discount);
            BigDecimal couponOff = BigDecimal.ZERO.setScale(2);
            if (d.couponApplies(coupon) && coupon.percentOff() != null) {
                couponOff = percentOf(net, coupon.percentOff());
            }
            BigDecimal amount = net.subtract(couponOff);
            if (d.credit()) {
                prorated = prorated.negate();
                discount = discount.negate();
                amount = amount.negate();
            }
            subtotal = subtotal.add(prorated);
            discounts = discounts.add(discount);
            coupons = coupons.add(couponOff);
            lines.add(new PricedLine(d, money(d.fullPrice()), prorated, discount, couponOff, amount));
        }
        BigDecimal afterLines = subtotal.subtract(discounts).subtract(coupons);
        // an amount off comes off the lines of the coupon's sectors only
        BigDecimal covered = BigDecimal.ZERO;
        if (coupon != null && coupon.amountOff() != null) {
            for (PricedLine l : lines) if (l.draft().couponApplies(coupon)) covered = covered.add(l.amount());
        }
        BigDecimal reach = covered.min(afterLines);
        if (coupon != null && coupon.amountOff() != null && reach.signum() > 0) {
            BigDecimal off = coupon.amountOff().min(reach);
            coupons = coupons.add(money(off));
            afterLines = afterLines.subtract(money(off));
        }
        BigDecimal taxable = afterLines.max(BigDecimal.ZERO);
        List<TaxLine> taxLines = new ArrayList<>();
        BigDecimal taxTotal = BigDecimal.ZERO.setScale(2);
        for (Tax t : taxes == null ? List.<Tax>of() : taxes) {
            BigDecimal a = percentOf(taxable, t.rate());
            taxLines.add(new TaxLine(t.name(), t.rate(), a));
            taxTotal = taxTotal.add(a);
        }
        BigDecimal total = money(afterLines.add(taxTotal));
        BigDecimal credit = creditBalance == null ? BigDecimal.ZERO : creditBalance;
        BigDecimal applied = total.signum() <= 0 ? BigDecimal.ZERO.setScale(2) : money(credit.min(total));
        BigDecimal due = total.subtract(applied).max(BigDecimal.ZERO);
        return new Priced(List.copyOf(lines), money(subtotal), money(discounts), money(coupons), List.copyOf(taxLines), money(taxTotal), total,
                applied, money(due));
    }

    // ---- one-off charges (manual invoices)

    /**
     * A one-off line: {@code quantity} x {@code unitPrice}, less {@code lineDiscount}; taxed only when {@code taxable}.
     * No coupon and no multi-sector discount.
     */
    public record ManualLine(String chargeCode, String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal lineDiscount,
                             boolean taxable) {
        public BigDecimal gross() {
            return money(quantity.multiply(unitPrice));
        }

        public BigDecimal amount() {
            return money(gross().subtract(lineDiscount == null ? BigDecimal.ZERO : lineDiscount));
        }
    }

    public record PricedManual(List<ManualLine> lines, BigDecimal subtotal, BigDecimal discountTotal, List<TaxLine> taxes, BigDecimal taxTotal,
                               BigDecimal total) {
    }

    /** Prices a manual invoice: each line's amount, then the taxes on the taxable lines only. */
    public static PricedManual priceManual(List<ManualLine> lines, List<Tax> taxes) {
        BigDecimal subtotal = BigDecimal.ZERO.setScale(2);
        BigDecimal discounts = BigDecimal.ZERO.setScale(2);
        BigDecimal taxable = BigDecimal.ZERO.setScale(2);
        for (ManualLine l : lines) {
            if (l.lineDiscount() != null && l.lineDiscount().compareTo(l.gross()) > 0) {
                throw new IllegalArgumentException("A line's discount is more than the line");
            }
            subtotal = subtotal.add(l.gross());
            discounts = discounts.add(money(l.lineDiscount() == null ? BigDecimal.ZERO : l.lineDiscount()));
            if (l.taxable()) taxable = taxable.add(l.amount());
        }
        List<TaxLine> taxLines = new ArrayList<>();
        BigDecimal taxTotal = BigDecimal.ZERO.setScale(2);
        for (Tax t : taxes == null ? List.<Tax>of() : taxes) {
            BigDecimal a = percentOf(taxable, t.rate());
            taxLines.add(new TaxLine(t.name(), t.rate(), a));
            taxTotal = taxTotal.add(a);
        }
        return new PricedManual(List.copyOf(lines), money(subtotal), money(discounts), List.copyOf(taxLines), money(taxTotal),
                money(subtotal.subtract(discounts).add(taxTotal)));
    }

    /** Days after an unpaid manual invoice's due date when the owner is reminded; it never makes a sector read only. */
    public static final List<Integer> MANUAL_REMINDER_DAYS = List.of(7, 14);

    // ---- asset limit grace, coupons, agreements

    /** The most assets a sector may hold: the tier's limit plus the grace share, rounded down (500 at 10%: 550). */
    public static long assetCeiling(int limit, int gracePercent) {
        return BigDecimal.valueOf(limit).multiply(BigDecimal.valueOf(100L + Math.max(0, gracePercent)))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.FLOOR).longValueExact();
    }

    /**
     * The cycles a REPEATING coupon lasts on the interval: its cycles are months, so a yearly plan takes a cycle for
     * each started twelve (12 months: 1 yearly cycle).
     */
    public static Integer couponCycles(Integer durationCycles, Subscription.Interval interval) {
        if (durationCycles == null) return null;
        return interval == Subscription.Interval.YEARLY ? Math.max(1, (durationCycles + 11) / 12) : durationCycles;
    }

    /**
     * How the coupon reads on an invoice: its description (or code) and what it takes off, with the cycle it is in for
     * a repeating one ("Founding customer, 30% off (month 3 of 12)"). {@code cyclesLeft}: before this invoice spends one.
     */
    public static String couponLabel(String code, String description, BigDecimal percentOff, BigDecimal amountOff, String currency,
                                     String duration, Integer totalCycles, Integer cyclesLeft, Subscription.Interval interval) {
        String name = description == null || description.isBlank() ? code : description.split("[:(]")[0].strip();
        String off = percentOff != null ? percentOff.stripTrailingZeros().toPlainString() + "% off"
                : currency + " " + money(amountOff).toPlainString() + " off";
        String label = name + ", " + off;
        if ("REPEATING".equals(duration) && totalCycles != null && cyclesLeft != null && totalCycles > 0) {
            int n = Math.min(totalCycles, Math.max(1, totalCycles - cyclesLeft + 1));
            label += " (" + (interval == Subscription.Interval.YEARLY ? "year " : "month ") + n + " of " + totalCycles + ")";
        }
        return label.length() > 200 ? label.substring(0, 200) : label;
    }

    /** Whether two date ranges (an end of null: open) share a day. */
    public static boolean overlaps(LocalDate aStart, LocalDate aEnd, LocalDate bStart, LocalDate bEnd) {
        return (aEnd == null || !aEnd.isBefore(bStart)) && (bEnd == null || !bEnd.isBefore(aStart));
    }

    /** The days before an agreed price ends when the owner is told. */
    public static final List<Integer> AGREEMENT_ENDING_DAYS = List.of(30, 7);

    /** The days before a repeating coupon's last discounted renewal when the owner is told. */
    public static final int COUPON_ENDING_DAYS = 30;

    /**
     * The day of the next charge after {@code attemptsSoFar} attempts, made {@code today}: the retry day after the due
     * date, but never today or earlier (a first charge made late spaces its retries from today). Null when spent.
     */
    public static LocalDate nextAttempt(LocalDate dueOn, int attemptsSoFar, LocalDate today) {
        LocalDate next = nextAttempt(dueOn, attemptsSoFar);
        if (next == null || next.isAfter(today)) return next;
        int retry = attemptsSoFar - 1;
        int gap = retry <= 0 ? RETRY_DAYS.getFirst() : RETRY_DAYS.get(retry) - RETRY_DAYS.get(retry - 1);
        return today.plusDays(gap);
    }

    /** The day a failed charge is tried next, or null when the retries are spent. */
    public static LocalDate nextAttempt(LocalDate dueOn, int attemptsSoFar) {
        // the first attempt is on the due date itself; the retries follow
        int retry = attemptsSoFar - 1;
        if (retry < 0) return dueOn;
        return retry < RETRY_DAYS.size() ? dueOn.plusDays(RETRY_DAYS.get(retry)) : null;
    }

    /** Whether {@code used} of {@code limit} (null: no limit) has reached the warning share. */
    public static boolean nearLimit(long used, Long limit) {
        return limit != null && limit > 0 && used * 100 >= limit * WARN_PERCENT;
    }

    public static boolean atLimit(long used, Long limit) {
        return limit != null && used >= limit;
    }

    public static String text(String s, int max, String label) {
        return text(s, max, label, null);
    }

    /** As above; 400 {@code FIELD_TOO_LONG} carries {@code data: {field: key}} for the client to mark the field. */
    public static String text(String s, int max, String label, String key) {
        if (s == null) return null;
        String t = s.strip();
        if (t.isEmpty()) return null;
        if (t.length() > max) {
            String message = label + " is at most " + max + " characters.";
            if (key == null) throw new ApiError(HttpStatus.BAD_REQUEST, message, "FIELD_TOO_LONG");
            throw new ApiError(HttpStatus.BAD_REQUEST, message, "FIELD_TOO_LONG", java.util.Map.of("field", key, "max", max));
        }
        return t;
    }
}
