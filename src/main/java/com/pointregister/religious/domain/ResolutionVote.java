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

/** A trustee's vote on a resolution. */
@Entity
@Table(name = "rel_resolution_vote")
public class ResolutionVote extends OrganisationRecord {
    public static final String _resolutionId = "resolutionId";
    @Column(name = "resolution_id", nullable = false)
    private UUID resolutionId;

    public static final String _membershipId = "membershipId";
    @Column(name = "membership_id", nullable = false)
    private UUID membershipId;

    public static final String _approve = "approve";
    @Column(name = "approve", nullable = false)
    private boolean approve;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getResolutionId() {
        return resolutionId;
    }

    public void setResolutionId(UUID resolutionId) {
        this.resolutionId = resolutionId;
    }

    public UUID getMembershipId() {
        return membershipId;
    }

    public void setMembershipId(UUID membershipId) {
        this.membershipId = membershipId;
    }

    public boolean isApprove() {
        return approve;
    }

    public void setApprove(boolean approve) {
        this.approve = approve;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<ResolutionVote> query(EntityManager em) {
        return new QueryBuilder<>(em, ResolutionVote.class);
    }
}
