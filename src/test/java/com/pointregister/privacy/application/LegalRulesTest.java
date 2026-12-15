package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.privacy.application.LegalRules.Accepted;
import com.pointregister.privacy.application.LegalRules.Doc;
import com.pointregister.privacy.application.LegalRules.DocType;
import com.pointregister.privacy.application.LegalRules.Given;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LegalRulesTest {
    static final LocalDate TODAY = LocalDate.of(2027, 3, 1);
    static final UUID ORG = UUID.randomUUID();

    static Doc doc(DocType t, String version, LocalDate effective, boolean requires) {
        return new Doc(t, version, effective, requires, "", OffsetDateTime.of(effective.minusDays(31).atStartOfDay(), ZoneOffset.UTC));
    }

    final Doc draftTerms = doc(DocType.TERMS, "0.1-draft", LocalDate.of(2026, 12, 14), false);
    final Doc terms = doc(DocType.TERMS, "2027-02-01", LocalDate.of(2027, 2, 1), true);
    final Doc nextTerms = doc(DocType.TERMS, "2027-04-01", LocalDate.of(2027, 4, 1), true);
    final Doc privacy = doc(DocType.PRIVACY, "2027-01-10", LocalDate.of(2027, 1, 10), false);
    final Doc dpa = doc(DocType.DPA, "2027-02-01", LocalDate.of(2027, 2, 1), true);
    final List<Doc> published = List.of(draftTerms, terms, nextTerms, privacy, dpa);

    @Test
    void currentIsTheNewestInEffectAndUpcomingIsNotYet() {
        assertThat(LegalRules.current(published, DocType.TERMS, TODAY)).contains(terms);
        assertThat(LegalRules.current(published, DocType.COOKIES, TODAY)).isEmpty();
        assertThat(LegalRules.upcoming(published, TODAY)).containsExactly(nextTerms);
        assertThat(LegalRules.required(published, DocType.PRIVACY, TODAY)).isEmpty();
    }

    @Test
    void aMemberOwesTheTermsForThemselves() {
        var needs = LegalRules.outstanding(published, TODAY, List.of(), List.of(), false);
        assertThat(needs).extracting(n -> n.doc().type(), LegalRules.Need::forOrganisation)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(DocType.TERMS, false));
    }

    @Test
    void anOwnerOwesTheTermsForTheOrganisationAndNeverTheDpaOnItsOwn() {
        // a withdrawn type's version marked "requires acceptance" is never asked for
        var needs = LegalRules.outstanding(published, TODAY, List.of(), List.of(), true);
        assertThat(needs).extracting(n -> n.doc().type(), LegalRules.Need::forOrganisation).containsExactly(
                org.assertj.core.groups.Tuple.tuple(DocType.TERMS, true));
    }

    @Test
    void ownersHearOfEveryComingVersion() {
        var dpaChange = doc(DocType.DPA, "2027-05-01", LocalDate.of(2027, 5, 1), false);
        var withDpa = new java.util.ArrayList<>(published);
        withDpa.add(dpaChange);
        assertThat(LegalRules.coming(withDpa, TODAY)).containsExactly(nextTerms, dpaChange);
        assertThat(LegalRules.upcoming(withDpa, TODAY)).containsExactly(nextTerms);
    }

    @Test
    void acceptingTheRequiredOrANewerVersionCovers() {
        var mine = List.of(new Accepted(DocType.TERMS, "2027-04-01", null));
        assertThat(LegalRules.outstanding(published, TODAY, mine, List.of(), false)).isEmpty();
        var old = List.of(new Accepted(DocType.TERMS, "0.1-draft", null));
        assertThat(LegalRules.outstanding(published, TODAY, old, List.of(), false)).hasSize(1);
        var forOrg = List.of(new Accepted(DocType.TERMS, "2027-02-01", ORG), new Accepted(DocType.DPA, "2027-02-01", ORG));
        // another owner accepted for the organisation: this owner still owes the terms for themselves
        assertThat(LegalRules.outstanding(published, TODAY, List.of(), forOrg, true)).extracting(n -> n.doc().type(), LegalRules.Need::forOrganisation)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(DocType.TERMS, false));
    }

    @Test
    void signUpMustSendEachCurrentVersion() {
        var all = List.of(new Given("terms", "2027-02-01"), new Given("privacy", "2027-01-10"));
        // only the terms are asked for: a client still sending the withdrawn privacy policy or dpa has them ignored
        assertThat(LegalRules.checkGiven(published, TODAY, all, LegalRules.AT_SIGNUP)).containsOnlyKeys(DocType.TERMS);
        var withDpa = List.of(new Given("terms", "2027-02-01"), new Given("privacy", "2027-01-10"), new Given("dpa", "2027-02-01"));
        assertThat(LegalRules.checkGiven(published, TODAY, withDpa, LegalRules.AT_SIGNUP)).containsOnlyKeys(DocType.TERMS);

        assertThatThrownBy(() -> LegalRules.checkGiven(published, TODAY, all.subList(1, 2), LegalRules.AT_SIGNUP))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("TERMS_NOT_ACCEPTED"));
        assertThatThrownBy(() -> LegalRules.checkGiven(published, TODAY, null, LegalRules.AT_SIGNUP))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("TERMS_NOT_ACCEPTED"));
        var stale = List.of(new Given("terms", "0.1-draft"), new Given("privacy", "2027-01-10"));
        assertThatThrownBy(() -> LegalRules.checkGiven(published, TODAY, stale, LegalRules.AT_SIGNUP))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("TERMS_VERSION_STALE"));
        var unknown = List.of(new Given("terms", "1999-01-01"), new Given("privacy", "2027-01-10"));
        assertThatThrownBy(() -> LegalRules.checkGiven(published, TODAY, unknown, LegalRules.AT_SIGNUP))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("TERMS_VERSION_STALE"));
    }

    @Test
    void joiningAsksOnlyForTheTerms() {
        var given = List.of(new Given("TERMS", "2027-02-01"), new Given("privacy", "2027-01-10"));
        assertThat(LegalRules.checkGiven(published, TODAY, given, LegalRules.AT_JOINING)).containsOnlyKeys(DocType.TERMS);
        assertThat(LegalRules.hasAccepted(published, TODAY, List.of(new Accepted(DocType.TERMS, "2027-02-01", null)),
                LegalRules.AT_JOINING)).isTrue();
        assertThat(LegalRules.hasAccepted(published, TODAY, List.of(new Accepted(DocType.PRIVACY, "2027-01-10", null)),
                LegalRules.AT_JOINING)).isFalse();
    }

    @Test
    void onlyTheTermsAreStillInUse() {
        assertThat(DocType.parseInUse("terms")).isEqualTo(DocType.TERMS);
        for (String withdrawn : List.of("privacy", "cookies", "dpa")) {
            assertThat(DocType.parse(withdrawn).inUse()).isFalse();
            assertThatThrownBy(() -> DocType.parseInUse(withdrawn))
                    .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("LEGAL_DOCUMENT_NOT_FOUND"));
        }
    }

    @Test
    void anUnknownTypeIsNotFound() {
        assertThatThrownBy(() -> DocType.parse("eula"))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("LEGAL_DOCUMENT_NOT_FOUND"));
        assertThat(DocType.parse("dpa")).isEqualTo(DocType.DPA);
    }

    @Test
    void draftsLeaveThePublicListOnceAFinalVersionIsOut() {
        Doc draft2 = doc(DocType.TERMS, "0.3-draft", LocalDate.of(2026, 12, 14), false);
        assertThat(LegalRules.listed(List.of(draftTerms, draft2, privacy), DocType.TERMS)).containsExactlyInAnyOrder(draftTerms, draft2);
        Doc first = doc(DocType.TERMS, "1.0", LocalDate.of(2026, 12, 14), false);
        assertThat(LegalRules.listed(List.of(draftTerms, draft2, first, privacy), DocType.TERMS)).containsExactly(first);
        assertThat(LegalRules.isDraft("0.3-DRAFT")).isTrue();
        assertThat(LegalRules.isDraft("1.0")).isFalse();
    }
}
