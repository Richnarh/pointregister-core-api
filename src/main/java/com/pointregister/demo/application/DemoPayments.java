package com.pointregister.demo.application;

import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Payments of the billing demo (Phase 10, V87), on the invoices {@link DemoBilling} made:
 * <ul>
 *     <li>Lakeside Academy: the first renewal paid at checkout with a Visa card, saved (the default) and charged on
 *     every renewal since; the third renewal's charge declined (Insufficient Funds), then paid two days later. An older
 *     Mastercard that has expired is still on file. Paystack's events for each charge.</li>
 *     <li>Ho Municipal Assembly: the yearly renewal paid by MTN mobile money.</li>
 *     <li>Coastline Beach Hotel: past renewals paid by card at checkout; the overdue one with a mobile money attempt that
 *     timed out and a renewal link still waiting.</li>
 *     <li>Kente Events Rentals: past renewals by Telecel Cash; the overdue one's link declined.</li>
 *     <li>Savannah Water Trust: bank transfers marked paid by the platform.</li>
 * </ul>
 * Once (an organisation with a payment is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoPayments {
    private final DemoOrganisations orgs;
    private final DemoSectorPacks packs;
    private final CrudService cs;

    DemoPayments(DemoOrganisations orgs, DemoSectorPacks packs, CrudService cs) {
        this.orgs = orgs;
        this.packs = packs;
        this.cs = cs;
    }

    private record Inv(UUID id, BigDecimal amountDue, String currency, OffsetDateTime paidAt, int attempts, String status) {
    }

    /** One payment row as the demo writes it ("" for none). */
    private record Pay(String source, String method, String status, String channel, String brand, String last4, String network,
                       OffsetDateTime paidAt, OffsetDateTime createdAt, String failure, String recordedBy, String providerReference) {
    }

    void build() {
        DemoSeeder.part("Lakeside Academy's card payments", this::lakeside);
        DemoSeeder.part("Ho Municipal Assembly's mobile money payment", () -> simple("PUBLIC_SECTOR", "MTN"));
        DemoSeeder.part("Coastline Beach Hotel's payments", this::coastline);
        DemoSeeder.part("Kente Events Rentals' payments", this::kente);
        DemoSeeder.part("Savannah Water Trust's bank transfers", this::savannah);
    }

    private void lakeside() {
        DemoContext d = packs.pilotOf("EDUCATION");
        if (d == null || paid(d) || !orgs.has(d, "invoice")) return;
        orgs.inOrganisation(d, () -> {
            UUID customer = JavaUtils.genId();
            cs.sql("INSERT INTO paystack_customer (id, organisation_id, customer_code, email) VALUES (:id, :org, :code, :email)")
                    .param("id", customer).param("org", d.org).param("code", "CUS_demo" + d.org.toString().substring(0, 8))
                    .param("email", d.email("owner")).update();
            card(d.org, customer, com.pointregister.billing.payment.application.PaymentService.DEMO_CODE + "visa_" + d.org.toString().substring(0, 6), "SIG_demo_visa", "visa", "4081", 12, AppTime.today().getYear() + 3,
                    "TEST BANK", true, AppTime.now().minusMonths(7));
            card(d.org, customer, com.pointregister.billing.payment.application.PaymentService.DEMO_CODE + "mc_" + d.org.toString().substring(0, 6), "SIG_demo_mc", "mastercard", "5060", 11, 2025, "TEST BANK", false,
                    AppTime.now().minusMonths(20));
            boolean first = true;
            for (Inv i : invoices(d.org, "PAID")) {
                if (i.attempts() >= 2) {
                    OffsetDateTime declined = i.paidAt().minusDays(2);
                    UUID failed = payment(d.org, i, new Pay("RECURRING", "PAYSTACK_CARD", "FAILED", "card", "visa", "4081", "", null, declined,
                            "Insufficient Funds", "", "4" + Math.abs(i.id().hashCode() % 100000000)));
                    event(d.org, failed, "charge.failed", declined, "FAILED");
                }
                UUID paid = payment(d.org, i, new Pay(first ? "CHECKOUT" : "RECURRING", "PAYSTACK_CARD", "SUCCEEDED", "card", "visa", "4081", "",
                        i.paidAt(), i.paidAt().minusMinutes(2), "", "", "5" + Math.abs(i.id().hashCode() % 100000000)));
                event(d.org, paid, "charge.success", i.paidAt(), "PAID");
                first = false;
            }
            return null;
        });
    }

    /** Every paid renewal by mobile money at checkout. */
    private void simple(String pilot, String network) {
        DemoContext d = packs.pilotOf(pilot);
        if (d == null || paid(d) || !orgs.has(d, "invoice")) return;
        orgs.inOrganisation(d, () -> {
            for (Inv i : invoices(d.org, "PAID")) {
                UUID paid = payment(d.org, i, new Pay("CHECKOUT", "PAYSTACK_MOBILE_MONEY", "SUCCEEDED", "mobile_money", "", "", network, i.paidAt(),
                        i.paidAt().minusMinutes(4), "", "", "6" + Math.abs(i.id().hashCode() % 100000000)));
                event(d.org, paid, "charge.success", i.paidAt(), "PAID");
            }
            return null;
        });
    }

    private void coastline() {
        DemoContext d = packs.pilotOf("HOSPITALITY");
        if (d == null || paid(d) || !orgs.has(d, "invoice")) return;
        orgs.inOrganisation(d, () -> {
            for (Inv i : invoices(d.org, "PAID")) {
                payment(d.org, i, new Pay("CHECKOUT", "PAYSTACK_CARD", "SUCCEEDED", "card", "mastercard", "1381", "", i.paidAt(),
                        i.paidAt().minusMinutes(3), "", "", "7" + Math.abs(i.id().hashCode() % 100000000)));
            }
            for (Inv i : invoices(d.org, "OPEN")) {
                OffsetDateTime tried = AppTime.now().minusDays(3);
                UUID failed = payment(d.org, i, new Pay("CHECKOUT", "PAYSTACK_MOBILE_MONEY", "FAILED", "mobile_money", "", "", "MTN", null, tried,
                        "Transaction timed out", "", "8" + Math.abs(i.id().hashCode() % 100000000)));
                event(d.org, failed, "charge.failed", tried, "FAILED");
                payment(d.org, i, new Pay("LINK", "", "PENDING", "", "", "", "", null, AppTime.now().minusDays(1), "", "", ""));
            }
            return null;
        });
    }

    private void kente() {
        DemoContext d = packs.pilotOf("RENTAL_EVENTS");
        if (d == null || paid(d) || !orgs.has(d, "invoice")) return;
        orgs.inOrganisation(d, () -> {
            for (Inv i : invoices(d.org, "PAID")) {
                payment(d.org, i, new Pay("CHECKOUT", "PAYSTACK_MOBILE_MONEY", "SUCCEEDED", "mobile_money", "", "", "VOD", i.paidAt(),
                        i.paidAt().minusMinutes(5), "", "", "9" + Math.abs(i.id().hashCode() % 100000000)));
            }
            for (Inv i : invoices(d.org, "OPEN")) {
                OffsetDateTime tried = AppTime.now().minusDays(12);
                UUID failed = payment(d.org, i, new Pay("LINK", "PAYSTACK_MOBILE_MONEY", "FAILED", "mobile_money", "", "", "VOD", null, tried,
                        "Declined by the payer", "", "3" + Math.abs(i.id().hashCode() % 100000000)));
                event(d.org, failed, "charge.failed", tried, "FAILED");
            }
            return null;
        });
    }

    private void savannah() {
        DemoContext d = packs.pilotOf("NGO");
        if (d == null || paid(d) || !orgs.has(d, "invoice")) return;
        orgs.inOrganisation(d, () -> {
            for (Inv i : invoices(d.org, "PAID")) {
                payment(d.org, i, new Pay("BANK_TRANSFER", "BANK_TRANSFER", "SUCCEEDED", "bank_transfer", "", "", "", i.paidAt(), i.paidAt(), "",
                        "platform:billing@pointregister.com", "GCB-" + i.id().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT)));
            }
            return null;
        });
    }

    // ---- rows

    /** Whether the demo's payments are there (a payment made by a run with Paystack keys doesn't count). */
    private boolean paid(DemoContext d) {
        return Boolean.TRUE.equals(orgs.inOrganisation(d, () -> cs.sql(
                "SELECT count(*) > 0 FROM payment WHERE organisation_id = :org AND created_by = 'demo'").param("org", d.org).scalar(Boolean.class)));
    }

    private List<Inv> invoices(UUID org, String status) {
        return cs.sql("""
                        SELECT id, amount_due, currency, paid_at, attempts, status FROM invoice
                        WHERE organisation_id = :org AND status = :status AND amount_due > 0 AND deleted_at IS NULL ORDER BY period_start""")
                .param("org", org).param("status", status)
                .list(r -> new Inv((UUID) r.get(0), r.getBigDecimal(1), r.getString(2), r.getOffsetDateTime(3), r.getInt(4),
                        r.getString(5)));
    }

    private UUID payment(UUID org, Inv i, Pay p) {
        UUID id = JavaUtils.genId();
        cs.sql("""
                        INSERT INTO payment (id, organisation_id, invoice_id, source, method, status, amount, currency, provider_reference, channel,
                            card_brand, card_last4, mobile_network, paid_at, failure_reason, recorded_by, created_at, created_by)
                        VALUES (:id, :org, :inv, :source, NULLIF(:method, ''), :status, :amount, :currency, NULLIF(:ref, ''), NULLIF(:channel, ''),
                            NULLIF(:brand, ''), NULLIF(:last4, ''), NULLIF(:network, ''), CAST(NULLIF(:paid, '') AS timestamptz), NULLIF(:failure, ''),
                            NULLIF(:by, ''), CAST(:created AS timestamptz), 'demo')""")
                .param("id", id).param("org", org).param("inv", i.id()).param("source", p.source()).param("method", p.method())
                .param("status", p.status()).param("amount", i.amountDue()).param("currency", i.currency()).param("ref", p.providerReference())
                .param("channel", p.channel()).param("brand", p.brand()).param("last4", p.last4()).param("network", p.network())
                .param("paid", p.paidAt() == null ? "" : p.paidAt().toString()).param("failure", p.failure()).param("by", p.recordedBy())
                .param("created", p.createdAt().toString()).update();
        return id;
    }

    private void card(UUID org, UUID customer, String code, String signature, String brand, String last4, int month, int year, String bank,
                      boolean isDefault, OffsetDateTime created) {
        cs.sql("""
                        INSERT INTO paystack_authorization (id, organisation_id, customer_id, authorization_code, signature, channel, brand, last4,
                            exp_month, exp_year, bank, is_default, created_at, created_by)
                        VALUES (:id, :org, :customer, :code, :sig, 'card', :brand, :last4, :month, :year, :bank, :def, CAST(:created AS timestamptz), 'demo')""")
                .param("id", JavaUtils.genId()).param("org", org).param("customer", customer).param("code", code).param("sig", signature)
                .param("brand", brand).param("last4", last4).param("month", month).param("year", year).param("bank", bank).param("def", isDefault)
                .param("created", created.toString()).update();
    }

    /** Paystack's event for a payment, as the webhook would have noted it. */
    private void event(UUID org, UUID payment, String event, OffsetDateTime at, String outcome) {
        cs.sql("""
                        INSERT INTO webhook_event (id, provider, event, data_id, reference, organisation_id, payment_id, outcome, received_at, processed_at)
                        VALUES (:id, 'PAYSTACK', :event, :data, :ref, :org, :pay, :outcome, CAST(:at AS timestamptz), CAST(:at AS timestamptz))
                        ON CONFLICT (provider, event, data_id) DO NOTHING""")
                .param("id", JavaUtils.genId()).param("event", event).param("data", "demo-" + payment).param("ref", payment.toString())
                .param("org", org).param("pay", payment).param("outcome", outcome).param("at", at.plusSeconds(3).toString()).update();
    }
}
