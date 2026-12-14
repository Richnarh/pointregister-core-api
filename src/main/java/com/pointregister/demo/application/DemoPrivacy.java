package com.pointregister.demo.application;

import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Privacy in the demo (Act 843, V97): every Ridgeview member has accepted the terms and privacy policy in force, the
 * owner also the terms and data processing agreement for the organisation, and two members agreed to product news.
 * Four requests about personal data: an access request due in 5 days (assigned to the owner), a correction in
 * progress, an objection overdue by 2 days, and a deletion done last month. Once (an organisation with a data request
 * is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoPrivacy {
    private final DemoOrganisations orgs;
    private final CrudService cs;

    DemoPrivacy(DemoOrganisations orgs, CrudService cs) {
        this.orgs = orgs;
        this.cs = cs;
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "data_request")) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            UUID owner = null;
            int consenting = 0;
            for (DemoContext.Person p : d.people.values()) {
                TenantSession.bind(cs.getEm(), d.org, p.userId());
                boolean isOwner = "OWNER".equals(p.role());
                if (isOwner && owner == null) owner = p.membershipId();
                for (String type : isOwner ? new String[]{"TERMS", "PRIVACY", "DPA"} : new String[]{"TERMS", "PRIVACY"}) {
                    boolean forOrganisation = isOwner && !type.equals("PRIVACY");
                    cs.sql("""
                                    INSERT INTO legal_acceptance (id, user_id, organisation_id, type, version, accepted_at, ip, user_agent, channel)
                                    SELECT :id, :user, CAST(:org AS uuid), type, version, :at, '196.216.4.20', 'Mozilla/5.0 (demo)', 'WEB'
                                    FROM legal_document WHERE type = :type AND published_at IS NOT NULL AND effective_at <= current_date
                                    ORDER BY effective_at DESC, published_at DESC LIMIT 1""")
                            .param("id", JavaUtils.genId()).param("user", p.userId()).param("org", forOrganisation ? d.org : null)
                            .param("type", type).param("at", now.minusDays(1)).update();
                }
                boolean consent = consenting < 2 && !isOwner;
                if (consent) consenting++;
                cs.sql("""
                                INSERT INTO privacy_setting (id, user_id, marketing_consent, marketing_consent_at, marketing_consent_source, created_by)
                                VALUES (:id, :user, :consent, :at, 'INVITATION', 'demo') ON CONFLICT (user_id) DO NOTHING""")
                        .param("id", JavaUtils.genId()).param("user", p.userId()).param("consent", consent)
                        .param("at", consent ? now.minusDays(20) : null).update();
            }
            TenantSession.bind(cs.getEm(), d.org, null);
            request(d, "Kofi Boateng", "kofi.boateng@example.com", "ACCESS",
                    "Former driver. Asks for every record that names him: vehicle custody, damage reports and photos.",
                    "OPEN", now.minusDays(35), now.plusDays(5), owner, null);
            request(d, "Efua Asante", "+233 24 555 0142", "CORRECTION",
                    "Her name is misspelt as custodian of the Tema laptops (\"Efuah\").", "IN_PROGRESS", now.minusDays(12),
                    now.plusDays(28), owner, null);
            request(d, "Yaw Darko", "yaw.darko@example.com", "OBJECTION",
                    "Objects to his photo on the asset handover records being kept.", "OPEN", now.minusDays(23), now.minusDays(2), null, null);
            request(d, "Abena Owusu", "abena.owusu@example.com", "DELETION",
                    "Left in March; asks that her phone number be removed.", "DONE", now.minusDays(60), now.minusDays(20), owner,
                    "Phone number removed from her former membership on " + now.minusDays(30).toLocalDate() + "; custody history kept (legal hold).");
            return null;
        });
    }

    private void request(DemoContext d, String name, String contact, String type, String details, String status, OffsetDateTime received,
                         OffsetDateTime due, UUID assignee, String outcome) {
        boolean closed = status.equals("DONE") || status.equals("REFUSED");
        cs.sql("""
                        INSERT INTO data_request (id, organisation_id, requester_name, requester_contact, type, details, source, status,
                                                  received_at, due_at, assigned_membership_id, closed_at, outcome, created_at, created_by)
                        VALUES (:id, :org, :name, :contact, :type, :details, 'DIRECT', :status, :received, :due, :assignee, :closed, :outcome,
                                :received, 'demo')""")
                .param("id", JavaUtils.genId()).param("org", d.org).param("name", name).param("contact", contact).param("type", type)
                .param("details", details).param("status", status).param("received", received).param("due", due)
                .param("assignee", assignee).param("closed", closed ? due.minusDays(10) : null).param("outcome", outcome).update();
    }
}
