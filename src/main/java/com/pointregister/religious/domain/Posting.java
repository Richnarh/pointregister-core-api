package com.pointregister.religious.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A minister posted from an assembly, and the successor who takes over the items in their care. */
@Entity
@Table(name = "rel_posting")
public class Posting extends OrganisationRecord {
    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _outgoingMembershipId = "outgoingMembershipId";
    @Column(name = "outgoing_membership_id", nullable = false)
    private UUID outgoingMembershipId;

    public static final String _incomingMembershipId = "incomingMembershipId";
    @Column(name = "incoming_membership_id", nullable = false)
    private UUID incomingMembershipId;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _toBranchId = "toBranchId";
    @Column(name = "to_branch_id")
    private UUID toBranchId;

    public static final String _effectiveOn = "effectiveOn";
    @Column(name = "effective_on", nullable = false)
    private LocalDate effectiveOn;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getOutgoingMembershipId() {
        return outgoingMembershipId;
    }

    public void setOutgoingMembershipId(UUID outgoingMembershipId) {
        this.outgoingMembershipId = outgoingMembershipId;
    }

    public UUID getIncomingMembershipId() {
        return incomingMembershipId;
    }

    public void setIncomingMembershipId(UUID incomingMembershipId) {
        this.incomingMembershipId = incomingMembershipId;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getToBranchId() {
        return toBranchId;
    }

    public void setToBranchId(UUID toBranchId) {
        this.toBranchId = toBranchId;
    }

    public LocalDate getEffectiveOn() {
        return effectiveOn;
    }

    public void setEffectiveOn(LocalDate effectiveOn) {
        this.effectiveOn = effectiveOn;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Posting> query(EntityManager em) {
        return new QueryBuilder<>(em, Posting.class);
    }
}
