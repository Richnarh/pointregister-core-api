package com.pointregister.billing.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.Mailer;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Sales and custom-work enquiries: the landing page's and the owner app's form (public, rate-limited, with a honeypot
 * and a minimum time on the form), and the platform console's follow-up (status, owner, notes, follow-up day). The
 * sender gets the reference by email and sales a copy. Closed enquiries are kept 2 years.
 */
@Service
public class EnquiryService {
    private static final Logger log = LoggerFactory.getLogger(EnquiryService.class);
    public static final Set<String> TYPES = Set.of("ENTERPRISE", "CUSTOM_WORK", "OTHER");
    public static final List<String> STATUSES = List.of("NEW", "CONTACTED", "QUOTED", "WON", "LOST");
    private static final Set<String> SOURCES = Set.of("LANDING", "BILLING", "HELP");
    /** Less time than this between opening the form and sending it: a bot. */
    static final long MIN_FORM_MILLIS = 3_000;

    private final CrudService cs;
    private final PlatformDb db;
    private final PlatformAudit audit;
    private final Mailer mailer;
    private final String salesEmail;

    EnquiryService(CrudService cs, PlatformDb db, PlatformAudit audit, Mailer mailer,
                   @Value("${app.sales-email:sales@pointregister.com}") String salesEmail) {
        this.cs = cs;
        this.db = db;
        this.audit = audit;
        this.mailer = mailer;
        this.salesEmail = salesEmail;
    }

    /**
     * {@code website}: the honeypot (people leave it empty); {@code elapsedMs}: how long the form was open, measured on
     * the sender's device (its clock is never compared with ours, so a fast clock can't drop a real enquiry); {@code sectors}: sector codes; {@code source}: LANDING, BILLING or HELP.
     */
    public record EnquiryIn(String type, String name, String email, String phone, String organisationName, List<String> sectors,
                            Integer assetCount, Integer branchCount, String message, String contactTime, String source, String website,
                            Long elapsedMs) {
    }

    public record Received(String reference) {
    }

    /**
     * {@code POST /enquiries} (public) and {@code POST /billing/enquiries} ({@code org}: the signed-in sender's).
     * 400 {@code ENQUIRY_INVALID}. A bot (the honeypot filled, or sent too fast) is answered as if it worked, and
     * nothing is kept.
     */
    @Transactional
    public Received submit(EnquiryIn in, UUID org) {
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the enquiry.", "ENQUIRY_INVALID");
        int year = AppTime.today().getYear();
        if (looksLikeBot(in.website(), in.elapsedMs())) {
            log.info("Enquiry dropped: looks automated");
            return new Received(String.format("ENQ-%d-%04d", year, 1 + new Random().nextInt(9000)));
        }
        String type = in.type() == null || in.type().isBlank() ? "OTHER" : in.type().strip().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(type)) throw new ApiError(HttpStatus.BAD_REQUEST, "The type is ENTERPRISE, CUSTOM_WORK or OTHER.", "ENQUIRY_INVALID");
        String name = required(BillingRules.text(in.name(), 120, "The name"), "Your name");
        String email = required(BillingRules.text(in.email(), 254, "The email"), "Your email").toLowerCase(Locale.ROOT);
        if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Enter a valid email.", "ENQUIRY_INVALID");
        String phone = BillingRules.text(in.phone(), 40, "The phone");
        String orgName = BillingRules.text(in.organisationName(), 200, "The organisation");
        String message = required(BillingRules.text(in.message(), 5000, "The message"), "A message");
        String contactTime = BillingRules.text(in.contactTime(), 120, "The time to contact you");
        String source = in.source() == null || in.source().isBlank() ? null : in.source().strip().toUpperCase(Locale.ROOT);
        if (source != null && !SOURCES.contains(source)) source = null;
        List<String> sectors = new ArrayList<>();
        for (String s : in.sectors() == null ? List.<String>of() : in.sectors()) {
            String c = s == null ? "" : s.strip().toUpperCase(Locale.ROOT);
            if (!c.matches("^[A-Z][A-Z0-9_]{1,39}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown sector: " + s, "ENQUIRY_INVALID");
            if (!sectors.contains(c)) sectors.add(c);
        }
        if (sectors.size() > 20) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 20 sectors.", "ENQUIRY_INVALID");
        count(in.assetCount(), "The asset count");
        count(in.branchCount(), "The branch count");

        Long n = cs.sql("""
                        INSERT INTO billing_counter (kind, year, last_value) VALUES ('ENQUIRY', :year, 1)
                        ON CONFLICT (kind, year) DO UPDATE SET last_value = billing_counter.last_value + 1
                        RETURNING last_value""")
                .param("year", year).scalar(Long.class);
        String reference = String.format("ENQ-%d-%04d", year, n == null ? 0 : n);
        cs.sql("""
                        INSERT INTO enquiry (id, reference, type, organisation_id, name, email, phone, organisation_name, sectors, asset_count,
                                             branch_count, message, contact_time, source, created_at)
                        VALUES (:id, :ref, :type, :org, :name, :email, :phone, :orgName, CAST(:sectors AS text[]), :assets, :branches, :message,
                                :contact, :source, now())""")
                .param("id", JavaUtils.genId()).param("ref", reference).param("type", type).param("org", org).param("name", name)
                .param("email", email).param("phone", phone).param("orgName", orgName).param("sectors", "{" + String.join(",", sectors) + "}")
                .param("assets", in.assetCount()).param("branches", in.branchCount()).param("message", message).param("contact", contactTime)
                .param("source", source).update();

        mailer.sendPlain(email, "We received your enquiry " + reference,
                "Hello " + name + ",\n\nThank you for contacting Point Register. Your reference is " + reference + ". Someone from our team "
                        + "will reply within one working day.\n\nPoint Register");
        mailer.sendPlain(salesEmail, "New " + type.toLowerCase(Locale.ROOT).replace('_', ' ') + " enquiry " + reference,
                "Reference: " + reference + "\nType: " + type + "\nName: " + name + "\nEmail: " + email
                        + (phone == null ? "" : "\nPhone: " + phone) + (orgName == null ? "" : "\nOrganisation: " + orgName)
                        + (sectors.isEmpty() ? "" : "\nSectors: " + String.join(", ", sectors))
                        + (in.assetCount() == null ? "" : "\nAssets: " + in.assetCount())
                        + (in.branchCount() == null ? "" : "\nBranches: " + in.branchCount())
                        + (contactTime == null ? "" : "\nBest time: " + contactTime) + (org == null ? "" : "\nSigned in: yes")
                        + "\n\n" + message + "\n\nFollow it up in the platform console.");
        return new Received(reference);
    }

