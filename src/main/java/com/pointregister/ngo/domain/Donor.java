package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** A donor or funder of the organisation's projects. */
@Entity
@Table(name = "donor")
public class Donor extends OrganisationRecord {
    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    public static final String _country = "country";
    @Column(name = "country")
    private String country;

    public static final String _contactName = "contactName";
    @Column(name = "contact_name")
    private String contactName;

    public static final String _contactEmail = "contactEmail";
    @Column(name = "contact_email")
    private String contactEmail;

    public static final String _contactPhone = "contactPhone";
    @Column(name = "contact_phone")
    private String contactPhone;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCountry() {
        return country;
    }

    public void setCountry(String country) {
        this.country = country;
    }

    public String getContactName() {
        return contactName;
    }

    public void setContactName(String contactName) {
        this.contactName = contactName;
    }

    public String getContactEmail() {
        return contactEmail;
    }

    public void setContactEmail(String contactEmail) {
        this.contactEmail = contactEmail;
    }

    public String getContactPhone() {
        return contactPhone;
    }

    public void setContactPhone(String contactPhone) {
        this.contactPhone = contactPhone;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Donor> query(EntityManager em) {
        return new QueryBuilder<>(em, Donor.class);
    }
}
