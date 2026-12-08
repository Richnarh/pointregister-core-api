package com.pointregister.notification.application;

import com.pointregister.factory.CrudService;
import com.pointregister.notification.domain.Delivery;
import com.pointregister.notification.domain.Notification;
import com.pointregister.notification.domain.NotificationPreference;
import com.pointregister.notification.domain.NotificationSettings;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The one way every notice goes out: {@link #publish}. In the business change's own transaction (the organisation
 * bound) it writes, for each recipient, the in-app notification (once per de-duplication key: a job run twice, or a
 * publish repeated, adds nothing) and a delivery per extra channel:
 * <ul>
 *   <li>the channels: the member's choice for the type, else the type's defaults; a mandatory type keeps its defaults;
 *       a reminder rule may add channels (texts to custodians);</li>
 *   <li>email: straight away, or into the daily digest when the member chose it for a digestible type (never for
 *       Critical or High notices);</li>
 *   <li>text messages: only to a member who opted in with their verified number; held through quiet hours (the
 *       member's, else the organisation's) except Critical notices;</li>
 *   <li>in-app: the notification itself (marked read at once when the member switched in-app off for the type).</li>
 * </ul>
 * {@link DeliveryWorker} sends the deliveries after commit, with retries, the text allowance and the fallback to
 * email. Sign-in and verification codes never come here: they are sent at once, always.
 */
@Service
public class NotificationService {
    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final CrudService cs;
    private final DeliveryWorker worker;

    public NotificationService(CrudService cs, @Lazy DeliveryWorker worker) {
        this.cs = cs;
        this.worker = worker;
    }

    public enum Urgency { CRITICAL, HIGH, NORMAL, LOW }

    /**
     * A notice to publish. {@code link}: the app's page for it ("/work-orders/<id>"); {@code dedupeKey}: makes it once
     * per recipient (null: every publish is new); {@code urgency}: null for the type's; {@code extraChannels}: added to
     * the recipients' channels.
     */
    public record Event(String type, UUID organisationId, Collection<UUID> recipients, String title, String body, String entityType,
                        UUID entityId, String link, UUID branchId, String dedupeKey, Urgency urgency, Set<String> extraChannels) {

        public static Event of(String type, UUID organisationId, Collection<UUID> recipients, String title, String body) {
            return new Event(type, organisationId, recipients, title, body, null, null, null, null, null, null, null);
        }

        public Event about(String entityType, UUID entityId, String link) {
            return new Event(type, organisationId, recipients, title, body, entityType, entityId, link, branchId, dedupeKey, urgency, extraChannels);
        }

        public Event branch(UUID branch) {
            return new Event(type, organisationId, recipients, title, body, entityType, entityId, link, branch, dedupeKey, urgency, extraChannels);
        }

        public Event once(String key) {
            return new Event(type, organisationId, recipients, title, body, entityType, entityId, link, branchId, key, urgency, extraChannels);
        }

        public Event urgent(Urgency u) {
            return new Event(type, organisationId, recipients, title, body, entityType, entityId, link, branchId, dedupeKey, u, extraChannels);
        }

        public Event plus(Set<String> channels) {
            return new Event(type, organisationId, recipients, title, body, entityType, entityId, link, branchId, dedupeKey, urgency, channels);
        }
    }

    /** A type of the catalogue. */
    record Type(String key, String urgency, List<String> defaults, boolean mandatory, boolean digestible) {
    }

    /** Who receives: their address, name and, when they opted in with their verified number, their phone. */
    record Recipient(UUID membershipId, String email, String name, String phone) {
    }

