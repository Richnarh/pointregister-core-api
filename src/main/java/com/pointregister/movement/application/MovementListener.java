package com.pointregister.movement.application;

import com.pointregister.movement.domain.Movement;

import java.util.Map;

/**
 * Told of every step a movement's timeline records (REQUESTED, APPROVAL_GIVEN, APPROVED, REJECTED, DISPATCHED, RECEIVED,
 * RETURNED, ...), in the writer's transaction, after the step is saved: the outgoing webhooks listen here. A listener
 * must not throw for an event it cannot raise.
 */
public interface MovementListener {

    void onStep(Movement movement, String step, Map<String, ?> data);
}
