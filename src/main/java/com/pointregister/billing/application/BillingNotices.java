package com.pointregister.billing.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.billing.domain.Subscription;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.application.NotificationService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Tells the organisation's billing managers (BILLING_MANAGE) about billing, once per {@code once} key. */
@Component
public class BillingNotices {
    private final CrudService cs;
    private final ObjectProvider<AccessService> access;
    private final ObjectProvider<NotificationService> notices;

    BillingNotices(CrudService cs, ObjectProvider<AccessService> access, ObjectProvider<NotificationService> notices) {
        this.cs = cs;
        this.access = access;
        this.notices = notices;
    }

    public void tell(UUID org, String type, String title, String body, String once) {
        tell(org, type, title, body, once, null);
    }

    /** {@code invoiceId}: the notice opens that invoice (else the Billing page). */
    public void tell(UUID org, String type, String title, String body, String once, UUID invoiceId) {
        List<UUID> to = access.getObject().recipients(org, "BILLING_MANAGE", List.of(), List.of(), List.of()).stream()
                .map(AccessService.Recipient::membershipId).toList();
        if (to.isEmpty()) return;
        Subscription s = Subscription.query(cs.getEm()).where(Subscription._organisationId, org).andWhereIsNull(Subscription._deletedAt).execute();
        NotificationService.Event e = NotificationService.Event.of(type, org, to, title, body);
        e = invoiceId != null ? e.about("invoice", invoiceId, "/settings/billing/invoices/" + invoiceId)
                : e.about("subscription", s == null ? null : s.getId(), "/settings/billing");
        notices.getObject().publish(e.once(once));
    }
}
