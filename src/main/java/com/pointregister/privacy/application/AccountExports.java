package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.exception.RateLimited;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.notification.Mailer;
import com.pointregister.privacy.domain.AccountExport;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * "Download my data" (s.32 of Act 843): a ZIP of the person's own data, in JSON and CSV. It holds their account,
 * privacy settings, organisations, sessions and sign-in history, acceptances of the legal documents, privacy requests,
 * and the assets they hold or have held in the organisation they asked from (row-level security keeps every other
 * organisation's register out). Made at once, kept 7 days, one a day; the person is emailed when it is ready.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class AccountExports {
    static final String AREA = "account-exports";
    static final Duration KEEP = Duration.ofDays(7);
    static final Duration ONE_A_DAY = Duration.ofHours(24);

    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules()
            .enable(SerializationFeature.INDENT_OUTPUT).build();

    private final CrudService cs;
    private final Uploads uploads;
    private final PrivacySettings settings;
    private final AccountRequests requests;
    private final Mailer mailer;

    public AccountExports(CrudService cs, Uploads uploads, PrivacySettings settings, AccountRequests requests, Mailer mailer) {
        this.cs = cs;
        this.uploads = uploads;
        this.settings = settings;
        this.requests = requests;
        this.mailer = mailer;
    }

    public record ExportView(UUID id, String status, Long sizeBytes, OffsetDateTime expiresAt, OffsetDateTime createdAt) {
    }

    public record Download(String url, OffsetDateTime expiresAt) {
    }

    /** {@code GET /me/data-export}: the person's exports, newest first (the last 10). */
    public List<ExportView> mine() {
        OffsetDateTime now = AppTime.now();
        return AccountExport.query(cs.getEm()).where(AccountExport._userId, RequestContext.current().userId())
                .orderByDesc(AccountExport._createdAt).limit(10).list().stream().map(e -> view(e, now)).toList();
    }

    /** {@code POST /me/data-export}: builds the export now and emails the person. 429 when one was made in the last 24 hours. */
    @Transactional(noRollbackFor = ApiError.class)
    public ExportView create() {
        RequestContext ctx = RequestContext.current();
        OffsetDateTime now = AppTime.now();
        AccountExport recent = AccountExport.query(cs.getEm()).where(AccountExport._userId, ctx.userId())
                .andWhere(AccountExport._createdAt, ">", now.minus(ONE_A_DAY))
                .orderByDesc(AccountExport._createdAt).limit(1).execute();
        if (recent != null) {
            throw new RateLimited("You made an export in the last 24 hours. Download that one, or try again tomorrow.",
                    Duration.between(now, recent.getCreatedAt().plus(ONE_A_DAY)).toSeconds());
        }
        AccountExport e = new AccountExport();
        UUID id = e.ensureId();
        e.setUserId(ctx.userId());
        byte[] zip = build(ctx.userId(), ctx.organisationId(), now);
        e.setStorageKey(uploads.store(ctx.organisationId(), AREA, id + ".zip", zip, "application/zip"));
        e.setSizeBytes((long) zip.length);
        e.setStatus(AccountExport.Status.READY);
        e.setExpiresAt(now.plus(KEEP));
        cs.save(e);
        cs.flush();
        Map<String, Object> person = account(ctx.userId());
        mailer.sendNotice((String) person.get("email"), (String) person.get("fullName"), "Your data export is ready",
                "The copy of your data you asked for is ready. Download it in Account › Privacy before "
                        + e.getExpiresAt().toLocalDate() + ", when it is deleted.", "/account/privacy");
        return view(e, now);
    }

    /** {@code GET /me/data-export/{id}/download}: a short-lived link. 404 {@code NOT_FOUND}; 410 {@code EXPORT_EXPIRED}. */
    public Download download(UUID id) {
        RequestContext ctx = RequestContext.current();
        AccountExport e = id == null ? null : AccountExport.query(cs.getEm()).where(AccountExport._id, id)
                .andWhere(AccountExport._userId, ctx.userId()).execute();
        if (e == null) throw new ApiError(HttpStatus.NOT_FOUND, "Export not found", "NOT_FOUND");
        OffsetDateTime now = AppTime.now();
        if (e.getStatus() != AccountExport.Status.READY || !e.getExpiresAt().isAfter(now) || e.getStorageKey() == null) {
            throw new ApiError(HttpStatus.GONE, "This export has expired. Make a new one.", "EXPORT_EXPIRED");
        }
        String url = uploads.downloadUrl(e.getStorageKey());
        if (url == null) throw new ApiError(HttpStatus.GONE, "This export has expired. Make a new one.", "EXPORT_EXPIRED");
        return new Download(url, now.plus(Uploads.DOWNLOAD_TTL));
    }

    /** An erased account's exports: their files are deleted and they expire. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void eraseFor(UUID userId) {
        for (AccountExport e : AccountExport.query(cs.getEm()).where(AccountExport._userId, userId)
                .andWhere(AccountExport._status, AccountExport.Status.READY).list()) {
            String key = e.getStorageKey();
            e.setStatus(AccountExport.Status.EXPIRED);
            e.setStorageKey(null);
            cs.save(e);
            uploads.delete(key);
        }
        cs.flush();
    }

    // ---- the file

    /** The ZIP of the person's data, as seen in this transaction (the person and the organisation bound). */
    byte[] build(UUID userId, UUID organisationId, OffsetDateTime now) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            put(zip, "README.txt", readme(now).getBytes(StandardCharsets.UTF_8));
            Map<String, Object> account = account(userId);
            account.put("privacy", settings.of(userId));
            put(zip, "account.json", JSON.writeValueAsBytes(account));
            put(zip, "organisations.csv", csv(cs.sql("""
                            SELECT o.name AS organisation, o.code AS organisation_code, m.role_code AS role, m.status, m.joined_at
                            FROM membership m JOIN organisation o ON o.id = m.organisation_id
                            WHERE m.user_id = :user ORDER BY m.joined_at""")
                    .param("user", userId).rows()));
            put(zip, "sessions.csv", csv(cs.sql("""
                            SELECT created_at AS signed_in_at, last_used_at, expires_at, revoked_at, ip, user_agent, device_name
                            FROM refresh_token WHERE user_id = :user ORDER BY created_at DESC""")
                    .param("user", userId).rows()));
            put(zip, "legal-acceptances.csv", csv(cs.sql("""
                            SELECT type, version, accepted_at, CASE WHEN organisation_id IS NULL THEN 'yourself' ELSE 'organisation' END AS accepted_for,
                                   channel, ip, user_agent
                            FROM legal_acceptance WHERE user_id = :user ORDER BY accepted_at""")
                    .param("user", userId).rows()));
            put(zip, "privacy-requests.json", JSON.writeValueAsBytes(requests.of(userId)));
            // the bound organisation only: row-level security keeps other registers out
            put(zip, "assets-held.csv", csv(cs.sql("""
                            SELECT a.code AS asset_code, a.name AS asset, c.kind, c.out_at, c.due_at, c.returned_at, c.out_condition,
                                   c.return_condition
                            FROM custody_assignment c
                            JOIN membership m ON m.id = c.membership_id
                            JOIN asset a ON a.id = c.asset_id
                            WHERE m.user_id = :user AND c.organisation_id = :org ORDER BY c.out_at""")
                    .param("user", userId).param("org", organisationId).rows()));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return out.toByteArray();
    }

    private Map<String, Object> account(UUID userId) {
        List<Row> rows = cs.sql("""
                        SELECT id, email, full_name, phone_e164, email_verified_at, phone_verified_at, mfa_enabled, notification_email,
                               created_at, last_login_at
                        FROM app_user WHERE id = :id""")
                .param("id", userId).rows();
        if (rows.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Account not found", "NOT_FOUND");
        Row r = rows.getFirst();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(r.get("id")));
        m.put("email", r.getString("email"));
        m.put("fullName", r.getString("full_name"));
        m.put("phone", r.getString("phone_e164"));
        m.put("emailVerifiedAt", str(r.getOffsetDateTime("email_verified_at")));
        m.put("phoneVerifiedAt", str(r.getOffsetDateTime("phone_verified_at")));
        m.put("twoStepVerification", r.bool("mfa_enabled"));
        m.put("notificationEmail", r.getString("notification_email"));
        m.put("createdAt", str(r.getOffsetDateTime("created_at")));
        m.put("lastSignInAt", str(r.getOffsetDateTime("last_login_at")));
        return m;
    }

    private static String readme(OffsetDateTime now) {
        return """
                Your Point Register data, as of %s.

                account.json            your account details and privacy settings
                organisations.csv       the organisations you belong to, or belonged to, and your role
                sessions.csv            your sign-ins: when, from which address and browser
                legal-acceptances.csv   the versions of the terms (and earlier legal documents) you accepted
                privacy-requests.json   the privacy requests you made
                assets-held.csv         the assets you hold or have held in the organisation you asked from

                What an organisation records about you in its register (its asset history, notes, photos) is held for that
                organisation. To see it, ask the organisation; Point Register helps it answer.
                Questions: privacy@pointregister.com
                """.formatted(now.toLocalDate());
    }

    static byte[] csv(List<Row> rows) {
        StringBuilder sb = new StringBuilder();
        if (!rows.isEmpty()) {
            sb.append(String.join(",", rows.getFirst().labels().stream().map(AccountExports::cell).toList())).append("\r\n");
            for (Row r : rows) {
                for (int i = 0; i < r.size(); i++) {
                    if (i > 0) sb.append(',');
                    Object v = r.get(i);
                    sb.append(cell(v == null ? "" : String.valueOf(v)));
                }
                sb.append("\r\n");
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** A CSV cell: quoted when needed, and a leading = + - @ neutralised so a spreadsheet never runs it as a formula. */
    static String cell(String v) {
        String s = v;
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) s = "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }

    private static void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    private static String str(OffsetDateTime t) {
        return t == null ? null : t.toString();
    }

    private static ExportView view(AccountExport e, OffsetDateTime now) {
        String status = e.getStatus() == AccountExport.Status.READY && !e.getExpiresAt().isAfter(now) ? "EXPIRED" : e.getStatus().name();
        return new ExportView(e.getId(), status, e.getSizeBytes(), e.getExpiresAt(), e.getCreatedAt());
    }
}
