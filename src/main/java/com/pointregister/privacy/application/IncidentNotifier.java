package com.pointregister.privacy.application;

import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.application.NotificationService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Tells an organisation's owners of a security incident that affects its data (in the app and by email: the
 * {@code SECURITY_INCIDENT} notice is mandatory). Runs on the API's connection with the organisation bound, for the
 * platform console, which cannot reach the organisation's members itself.
 */
@Component
public class IncidentNotifier {
    private final CrudService cs;
    private final NotificationService notices;
    private final TransactionTemplate tx;

    IncidentNotifier(CrudService cs, NotificationService notices, PlatformTransactionManager tm) {
        this.cs = cs;
        this.notices = notices;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The number of owners told (0 for an organisation with none, or none at all). Sent once per notice. */
    public int notifyOwners(UUID organisationId, UUID noticeId, String subject, String body) {
        Integer n = SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), organisationId, null);
            List<UUID> owners = cs.sql("""
                            SELECT id FROM membership WHERE organisation_id = :org AND role_code = 'OWNER' AND status = 'ACTIVE' AND NOT service""")
                    .param("org", organisationId).list(r -> (UUID) r.get(0));
            if (owners.isEmpty()) return 0;
            notices.publish(NotificationService.Event.of("SECURITY_INCIDENT", organisationId, owners, subject, body)
                    .once("SECURITY_INCIDENT:" + noticeId));
            return owners.size();
        }));
        return n == null ? 0 : n;
    }
}
