package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.Mailer;
import com.pointregister.privacy.domain.AccountRequest;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A person's requests about their own account data (Point Register is the controller): access, correction, deletion,
 * objection, and stopping product news (done at once). Platform staff answer the others on the console, within 40
 * days (21 for an objection); the privacy mailbox is told of each new one, and the person gets an acknowledgement.
 * <p>
 * Not written to an organisation's audit log: a person's request about their account is not the organisation's business.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class AccountRequests {
    /** Open requests a person may have at once. */
    static final int MAX_OPEN = 10;

    private final CrudService cs;
    private final PrivacySettings settings;
    private final Mailer mailer;
    private final String inbox;

    public AccountRequests(CrudService cs, PrivacySettings settings, Mailer mailer,
                           @Value("${pointregister.privacy.inbox:}") String inbox) {
        this.cs = cs;
        this.settings = settings;
        this.mailer = mailer;
        this.inbox = inbox == null ? "" : inbox.trim();
    }

    public record AccountRequestView(UUID id, String type, String details, String status, OffsetDateTime dueAt, OffsetDateTime closedAt,
                                     String outcome, OffsetDateTime createdAt) {
    }

    public record NewAccountRequest(String type, String details) {
    }

    /** {@code GET /me/data-requests}: the person's own, newest first (the last 100). */
    public List<AccountRequestView> mine() {
        return AccountRequest.query(cs.getEm()).where(AccountRequest._userId, RequestContext.current().userId())
                .orderByDesc(AccountRequest._createdAt).limit(100).list().stream().map(AccountRequests::view).toList();
    }

    /**
     * {@code POST /me/data-requests}: 400 {@code TYPE_INVALID}, {@code DETAILS_INVALID}; 409 {@code TOO_MANY_OPEN_REQUESTS}.
     * A marketing opt-out turns product news off and is closed at once.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public AccountRequestView create(NewAccountRequest in) {
        RequestContext ctx = RequestContext.current();
        NewAccountRequest body = in == null ? new NewAccountRequest(null, null) : in;
        AccountRequest.Type type = DataRequestRules.type(body.type(), AccountRequest.Type.class);
        String details = DataRequestRules.details(body.details());
        long open = AccountRequest.query(cs.getEm()).where(AccountRequest._userId, ctx.userId())
                .andWhereIn(AccountRequest._status, List.of(AccountRequest.Status.OPEN, AccountRequest.Status.IN_PROGRESS)).count();
        if (open >= MAX_OPEN) {
            throw new ApiError(HttpStatus.CONFLICT, "You have " + MAX_OPEN + " requests open already. We'll answer those first.",
                    "TOO_MANY_OPEN_REQUESTS");
        }
        Person person = person(ctx.userId());
        OffsetDateTime now = AppTime.now();
        AccountRequest r = new AccountRequest();
        r.ensureId();
        r.setUserId(ctx.userId());
        r.setRequesterEmail(person.email());
        r.setRequesterName(person.name());
        r.setType(type);
        r.setDetails(details);
        r.setDueAt(DataRequestRules.dueAt(type.name(), now));
        if (type == AccountRequest.Type.MARKETING_OPT_OUT) {
            settings.optOut(ctx.userId(), ctx.organisationId());
            r.setStatus(AccountRequest.Status.DONE);
            r.setClosedAt(now);
            r.setHandledBy("system");
            r.setOutcome("Product news and tips are off.");
        }
        cs.save(r);
        cs.flush();
        if (type != AccountRequest.Type.MARKETING_OPT_OUT) {
            String what = type.name().toLowerCase(java.util.Locale.ROOT);
            mailer.sendNotice(person.email(), person.name(), "We received your privacy request",
                    "We received your " + what + " request on " + now.toLocalDate() + ". We will answer by " + r.getDueAt().toLocalDate()
                            + ". You can follow it in Account › Privacy.", "/account/privacy");
            if (!inbox.isEmpty()) {
                mailer.sendNotice(inbox, null, "Privacy request: " + type.name(),
                        "A " + what + " request (" + r.getId() + ") is due on " + r.getDueAt().toLocalDate()
                                + ". Answer it in the platform console, under Privacy requests.", null);
            }
        }
        return view(r);
    }

    /** The person's requests, for their data export (the person bound in this transaction). */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public List<AccountRequestView> of(UUID userId) {
        return AccountRequest.query(cs.getEm()).where(AccountRequest._userId, userId).orderByDesc(AccountRequest._createdAt).list()
                .stream().map(AccountRequests::view).toList();
    }

    private record Person(String email, String name) {
    }

    private Person person(UUID userId) {
        List<Person> p = cs.sql("SELECT email, full_name FROM app_user WHERE id = :id").param("id", userId)
                .list(r -> new Person(r.getString("email"), r.getString("full_name")));
        if (p.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Account not found", "NOT_FOUND");
        return p.getFirst();
    }

    static AccountRequestView view(AccountRequest r) {
        return new AccountRequestView(r.getId(), r.getType().name(), r.getDetails(), r.getStatus().name(), r.getDueAt(), r.getClosedAt(),
                r.getOutcome(), r.getCreatedAt());
    }
}
