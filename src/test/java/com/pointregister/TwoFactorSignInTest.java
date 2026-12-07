package com.pointregister;

import com.pointregister.identity.application.Totp;
import com.pointregister.notification.Mailer;
import com.pointregister.support.ApiClient;
import com.pointregister.support.ApiClient.Response;
import com.pointregister.support.FakeIdentityProvider;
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
import java.util.List;
import java.util.Map;

import static com.pointregister.support.FakeIdentityProvider.GOOGLE_CLIENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * Two-step sign-in: once a person has a confirmed authenticator, every way of signing in (password, Google, accepting
 * an invitation) stops after the first factor and only a code completes it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TwoFactorSignInTest {
    private static final String PASSWORD = "correct horse battery";
    private static final FakeIdentityProvider IDP = FakeIdentityProvider.get();

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String url = TestDatabases.create("asset_mfa");
        dbUrl = url;
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
        registry.add("auth.oauth.google.client-ids", () -> GOOGLE_CLIENT);
        registry.add("auth.oauth.google.jwks-uri", IDP::jwksUri);
    }

    static String dbUrl;

    @LocalServerPort
    int port;

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    ApiClient api;
    String secret;
    String factorId;
    List<String> recoveryCodes;
    /** The exact code that confirmed the authenticator (replaying it must fail, whatever the clock does). */
    String confirmCode;

    @BeforeAll
    void client() {
        api = new ApiClient(port);
    }

    @Test
    @Order(1)
    void enrolAnAuthenticator() {
        String token = api.post("/auth/signup", null, signup("Mensah Works", "mensah@example.test")).data().path("accessToken").asString();
        assertThat(api.get("/me/mfa", token).data().path("enabled").asBoolean()).isFalse();

        JsonNode setup = api.post("/me/mfa/totp/setup", token, null).data();
        secret = setup.path("secret").asString();
        factorId = setup.path("factorId").asString();
        assertThat(setup.path("otpauthUri").asString()).startsWith("otpauth://totp/").contains("secret=" + secret);

        assertThat(api.post("/me/mfa/totp/confirm", token, Map.of("code", "000000")).error()).isEqualTo("CODE_INVALID");
        confirmCode = code(-1);
        JsonNode confirmed = api.post("/me/mfa/totp/confirm", token, Map.of("code", confirmCode)).data();
        recoveryCodes = confirmed.path("recoveryCodes").valueStream().map(JsonNode::asString).toList();
        assertThat(recoveryCodes).hasSize(10);
        assertThat(api.get("/me/mfa", token).data().path("recoveryCodesLeft").asInt()).isEqualTo(10);
    }

    @Test
    @Order(2)
    void passwordSignInStopsAtTheSecondStep() {
        Response first = api.post("/auth/login", null, Map.of("email", "mensah@example.test", "password", PASSWORD));
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.data().path("mfaRequired").asBoolean()).isTrue();
        assertThat(first.data().has("accessToken")).isFalse();
        assertThat(first.data().has("session")).isFalse();
        assertThat(first.refreshCookie()).isEmpty();
        String challenge = first.data().path("challengeId").asString();
        assertThat(first.data().path("methods").valueStream().map(JsonNode::asString).toList()).containsExactly("totp", "recovery_code");

        // the code used to confirm the app cannot be replayed
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", confirmCode)).error()).isEqualTo("CODE_INVALID");
        Response done = api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", code(0)));
        assertThat(done.status()).isEqualTo(200);
        assertThat(done.data().path("accessToken").asString()).isNotBlank();
        assertThat(done.data().path("session").path("organisation").path("name").asString()).isEqualTo("Mensah Works");
        assertThat(done.refreshCookie()).isPresent();
        assertThat(api.get("/me", done.data().path("accessToken").asString()).status()).isEqualTo(200);

        // a challenge answers once
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", code(1))).error())
                .isEqualTo("MFA_CHALLENGE_INVALID");
        // the refresh token of a two-step sign-in keeps working
        assertThat(api.refresh(done.refreshCookie().orElseThrow()).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void recoveryCodesWorkOnce() {
        String challenge = login("mensah@example.test");
        Response done = api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "recoveryCode", recoveryCodes.getFirst().toLowerCase()));
        assertThat(done.status()).isEqualTo(200);
        assertThat(api.get("/me/mfa", done.data().path("accessToken").asString()).data().path("recoveryCodesLeft").asInt()).isEqualTo(9);

        String again = login("mensah@example.test");
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", again, "recoveryCode", recoveryCodes.getFirst())).error())
                .isEqualTo("CODE_INVALID");
    }

    @Test
    @Order(4)
    void aChallengeEndsAfterFiveWrongCodes() {
        String challenge = login("mensah@example.test");
        for (int i = 0; i < 5; i++) {
            assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", "123456")).error()).isEqualTo("CODE_INVALID");
        }
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "recoveryCode", recoveryCodes.get(1))).error())
                .isEqualTo("MFA_CHALLENGE_INVALID");
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", "made-up", "code", "123456")).error())
                .isEqualTo("MFA_CHALLENGE_INVALID");
    }

    @Test
    @Order(5)
    void googleSignInAlsoAsksForTheSecondFactor() {
        Map<String, Object> body = new HashMap<>(Map.of("idToken", IDP.google("g-mfa", "gee@example.test"),
                "organisationName", "Gee Ltd", "regionCode", "GA"));
        String token = api.post("/auth/google", null, body).data().path("auth").path("accessToken").asString();
        String gSecret = api.post("/me/mfa/totp/setup", token, null).data().path("secret").asString();
        assertThat(api.post("/me/mfa/totp/confirm", token, Map.of("code", Totp.code(gSecret, step(0)))).status()).isEqualTo(200);

        Response first = api.post("/auth/google", null, Map.of("idToken", IDP.google("g-mfa", "gee@example.test")));
        assertThat(first.data().path("outcome").asString()).isEqualTo("MFA_REQUIRED");
        assertThat(first.data().path("auth").has("accessToken")).isFalse();
        assertThat(first.refreshCookie()).isEmpty();
        Response done = api.post("/auth/mfa/verify", null, Map.of("challengeId",
                first.data().path("auth").path("challengeId").asString(), "code", Totp.code(gSecret, step(1))));
        assertThat(done.status()).isEqualTo(200);
        assertThat(done.data().path("session").path("organisation").path("name").asString()).isEqualTo("Gee Ltd");
    }

    @Test
    @Order(6)
    void acceptingAnInvitationAsAnExistingUserAsksForTheSecondFactor() {
        // another organisation invites the person with 2FA
        Response other = api.post("/auth/signup", null, signup("Otu Farms", "otu@example.test"));
        String owner = other.data().path("accessToken").asString();
        String head = other.data().path("session").path("homeBranch").path("id").asString();
        ArgumentCaptor<String> verifyCode = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendEmailVerification(eq("otu@example.test"), any(), verifyCode.capture(), anyString());
        api.post("/auth/email/verify", owner, Map.of("code", verifyCode.getValue()));
        api.post("/invitations", owner, Map.of("email", "mensah@example.test", "roleCode", "AUDITOR", "homeBranchId", head));
        ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendInvitation(eq("mensah@example.test"), anyString(), anyString(), anyString(), link.capture());

        Response accepted = api.post("/invitations/accept", null, Map.of("token", link.getValue(), "password", PASSWORD));
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.data().path("mfaRequired").asBoolean()).isTrue();
        assertThat(accepted.refreshCookie()).isEmpty();
        Response done = api.post("/auth/mfa/verify", null, Map.of("challengeId", accepted.data().path("challengeId").asString(),
                "recoveryCode", recoveryCodes.get(2)));
        assertThat(done.data().path("session").path("organisation").path("name").asString()).isEqualTo("Otu Farms");
        assertThat(done.data().path("session").path("membership").path("role").asString()).isEqualTo("AUDITOR");
    }

    @Test
    @Order(7)
    void removingTheLastFactorTurnsTwoFactorOff() {
        String challenge = login("mensah@example.test");
        String token = api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "recoveryCode", recoveryCodes.get(3)))
                .data().path("accessToken").asString();
        assertThat(api.send("DELETE", "/me/mfa/" + factorId, token, Map.of("code", "000000"), null).error()).isEqualTo("CODE_INVALID");
        Response removed = api.send("DELETE", "/me/mfa/" + factorId, token, Map.of("code", code(1)), null);
        assertThat(removed.status()).isEqualTo(200);
        assertThat(removed.data().path("enabled").asBoolean()).isFalse();

        Response direct = api.post("/auth/login", null, Map.of("email", "mensah@example.test", "password", PASSWORD));
        assertThat(direct.data().path("accessToken").asString()).isNotBlank();
        assertThat(direct.data().has("mfaRequired")).isFalse();
    }

    @Test
    @Order(8)
    void wrongCodesAcrossChallengesLockTheAccount() {
        String token = api.post("/auth/signup", null, signup("Lock Ltd", "locky@example.test")).data().path("accessToken").asString();
        String lockSecret = api.post("/me/mfa/totp/setup", token, null).data().path("secret").asString();
        List<String> codes = api.post("/me/mfa/totp/confirm", token, Map.of("code", Totp.code(lockSecret, step(0)))).data()
                .path("recoveryCodes").valueStream().map(JsonNode::asString).toList();
        // turning 2FA on revoked the refresh tokens of earlier sessions; this access token lives out its 15 minutes
        assertThat(api.get("/me/mfa", token).status()).isEqualTo(200);

        // a recovery code also proves the person (lost phone): new codes replace the old
        String signedIn = api.post("/auth/mfa/verify", null, Map.of("challengeId", login("locky@example.test"),
                "recoveryCode", codes.getFirst())).data().path("accessToken").asString();
        List<String> fresh = api.post("/me/mfa/recovery-codes", signedIn, Map.of("code", codes.get(1))).data()
                .path("recoveryCodes").valueStream().map(JsonNode::asString).toList();
        assertThat(fresh).hasSize(10).doesNotContainAnyElementsOf(codes);

        // a known password gives 10 guesses at the second factor in all, not 5 per challenge
        for (int round = 0; round < 2; round++) {
            String challenge = login("locky@example.test");
            for (int i = 0; i < 5; i++) {
                api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", "123456"));
            }
        }
        Response locked = api.post("/auth/login", null, Map.of("email", "locky@example.test", "password", PASSWORD));
        assertThat(locked.status()).isEqualTo(429);
        assertThat(locked.raw().headers().firstValue("Retry-After")).isPresent();
    }

    @Test
    @Order(9)
    void anAuthenticatorStoredUnderAnotherKeyIsAClearErrorNotA500() {
        Map<String, Object> body = new HashMap<>(Map.of("idToken", IDP.google("g-garbled", "garbled@example.test"),
                "organisationName", "Garbled Ltd", "regionCode", "GA"));
        String token = api.post("/auth/google", null, body).data().path("auth").path("accessToken").asString();
        String gSecret = api.post("/me/mfa/totp/setup", token, null).data().path("secret").asString();
        List<String> codes = new java.util.ArrayList<>();
        api.post("/me/mfa/totp/confirm", token, Map.of("code", Totp.code(gSecret, step(0)))).data().path("recoveryCodes")
                .forEach(c -> codes.add(c.asString()));
        // as if the server restarted with another key: the stored secret no longer decrypts
        TestDatabases.exec(dbUrl, "UPDATE mfa_factor SET secret_encrypted = decode('01' || repeat('00', 40), 'hex')"
                + " WHERE user_id = (SELECT id FROM app_user WHERE email = 'garbled@example.test')");
        Response first = api.post("/auth/google", null, Map.of("idToken", IDP.google("g-garbled", "garbled@example.test")));
        String challenge = first.data().path("auth").path("challengeId").asString();
        Response refused = api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "code", Totp.code(gSecret, step(1))));
        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.error()).isEqualTo("AUTHENTICATOR_UNREADABLE");
        // a recovery code still signs in
        assertThat(api.post("/auth/mfa/verify", null, Map.of("challengeId", challenge, "recoveryCode", codes.getFirst())).status()).isEqualTo(200);
    }

    private String login(String email) {
        Response r = api.post("/auth/login", null, Map.of("email", email, "password", PASSWORD));
        assertThat(r.data().path("mfaRequired").asBoolean()).isTrue();
        return r.data().path("challengeId").asString();
    }

    /** The authenticator code {@code offset} steps from now (each may be used once, and only newer than the last). */
    private String code(int offset) {
        return Totp.code(secret, step(offset));
    }

    private static long step(int offset) {
        return Totp.step(Instant.now()) + offset;
    }

    private static Map<String, Object> signup(String organisation, String email) {
        Map<String, Object> m = new HashMap<>();
        m.put("organisationName", organisation);
        m.put("regionCode", "GA");
        m.put("email", email);
        m.put("password", PASSWORD);
        return m;
    }
}
