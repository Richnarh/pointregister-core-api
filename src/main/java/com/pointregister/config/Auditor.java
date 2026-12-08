package com.pointregister.config;

import com.pointregister.utils.RequestContext;
import org.springframework.data.domain.AuditorAware;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Who goes into {@code created_by} / {@code updated_by}: the signed-in person's email, never their user id.
 * <p>
 * Entities extending {@link com.pointregister.entities.Auditable} get it through Spring Data's auditing listener;
 * raw SQL writes pass {@link #current()}. When nobody is signed in (sign-up, invitation links, schedulers) nothing is
 * filled in and whatever the code set itself is kept.
 */
@Component("auditorAware")
public class Auditor implements AuditorAware<String> {
    /** What raw SQL writes when nobody is signed in. */
    public static final String SYSTEM = "system";

    private static final String CACHE = Auditor.class.getName() + ".name";
    private static volatile JdbcTemplate jdbc;

    public Auditor(JdbcTemplate jdbcTemplate) {
        jdbc = jdbcTemplate;
    }

    @Override
    public Optional<String> getCurrentAuditor() {
        return find();
    }

    /** The signed-in person's email, or {@link #SYSTEM} when nobody is signed in. */
    public static String current() {
        return find().orElse(SYSTEM);
    }

    /** The signed-in person's email. */
    public static Optional<String> find() {
        RequestContext ctx = RequestContext.find().orElse(null);
        if (ctx != null && ctx.isSupport()) return Optional.of("platform:" + ctx.support().adminEmail());
        // an API key's changes name the key (its prefix), not its service user's placeholder email
        if (ctx != null && ctx.isApiKey()) return Optional.of("api-key:" + ctx.apiKey().prefix());
        UUID userId = ctx == null ? null : ctx.userId();
        if (userId == null) return Optional.empty();
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        // cached per request and per person, so one lookup serves every save in the request
        String key = CACHE + ":" + userId;
        if (request != null && request.getAttribute(key, RequestAttributes.SCOPE_REQUEST) instanceof String name) {
            return Optional.of(name);
        }
        Optional<String> name = nameOf(userId);
        if (request != null && name.isPresent()) request.setAttribute(key, name.get(), RequestAttributes.SCOPE_REQUEST);
        return name;
    }

    /** A user's email; the id itself for an unknown user. */
    public static Optional<String> nameOf(UUID userId) {
        if (userId == null || jdbc == null) return Optional.ofNullable(userId).map(UUID::toString);
        // JdbcTemplate, not the EntityManager: this runs inside Hibernate's flush (the auditing listener), where a
        // JPA query would trigger another flush. app_user is a global table (no row-level security).
        List<String> rows = jdbc.queryForList("SELECT email::text FROM app_user WHERE id = ?", String.class, userId);
        return rows.isEmpty() || rows.getFirst() == null ? Optional.of(userId.toString()) : Optional.of(rows.getFirst());
    }
}
