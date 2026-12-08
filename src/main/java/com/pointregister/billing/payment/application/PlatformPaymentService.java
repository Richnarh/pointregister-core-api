package com.pointregister.billing.payment.application;

import com.pointregister.billing.application.PlatformBillingService;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.AppTime;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * The platform console's side of payments: a bank transfer marked paid (in the invoice's organisation, audited) and the
 * billing summary across organisations (read on the platform connection).
 */
@Service
public class PlatformPaymentService {
    private final PlatformBillingService billing;
    private final PaymentService payments;
    private final PlatformDb db;
    private final PlatformAudit audit;

    PlatformPaymentService(PlatformBillingService billing, PaymentService payments, PlatformDb db, PlatformAudit audit) {
        this.billing = billing;
        this.payments = payments;
        this.db = db;
        this.audit = audit;
    }

    /**
     * {@code POST /platform/billing/invoices/{id}/mark-paid {reference, paidOn, amount}}: a bank transfer received. 404
     * {@code INVOICE_NOT_FOUND}; 400 {@code REFERENCE_REQUIRED}, {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE},
     * {@code PAYMENT_AMOUNT_MISMATCH}; 409 {@code INVOICE_NOT_OPEN}.
     */
    public PaymentService.PaymentView markPaid(PlatformAdmin admin, UUID invoiceId, String reference, LocalDate paidOn, BigDecimal amount,
                                               HttpServletRequest http) {
        PaymentService.PaymentView p = billing.inOrganisationOf(invoiceId,
                org -> payments.recordBankTransfer(org, invoiceId, reference, paidOn, amount, "platform:" + admin.email()));
        UUID org = billing.organisationOf(invoiceId);
        db.inTransaction(jdbc -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("invoice", p.invoiceNumber());
            details.put("amount", p.amount());
            details.put("currency", p.currency());
            details.put("reference", p.providerReference());
            audit.write(jdbc, admin.id(), "BILLING_INVOICE_MARKED_PAID", org, details, http);
            return null;
        });
        return p;
    }

    /** MRR and ARR by currency (ARR = 12 × MRR), from each organisation's latest renewal invoice while a line is active. */
    public record Recurring(String currency, BigDecimal mrr, BigDecimal arr, int organisations) {
    }

    public record LineCount(String sectorCode, String tierCode, String status, int lines) {
    }

    /** Trials whose end came in the last 90 days, and how many of them became paying lines. {@code rate}: percent. */
    public record Conversion(int ended, int converted, BigDecimal rate) {
    }

    public record Amount(String currency, BigDecimal amount, int count) {
    }

    public record PastDue(UUID organisationId, String organisationName, int invoices, String currency, BigDecimal amountDue, LocalDate oldestDueOn) {
    }

    /** {@code month}: the first day of the month (Africa/Accra). */
    public record MonthRevenue(LocalDate month, String currency, BigDecimal amount, int invoices) {
    }

    public record Summary(LocalDate asOf, List<Recurring> recurring, List<LineCount> activeLines, int trialsActive, int trialsEndingIn7Days,
                          Conversion trialConversion90Days, List<Amount> failedPayments30Days, List<PastDue> pastDue, List<MonthRevenue> revenue,
                          List<Amount> toSettle) {
    }

    /** {@code GET /platform/billing/summary}; {@code toSettle}: payments taken that no invoice took, to refund. */
    public Summary summary() {
        LocalDate today = AppTime.today();
        return db.inTransaction(jdbc -> {
            List<Recurring> recurring = jdbc.query("""
                            WITH latest AS (
                                SELECT DISTINCT ON (i.organisation_id) i.organisation_id, i.currency, i.billing_interval, i.total - i.tax_total AS net
                                FROM invoice i
                                WHERE i.deleted_at IS NULL AND i.kind = 'RENEWAL' AND i.status IN ('OPEN', 'PAID')
                                  AND EXISTS (SELECT 1 FROM subscription_item si WHERE si.organisation_id = i.organisation_id
                                              AND si.deleted_at IS NULL AND si.status IN ('ACTIVE', 'GRACE'))
                                ORDER BY i.organisation_id, i.period_start DESC, i.issued_on DESC)
                            SELECT currency, sum(CASE WHEN billing_interval = 'YEARLY' THEN net / 12 ELSE net END), count(*)
                            FROM latest GROUP BY currency ORDER BY currency""",
                    (rs, n) -> {
                        BigDecimal mrr = rs.getBigDecimal(2).setScale(2, RoundingMode.HALF_UP);
                        return new Recurring(rs.getString(1), mrr, mrr.multiply(BigDecimal.valueOf(12)), rs.getInt(3));
                    });
            List<LineCount> lines = jdbc.query("""
                            SELECT sector_code, tier_code, status, count(*) FROM subscription_item
                            WHERE deleted_at IS NULL AND status IN ('ACTIVE', 'GRACE')
                            GROUP BY sector_code, tier_code, status ORDER BY sector_code, tier_code, status""",
                    (rs, n) -> new LineCount(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)));
            int[] trials = jdbc.query("""
                            SELECT count(*), count(*) FILTER (WHERE trial_ends_at < CAST(CAST(? AS date) + 8 AS timestamp) AT TIME ZONE 'Africa/Accra')
                            FROM subscription_item WHERE deleted_at IS NULL AND status = 'TRIAL'""",
                    rs -> rs.next() ? new int[]{rs.getInt(1), rs.getInt(2)} : new int[]{0, 0}, today);
            Conversion conversion = jdbc.query("""
                            SELECT count(*), count(*) FILTER (WHERE status IN ('ACTIVE', 'GRACE'))
                            FROM subscription_item
                            WHERE deleted_at IS NULL AND trial_ends_at IS NOT NULL AND trial_ends_at <= now()
                              AND trial_ends_at > now() - interval '90 days'""",
                    rs -> {
                        if (!rs.next()) return new Conversion(0, 0, BigDecimal.ZERO);
                        int ended = rs.getInt(1), converted = rs.getInt(2);
                        return new Conversion(ended, converted, rate(converted, ended));
                    });
            List<Amount> failed = jdbc.query("""
                            SELECT currency, sum(amount), count(*) FROM payment
                            WHERE deleted_at IS NULL AND status = 'FAILED' AND created_at > now() - interval '30 days'
                            GROUP BY currency ORDER BY currency""",
                    (rs, n) -> new Amount(rs.getString(1), rs.getBigDecimal(2), rs.getInt(3)));
            List<PastDue> pastDue = jdbc.query("""
                            SELECT i.organisation_id, o.name, count(*), i.currency, sum(i.amount_due), min(i.due_on)
                            FROM invoice i JOIN organisation o ON o.id = i.organisation_id
                            WHERE i.deleted_at IS NULL AND i.status = 'OPEN' AND i.due_on < ?
                            GROUP BY i.organisation_id, o.name, i.currency ORDER BY min(i.due_on), o.name""",
                    (rs, n) -> new PastDue(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getBigDecimal(5),
                            rs.getObject(6, LocalDate.class)), today);
            LocalDate from = today.withDayOfMonth(1).minusMonths(11);
            List<MonthRevenue> revenue = jdbc.query("""
                            SELECT CAST(date_trunc('month', paid_at AT TIME ZONE 'Africa/Accra') AS date), currency, sum(amount_due), count(*)
                            FROM invoice
                            WHERE deleted_at IS NULL AND status = 'PAID' AND paid_at IS NOT NULL
                              AND CAST(paid_at AT TIME ZONE 'Africa/Accra' AS date) >= ?
                            GROUP BY 1, 2 ORDER BY 1, 2""",
                    (rs, n) -> new MonthRevenue(rs.getObject(1, LocalDate.class), rs.getString(2), rs.getBigDecimal(3), rs.getInt(4)), from);
            // money taken that no invoice took (paid twice, or the invoice voided since): to refund
            List<Amount> toSettle = jdbc.query("""
                            SELECT currency, sum(amount), count(*) FROM payment
                            WHERE deleted_at IS NULL AND status = 'SUCCEEDED' AND failure_reason LIKE ?
                            GROUP BY currency ORDER BY currency""",
                    (rs, n) -> new Amount(rs.getString(1), rs.getBigDecimal(2), rs.getInt(3)), PaymentService.SETTLE + "%");
            return new Summary(today, recurring, lines, trials[0], trials[1], conversion, failed, pastDue, revenue, toSettle);
        });
    }

    /** {@code part} of {@code whole} in percent, 1 decimal; 0 when there is nothing to count. */
    static BigDecimal rate(int part, int whole) {
        if (whole <= 0) return BigDecimal.ZERO.setScale(1, RoundingMode.UNNECESSARY);
        return BigDecimal.valueOf(part * 100L).divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }
}
