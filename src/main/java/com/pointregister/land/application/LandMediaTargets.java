package com.pointregister.land.application;

import com.pointregister.media.application.MediaTargets;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/** A parcel's document file and a patrol's photos are seen by whoever can see the parcel. */
@Component
class LandMediaTargets implements MediaTargets {
    private final ObjectProvider<LandService> service;

    LandMediaTargets(ObjectProvider<LandService> service) {
        this.service = service;
    }

    @Override
    public Set<String> types() {
        return Set.of(LandService.DOCUMENT_TARGET, LandService.PATROL_TARGET);
    }

    @Override
    public boolean canSee(String targetType, UUID targetId) {
        return service.getObject().canSee(targetType, targetId);
    }
}
