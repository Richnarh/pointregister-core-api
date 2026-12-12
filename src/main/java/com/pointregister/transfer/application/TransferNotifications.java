package com.pointregister.transfer.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.transfer.domain.OrgTransfer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Who hears about a transfer, by email (the spec's notification table; the inbox and outbox lists are the in-app
 * side until Phase 8's channels):
 * <ul>
 *   <li>submitted for approval: the sender's approvers at the sending branch;</li>
 *   <li>sent: the receiver's accepters (at the suggested branch, or those who reach every branch);</li>
 *   <li>changes requested, rejected, accepted: the transfer's creator and the sender's approvers;</li>
 *   <li>expiring in 2 days: the receiver's accepters ({@link TransferExpiryJob});</li>
 *   <li>dispatched, differences found on receipt, completed, files copied or not: each side's contact on the transfer
 *       (the sender's creator, the receiver's accepter).</li>
 * </ul>
 * Mail goes after the change commits. Each organisation's recipients are read with that organisation bound, in a
 * transaction of its own (the step that triggered it may be bound to the other side, or to none).
 */
@Component
class TransferNotifications {
    private static final Logger log = LoggerFactory.getLogger(TransferNotifications.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final CrudService cs;
    private final AccessService access;
    private final com.pointregister.notification.application.NotificationService publisher;
    private final TransactionTemplate tx;

    TransferNotifications(CrudService cs, AccessService access, com.pointregister.notification.application.NotificationService publisher,
                          PlatformTransactionManager tm) {
        this.cs = cs;
        this.access = access;
        this.publisher = publisher;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Who a notice is for. */
    enum Audience { SENDER_APPROVERS, SENDER_APPROVERS_AND_CREATOR, RECEIVER_ACCEPTERS, SENDER_CONTACT, RECEIVER_CONTACT }

    record Notice(Audience audience, String subject, String text) {
    }

    /** What the notices say of a transfer, taken while it is at hand. */
    record Facts(UUID id, String number, UUID sender, UUID receiver, String senderName, String receiverName, UUID senderBranch,
                 UUID receiverBranch, UUID creator, UUID accepter, OffsetDateTime expiresAt) {
        static Facts of(OrgTransfer t) {
            return new Facts(t.getId(), t.getNumber(), t.getSenderOrgId(), t.getReceiverOrgId(), t.getSenderOrgName(),
                    t.getReceiverOrgName(), t.getSenderBranchId(), t.getReceiverBranchId(), t.getCreatedByMembershipId(),
                    t.getAcceptedByMembershipId(), t.getExpiresAt());
        }
    }

    /** The notices a timeline event calls for (none for most). Pure: decided without the database. */
    static List<Notice> notices(String type, Facts f, Map<String, ?> data) {
        String n = f.number();
        return switch (type) {
            case "SUBMITTED" -> List.of(new Notice(Audience.SENDER_APPROVERS, "Approve transfer " + n,
                    "Transfer " + n + " to " + f.receiverName() + " is waiting for your approval."));
            case "SENT" -> List.of(new Notice(Audience.RECEIVER_ACCEPTERS, "Incoming transfer " + n + " from " + f.senderName(),
                    f.senderName() + " is transferring assets to you (" + n + "). Review what is shared, map the assets and accept"
                            + " or reject it" + (f.expiresAt() == null ? "." : " by " + DATE.format(f.expiresAt()) + ".")));
            case "CHANGES_REQUESTED" -> List.of(new Notice(Audience.SENDER_APPROVERS_AND_CREATOR, "Changes requested: transfer " + n,
                    f.receiverName() + " asked for changes to transfer " + n + note(data)));
            case "REJECTED" -> List.of(new Notice(Audience.SENDER_APPROVERS_AND_CREATOR, "Rejected: transfer " + n,
                    f.receiverName() + " rejected transfer " + n + note(data) + " The assets are free again."));
            case "ACCEPTED" -> List.of(new Notice(Audience.SENDER_APPROVERS_AND_CREATOR, "Accepted: transfer " + n,
                    f.receiverName() + " accepted transfer " + n + ". Print the gate pass and scan the assets out, or, for a"
                            + " hand-over on acceptance, it completes now."));
            case "DISPATCHED" -> both("Dispatched: transfer " + n,
                    "Transfer " + n + " from " + f.senderName() + " to " + f.receiverName() + " is on its way ("
                            + count(data, "items") + " assets). Scan them in when they arrive.");
            case "RECEIPT_RECORDED" -> {
                long missing = count(data, "short");
                long refused = count(data, "refused");
                if (missing + refused == 0) yield List.of();
                yield both("Differences found: transfer " + n, "On receipt of transfer " + n + ", " + differences(missing, refused)
                        + " Short assets stay with " + f.senderName() + " as missing in transit; refused ones go back.");
            }
            case "COMPLETED" -> both("Completed: transfer " + n, "Transfer " + n + " from " + f.senderName() + " to "
                    + f.receiverName() + " is complete: " + count(data, "received") + " assets changed hands. The certificate"
                    + " is ready to download.");
            case "FILES_COPIED" -> both("Files copied: transfer " + n, "Every shared file of transfer " + n
                    + " is now copied to " + f.receiverName() + ".");
            case "FILES_FAILED" -> both("Files not copied: transfer " + n, count(data, "failed")
                    + " shared files of transfer " + n + " could not be copied. " + f.receiverName() + " can retry them on the transfer.");
            case "EXPIRING" -> List.of(new Notice(Audience.RECEIVER_ACCEPTERS, "Expiring soon: transfer " + n + " from " + f.senderName(),
                    "Transfer " + n + " from " + f.senderName() + " expires"
                            + (f.expiresAt() == null ? " soon" : " on " + DATE.format(f.expiresAt())) + ". Accept, reject or ask for changes before then."));
            default -> List.of();
        };
    }

    private static List<Notice> both(String subject, String text) {
        return List.of(new Notice(Audience.SENDER_CONTACT, subject, text), new Notice(Audience.RECEIVER_CONTACT, subject, text));
    }

    private static String differences(long missing, long refused) {
        List<String> parts = new ArrayList<>();
        if (missing > 0) parts.add(missing + (missing == 1 ? " asset was" : " assets were") + " reported short");
        if (refused > 0) parts.add(refused + (refused == 1 ? " asset was" : " assets were") + " refused");
        return String.join(" and ", parts) + ".";
    }

    private static String note(Map<String, ?> data) {
        Object note = data == null ? null : data.get("note");
        return note == null ? "." : ": \"" + note + "\".";
    }

    private static long count(Map<String, ?> data, String key) {
        Object v = data == null ? null : data.get(key);
        return v instanceof Number num ? num.longValue() : 0;
    }

    // ---- sending

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox, for transfer.incoming (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    /** Sends what the event calls for once the current transaction commits (at once outside one). */
    void onEvent(OrgTransfer t, String type, Map<String, ?> data) {
        if ("SENT".equals(type) && webhooks != null) {
            Facts facts = Facts.of(t);
            Map<String, Object> transfer = new LinkedHashMap<>();
            transfer.put("id", t.getId());
            transfer.put("number", t.getNumber());
            transfer.put("reason", t.getReason() == null ? null : t.getReason().name());
            transfer.put("price", t.getPrice());
            transfer.put("currency", t.getCurrency());
            transfer.put("expiresAt", t.getExpiresAt() == null ? null : t.getExpiresAt().toString());
            transfer.put("suggestedBranchId", t.getReceiverBranchId());
            Map<String, Object> incoming = new LinkedHashMap<>();
            incoming.put("transfer", transfer);
            incoming.put("senderOrganisation", Map.of("name", t.getSenderOrgName(), "code", t.getSenderOrgCode()));
            incoming.put("assetCount", count(data, "assets"));
            afterCommit(() -> incoming(facts, incoming));
        }
        List<Notice> notices = notices(type, Facts.of(t), data);
        if (notices.isEmpty()) return;
        Facts facts = Facts.of(t);
        String catalogue = typeOf(type);
        Runnable send = () -> deliver(facts, notices, catalogue);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
    }

    /** The catalogue type (V53) of a transfer event's notices. */
    static String typeOf(String event) {
        return switch (event) {
            case "SUBMITTED" -> "TRANSFER_APPROVAL";
            case "SENT" -> "TRANSFER_INCOMING";
            case "CHANGES_REQUESTED", "REJECTED", "ACCEPTED" -> "TRANSFER_DECIDED";
            case "EXPIRING" -> "TRANSFER_EXPIRING";
            case "FILES_COPIED", "FILES_FAILED" -> "TRANSFER_FILES";
            default -> "TRANSFER_HANDOVER";
        };
    }

    private static void afterCommit(Runnable work) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    work.run();
                }
            });
        } else {
            work.run();
        }
    }

    /**
     * transfer.incoming, in the receiving organisation (bound in a transaction of its own, once the sender's step has
     * committed), for its endpoints that want it.
     */
    private void incoming(Facts f, Map<String, Object> data) {
        String type = com.pointregister.webhook.application.WebhookRules.TRANSFER_INCOMING;
        try {
            SystemContext.run(() -> tx.execute(s -> {
                TenantSession.bind(cs.getEm(), f.receiver(), null);
                if (webhooks.wants(f.receiver(), type)) webhooks.publish(f.receiver(), type, f.receiverBranch(), null, data);
                return null;
            }));
        } catch (RuntimeException e) {
            log.warn("transfer.incoming not recorded: {}", e.getClass().getSimpleName());
        }
    }

    private void deliver(Facts f, List<Notice> notices, String type) {
        for (Notice notice : notices) {
            boolean senderSide = notice.audience() == Audience.SENDER_APPROVERS || notice.audience() == Audience.SENDER_APPROVERS_AND_CREATOR
                    || notice.audience() == Audience.SENDER_CONTACT;
            UUID org = senderSide ? f.sender() : f.receiver();
            try {
                SystemContext.run(() -> tx.execute(s -> {
                    TenantSession.bind(cs.getEm(), org, null);
                    List<UUID> members = recipients(f, notice.audience()).stream().map(AccessService.Recipient::membershipId).toList();
                    publisher.publish(com.pointregister.notification.application.NotificationService.Event.of(type, org, members, notice.subject(),
                            notice.text()).about("org_transfer", f.id(), "/transfers/" + f.id()));
                    return null;
                }));
            } catch (RuntimeException e) {
                // the change is saved: a notice that cannot go out is logged, never an error for the person
                log.warn("Transfer notice not sent ({}): {}", notice.audience(), e.getClass().getSimpleName());
            }
        }
    }

    private List<AccessService.Recipient> recipients(Facts f, Audience audience) {
        return switch (audience) {
            case SENDER_APPROVERS -> access.recipients(f.sender(), "TRANSFER_APPROVE", List.of(f.senderBranch()), List.of(), List.of());
            case SENDER_APPROVERS_AND_CREATOR -> access.recipients(f.sender(), "TRANSFER_APPROVE", List.of(f.senderBranch()), List.of(),
                    f.creator() == null ? List.of() : List.of(f.creator()));
            case RECEIVER_ACCEPTERS -> access.recipients(f.receiver(), "TRANSFER_ACCEPT",
                    f.receiverBranch() == null ? List.of() : List.of(f.receiverBranch()), List.of(), List.of());
            case SENDER_CONTACT -> f.creator() == null ? List.of()
                    : access.recipients(f.sender(), "", List.of(), List.of(), List.of(f.creator()));
            case RECEIVER_CONTACT -> f.accepter() == null ? List.of()
                    : access.recipients(f.receiver(), "", List.of(), List.of(), List.of(f.accepter()));
        };
    }
}