    /** The honeypot filled, or the form sent less than {@value #MIN_FORM_MILLIS} ms after it was opened (as the sender measured it). */
    static boolean looksLikeBot(String honeypot, Long elapsedMs) {
        if (honeypot != null && !honeypot.isBlank()) return true;
        return elapsedMs != null && elapsedMs < MIN_FORM_MILLIS;
    }

    private static String required(String v, String what) {
        if (v == null) throw new ApiError(HttpStatus.BAD_REQUEST, what + " is required.", "ENQUIRY_INVALID");
        return v;
    }

    private static void count(Integer v, String what) {
        if (v != null && (v < 0 || v > 10_000_000)) throw new ApiError(HttpStatus.BAD_REQUEST, what + " is 0 or more.", "ENQUIRY_INVALID");
    }

    // ---- the platform console

    public record EnquiryRow(UUID id, String reference, String type, UUID organisationId, String organisationName, String name, String email,
                             String phone, List<String> sectors, Integer assetCount, Integer branchCount, String message, String contactTime,
                             String source, String status, String owner, String notes, LocalDate followUpOn, OffsetDateTime createdAt,
                             OffsetDateTime closedAt, long version) {
    }

    /** {@code status} WON or LOST closes it (kept 2 years from then); another status opens it again. */
    public record EnquiryPatch(String status, String owner, String notes, LocalDate followUpOn, Boolean clearFollowUp, Long version) {
    }

    private static final String SELECT = """
            SELECT e.id, e.reference, e.type, e.organisation_id, coalesce(o.name, e.organisation_name), e.name, e.email, e.phone, e.sectors,
                   e.asset_count, e.branch_count, e.message, e.contact_time, e.source, e.status, e.owner, e.notes, e.follow_up_on, e.created_at,
                   e.closed_at, e.version
            FROM enquiry e LEFT JOIN organisation o ON o.id = e.organisation_id
            """;

