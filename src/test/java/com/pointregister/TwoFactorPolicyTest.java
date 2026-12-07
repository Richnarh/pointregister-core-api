package com.pointregister;

import com.pointregister.identity.application.Totp;
import com.pointregister.notification.Mailer;
import com.pointregister.support.ApiClient;
import com.pointregister.support.ApiClient.Response;
import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * The organisation's 2FA policy (acceptance criterion 4): an Owner requires 2FA for Admins, and an Admin without it
 * is forced to set it up at the next sign-in, with an enrol-only token that reaches nothing else.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TwoFactorPolicyTest {
    private static final String PASSWORD = "correct horse battery";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String url = TestDatabases.create("asset_mfa_policy");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
    }

    @LocalServerPort
    int port;

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    ApiClient api;
    String owner;
    String ownerSecret;
    String admin;
    String adminRefresh;
    String viewer;

    @BeforeAll
    void client() {
        api = new ApiClient(port);
    }

    @Test
    @Order(1)
    void anOrganisationWithAnAdminAndAViewer() {
        Response signup = api.post("/auth/signup", null, Map.of("organisationName", "Asante Group", "regionCode", "AS",
                "email", "owner@asante.test", "password", PASSWORD));
        owner = signup.data().path("accessToken").asString();
        String head = signup.data().path("session").path("homeBranch").path("id").asString();
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendEmailVerification(eq("owner@asante.test"), any(), code.capture(), anyString());
        api.post("/auth/email/verify", owner, Map.of("code", code.getValue()));

        Response a = join("admin@asante.test", "ADMIN", head);
        admin = a.data().path("accessToken").asString();
        adminRefresh = a.refreshCookie().orElseThrow();
        viewer = join("viewer@asante.test", "VIEWER", head).data().path("accessToken").asString();
    }

    @Test
    @Order(2)
    void onlyTheOwnerSetsThePolicyAndOnlyWithTwoFactorThemselves() {
        long version = api.get("/organisation", owner).data().path("version").asLong();
        assertThat(api.put("/organisation/security-policy", admin, Map.of("mfaPolicy", "ADMINS", "version", version)).status())
                .isEqualTo(403);
        assertThat(api.put("/organisation/security-policy", owner, Map.of("mfaPolicy", "ADMINS", "version", version)).error())
                .isEqualTo("MFA_REQUIRED_FIRST");

        ownerSecret = api.post("/me/mfa/totp/setup", owner, null).data().path("secret").asString();
        api.post("/me/mfa/totp/confirm", owner, Map.of("code", Totp.code(ownerSecret, step(-1))));
        // 2FA is on, but this session did not pass it: the policy would end it, so sign in with the code first
        assertThat(api.put("/organisation/security-policy", owner, Map.of("mfaPolicy", "ADMINS", "version", version)).error())
                .isEqualTo("MFA_REQUIRED_FIRST");
        String challenge = api.post("/auth/login", null, Map.of("email", "owner@asante.test", "password", PASSWORD))
                .data().path("challengeId").asString();
        owner = api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", Totp.code(ownerSecret, step(0))))
                .data().path("accessToken").asString();
        Response saved = api.put("/organisation/security-policy", owner, Map.of("mfaPolicy", "ADMINS", "version", version));
        assertThat(saved.status()).isEqualTo(200);
        assertThat(saved.data().path("mfaPolicy").asString()).isEqualTo("ADMINS");
        verify(mailer, atLeastOnce()).sendSecurityNotice(eq("admin@asante.test"), any(), contains("requires two-factor"));
    }

    @Test
    @Order(3)
    void theAdminsExistingSessionEnds() {
        Response me = api.get("/me", admin);
        assertThat(me.status()).isEqualTo(401);
        assertThat(me.error()).isEqualTo("MFA_ENROLMENT_REQUIRED");
        Response refresh = api.refresh(adminRefresh);
        assertThat(refresh.status()).isEqualTo(401);
        assertThat(refresh.error()).isEqualTo("MFA_ENROLMENT_REQUIRED");
        // the Viewer is not covered by ADMINS
        assertThat(api.get("/me", viewer).status()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void theAdminSignsInWithAnEnrolOnlyTokenAndMustSetUpTwoFactor() {
        Response login = api.post("/auth/login", null, Map.of("email", "admin@asante.test", "password", PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.data().path("mfaEnrolmentRequired").asBoolean()).isTrue();
        assertThat(login.data().has("session")).isFalse();
        assertThat(login.refreshCookie()).isEmpty();
        String enrol = login.data().path("accessToken").asString();

        // nothing but two-factor setup
        for (String path : new String[]{"/me", "/branches", "/organisation", "/members", "/me/organisations"}) {
            Response blocked = api.get(path, enrol);
            assertThat(blocked.status()).as(path).isEqualTo(403);
            assertThat(blocked.error()).isEqualTo("MFA_ENROLMENT_REQUIRED");
        }
        assertThat(api.post("/auth/switch-organisation", enrol, Map.of("organisationId", "00000000-0000-0000-0000-000000000001")).status())
                .isEqualTo(403);
        assertThat(api.get("/me/mfa", enrol).status()).isEqualTo(200);

        String secret = api.post("/me/mfa/totp/setup", enrol, null).data().path("secret").asString();
        Response confirmed = api.post("/me/mfa/totp/confirm", enrol, Map.of("code", Totp.code(secret, step(0))));
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.data().path("recoveryCodes")).hasSize(10);
        JsonNode auth = confirmed.data().path("auth");
        assertThat(auth.path("accessToken").asString()).isNotBlank();
        assertThat(auth.path("session").path("membership").path("role").asString()).isEqualTo("ADMIN");
        assertThat(confirmed.refreshCookie()).isPresent();
        admin = auth.path("accessToken").asString();
        assertThat(api.get("/me", admin).status()).isEqualTo(200);
        assertThat(api.get("/members", admin).status()).isEqualTo(200);

        // and from now on the Admin signs in in two steps
        Response next = api.post("/auth/login", null, Map.of("email", "admin@asante.test", "password", PASSWORD));
        assertThat(next.data().path("mfaRequired").asBoolean()).isTrue();

        // the policy keeps the Admin from turning 2FA off
        String factor = api.get("/me/mfa", admin).data().path("factors").get(0).path("id").asString();
        assertThat(api.send("DELETE", "/me/mfa/" + factor, admin, Map.of("code", Totp.code(secret, step(1))), null).error())
                .isEqualTo("MFA_REQUIRED_BY_POLICY");

        // but a lost phone can be replaced: a new authenticator, confirmed with a recovery code
        String recovery = confirmed.data().path("recoveryCodes").get(0).asString();
        String newSecret = api.post("/me/mfa/totp/setup", admin, null).data().path("secret").asString();
        assertThat(api.post("/me/mfa/totp/confirm", admin, Map.of("code", Totp.code(newSecret, step(0)))).error())
                .isEqualTo("CURRENT_CODE_REQUIRED");
        // a wrong new code does not spend the recovery code: it works on the retry
        assertThat(api.post("/me/mfa/totp/confirm", admin, Map.of("code", "000000", "currentCode", recovery)).error()).isEqualTo("CODE_INVALID");
        Response replaced = api.post("/me/mfa/totp/confirm", admin, Map.of("code", Totp.code(newSecret, step(0)), "currentCode", recovery));
        assertThat(replaced.status()).isEqualTo(200);
        assertThat(replaced.data().has("recoveryCodes")).isFalse();
        assertThat(api.get("/me/mfa", admin).data().path("factors")).hasSize(1);
        verify(mailer, atLeastOnce()).sendSecurityNotice(eq("admin@asante.test"), any(), contains("replaced"));

        // the old phone no longer signs in; the new one does
        String c = api.post("/auth/login", null, Map.of("email", "admin@asante.test", "password", PASSWORD)).data().path("challengeId").asString();
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", c, "code", Totp.code(secret, step(1)))).error()).isEqualTo("CODE_INVALID");
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", c, "code", Totp.code(newSecret, step(1)))).status()).isEqualTo(200);
    }

    @Test
    @Order(5)
    void everyoneCoversTheViewerToo() {
        long version = api.get("/organisation", owner).data().path("version").asLong();
        assertThat(api.put("/organisation/security-policy", owner, Map.of("mfaPolicy", "EVERYONE", "version", version)).status())
                .isEqualTo(200);
        assertThat(api.get("/me", viewer).error()).isEqualTo("MFA_ENROLMENT_REQUIRED");
        Response login = api.post("/auth/login", null, Map.of("email", "viewer@asante.test", "password", PASSWORD));
        assertThat(login.data().path("mfaEnrolmentRequired").asBoolean()).isTrue();

        // back to NONE: the Viewer signs straight in again
        version = api.get("/organisation", owner).data().path("version").asLong();
        assertThat(api.put("/organisation/security-policy", owner, Map.of("mfaPolicy", "NONE", "version", version)).status())
                .isEqualTo(200);
        Response direct = api.post("/auth/login", null, Map.of("email", "viewer@asante.test", "password", PASSWORD));
        assertThat(direct.data().has("mfaEnrolmentRequired")).isFalse();
        assertThat(direct.data().path("session").path("membership").path("role").asString()).isEqualTo("VIEWER");
    }

    private Response join(String email, String role, String home) {
        api.post("/invitations", owner, Map.of("email", email, "roleCode", role, "homeBranchId", home));
        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendInvitation(eq(email), anyString(), anyString(), anyString(), token.capture());
        Map<String, Object> body = new HashMap<>(Map.of("token", token.getValue(), "password", PASSWORD));
        Response accepted = api.post("/invitations/accept", null, body);
        assertThat(accepted.status()).isEqualTo(200);
        return accepted;
    }

    private static long step(int offset) {
        return Totp.step(Instant.now()) + offset;
    }
}
