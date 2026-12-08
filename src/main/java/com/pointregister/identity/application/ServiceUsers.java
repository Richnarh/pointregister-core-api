package com.pointregister.identity.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.domain.AppUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The users API keys act as. A service user has no password and no identity, status DISABLED, and an address under
 * the reserved {@code .invalid} domain, so no sign-in, reset or link can ever reach it. Its name ("API key: ...") is
 * what member names and the audit log show.
 */
@Service
public class ServiceUsers {
    static final String DOMAIN = "api-keys.pointregister.invalid";

    private final CrudService cs;

    public ServiceUsers(CrudService cs) {
        this.cs = cs;
    }

    public static String displayName(String keyName) {
        return "API key: " + keyName;
    }

    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public UUID create(UUID keyId, String keyName) {
        AppUser user = new AppUser();
        UUID id = user.ensureId();
        user.setEmail("key-" + keyId + "@" + DOMAIN);
        user.setFullName(displayName(keyName));
        user.setStatus(AppUser.Status.DISABLED);
        user.setService(true);
        cs.save(user);
        return id;
    }

    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void rename(UUID userId, String keyName) {
        AppUser user = cs.getById(AppUser.class, userId);
        if (!user.isService()) throw new IllegalStateException("Not a service user: " + userId);
        user.setFullName(displayName(keyName));
        cs.save(user);
    }
}
