package com.pointregister.publicsector.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A board of survey: a board convened to inspect a branch's assets and recommend what becomes of each. */
@Entity
@Table(name = "ps_board_survey")
public class BoardSurvey extends OrganisationRecord {
    public enum Status { OPEN, SUBMITTED, APPROVED, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _title = "title";
    @Column(name = "title", nullable = false)
    private String title;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _convenedOn = "convenedOn";
    @Column(name = "convened_on", nullable = false)
    private LocalDate convenedOn;

    public static final String _chair = "chair";
    @Column(name = "chair", nullable = false)
    private String chair;

    public static final String _members = "members";
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "members", nullable = false, columnDefinition = "text[]")
    private List<String> members = new ArrayList<>();

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.OPEN;

    public static final String _summary = "summary";
    @Column(name = "summary")
    private String summary;

    public static final String _submittedAt = "submittedAt";
    @Column(name = "submitted_at")
    private OffsetDateTime submittedAt;

    public static final String _approvedAt = "approvedAt";
    @Column(name = "approved_at")
    private OffsetDateTime approvedAt;

    public static final String _approvedByMembershipId = "approvedByMembershipId";
    @Column(name = "approved_by_membership_id")
    private UUID approvedByMembershipId;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public LocalDate getConvenedOn() {
        return convenedOn;
    }

    public void setConvenedOn(LocalDate convenedOn) {
        this.convenedOn = convenedOn;
    }

    public String getChair() {
        return chair;
    }

    public void setChair(String chair) {
        this.chair = chair;
    }

    public List<String> getMembers() {
        return members;
    }

    public void setMembers(List<String> members) {
        this.members = members;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public OffsetDateTime getSubmittedAt() {
        return submittedAt;
    }

    public void setSubmittedAt(OffsetDateTime submittedAt) {
        this.submittedAt = submittedAt;
    }

    public OffsetDateTime getApprovedAt() {
        return approvedAt;
    }

    public void setApprovedAt(OffsetDateTime approvedAt) {
        this.approvedAt = approvedAt;
    }

    public UUID getApprovedByMembershipId() {
        return approvedByMembershipId;
    }

    public void setApprovedByMembershipId(UUID approvedByMembershipId) {
        this.approvedByMembershipId = approvedByMembershipId;
    }

    public static QueryBuilder<BoardSurvey> query(EntityManager em) {
        return new QueryBuilder<>(em, BoardSurvey.class);
    }

    public static final String _technicalMember = "technicalMember";
    @Column(name = "technical_member")
    private String technicalMember;

    public static final String _departmentMember = "departmentMember";
    @Column(name = "department_member")
    private String departmentMember;

    public String getTechnicalMember() {
        return technicalMember;
    }

    public void setTechnicalMember(String technicalMember) {
        this.technicalMember = technicalMember;
    }

    public String getDepartmentMember() {
        return departmentMember;
    }

    public void setDepartmentMember(String departmentMember) {
        this.departmentMember = departmentMember;
    }
}
