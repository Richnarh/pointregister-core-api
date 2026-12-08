package com.pointregister.education.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.util.UUID;

/** A school term: its dates and the day what was lent for it is due back. */
@Entity
@Table(name = "edu_term")
public class Term extends OrganisationRecord {
    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _endsOn = "endsOn";
    @Column(name = "ends_on", nullable = false)
    private LocalDate endsOn;

    public static final String _returnsDueOn = "returnsDueOn";
    @Column(name = "returns_due_on", nullable = false)
    private LocalDate returnsDueOn;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public void setStartsOn(LocalDate startsOn) {
        this.startsOn = startsOn;
    }

    public LocalDate getEndsOn() {
        return endsOn;
    }

    public void setEndsOn(LocalDate endsOn) {
        this.endsOn = endsOn;
    }

    public LocalDate getReturnsDueOn() {
        return returnsDueOn;
    }

    public void setReturnsDueOn(LocalDate returnsDueOn) {
        this.returnsDueOn = returnsDueOn;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Term> query(EntityManager em) {
        return new QueryBuilder<>(em, Term.class);
    }
}
