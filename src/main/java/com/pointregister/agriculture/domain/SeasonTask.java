package com.pointregister.agriculture.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A task of a season, and the machine it needs (booked on the shared equipment calendar). */
@Entity
@Table(name = "agr_season_task")
public class SeasonTask extends OrganisationRecord {
    public enum Task { LAND_PREPARATION, PLOUGHING, PLANTING, FERTILISING, SPRAYING, WEEDING, IRRIGATION, HARVEST, OTHER }
    public enum Status { PLANNED, DONE, CANCELLED }

    public static final String _seasonId = "seasonId";
    @Column(name = "season_id", nullable = false)
    private UUID seasonId;

    public static final String _task = "task";
    @Enumerated(EnumType.STRING)
    @Column(name = "task", nullable = false)
    private Task task;

    public static final String _plannedOn = "plannedOn";
    @Column(name = "planned_on", nullable = false)
    private LocalDate plannedOn;

    public static final String _days = "days";
    @Column(name = "days", nullable = false)
    private int days = 1;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.PLANNED;

    public static final String _doneOn = "doneOn";
    @Column(name = "done_on")
    private LocalDate doneOn;

    public static final String _machineId = "machineId";
    @Column(name = "machine_id")
    private UUID machineId;

    public static final String _bookingId = "bookingId";
    @Column(name = "booking_id")
    private UUID bookingId;

    public static final String _partner = "partner";
    @Column(name = "partner")
    private String partner;

    public static final String _ratePerDay = "ratePerDay";
    @Column(name = "rate_per_day")
    private BigDecimal ratePerDay;

    public static final String _hours = "hours";
    @Column(name = "hours")
    private BigDecimal hours;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getSeasonId() {
        return seasonId;
    }

    public void setSeasonId(UUID seasonId) {
        this.seasonId = seasonId;
    }

    public Task getTask() {
        return task;
    }

    public void setTask(Task task) {
        this.task = task;
    }

    public LocalDate getPlannedOn() {
        return plannedOn;
    }

    public void setPlannedOn(LocalDate plannedOn) {
        this.plannedOn = plannedOn;
    }

    public int getDays() {
        return days;
    }

    public void setDays(int days) {
        this.days = days;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getDoneOn() {
        return doneOn;
    }

    public void setDoneOn(LocalDate doneOn) {
        this.doneOn = doneOn;
    }

    public UUID getMachineId() {
        return machineId;
    }

    public void setMachineId(UUID machineId) {
        this.machineId = machineId;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public void setBookingId(UUID bookingId) {
        this.bookingId = bookingId;
    }

    public String getPartner() {
        return partner;
    }

    public void setPartner(String partner) {
        this.partner = partner;
    }

    public BigDecimal getRatePerDay() {
        return ratePerDay;
    }

    public void setRatePerDay(BigDecimal ratePerDay) {
        this.ratePerDay = ratePerDay;
    }

    public BigDecimal getHours() {
        return hours;
    }

    public void setHours(BigDecimal hours) {
        this.hours = hours;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<SeasonTask> query(EntityManager em) {
        return new QueryBuilder<>(em, SeasonTask.class);
    }
}
