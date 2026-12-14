package com.pointregister.privacy.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.privacy.domain.DataRequest;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An organisation's data requests: what people whose details are in its register asked of it (the organisation is the
 * controller of that data). Logged, assigned and closed by those with {@code DATA_REQUEST_MANAGE}, with the due date
 * the law sets (40 days, 21 for an objection). Changes are in the audit log through the entity listener.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class DataRequests {
    private final CrudService cs;

    public DataRequests(CrudService cs) {
        this.cs = cs;
    }

    public record DataRequestView(UUID id, String requesterName, String requesterContact, UUID requesterMembershipId, String type,
                                  String details, String source, String status, OffsetDateTime receivedAt, OffsetDateTime dueAt,
                                  long daysLeft, boolean overdue, UUID assignedMembershipId, String assignedName,
                                  OffsetDateTime closedAt, String outcome, OffsetDateTime createdAt, String createdBy, long version) {
    }

    /** {@code receivedAt}: when the organisation got it (default now); the due date counts from there. */
    public record NewDataRequest(String requesterName, String requesterContact, UUID requesterMembershipId, String type, String details,
                                 OffsetDateTime receivedAt, UUID assignedMembershipId) {
    }

    /** Only what is sent changes; {@code version} is the one read. {@code clearAssignee}: unassign. */
    public record DataRequestPatch(String status, UUID assignedMembershipId, Boolean clearAssignee, String outcome, String details,
                                   Long version) {
    }

    /** {@code status}: open (open and in progress), closed, or all (default). Oldest due first for open ones. */
    public PagedResult<DataRequestView> list(Pageable pageable, String status) {
        Pagination<DataRequest> pagination = new Pagination<>(DataRequest.class, cs);
        String s = status == null ? "open" : status.trim().toLowerCase(java.util.Locale.ROOT);
        PagedResult<DataRequest> page = pagination.page(pageable, qb -> {
            qb.whereIsNull(DataRequest._deletedAt);
            if (s.equals("open")) qb.andWhereIn(DataRequest._status, List.of(DataRequest.Status.OPEN, DataRequest.Status.IN_PROGRESS));
            else if (s.equals("closed")) qb.andWhereIn(DataRequest._status, List.of(DataRequest.Status.DONE, DataRequest.Status.REFUSED));
            if (!pageable.getSort().isSorted()) {
                if (s.equals("open")) qb.orderByAsc(DataRequest._dueAt).thenByAsc(DataRequest._id);
                else qb.orderByDesc(DataRequest._receivedAt).thenByDesc(DataRequest._id);
            }
        });
        Map<UUID, String> names = names(page.pageResult().stream().map(DataRequest::getAssignedMembershipId).toList());
        OffsetDateTime now = AppTime.now();
        return pagination.map(page, r -> view(r, names, now));
    }

    /** 404 {@code NOT_FOUND}. */
    public DataRequestView get(UUID id) {
        DataRequest r = find(id);
        return view(r, names(java.util.Collections.singletonList(r.getAssignedMembershipId())), AppTime.now());
    }

    /**
     * Logs a request: 400 {@code REQUESTER_NAME_INVALID}, {@code REQUESTER_CONTACT_INVALID}, {@code TYPE_INVALID},
     * {@code DETAILS_INVALID}, {@code RECEIVED_AT_INVALID}, {@code MEMBER_NOT_FOUND}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public DataRequestView create(NewDataRequest in) {
        NewDataRequest body = in == null ? new NewDataRequest(null, null, null, null, null, null, null) : in;
        OffsetDateTime now = AppTime.now();
        String name = DataRequestRules.requesterName(body.requesterName());
        String contact = DataRequestRules.contact(body.requesterContact());
        DataRequest.Type type = DataRequestRules.type(body.type(), DataRequest.Type.class);
        String details = DataRequestRules.details(body.details());
        OffsetDateTime received = DataRequestRules.receivedAt(body.receivedAt(), now);
        if (body.requesterMembershipId() != null) requireMember(body.requesterMembershipId());
        if (body.assignedMembershipId() != null) requireMember(body.assignedMembershipId());

        DataRequest r = new DataRequest();
        r.ensureId();
        r.setOrganisationId(RequestContext.current().organisationId());
        r.setRequesterName(name);
        r.setRequesterContact(contact);
        r.setRequesterMembershipId(body.requesterMembershipId());
        r.setType(type);
        r.setDetails(details);
        r.setSource(DataRequest.Source.DIRECT);
        r.setReceivedAt(received);
        r.setDueAt(DataRequestRules.dueAt(type.name(), received));
        r.setAssignedMembershipId(body.assignedMembershipId());
        cs.save(r);
        cs.flush();
        return get(r.getId());
    }

    /**
     * Assigns, moves on, closes (with an outcome) or adds details. 404 {@code NOT_FOUND}; 400 {@code VERSION_REQUIRED},
     * {@code STATUS_INVALID}, {@code OUTCOME_REQUIRED}, {@code OUTCOME_INVALID}, {@code DETAILS_INVALID},
     * {@code MEMBER_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code DATA_REQUEST_CLOSED}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public DataRequestView update(UUID id, DataRequestPatch in) {
        // found first: an id of another organisation, or none, is 404 whatever the body holds
        DataRequest r = find(id);
        DataRequestPatch body = in == null ? new DataRequestPatch(null, null, null, null, null, null) : in;
        if (body.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (body.version() != r.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This request was changed by someone else. Reload it.", "VERSION_CONFLICT");
        }
        String outcome = body.outcome() == null ? r.getOutcome() : DataRequestRules.outcome(body.outcome());
        String to = DataRequestRules.transition(r.getStatus().name(), body.status(), outcome);
        boolean closing = DataRequestRules.closed(to) && !DataRequestRules.closed(r.getStatus().name());
        if (!closing && DataRequestRules.closed(r.getStatus().name())
                && (body.assignedMembershipId() != null || Boolean.TRUE.equals(body.clearAssignee()) || body.details() != null
                || body.outcome() != null)) {
            throw new ApiError(HttpStatus.CONFLICT, "This request is closed.", "DATA_REQUEST_CLOSED");
        }
        String details = body.details() == null ? r.getDetails() : DataRequestRules.details(body.details());
        UUID assignee = Boolean.TRUE.equals(body.clearAssignee()) ? null
                : body.assignedMembershipId() != null ? body.assignedMembershipId() : r.getAssignedMembershipId();
        if (body.assignedMembershipId() != null) requireMember(body.assignedMembershipId());

        r.setStatus(DataRequest.Status.valueOf(to));
        r.setOutcome(outcome);
        r.setDetails(details);
        r.setAssignedMembershipId(assignee);
        if (closing) r.setClosedAt(AppTime.now());
        cs.save(r);
        cs.flush();
        return get(r.getId());
    }

    // ---- helpers

    private DataRequest find(UUID id) {
        DataRequest r = id == null ? null : DataRequest.query(cs.getEm()).where(DataRequest._id, id).andWhereIsNull(DataRequest._deletedAt).execute();
        if (r == null) throw new ApiError(HttpStatus.NOT_FOUND, "Data request not found", "NOT_FOUND");
        return r;
    }

    /** An active member of this organisation (tenant filter): 400 {@code MEMBER_NOT_FOUND} otherwise. */
    private void requireMember(UUID membershipId) {
        Membership m = Membership.query(cs.getEm()).where(Membership._id, membershipId).execute();
        if (m == null || m.getStatus() != Membership.Status.ACTIVE || m.isService()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a member of this organisation.", "MEMBER_NOT_FOUND");
        }
    }

    private Map<UUID, String> names(Collection<UUID> membershipIds) {
        List<UUID> ids = membershipIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, String> names = new HashMap<>();
        if (ids.isEmpty()) return names;
        cs.sql("SELECT m.id, coalesce(u.full_name, u.email) AS name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id IN (:ids)")
                .paramIn("ids", ids)
                .list(row -> names.put((UUID) row.get("id"), row.getString("name")));
        return names;
    }

    private static DataRequestView view(DataRequest r, Map<UUID, String> names, OffsetDateTime now) {
        boolean open = r.isOpen();
        return new DataRequestView(r.getId(), r.getRequesterName(), r.getRequesterContact(), r.getRequesterMembershipId(), r.getType().name(),
                r.getDetails(), r.getSource().name(), r.getStatus().name(), r.getReceivedAt(), r.getDueAt(),
                DataRequestRules.daysLeft(r.getDueAt(), now), open && !r.getDueAt().isAfter(now), r.getAssignedMembershipId(),
                r.getAssignedMembershipId() == null ? null : names.get(r.getAssignedMembershipId()), r.getClosedAt(), r.getOutcome(),
                r.getCreatedAt(), r.getCreatedBy(), r.getVersion());
    }
}
