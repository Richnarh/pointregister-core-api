package com.pointregister.ngo.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * The NGO pack's rules: numbers, the donor's share of an asset's cost, the template fields a grant keeps on its assets,
 * the report period and tidy values. No Spring, no database.
 */
public final class NgoRules {
    /** At most this many assets in one link, approval or handover. */
    public static final int MAX_ASSETS = 500;
    /** A grant ending within this many days is ENDING. */
    public static final int ENDING_DAYS = 90;
    /** A report covers at most this many days. */
    public static final int MAX_REPORT_DAYS = 3660;

    /** ACTIVE: running; ENDING: ends within 90 days; ENDED: past its end but not closed; CLOSED. */
    public enum GrantState { ACTIVE, ENDING, ENDED, CLOSED }

    private NgoRules() {
    }

    public static String approvalNumber(int year, long n) {
        return String.format(Locale.ROOT, "DAP-%d-%05d", year, n);
    }

    public static String handoverNumber(int year, long n) {
        return String.format(Locale.ROOT, "PHO-%d-%05d", year, n);
    }

    public static GrantState grantState(boolean closed, LocalDate endsOn, LocalDate today) {
        if (closed) return GrantState.CLOSED;
        if (endsOn == null) return GrantState.ACTIVE;
        if (endsOn.isBefore(today)) return GrantState.ENDED;
        return endsOn.isAfter(today.plusDays(ENDING_DAYS)) ? GrantState.ACTIVE : GrantState.ENDING;
    }

    /**
     * What the grant paid for an asset: the amount recorded, else the donor's share of its cost; null when neither is
     * known.
     */
    public static BigDecimal funded(BigDecimal fundedAmount, BigDecimal sharePercent, BigDecimal cost) {
        if (fundedAmount != null) return fundedAmount.setScale(2, RoundingMode.HALF_UP);
        if (cost == null) return null;
        BigDecimal share = sharePercent == null ? BigDecimal.valueOf(100) : sharePercent;
        return cost.multiply(share).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    /** The template's Title held by option for a title holder. */
    public static String titleHolderOption(String titleHolder) {
        return switch (titleHolder) {
            case "DONOR" -> "Donor";
            case "BENEFICIARY" -> "Beneficiary";
            case "GOVERNMENT" -> "Government";
            default -> "Organisation";
        };
    }

    /**
     * The template fields a grant keeps on each asset it paid for (only those the asset's category shows are written):
     * donor, grant number, project, its end, the donor's share, who holds title and whether the donor approves leaving.
     */
    public static Map<String, Object> grantFields(String donor, String grantNumber, String project, LocalDate endsOn, BigDecimal sharePercent,
                                                  String titleHolder, boolean needsApproval) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("donor", donor);
        out.put("grant_number", grantNumber);
        out.put("project_name", project);
        out.put("project_end_date", endsOn == null ? null : endsOn.toString());
        out.put("cost_share_percent", sharePercent == null ? null : new BigDecimal(sharePercent.stripTrailingZeros().toPlainString()));
        out.put("title_holder", titleHolderOption(titleHolder));
        out.put("disposal_needs_donor_approval", needsApproval);
        return out;
    }

    // ---- values

    /** Text stripped (null when blank); 400 {@code TEXT_TOO_LONG} past {@code max} characters. */
    public static String text(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return v;
    }

    /** Text that must be given: 400 {@code code} when blank, {@code TEXT_TOO_LONG} past {@code max}. */
    public static String required(String value, int max, String message, String code) {
        String v = text(value, max);
        if (v == null) throw new ApiError(HttpStatus.BAD_REQUEST, message, code);
        return v;
    }

    /** 400 {@code AMOUNT_INVALID} for a negative amount or one with more than 2 decimals. */
    public static BigDecimal money(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** 400 {@code SHARE_INVALID} outside 0 (excluded) to 100, or with more than 2 decimals. */
    public static BigDecimal share(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() <= 0 || v.compareTo(BigDecimal.valueOf(100)) > 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The donor's share is more than 0 and at most 100 percent.", "SHARE_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** 400 {@code CURRENCY_INVALID}; null when not given. */
    public static String currency(String currency) {
        if (currency == null || currency.isBlank()) return null;
        String c = currency.strip().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Use a 3-letter currency code.", "CURRENCY_INVALID");
        return c;
    }

    /** 400 {@code PERIOD_INVALID} when the end is before the start. */
    public static void period(LocalDate from, LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The end cannot be before the start.", "PERIOD_INVALID");
        }
    }

    /** The report period: the grant's own by default, at most 10 years; 400 {@code PERIOD_INVALID}. */
    public static LocalDate[] reportPeriod(LocalDate from, LocalDate to, LocalDate grantStart, LocalDate today) {
        LocalDate f = from != null ? from : grantStart;
        LocalDate t = to != null ? to : today;
        period(f, t);
        if (f.plusDays(MAX_REPORT_DAYS).isBefore(t)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A report covers at most 10 years.", "PERIOD_INVALID");
        }
        return new LocalDate[]{f, t};
    }

    /** The distinct assets of a request: 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}. */
    public static List<UUID> assets(List<UUID> ids) {
        List<UUID> out = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (out.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ASSETS_REQUIRED");
        if (out.size() > MAX_ASSETS) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + MAX_ASSETS + " assets at once.", "TOO_MANY_ASSETS");
        return out;
    }

    /** 400 {@code DATE_IN_FUTURE} for a day after today. */
    public static LocalDate notFuture(LocalDate day, LocalDate today, String what) {
        if (day != null && day.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, what + " cannot be in the future.", "DATE_IN_FUTURE");
        return day;
    }
}