    /**
     * Publishes the notice to each recipient (active members of the organisation; others are skipped). Returns how
     * many notifications were made (those already made under the key are not counted). Never throws for one
     * recipient's trouble: a notice is not worth failing the business change.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int publish(Event e) {
        if (e.recipients() == null || e.recipients().isEmpty()) return 0;
        Type type = type(e.type());
        if (type == null) throw new IllegalArgumentException("Unknown notification type " + e.type());
        String urgency = e.urgency() != null ? e.urgency().name() : type.urgency();
        NotificationSettings settings = settings(e.organisationId());
        Map<String, NotificationPreference> prefs = preferences(e.organisationId(), e.recipients(), e.type());
        OffsetDateTime now = AppTime.now();
        int made = 0;
        for (Recipient r : recipients(e.organisationId(), e.recipients())) {
            NotificationPreference typePref = prefs.get(r.membershipId() + "|" + e.type());
            NotificationPreference general = prefs.get(r.membershipId() + "|*");
            Set<String> channels = NotificationRules.channels(type.defaults(), type.mandatory(),
                    typePref == null || typePref.getChannels() == null ? null : List.of(typePref.getChannels()), e.extraChannels());
            UUID id = JavaUtils.genId();
            boolean digest = type.digestible() && !"CRITICAL".equals(urgency) && !"HIGH".equals(urgency) && channels.contains("EMAIL")
                    && Boolean.TRUE.equals(typePref != null && typePref.getDigest() != null ? typePref.getDigest()
                    : general == null ? null : general.getDigest());
            int inserted = cs.sql("""
                            INSERT INTO notification (id, organisation_id, recipient_membership_id, type_key, urgency, title, body, entity_type,
                                                      entity_id, link, branch_id, dedupe_key, read_at, digest_pending, created_at, created_by)
                            VALUES (:id, :org, :member, :type, :urgency, :title, :body, :entityType, :entityId, :link, :branch, :dedupe,
                                    :readAt, :digest, :now, 'system')
                            ON CONFLICT (organisation_id, recipient_membership_id, dedupe_key) WHERE dedupe_key IS NOT NULL DO NOTHING""")
                    .param("id", id).param("org", e.organisationId()).param("member", r.membershipId()).param("type", e.type())
                    .param("urgency", urgency).param("title", cut(e.title(), 300)).param("body", cut(e.body() == null ? "" : e.body(), 4000))
                    .param("entityType", e.entityType()).param("entityId", e.entityId()).param("link", e.link()).param("branch", e.branchId())
                    .param("dedupe", e.dedupeKey()).param("readAt", channels.contains("IN_APP") ? null : now).param("digest", digest)
                    .param("now", now).update();
            if (inserted == 0) continue;
            made++;
            if (channels.contains("EMAIL") && !digest && r.email() != null) delivery(e.organisationId(), id, Delivery.Channel.EMAIL, r.email(), now);
            if (channels.contains("SMS") && r.phone() != null) {
                LocalTime from = general != null && general.getQuietFrom() != null ? general.getQuietFrom() : settings.getQuietFrom();
                LocalTime to = general != null && general.getQuietTo() != null ? general.getQuietTo() : settings.getQuietTo();
                OffsetDateTime at = "CRITICAL".equals(urgency) ? now : NotificationRules.release(now, from, to);
                Delivery d = delivery(e.organisationId(), id, Delivery.Channel.SMS, r.phone(), at);
                if (at.isAfter(now)) {
                    d.setStatus(Delivery.Status.HELD_QUIET);
                    cs.save(d);
                }
            }
        }
        cs.flush();
        if (made > 0) afterCommit(() -> worker.sendSoon(e.organisationId()));
        return made;
    }

    private Delivery delivery(UUID org, UUID notificationId, Delivery.Channel channel, String to, OffsetDateTime at) {
        Delivery d = new Delivery();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(org);
        d.setNotificationId(notificationId);
        d.setChannel(channel);
        d.setToAddress(to);
        d.setStatus(Delivery.Status.QUEUED);
        d.setNextAttemptAt(at);
        cs.save(d);
        return d;
    }

    // ---- reading what publish needs

    Type type(String key) {
        return cs.sql("SELECT key, urgency, array_to_string(default_channels, ',') AS channels, mandatory, digestible FROM notification_type WHERE key = :k")
                .param("k", key)
                .list(r -> new Type(r.getString(0), r.getString(1), List.of(r.getString(2).split(",")), Boolean.TRUE.equals(r.get(3)),
                        Boolean.TRUE.equals(r.get(4))))
                .stream().findFirst().orElse(null);
    }

    /** The organisation's settings (made with the defaults when it has none yet). */
    NotificationSettings settings(UUID org) {
        NotificationSettings s = NotificationSettings.query(cs.getEm()).where(NotificationSettings._organisationId, org)
                .andWhereIsNull(NotificationSettings._deletedAt).execute();
        if (s != null) return s;
        cs.sql("""
                        INSERT INTO notification_settings (id, organisation_id, created_at, created_by) VALUES (:id, :org, now(), 'system')
                        ON CONFLICT (organisation_id) DO NOTHING""").param("id", JavaUtils.genId()).param("org", org).update();
        return NotificationSettings.query(cs.getEm()).where(NotificationSettings._organisationId, org).execute();
    }

    private Map<String, NotificationPreference> preferences(UUID org, Collection<UUID> members, String type) {
        Map<String, NotificationPreference> out = new HashMap<>();
        NotificationPreference.query(cs.getEm()).where(NotificationPreference._organisationId, org)
                .andWhereIn(NotificationPreference._membershipId, List.copyOf(members))
                .andWhereIn(NotificationPreference._typeKey, List.of(type, "*")).andWhereIsNull(NotificationPreference._deletedAt).list()
                .forEach(p -> out.put(p.getMembershipId() + "|" + p.getTypeKey(), p));
        return out;
    }

    /** Active members, with their phone only when they opted in with the number they verified. */
    List<Recipient> recipients(UUID org, Collection<UUID> members) {
        return cs.sql("""
                        SELECT m.id, u.email::text AS email, COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text) AS name,
                               CASE WHEN u.phone_verified_at IS NOT NULL AND c.phone_e164 = u.phone_e164 THEN c.phone_e164 END AS phone
                        FROM membership m JOIN app_user u ON u.id = m.user_id
                        LEFT JOIN sms_consent c ON c.organisation_id = m.organisation_id AND c.membership_id = m.id
                             AND c.withdrawn_at IS NULL AND c.deleted_at IS NULL
                        WHERE m.organisation_id = :org AND m.id IN (:ids) AND m.status = 'ACTIVE' AND NOT m.service""")
                .param("org", org).param("ids", members.stream().filter(Objects::nonNull).distinct().toList())
                .list(r -> new Recipient((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3)));
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    private static void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        r.run();
                    } catch (RuntimeException e) {
                        log.warn("Delivery kick failed: {}", e.getClass().getSimpleName());
                    }
                }
            });
        }
    }

    /** For the delivery worker's fallback and the allowance notice: a notification's own copy, by id. */
    Optional<Notification> notification(UUID id) {
        return cs.findById(Notification.class, id);
    }
}
