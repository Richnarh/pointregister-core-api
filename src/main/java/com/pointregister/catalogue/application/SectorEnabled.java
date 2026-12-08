package com.pointregister.catalogue.application;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Told when an organisation enables a sector, in the same transaction, after the sector is set up (billing opens the
 * sector's subscription line). {@code trialEndsAt} null: the sector starts active, without a trial.
 */
public interface SectorEnabled {
    void enabled(UUID organisationId, String sectorCode, OffsetDateTime trialEndsAt);
}