    /** {@code GET /platform/enquiries?status=&type=&q=}: newest first, at most 500. */
    public List<EnquiryRow> list(String status, String type, String q) {
        String st = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        if (st != null && !STATUSES.contains(st)) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown status: " + status, "STATUS_INVALID");
        String ty = type == null || type.isBlank() ? null : type.strip().toUpperCase(Locale.ROOT);
        if (ty != null && !TYPES.contains(ty)) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown type: " + type, "TYPE_INVALID");
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("%", "\\%").replace("_", "\\_") + "%";
        return db.inTransaction(jdbc -> jdbc.query(SELECT + """
                        WHERE (CAST(? AS text) IS NULL OR e.status = ?) AND (CAST(? AS text) IS NULL OR e.type = ?)
                          AND (CAST(? AS text) IS NULL OR lower(e.reference || ' ' || e.name || ' ' || e.email || ' ' || coalesce(e.organisation_name, '')
                               || ' ' || coalesce(o.name, '')) LIKE ?)
                        ORDER BY e.created_at DESC LIMIT 500""", this::row, st, st, ty, ty, like, like));
    }

    /** {@code GET /platform/enquiries/{id}}: 404 {@code ENQUIRY_NOT_FOUND}. */
    public EnquiryRow get(UUID id) {
        return db.inTransaction(jdbc -> find(jdbc, id));
    }

    private EnquiryRow find(JdbcTemplate jdbc, UUID id) {
        List<EnquiryRow> r = jdbc.query(SELECT + " WHERE e.id = ?", this::row, id);
        if (r.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Enquiry not found", "ENQUIRY_NOT_FOUND");
        return r.getFirst();
    }

    /** {@code PATCH /platform/enquiries/{id}}: only what is sent. 404 {@code ENQUIRY_NOT_FOUND}; 400 {@code STATUS_INVALID}; 409 {@code VERSION_CONFLICT}. */
    public EnquiryRow update(PlatformAdmin admin, UUID id, EnquiryPatch in, HttpServletRequest http) {
        return db.inTransaction(jdbc -> {
            EnquiryRow before = find(jdbc, id);
            if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the change.", "ENQUIRY_INVALID");
            if (in.version() == null || in.version() != before.version()) {
                throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
            }
            String status = in.status() == null ? before.status() : in.status().strip().toUpperCase(Locale.ROOT);
            if (!STATUSES.contains(status)) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown status: " + in.status(), "STATUS_INVALID");
            String owner = in.owner() == null ? before.owner() : BillingRules.text(in.owner(), 254, "The owner");
            String notes = in.notes() == null ? before.notes() : BillingRules.text(in.notes(), 5000, "The notes");
            LocalDate followUp = Boolean.TRUE.equals(in.clearFollowUp()) ? null : in.followUpOn() != null ? in.followUpOn() : before.followUpOn();
            boolean closed = status.equals("WON") || status.equals("LOST");
            OffsetDateTime closedAt = closed ? (before.closedAt() != null ? before.closedAt() : AppTime.now()) : null;
            jdbc.update("""
                            UPDATE enquiry SET status = ?, owner = ?, notes = ?, follow_up_on = ?, closed_at = ?, version = version + 1,
                                   updated_at = now(), updated_by = ? WHERE id = ?""",
                    status, owner, notes, followUp, closedAt, "platform:" + admin.email(), id);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reference", before.reference());
            if (!status.equals(before.status())) details.put("status", status);
            audit.write(jdbc, admin.id(), "ENQUIRY_UPDATED", before.organisationId(), details, http);
            return find(jdbc, id);
        });
    }

    /** Every day: enquiries closed more than 2 years ago are deleted. */
    @Scheduled(cron = "0 30 3 * * *", zone = "Africa/Accra")
    void purge() {
        if (!db.enabled()) return;
        try {
            Integer n = db.inTransaction(jdbc -> jdbc.update("DELETE FROM enquiry WHERE closed_at < now() - interval '2 years'"));
            if (n != null && n > 0) log.info("Deleted {} enquiries closed over 2 years ago", n);
        } catch (RuntimeException e) {
            log.warn("Enquiry purge failed: {}", e.getClass().getSimpleName());
        }
    }

    private EnquiryRow row(ResultSet rs, int n) throws SQLException {
        Array a = rs.getArray(9);
        List<String> sectors = a == null ? List.of() : List.of((String[]) a.getArray());
        return new EnquiryRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), sectors, (Integer) rs.getObject(10), (Integer) rs.getObject(11),
                rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getString(17),
                rs.getObject(18, LocalDate.class), rs.getObject(19, OffsetDateTime.class), rs.getObject(20, OffsetDateTime.class), rs.getLong(21));
    }
}
