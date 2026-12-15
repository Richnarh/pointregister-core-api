package com.pointregister.access.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A person's place in an organisation: one role and a branch scope. Every membership has a home branch, which its
 * access always includes. With {@link BranchScope#SELECTED} access covers the home branch's subtree plus the subtrees
 * of the branches in {@link MembershipBranch}.
 */
@Entity
@Table(name = "membership")
public class Membership extends OrganisationRecord {
    public enum Status { INVITED, ACTIVE, SUSPENDED, REMOVED }

    public enum BranchScope { ALL, SELECTED }

    /** Every sector of the organisation, or only those in membership_sector. */
    public enum SectorScope { ALL, SELECTED }

    public static final String _userId = "userId";
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    public static final String _roleCode = "roleCode";
    @Column(name = "role_code", nullable = false)
    private String roleCode;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.ACTIVE;

    public static final String _homeBranchId = "homeBranchId";
    @Column(name = "home_branch_id", nullable = false)
    private UUID homeBranchId;

    @Enumerated(EnumType.STRING)
    @Column(name = "branch_scope", nullable = false)
    private BranchScope branchScope = BranchScope.ALL;

    @Column(name = "last_active_branch_id")
    private UUID lastActiveBranchId;

    public static final String _sectorScope = "sectorScope";
    @Enumerated(EnumType.STRING)
    @Column(name = "sector_scope", nullable = false)
    private SectorScope sectorScope = SectorScope.ALL;

    /** The branch switcher's "All branches": a view setting, not access. */
    @Column(name = "active_all_branches", nullable = false)
    private boolean activeAllBranches;

    public boolean isActiveAllBranches() {
        return activeAllBranches;
    }

    public void setActiveAllBranches(boolean activeAllBranches) {
        this.activeAllBranches = activeAllBranches;
    }

    /** The sector switcher's choice; null for All sectors. A view setting, not access. */
    @Column(name = "active_sector_code")
    private String activeSectorCode;

    public SectorScope getSectorScope() {
        return sectorScope;
    }

    public void setSectorScope(SectorScope sectorScope) {
        this.sectorScope = sectorScope;
    }

    public String getActiveSectorCode() {
        return activeSectorCode;
    }

    public void setActiveSectorCode(String activeSectorCode) {
        this.activeSectorCode = activeSectorCode;
    }

    /** Set by a branch move that took the home branch out of the member's scope; cleared when an Admin sets it again. */
    public static final String _homeReview = "homeReview";
    public static final String HOME_MOVED_OUT_OF_SCOPE = "MOVED_OUT_OF_SCOPE";
    @Column(name = "home_review")
    private String homeReview;

    @Column(name = "home_review_at")
    private java.time.OffsetDateTime homeReviewAt;

    public String getHomeReview() {
        return homeReview;
    }

    public java.time.OffsetDateTime getHomeReviewAt() {
        return homeReviewAt;
    }

    /** The Admin has set the home branch or branch access again: the move's flag is settled. */
    public void clearHomeReview() {
        this.homeReview = null;
        this.homeReviewAt = null;
    }

    /** An API key's member: never a person, managed only under /api-keys, left out of member lists and pickers. */
    public static final String _service = "service";
    @Column(name = "service", nullable = false, updatable = false)
    private boolean service;

    public boolean isService() {
        return service;
    }

    public void setService(boolean service) {
        this.service = service;
    }

    public static final String _joinedAt = "joinedAt";
    @Column(name = "joined_at")
    private OffsetDateTime joinedAt;

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    public UUID getUserId() {
        return userId;
    }

    public void setUserId(UUID userId) {
        this.userId = userId;
    }

    public String getRoleCode() {
        return roleCode;
    }

    public void setRoleCode(String roleCode) {
        this.roleCode = roleCode;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public UUID getHomeBranchId() {
        return homeBranchId;
    }

    public void setHomeBranchId(UUID homeBranchId) {
        this.homeBranchId = homeBranchId;
    }

    public BranchScope getBranchScope() {
        return branchScope;
    }

    public void setBranchScope(BranchScope branchScope) {
        this.branchScope = branchScope;
    }

    public UUID getLastActiveBranchId() {
        return lastActiveBranchId;
    }

    public void setLastActiveBranchId(UUID lastActiveBranchId) {
        this.lastActiveBranchId = lastActiveBranchId;
    }

    public OffsetDateTime getJoinedAt() {
        return joinedAt;
    }

    public void setJoinedAt(OffsetDateTime joinedAt) {
        this.joinedAt = joinedAt;
    }

    public static QueryBuilder<Membership> query(EntityManager em) {
        return new QueryBuilder<>(em, Membership.class);
    }

    public static final String _staffNumber = "staffNumber";
    @Column(name = "staff_number")
    private String staffNumber;

    public static final String _jobTitle = "jobTitle";
    @Column(name = "job_title")
    private String jobTitle;

    public String getStaffNumber() {
        return staffNumber;
    }

    public void setStaffNumber(String staffNumber) {
        this.staffNumber = staffNumber;
    }

    public String getJobTitle() {
        return jobTitle;
    }

    public void setJobTitle(String jobTitle) {
        this.jobTitle = jobTitle;
    }
}
