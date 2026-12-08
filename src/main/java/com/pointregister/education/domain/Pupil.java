package com.pointregister.education.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.util.UUID;

/** A pupil of a school (a branch); pupils are not members and never sign in. */
@Entity
@Table(name = "edu_pupil")
public class Pupil extends OrganisationRecord {
    public enum Status { ACTIVE, LEFT }

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _admissionNumber = "admissionNumber";
    @Column(name = "admission_number", nullable = false)
    private String admissionNumber;

    public static final String _fullName = "fullName";
    @Column(name = "full_name", nullable = false)
    private String fullName;

    public static final String _className = "className";
    @Column(name = "class_name", nullable = false)
    private String className;

    public static final String _guardianName = "guardianName";
    @Column(name = "guardian_name")
    private String guardianName;

    public static final String _guardianPhone = "guardianPhone";
    @Column(name = "guardian_phone")
    private String guardianPhone;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _leftOn = "leftOn";
    @Column(name = "left_on")
    private LocalDate leftOn;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public String getAdmissionNumber() {
        return admissionNumber;
    }

    public void setAdmissionNumber(String admissionNumber) {
        this.admissionNumber = admissionNumber;
    }

    public String getFullName() {
        return fullName;
    }

    public void setFullName(String fullName) {
        this.fullName = fullName;
    }

    public String getClassName() {
        return className;
    }

    public void setClassName(String className) {
        this.className = className;
    }

    public String getGuardianName() {
        return guardianName;
    }

    public void setGuardianName(String guardianName) {
        this.guardianName = guardianName;
    }

    public String getGuardianPhone() {
        return guardianPhone;
    }

    public void setGuardianPhone(String guardianPhone) {
        this.guardianPhone = guardianPhone;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getLeftOn() {
        return leftOn;
    }

    public void setLeftOn(LocalDate leftOn) {
        this.leftOn = leftOn;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Pupil> query(EntityManager em) {
        return new QueryBuilder<>(em, Pupil.class);
    }
}
