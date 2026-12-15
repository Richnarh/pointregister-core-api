package com.pointregister.billing.application;

import com.pointregister.billing.domain.*;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.report.application.JasperPdf;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** The organisation's invoices and credit notes, their PDFs, and the platform's voids and credit notes. */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class InvoiceService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final CrudService cs;
    private final BillingCore core;

    InvoiceService(CrudService cs, BillingCore core) {
        this.cs = cs;
        this.core = core;
    }

    /**
     * A one-off line (a manual invoice's) has its {@code quantity}, {@code unitPrice} and {@code lineDiscount}, and its
     * {@code chargeCode} unless it is free text.
     */
    public record LineView(UUID id, String sectorCode, String tierCode, String description, LocalDate periodStart, LocalDate periodEnd,
                           BigDecimal listAmount, int days, int periodDays, BigDecimal discountPercent, BigDecimal discount, BigDecimal couponDiscount,
                           BigDecimal amount, String chargeCode, BigDecimal quantity, BigDecimal unitPrice, BigDecimal lineDiscount, boolean taxable) {
    }

    public record CreditNoteView(UUID id, String number, UUID invoiceId, BigDecimal amount, String currency, String reason, OffsetDateTime createdAt) {
    }

    /**
     * {@code overdue}: open past its due date. {@code billedTo}: who was billed, as it stood. {@code periodEnd} (of the
     * invoice and its lines) is exclusive, the next cycle's first day: a monthly cycle from 1 March ends on 1 April, so
     * show 31 March (as the PDF does). {@code kind} MANUAL: one-off charges (setup, labels, training, custom work).
     * {@code couponLabel}: the coupon as it reads on the invoice ("Founding customer, 30% off (month 3 of 12)").
     */
    public record InvoiceView(UUID id, String number, Invoice.Kind kind, Invoice.Status status, boolean overdue,
                              com.pointregister.billing.domain.Subscription.Interval interval, LocalDate periodStart, LocalDate periodEnd,
                              String currency, BigDecimal subtotal, BigDecimal discountTotal, BigDecimal couponTotal, BigDecimal taxTotal,
                              BigDecimal total, BigDecimal creditApplied, BigDecimal amountDue, List<SubscriptionService.TaxView> taxes,
                              Map<String, Object> billedTo, String couponCode, LocalDate issuedOn, LocalDate dueOn, OffsetDateTime paidAt,
                              OffsetDateTime voidedAt, String voidReason, int attempts, LocalDate nextAttemptOn, long version, List<LineView> lines,
                              List<CreditNoteView> creditNotes, String couponLabel) {
    }

    public record Invoices(int count, Map<Invoice.Status, Integer> byStatus, Map<String, BigDecimal> dueByCurrency, List<InvoiceView> list) {
    }

    public record Pdf(String fileName, byte[] bytes) {
    }

    /** {@code GET /billing/invoices?status=}: newest first, without their lines. */
    public Invoices list(UUID org, Invoice.Status status) {
        // a manual invoice is the platform's draft until it is sent
        var q = Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._status, "<>", Invoice.Status.DRAFT)
                .andWhereIsNull(Invoice._deletedAt);
        List<Invoice> all = q.orderByDesc(Invoice._issuedOn).thenByDesc(Invoice._number).list();
        Map<Invoice.Status, Integer> by = new EnumMap<>(Invoice.Status.class);
        Map<String, BigDecimal> due = new TreeMap<>();
        List<InvoiceView> list = new ArrayList<>();
        for (Invoice i : all) {
            by.merge(i.getStatus(), 1, Integer::sum);
            if (i.getStatus() == Invoice.Status.OPEN) due.merge(i.getCurrency(), i.getAmountDue(), BigDecimal::add);
            if (status == null || i.getStatus() == status) list.add(view(i, false));
        }
        return new Invoices(list.size(), by, due, list);
    }

    /** {@code GET /billing/invoices/{id}}: with its lines and credit notes. 404 {@code INVOICE_NOT_FOUND}. */
    public InvoiceView get(UUID org, UUID id) {
        Invoice inv = invoice(org, id);
        if (inv.getStatus() == Invoice.Status.DRAFT) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
        return view(inv, true);
    }

    /** The platform's view: a draft too. */
    InvoiceView getAny(UUID org, UUID id) {
        return view(invoice(org, id), true);
    }

    Invoice invoice(UUID org, UUID id) {
        Invoice inv = Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._id, id).andWhereIsNull(Invoice._deletedAt).execute();
        if (inv == null) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
        return inv;
    }

    InvoiceView view(Invoice i, boolean full) {
        List<LineView> lines = List.of();
        List<CreditNoteView> notes = List.of();
        if (full) {
            lines = InvoiceLine.query(cs.getEm()).where(InvoiceLine._invoiceId, i.getId()).andWhereIsNull(InvoiceLine._deletedAt)
                    .orderByAsc(InvoiceLine._sortOrder).list().stream()
                    .map(l -> new LineView(l.getId(), l.getSectorCode(), l.getTierCode(), l.getDescription(), l.getPeriodStart(), l.getPeriodEnd(),
                            l.getListAmount(), l.getDays(), l.getPeriodDays(), l.getDiscountPercent(), l.getDiscount(), l.getCouponDiscount(),
                            l.getAmount(), l.getOneOffChargeCode(), l.getUnitPrice() == null ? null : l.getQuantity(), l.getUnitPrice(),
                            l.getLineDiscount(), l.isTaxable())).toList();
            notes = CreditNote.query(cs.getEm()).where(CreditNote._invoiceId, i.getId()).andWhereIsNull(CreditNote._deletedAt).list().stream()
                    .map(n -> new CreditNoteView(n.getId(), n.getNumber(), n.getInvoiceId(), n.getAmount(), n.getCurrency(), n.getReason(),
                            n.getCreatedAt())).toList();
        }
        List<SubscriptionService.TaxView> taxes = new ArrayList<>();
        for (JsonNode t : JSON.readTree(i.getTaxes())) {
            taxes.add(new SubscriptionService.TaxView(t.path("name").asString(), new BigDecimal(t.path("rate").asString()),
                    new BigDecimal(t.path("amount").asString())));
        }
        Map<String, Object> billedTo = new LinkedHashMap<>();
        JSON.readTree(i.getBilledTo()).properties().forEach(e -> billedTo.put(e.getKey(), e.getValue().asString()));
        boolean overdue = i.getStatus() == Invoice.Status.OPEN && i.getDueOn().isBefore(AppTime.today());
        return new InvoiceView(i.getId(), i.getNumber(), i.getKind(), i.getStatus(), overdue, i.getBillingInterval(), i.getPeriodStart(),
                i.getPeriodEnd(), i.getCurrency(), i.getSubtotal(), i.getDiscountTotal(), i.getCouponTotal(), i.getTaxTotal(), i.getTotal(),
                i.getCreditApplied(), i.getAmountDue(), taxes, billedTo, i.getCouponCode(), i.getIssuedOn(), i.getDueOn(), i.getPaidAt(),
                i.getVoidedAt(), i.getVoidReason(), i.getAttempts(), i.getNextAttemptOn(), i.getVersion(), lines, notes, i.getCouponLabel());
    }

    /** {@code GET /billing/invoices/{id}/pdf}: the invoice (a receipt once paid is the payments side's). */
    public Pdf pdf(UUID org, UUID id) {
        InvoiceView v = get(org, id);
        ReportDocument.TableBuilder lines = new ReportDocument.TableBuilder("Lines", ReportLayouts.BILLING_INVOICE_LINES);
        for (LineView l : v.lines()) {
            // a one-off charge has no period: its quantity and unit price instead
            String period = l.quantity() != null ? l.quantity().stripTrailingZeros().toPlainString() + " x " + l.unitPrice().toPlainString()
                    : DAY.format(l.periodStart()) + " – " + DAY.format(l.periodEnd().minusDays(1));
            String discount = l.discount().signum() == 0 && l.couponDiscount().signum() == 0 ? ""
                    : l.discount().add(l.couponDiscount()).abs().toPlainString();
            lines.row(l.description(), period, discount, l.amount().toPlainString());
        }
        ReportDocument.TableBuilder totals = new ReportDocument.TableBuilder("Totals", ReportLayouts.BILLING_TOTALS);
        totals.row("Subtotal", v.subtotal().toPlainString());
        if (v.discountTotal().signum() != 0) totals.row("Multi-sector discount", "-" + v.discountTotal().abs().toPlainString());
        if (v.couponTotal().signum() != 0) totals.row(v.couponLabel() != null ? v.couponLabel() : "Coupon" + (v.couponCode() == null ? "" : " " + v.couponCode()), "-" + v.couponTotal().toPlainString());
        for (SubscriptionService.TaxView t : v.taxes()) totals.row(t.name() + " (" + t.rate().stripTrailingZeros().toPlainString() + "%)", t.amount().toPlainString());
        totals.row("Total (" + v.currency() + ")", v.total().toPlainString());
        if (v.creditApplied().signum() != 0) totals.row("Credit applied", "-" + v.creditApplied().toPlainString());
        totals.row(v.status() == Invoice.Status.PAID ? "Paid" : "Amount due (" + v.currency() + ")",
                v.status() == Invoice.Status.PAID ? v.total().subtract(v.creditApplied()).toPlainString() : v.amountDue().toPlainString());
        List<ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new ReportDocument.Fact("Invoice", v.number()));
        facts.add(new ReportDocument.Fact("Status", label(v.status().name()) + (v.overdue() ? " (overdue)" : "")));
        facts.add(new ReportDocument.Fact("Issued", DAY.format(v.issuedOn())));
        facts.add(new ReportDocument.Fact("Due", DAY.format(v.dueOn())));
        if (v.paidAt() != null) facts.add(new ReportDocument.Fact("Paid", DAY.format(v.paidAt().atZoneSameInstant(AppTime.ZONE).toLocalDate())));
        if (v.kind() != Invoice.Kind.MANUAL) {
            facts.add(new ReportDocument.Fact("Period", DAY.format(v.periodStart()) + " – " + DAY.format(v.periodEnd().minusDays(1))));
        }
        String to = String.valueOf(v.billedTo().getOrDefault("billingName", v.billedTo().getOrDefault("organisationName", "")));
        facts.add(new ReportDocument.Fact("Billed to", to));
        if (v.billedTo().get("address") != null) facts.add(new ReportDocument.Fact("Address", String.valueOf(v.billedTo().get("address"))));
        if (v.billedTo().get("tin") != null) facts.add(new ReportDocument.Fact("Customer TIN", String.valueOf(v.billedTo().get("tin"))));
        Map<String, String> settings = settings();
        if (settings.get(PriceBook.TIN) != null && !v.taxes().isEmpty()) facts.add(new ReportDocument.Fact("Our TIN", settings.get(PriceBook.TIN)));
        if (v.status() == Invoice.Status.OPEN && settings.get(PriceBook.BANK_DETAILS) != null) {
            facts.add(new ReportDocument.Fact("Pay by bank transfer to", settings.get(PriceBook.BANK_DETAILS) + " (reference " + v.number() + ")"));
        }
        ReportDocument doc = new ReportDocument("Invoice " + v.number(), "Point Register", facts, List.of(lines.build(), totals.build()), null, null,
                true, List.of());
        return new Pdf("invoice-" + v.number() + ".pdf", JasperPdf.render(doc));
    }

    private Map<String, String> settings() {
        Map<String, String> out = new HashMap<>();
        cs.sql("SELECT key, value FROM platform_setting WHERE key IN ('billing.tin', 'billing.bank_details')").list(r -> out.put(r.getString(0), r.getString(1)));
        return out;
    }

    private static String label(String code) {
        String s = code.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ---- the platform's corrections (the organisation bound by the caller)

    /**
     * Voids an open invoice (a mistake, a goodwill waiver): its lines no longer count as unpaid. 409 {@code INVOICE_NOT_OPEN}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public InvoiceView voidInvoice(UUID org, UUID id, String reason, String by) {
        Invoice inv = invoice(org, id);
        // the subscription first, then the invoice: the renewal job locks in the same order
        Subscription s = core.lock(org);
        cs.getEm().refresh(inv, LockModeType.PESSIMISTIC_WRITE);
        if (inv.getStatus() != Invoice.Status.OPEN && inv.getStatus() != Invoice.Status.DRAFT) {
            throw new ApiError(HttpStatus.CONFLICT, "Only an open invoice can be voided.", "INVOICE_NOT_OPEN");
        }
        String why = BillingRules.text(reason, 500, "The reason");
        if (why == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the invoice is voided.", "REASON_REQUIRED");
        // the credit and a coupon it used go back
        core.voidOpen(org, s, inv, why);
        // its lines in grace or read only for this invoice alone are active again
        core.activatePaid(org, inv);
        return view(inv, true);
    }

    /**
     * A credit against a paid invoice (at most what was paid, less earlier credit notes), used on the next invoices.
     * 409 {@code INVOICE_NOT_PAID}; 400 {@code CREDIT_TOO_HIGH}, {@code REASON_REQUIRED}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public CreditNoteView creditNote(UUID org, UUID invoiceId, BigDecimal amount, String reason, String by) {
        Invoice inv = invoice(org, invoiceId);
        Subscription s = core.lock(org);
        cs.getEm().refresh(inv, LockModeType.PESSIMISTIC_WRITE);
        if (inv.getStatus() != Invoice.Status.PAID) throw new ApiError(HttpStatus.CONFLICT, "Credit notes are made against paid invoices.", "INVOICE_NOT_PAID");
        String why = BillingRules.text(reason, 500, "The reason");
        if (why == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the credit is given.", "REASON_REQUIRED");
        BigDecimal paid = inv.getTotal().subtract(inv.getCreditApplied()).max(BigDecimal.ZERO);
        BigDecimal earlier = CreditNote.query(cs.getEm()).where(CreditNote._invoiceId, inv.getId()).andWhereIsNull(CreditNote._deletedAt).list()
                .stream().map(CreditNote::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2 || amount.add(earlier).compareTo(paid) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A credit is more than zero and at most what is left of the invoice ("
                    + inv.getCurrency() + " " + paid.subtract(earlier).toPlainString() + ").", "CREDIT_TOO_HIGH");
        }
        CreditNote n = new CreditNote();
        n.setId(JavaUtils.genId());
        n.setOrganisationId(org);
        n.setInvoiceId(inv.getId());
        n.setNumber(core.nextNumber("CREDIT_NOTE", "PR-CN-", AppTime.today().getYear()));
        n.setAmount(BillingRules.money(amount));
        n.setCurrency(inv.getCurrency());
        n.setReason(why);
        n.setIssuedBy(by);
        cs.save(n);
        s.setCreditBalance(BillingRules.money(s.getCreditBalance().add(n.getAmount())));
        cs.save(s);
        return new CreditNoteView(n.getId(), n.getNumber(), n.getInvoiceId(), n.getAmount(), n.getCurrency(), n.getReason(), AppTime.now());
    }
}
