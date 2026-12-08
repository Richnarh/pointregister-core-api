package com.pointregister.billing.payment.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.billing.application.BillingLedger;
import com.pointregister.billing.application.InvoiceService;
import com.pointregister.billing.domain.Invoice;
import com.pointregister.billing.domain.Subscription;
import com.pointregister.billing.payment.domain.Payment;
import com.pointregister.billing.payment.domain.PaystackAuthorization;
import com.pointregister.billing.payment.domain.PaystackCustomer;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.JasperPdf;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Paying invoices (Phase 10, V87): Paystack checkout and its verification, a Paystack result applied to its payment
 * (shared with the webhook), the saved cards, bank transfers recorded by the platform, the payments list and the
 * receipt. An invoice is marked paid only through {@link BillingLedger#paid}, after Paystack's own verification.
 * <p>
 * Every method runs with the organisation bound (a signed-in request, the renewal job, the webhook or the platform
 * after its lookup). Writes keep {@code noRollbackFor = ApiError} as the ledger does: a payment Paystack took is saved
 * even when the invoice can no longer take it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class PaymentService {
    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final CrudService cs;
    private final PaystackApi paystack;
    private final BillingLedger ledger;
    private final InvoiceService invoices;
    private final AccessService access;
    /** A transaction of its own (the renewal charge's row, committed before Paystack is called). */
    private final TransactionTemplate fresh;

    PaymentService(CrudService cs, PaystackApi paystack, BillingLedger ledger, InvoiceService invoices, AccessService access,
                   PlatformTransactionManager transactions) {
        this.cs = cs;
        this.paystack = paystack;
        this.ledger = ledger;
        this.invoices = invoices;
        this.access = access;
        this.fresh = new TransactionTemplate(transactions);
        this.fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** {@code reference}: the payment's id, which Paystack quotes. {@code publicKey}: for an inline checkout instead of the page. */
    public record Checkout(UUID reference, UUID invoiceId, String invoiceNumber, BigDecimal amount, String currency, String authorizationUrl,
                           String accessCode, String publicKey) {
    }

    /** A payment of an invoice. {@code method}: known once it succeeded or failed. */
    public record PaymentView(UUID id, UUID invoiceId, String invoiceNumber, Payment.Source source, Payment.Method method, Payment.Status status,
                              BigDecimal amount, String currency, String providerReference, String channel, String cardBrand, String cardLast4,
                              String mobileNetwork, OffsetDateTime paidAt, String failureReason, String recordedBy, OffsetDateTime createdAt,
                              long version) {
    }

    /** {@code succeeded}: what was paid, by currency. */
    public record Payments(Map<Payment.Status, Integer> byStatus, Map<String, BigDecimal> succeeded, PagedResult<PaymentView> payments) {
    }

    /** A saved card; {@code expired}: past its expiry month (renewals skip it). */
    public record CardView(UUID id, String brand, String last4, Integer expMonth, Integer expYear, String bank, boolean isDefault, boolean expired,
                           OffsetDateTime createdAt, long version) {
    }

    public record Pdf(String fileName, byte[] bytes) {
    }

    /** What applying a Paystack result did (the webhook notes it). */
    public enum Applied { PAID, ALREADY_PAID, NOT_APPLIED, FAILED, REFUSED, WAITING, MISMATCH, UNCHANGED }

    // ---- checkout

    /**
     * {@code POST /billing/invoices/{id}/checkout}: a Paystack transaction for what is due (cards and mobile money). The
     * reference is a new payment's id; the payer goes to {@code authorizationUrl}. 404 {@code INVOICE_NOT_FOUND}; 409
     * {@code INVOICE_NOT_OPEN}, {@code NOTHING_DUE}; 502 {@code PAYMENT_PROVIDER_ERROR}; 503 {@code PAYMENTS_UNAVAILABLE}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public Checkout checkout(UUID org, UUID invoiceId) {
        BillingLedger.Payable p = ledger.payable(org, invoiceId);
        return start(org, p, Payment.Source.CHECKOUT, email(org, p));
    }

    /** A Paystack transaction for an invoice (checkout, or a renewal link). */
    private Checkout start(UUID org, BillingLedger.Payable p, Payment.Source source, String email) {
        if (p.status() != Invoice.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This invoice is not open for payment.", "INVOICE_NOT_OPEN");
        if (p.amountDue() == null || p.amountDue().signum() <= 0) {
            throw new ApiError(HttpStatus.CONFLICT, "Nothing is due on this invoice.", "NOTHING_DUE");
        }
        requireConfigured();
        if (email == null) throw new ApiError(HttpStatus.CONFLICT, "Set the billing email first.", "BILLING_EMAIL_REQUIRED");
        UUID reference = JavaUtils.genId();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("invoiceId", p.invoiceId().toString());
        metadata.put("invoiceNumber", p.number());
        metadata.put("organisationId", org.toString());
        PaystackApi.Initialized init;
        try {
            init = paystack.initialize(email, PaymentRules.minor(p.amountDue()), p.currency(), reference.toString(), PaymentRules.CHANNELS, metadata);
        } catch (PaystackApi.PaystackException e) {
            throw new ApiError(HttpStatus.BAD_GATEWAY, "The payment could not be started. Try again in a moment.", "PAYMENT_PROVIDER_ERROR");
        }
        Payment pay = new Payment();
        pay.setId(reference);
        pay.setOrganisationId(org);
        pay.setInvoiceId(p.invoiceId());
        pay.setSource(source);
        pay.setStatus(Payment.Status.PENDING);
        pay.setAmount(p.amountDue());
        pay.setCurrency(p.currency());
        pay.setAuthorizationUrl(PaymentRules.text(init.authorizationUrl(), 500));
        cs.save(pay);
        cs.flush();
        return new Checkout(reference, p.invoiceId(), p.number(), p.amountDue(), p.currency(), init.authorizationUrl(), init.accessCode(),
                paystack.publicKey());
    }

    /**
     * {@code GET /billing/payments/{reference}/verify}: the callback page asks Paystack where the payment stands and the
     * result is applied (paid, failed, or still waiting); a payment that succeeded is never changed. 404
     * {@code PAYMENT_NOT_FOUND}; 400 {@code PAYMENT_AMOUNT_MISMATCH}; 502 {@code PAYMENT_PROVIDER_ERROR}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public PaymentView verify(UUID org, String reference) {
        UUID id = PaymentRules.reference(reference);
        Payment pay = id == null ? null : payment(org, id);
        if (pay == null) throw new ApiError(HttpStatus.NOT_FOUND, "Payment not found", "PAYMENT_NOT_FOUND");
        if (pay.getStatus() == Payment.Status.PENDING && pay.getSource() != Payment.Source.BANK_TRANSFER) {
            requireConfigured();
            PaystackApi.Transaction tx;
            try {
                tx = paystack.verify(pay.getId().toString());
            } catch (PaystackApi.PaystackException e) {
                throw new ApiError(HttpStatus.BAD_GATEWAY, "Paystack could not be asked about this payment. Try again in a moment.",
                        "PAYMENT_PROVIDER_ERROR");
            }
            if (apply(org, pay.getId(), tx) == Applied.MISMATCH) {
                // kept pending with the reason noted (noRollbackFor): the platform settles it with Paystack
                throw new ApiError(HttpStatus.BAD_REQUEST, "Paystack took a different amount or currency. Contact support with this reference.",
                        "PAYMENT_AMOUNT_MISMATCH");
            }
        }
        return view(payment(org, pay.getId()));
    }

    /**
     * A Paystack result for one of this organisation's payments (the verify callback, the webhook after its own verify
     * call, a charge's answer). A payment that succeeded is never changed. Success: the amount and currency must be the
     * payment's (else MISMATCH, nothing paid); the payment succeeds, the invoice is paid through the ledger, and a reusable
     * card is saved. ALREADY_PAID (paid twice) and NOT_APPLIED (the invoice can't take it any more) keep the money on
     * record with a note for the platform to refund. Failure: the payment fails and, for a renewal's charge, the ledger
     * is told. Anything else: WAITING.
     * <p>
     * Locks as the ledger does, the subscription first, then the payment: the renewal job (which holds the subscription)
     * and a webhook for the same payment never wait on each other in the opposite order.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public Applied apply(UUID org, UUID paymentId, PaystackApi.Transaction tx) {
        Payment pay = payment(org, paymentId);
        if (pay == null) return Applied.UNCHANGED;
        cs.sql("SELECT id FROM subscription WHERE organisation_id = :org FOR UPDATE").param("org", org).list(r -> r.get(0));
        cs.getEm().refresh(pay, LockModeType.PESSIMISTIC_WRITE);
        if (pay.getStatus() == Payment.Status.SUCCEEDED || pay.getSource() == Payment.Source.BANK_TRANSFER) return Applied.UNCHANGED;
        if (tx == null) return Applied.WAITING;
        if (tx.reference() != null && !pay.getId().toString().equalsIgnoreCase(tx.reference().strip())) return Applied.MISMATCH;
        if (tx.succeeded()) {
            if (!PaymentRules.matches(pay.getAmount(), pay.getCurrency(), tx.amountMinor(), tx.currency())) {
                log.warn("A Paystack payment did not match its amount or currency: left pending for the platform");
                pay.setFailureReason("Paystack reported " + (tx.currency() == null ? "" : tx.currency() + " ") + PaymentRules.major(tx.amountMinor())
                        + ", not " + pay.getCurrency() + " " + pay.getAmount().toPlainString());
                cs.save(pay);
                return Applied.MISMATCH;
            }
            details(pay, tx);
            pay.setStatus(Payment.Status.SUCCEEDED);
            pay.setPaidAt(tx.paidAt() != null ? tx.paidAt() : AppTime.now());
            pay.setFailureReason(null);
            cs.save(pay);
            cs.flush();
            Applied out;
            try {
                boolean changed = ledger.paid(org, pay.getInvoiceId(), new BillingLedger.PaymentRecord(pay.getAmount(), pay.getCurrency(),
                        Subscription.Method.PAYSTACK, pay.getId().toString(), pay.getPaidAt()));
                out = changed ? Applied.PAID : Applied.ALREADY_PAID;
            } catch (ApiError e) {
                // Paystack has the money: keep it on record; the invoice was voided or changed since the checkout
                pay.setFailureReason(PaymentRules.text(SETTLE + "paid, but not applied to the invoice: " + e.getMessage(), 500));
                cs.save(pay);
                log.warn("A Paystack payment could not be applied to its invoice ({})", e.getDetails());
                out = Applied.NOT_APPLIED;
            }
            if (out == Applied.ALREADY_PAID) {
                // the invoice was paid by another payment (two tabs, an old link, a bank transfer): this money is due back
                pay.setFailureReason(SETTLE + "the invoice was paid already; refund this payment");
                cs.save(pay);
                log.warn("An invoice was paid twice: a refund is due");
            }
            if (PaymentRules.saveable(tx.authorization())) saveCard(org, tx.authorization(), tx.customer());
            cs.flush();
            return out;
        }
        if (tx.failed()) {
            details(pay, tx);
            pay.setStatus(Payment.Status.FAILED);
            pay.setFailureReason(PaymentRules.text(tx.gatewayResponse() == null ? "Declined" : tx.gatewayResponse(), 500));
            cs.save(pay);
            cs.flush();
            if (pay.getSource() == Payment.Source.RECURRING) ledger.failed(org, pay.getInvoiceId(), pay.getFailureReason());
            return Applied.FAILED;
        }
        return Applied.WAITING;
    }

    /** How the note of a payment the platform must settle (a refund) starts; the console's summary counts them. */
    public static final String SETTLE = "To settle: ";

    private static void details(Payment pay, PaystackApi.Transaction tx) {
        pay.setProviderReference(PaymentRules.text(tx.id(), 100));
        pay.setChannel(PaymentRules.text(tx.channel(), 40));
        pay.setMethod(PaymentRules.method(tx.channel()));
        PaystackApi.Authorization a = tx.authorization();
        if (a == null) return;
        if (pay.getMethod() == Payment.Method.PAYSTACK_MOBILE_MONEY) {
            pay.setMobileNetwork(PaymentRules.text(a.bank() != null ? a.bank() : a.brand(), 40));
        } else {
            pay.setCardBrand(PaymentRules.text(a.brand() != null ? a.brand() : a.cardType(), 40));
            pay.setCardLast4(PaymentRules.last4(a.last4()));
        }
    }

    // ---- saved cards

    /** A reusable card from a successful payment: saved once (by its signature), the first one the default. */
    private void saveCard(UUID org, PaystackApi.Authorization a, PaystackApi.Customer c) {
        PaystackCustomer customer = PaystackCustomer.query(cs.getEm()).where(PaystackCustomer._organisationId, org)
                .andWhereIsNull(PaystackCustomer._deletedAt).execute();
        if (customer == null) {
            if (c == null || c.customerCode() == null) return;
            customer = new PaystackCustomer();
            customer.setId(JavaUtils.genId());
            customer.setOrganisationId(org);
            customer.setCustomerCode(PaymentRules.text(c.customerCode(), 60));
            customer.setEmail(PaymentRules.text(c.email(), 254));
            cs.save(customer);
        }
        // a charge must quote the email the card was saved under
        String email = c == null ? null : PaymentRules.text(c.email(), 254);
        Integer month = a.expMonth() != null && a.expMonth() >= 1 && a.expMonth() <= 12 ? a.expMonth() : null;
        Integer year = a.expYear() != null && a.expYear() >= 2000 && a.expYear() <= 2200 ? a.expYear() : null;
        List<PaystackAuthorization> cards = cards(org);
        for (PaystackAuthorization x : cards) {
            boolean same = (a.signature() != null && a.signature().equals(x.getSignature())) || a.authorizationCode().equals(x.getAuthorizationCode());
            if (same) {
                x.setAuthorizationCode(a.authorizationCode());
                if (month != null) x.setExpMonth(month);
                if (year != null) x.setExpYear(year);
                if (email != null) x.setEmail(email);
                cs.save(x);
                return;
            }
        }
        PaystackAuthorization card = new PaystackAuthorization();
        card.setId(JavaUtils.genId());
        card.setOrganisationId(org);
        card.setCustomerId(customer.getId());
        card.setAuthorizationCode(a.authorizationCode());
        card.setSignature(PaymentRules.text(a.signature(), 100));
        card.setChannel(a.channel() == null ? "card" : PaymentRules.text(a.channel(), 40));
        card.setBrand(PaymentRules.text(a.brand() != null ? a.brand() : a.cardType(), 40));
        card.setLast4(PaymentRules.last4(a.last4()));
        card.setExpMonth(month);
        card.setExpYear(year);
        card.setBank(PaymentRules.text(a.bank(), 100));
        card.setEmail(email);
        card.setIsDefault(cards.stream().noneMatch(PaystackAuthorization::isDefault));
        cs.save(card);
    }

    /** {@code GET /billing/cards}: the saved cards, the default first. */
    public List<CardView> cardViews(UUID org) {
        LocalDate today = AppTime.today();
        return cards(org).stream()
                .sorted(Comparator.comparing((PaystackAuthorization c) -> !c.isDefault()).thenComparing(PaystackAuthorization::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .map(c -> cardView(c, today)).toList();
    }

    /**
     * {@code DELETE /billing/cards/{id}?version=}: the card is removed (and deactivated at Paystack); the newest other card
     * becomes the default. 400 {@code VERSION_REQUIRED}; 404 {@code CARD_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public List<CardView> removeCard(UUID org, UUID id, Long version) {
        PaystackAuthorization card = card(org, id);
        lock(card, version);
        String code = card.getAuthorizationCode();
        boolean wasDefault = card.isDefault();
        card.setIsDefault(false);
        card.setDeletedAt(AppTime.now());
        cs.save(card);
        cs.flush();
        if (wasDefault) {
            cards(org).stream().max(Comparator.comparing(PaystackAuthorization::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                    .ifPresent(c -> {
                        c.setIsDefault(true);
                        cs.save(c);
                    });
        }
        if (paystack.configured()) {
            try {
                paystack.deactivateAuthorization(code);
            } catch (PaystackApi.PaystackException e) {
                // removed here all the same: it is never charged again from this side
                log.warn("A removed card could not be deactivated at Paystack");
            }
        }
        cs.flush();
        return cardViews(org);
    }

    /** {@code POST /billing/cards/{id}/default {version}}: renewals charge this card. 404 {@code CARD_NOT_FOUND}; 409 {@code VERSION_CONFLICT}. */
    @Transactional(noRollbackFor = ApiError.class)
    public List<CardView> makeDefault(UUID org, UUID id, Long version) {
        PaystackAuthorization card = card(org, id);
        lock(card, version);
        if (!card.isDefault()) {
            for (PaystackAuthorization c : cards(org)) {
                if (c.isDefault()) {
                    c.setIsDefault(false);
                    cs.save(c);
                }
            }
            cs.flush();
            card.setIsDefault(true);
            cs.save(card);
            cs.flush();
        }
        return cardViews(org);
    }

    /**
     * The card renewals charge: the default one if it has not expired, else the newest that has not. The demo's cards
     * ({@code AUTH_demo_}) are never charged.
     */
    PaystackAuthorization chargeable(UUID org) {
        LocalDate today = AppTime.today();
        List<PaystackAuthorization> usable = cards(org).stream().filter(c -> !PaymentRules.expired(c.getExpMonth(), c.getExpYear(), today))
                .filter(c -> !c.getAuthorizationCode().startsWith(DEMO_CODE)).toList();
        return usable.stream().filter(PaystackAuthorization::isDefault).findFirst()
                .orElse(usable.stream().max(Comparator.comparing(PaystackAuthorization::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                        .orElse(null));
    }

    /** The demo's saved cards' codes start so: they are not Paystack's. */
    public static final String DEMO_CODE = "AUTH_demo_";

    private List<PaystackAuthorization> cards(UUID org) {
        return PaystackAuthorization.query(cs.getEm()).where(PaystackAuthorization._organisationId, org)
                .andWhereIsNull(PaystackAuthorization._deletedAt).list();
    }

    private PaystackAuthorization card(UUID org, UUID id) {
        PaystackAuthorization c = id == null ? null : PaystackAuthorization.query(cs.getEm()).where(PaystackAuthorization._organisationId, org)
                .andWhere(PaystackAuthorization._id, id).andWhereIsNull(PaystackAuthorization._deletedAt).execute();
        if (c == null) throw new ApiError(HttpStatus.NOT_FOUND, "Card not found", "CARD_NOT_FOUND");
        return c;
    }

    private static CardView cardView(PaystackAuthorization c, LocalDate today) {
        return new CardView(c.getId(), c.getBrand(), c.getLast4(), c.getExpMonth(), c.getExpYear(), c.getBank(), c.isDefault(),
                PaymentRules.expired(c.getExpMonth(), c.getExpYear(), today), c.getCreatedAt(), c.getVersion());
    }

    // ---- renewals (PaymentGateway)

    /**
     * The renewal job's charge on the saved card (the organisation bound, in the job's transaction). A charge already
     * started for this invoice and not settled is asked about first (a rollback or a timeout last time): while Paystack
     * may still take it, no second charge is made. Otherwise a RECURRING payment is written and committed on its own
     * before Paystack is called, so the charge is always on record (the job may still roll back; the webhook then finds
     * it), and Paystack's answer is applied. A charge Paystack refused outright fails the payment, tells the ledger and
     * answers REFUSED (the job sends a link instead); a timeout leaves it pending, to be asked about again. Null when
     * there is no card to charge.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public Applied chargeSavedCard(UUID org, BillingLedger.Payable p, String fallbackEmail) {
        if (p.amountDue() == null || p.amountDue().signum() <= 0) return null;
        for (Payment open : Payment.query(cs.getEm()).where(Payment._organisationId, org).andWhere(Payment._invoiceId, p.invoiceId())
                .andWhere(Payment._source, Payment.Source.RECURRING).andWhere(Payment._status, Payment.Status.PENDING)
                .andWhereIsNull(Payment._deletedAt).list()) {
            Applied a = recheck(org, open);
            if (a != Applied.FAILED) return a;
        }
        PaystackAuthorization card = chargeable(org);
        String email = card == null ? null : card.getEmail() != null ? card.getEmail() : fallbackEmail;
        if (card == null || email == null) return null;
        UUID id = JavaUtils.genId();
        fresh.executeWithoutResult(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            cs.sql("""
                            INSERT INTO payment (id, organisation_id, invoice_id, source, method, status, amount, currency, channel, card_brand, card_last4,
                                created_at, created_by)
                            VALUES (:id, :org, :inv, 'RECURRING', 'PAYSTACK_CARD', 'PENDING', :amount, :currency, 'card', NULLIF(:brand, ''),
                                NULLIF(:last4, ''), now(), 'system')""")
                    .param("id", id).param("org", org).param("inv", p.invoiceId()).param("amount", p.amountDue()).param("currency", p.currency())
                    .param("brand", card.getBrand() == null ? "" : card.getBrand()).param("last4", card.getLast4() == null ? "" : card.getLast4())
                    .update();
        });
        PaystackApi.Transaction tx;
        try {
            tx = paystack.chargeAuthorization(email, PaymentRules.minor(p.amountDue()), p.currency(), card.getAuthorizationCode(), id.toString(),
                    Map.of("invoiceId", p.invoiceId().toString(), "invoiceNumber", p.number(), "organisationId", org.toString()));
        } catch (PaystackApi.PaystackException e) {
            if (!e.refused()) {
                log.warn("A renewal charge got no answer from Paystack: left pending, asked about again");
                return Applied.WAITING;
            }
            Payment pay = payment(org, id);
            pay.setStatus(Payment.Status.FAILED);
            pay.setFailureReason("Paystack refused the charge");
            cs.save(pay);
            cs.flush();
            ledger.failed(org, p.invoiceId(), "the saved card could not be charged");
            return Applied.REFUSED;
        }
        return apply(org, id, tx);
    }

    /**
     * A renewal charge left pending, asked about again. FAILED (a new charge may be made) when Paystack says it failed,
     * or when Paystack still can't say a day after it was started (it never reached Paystack).
     */
    private Applied recheck(UUID org, Payment open) {
        try {
            Applied a = apply(org, open.getId(), paystack.verify(open.getId().toString()));
            return a == Applied.UNCHANGED ? Applied.ALREADY_PAID : a;
        } catch (PaystackApi.PaystackException e) {
            if (open.getCreatedAt() != null && open.getCreatedAt().isAfter(AppTime.now().minusDays(1))) return Applied.WAITING;
            Payment pay = payment(org, open.getId());
            pay.setStatus(Payment.Status.FAILED);
            pay.setFailureReason("Paystack has no record of this charge");
            cs.save(pay);
            cs.flush();
            return Applied.FAILED;
        }
    }

    /** A renewal link: a Paystack transaction for what is due, paid without signing in (the link is emailed and texted). */
    @Transactional(noRollbackFor = ApiError.class)
    public Checkout link(UUID org, BillingLedger.Payable p, String email) {
        return start(org, p, Payment.Source.LINK, email);
    }

    // ---- bank transfer (the platform)

    /**
     * {@code POST /platform/billing/invoices/{id}/mark-paid}: a bank transfer the platform received (the organisation
     * bound): recorded as a payment, and the invoice paid through the ledger. 400 {@code REFERENCE_REQUIRED},
     * {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE}, {@code PAYMENT_AMOUNT_MISMATCH}; 404 {@code INVOICE_NOT_FOUND}; 409
     * {@code INVOICE_NOT_OPEN}. A mismatch saves nothing.
     */
    @Transactional
    public PaymentView recordBankTransfer(UUID org, UUID invoiceId, String reference, LocalDate paidOn, BigDecimal amount, String recordedBy) {
        BillingLedger.Payable p = ledger.payable(org, invoiceId);
        String ref = PaymentRules.text(reference, 100);
        if (ref == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the bank transfer's reference.", "REFERENCE_REQUIRED");
        BigDecimal paid = PaymentRules.amount(amount);
        LocalDate today = AppTime.today();
        LocalDate on = paidOn == null ? today : paidOn;
        if (on.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "The day it was paid cannot be in the future.", "DATE_IN_FUTURE");
        if (p.status() != Invoice.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This invoice is not open for payment.", "INVOICE_NOT_OPEN");
        Payment pay = new Payment();
        pay.setId(JavaUtils.genId());
        pay.setOrganisationId(org);
        pay.setInvoiceId(invoiceId);
        pay.setSource(Payment.Source.BANK_TRANSFER);
        pay.setMethod(Payment.Method.BANK_TRANSFER);
        pay.setStatus(Payment.Status.SUCCEEDED);
        pay.setAmount(paid);
        pay.setCurrency(p.currency());
        pay.setProviderReference(ref);
        pay.setChannel("bank_transfer");
        pay.setPaidAt(on.equals(today) ? AppTime.now() : on.atTime(12, 0).atZone(AppTime.ZONE).toOffsetDateTime());
        pay.setRecordedBy(PaymentRules.text(recordedBy, 254));
        cs.save(pay);
        cs.flush();
        // a mismatch (400) or an invoice no longer open (409) rolls this back: nothing is recorded
        boolean changed = ledger.paid(org, invoiceId, new BillingLedger.PaymentRecord(paid, p.currency(), Subscription.Method.BANK_TRANSFER, ref,
                pay.getPaidAt()));
        if (!changed) throw new ApiError(HttpStatus.CONFLICT, "This invoice is paid already.", "INVOICE_NOT_OPEN");
        return view(pay);
    }

    // ---- reading

    /** {@code GET /billing/payments?invoiceId=&status=}: newest first. */
    public Payments list(UUID org, UUID invoiceId, Payment.Status status, Pageable pageable) {
        if (invoiceId != null) ledger.payable(org, invoiceId);
        List<Payment> all = Payment.query(cs.getEm()).where(Payment._organisationId, org).andWhereIsNull(Payment._deletedAt)
                .orderByDesc(Payment._createdAt).list();
        Map<Payment.Status, Integer> by = new EnumMap<>(Payment.Status.class);
        for (Payment.Status s : Payment.Status.values()) by.put(s, 0);
        Map<String, BigDecimal> paid = new TreeMap<>();
        Map<UUID, String> numbers = numbers(org);
        List<PaymentView> shown = new ArrayList<>();
        for (Payment x : all) {
            if (invoiceId != null && !invoiceId.equals(x.getInvoiceId())) continue;
            by.merge(x.getStatus(), 1, Integer::sum);
            if (x.getStatus() == Payment.Status.SUCCEEDED) paid.merge(x.getCurrency(), x.getAmount(), BigDecimal::add);
            if (status == null || x.getStatus() == status) shown.add(view(x, numbers.get(x.getInvoiceId())));
        }
        return new Payments(by, paid, Pagination.page(shown, pageable));
    }

    /** {@code GET /billing/payments/{id}}. 404 {@code PAYMENT_NOT_FOUND}. */
    public PaymentView get(UUID org, UUID id) {
        Payment p = payment(org, id);
        if (p == null) throw new ApiError(HttpStatus.NOT_FOUND, "Payment not found", "PAYMENT_NOT_FOUND");
        return view(p);
    }

    /** {@code GET /billing/payments/{id}/receipt}: the receipt of a payment that succeeded. 404 {@code PAYMENT_NOT_FOUND}; 409 {@code PAYMENT_NOT_SUCCEEDED}. */
    public Pdf receipt(UUID org, UUID id) {
        PaymentView p = get(org, id);
        if (p.status() != Payment.Status.SUCCEEDED) {
            throw new ApiError(HttpStatus.CONFLICT, "Only a payment that went through has a receipt.", "PAYMENT_NOT_SUCCEEDED");
        }
        InvoiceService.InvoiceView inv = invoices.get(org, p.invoiceId());
        String number = receiptNumber(inv.number());
        ReportDocument.TableBuilder rows = new ReportDocument.TableBuilder("Payment", ReportLayouts.BILLING_TOTALS);
        rows.row("Invoice " + inv.number() + " (" + DAY.format(inv.periodStart()) + " – " + DAY.format(inv.periodEnd().minusDays(1)) + ")",
                inv.total().toPlainString());
        if (inv.creditApplied().signum() != 0) rows.row("Credit applied", "-" + inv.creditApplied().toPlainString());
        rows.row("Amount paid (" + p.currency() + ")", p.amount().toPlainString());
        List<ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new ReportDocument.Fact("Receipt", number));
        facts.add(new ReportDocument.Fact("Paid", DAY.format(p.paidAt().atZoneSameInstant(AppTime.ZONE).toLocalDate())));
        facts.add(new ReportDocument.Fact("Method", methodLabel(p)));
        if (p.providerReference() != null) facts.add(new ReportDocument.Fact("Reference", p.providerReference()));
        facts.add(new ReportDocument.Fact("Invoice", inv.number()));
        String to = String.valueOf(inv.billedTo().getOrDefault("billingName", inv.billedTo().getOrDefault("organisationName", "")));
        facts.add(new ReportDocument.Fact("Received from", to));
        if (inv.billedTo().get("tin") != null) facts.add(new ReportDocument.Fact("Customer TIN", String.valueOf(inv.billedTo().get("tin"))));
        ReportDocument doc = new ReportDocument("Receipt " + number, "Point Register", facts, List.of(rows.build()), null, null, true, List.of());
        return new Pdf("receipt-" + number + ".pdf", JasperPdf.render(doc));
    }

    /** The receipt's number: its invoice's, RCT for INV (PR-INV-2026-000123 gives PR-RCT-2026-000123). */
    static String receiptNumber(String invoiceNumber) {
        return invoiceNumber.replaceFirst("-INV-", "-RCT-");
    }

    static String methodLabel(PaymentView p) {
        if (p.method() == null) return "Paystack";
        return switch (p.method()) {
            case BANK_TRANSFER -> "Bank transfer";
            case PAYSTACK_MOBILE_MONEY -> "Mobile money" + (p.mobileNetwork() == null ? "" : " (" + p.mobileNetwork() + ")");
            case PAYSTACK_CARD -> "Card" + (p.cardBrand() == null && p.cardLast4() == null ? ""
                    : " (" + (p.cardBrand() == null ? "" : p.cardBrand() + " ") + (p.cardLast4() == null ? "" : "ending " + p.cardLast4()) + ")").replace("( ", "(")
                    .replace(" )", ")");
        };
    }

    // ---- inside

    Payment payment(UUID org, UUID id) {
        return Payment.query(cs.getEm()).where(Payment._organisationId, org).andWhere(Payment._id, id).andWhereIsNull(Payment._deletedAt).execute();
    }

    private PaymentView view(Payment p) {
        return view(p, cs.sql("SELECT number FROM invoice WHERE id = :id").param("id", p.getInvoiceId()).list(r -> r.getString(0)).stream()
                .findFirst().orElse(null));
    }

    private static PaymentView view(Payment p, String invoiceNumber) {
        return new PaymentView(p.getId(), p.getInvoiceId(), invoiceNumber, p.getSource(), p.getMethod(), p.getStatus(), p.getAmount(), p.getCurrency(),
                p.getProviderReference(), p.getChannel(), p.getCardBrand(), p.getCardLast4(), p.getMobileNetwork(), p.getPaidAt(), p.getFailureReason(),
                p.getRecordedBy(), p.getCreatedAt(), p.getVersion());
    }

    private Map<UUID, String> numbers(UUID org) {
        Map<UUID, String> out = new HashMap<>();
        cs.sql("SELECT id, number FROM invoice WHERE organisation_id = :org").param("org", org).list(r -> out.put((UUID) r.get(0), r.getString(1)));
        return out;
    }

    /** Who Paystack emails the receipt to: the billing email, else the signed-in person's. */
    private String email(UUID org, BillingLedger.Payable p) {
        if (p.billingEmail() != null && !p.billingEmail().isBlank()) return p.billingEmail().strip();
        UUID user = CurrentUser.id();
        if (user == null) return null;
        return cs.sql("SELECT email::text FROM app_user WHERE id = :id").param("id", user).list(r -> r.getString(0)).stream().findFirst().orElse(null);
    }

    /** Who a renewal link goes to: the billing email and the members who manage billing, with their verified phones. */
    record Contacts(List<String> emails, List<String> phones) {
    }

    Contacts contacts(UUID org, String billingEmail) {
        List<AccessService.Recipient> to = access.recipients(org, "BILLING_MANAGE", List.of(), List.of(), List.of());
        LinkedHashSet<String> emails = new LinkedHashSet<>();
        if (billingEmail != null && !billingEmail.isBlank()) emails.add(billingEmail.strip());
        for (AccessService.Recipient r : to) if (r.email() != null) emails.add(r.email());
        List<UUID> members = to.stream().map(AccessService.Recipient::membershipId).toList();
        List<String> phones = members.isEmpty() ? List.of() : cs.sql("""
                        SELECT DISTINCT u.phone_e164 FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.id IN (:ids) AND u.phone_e164 IS NOT NULL AND u.phone_verified_at IS NOT NULL""")
                .paramIn("ids", members).list(r -> r.getString(0));
        return new Contacts(List.copyOf(emails), phones);
    }

    private void requireConfigured() {
        if (!paystack.configured()) {
            throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "Online payments are not available yet. Pay by bank transfer.", "PAYMENTS_UNAVAILABLE");
        }
    }

    private void lock(PaystackAuthorization card, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(card, LockModeType.PESSIMISTIC_WRITE);
        if (version != card.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }
}
