package org.earnlumens.mediastore.application.auth;

import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService.Outcome;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService.Rotation;
import org.earnlumens.mediastore.domain.auth.model.RefreshTokenFamily;
import org.earnlumens.mediastore.domain.auth.repository.RefreshTokenFamilyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RefreshTokenRotationServiceTest {

    private static final String T = "acme";
    private static final String U = "oauth-1";
    private static final String FID = "fam-1";
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant EXP = NOW.plusSeconds(86_400);

    private RefreshTokenFamilyRepository repository;
    private RefreshTokenRotationService service;

    @BeforeEach
    void setUp() {
        repository = mock(RefreshTokenFamilyRepository.class);
        service = new RefreshTokenRotationService(repository, true, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static RefreshTokenFamily family(String current, String previous, Instant rotatedAt, boolean revoked) {
        return new RefreshTokenFamily(FID, T, U, current, previous, rotatedAt, revoked, null, NOW, EXP);
    }

    @Test
    void startFamily_persistsFreshIdsWithAbsoluteExpiry() {
        RefreshTokenRotationService.FamilyIds ids = service.startFamily(T, U, EXP);

        verify(repository).insert(T, U, ids.familyId(), ids.jti(), NOW, EXP);
        assertThat(ids.familyId()).isNotBlank().isNotEqualTo(ids.jti());
    }

    @Test
    void rotate_casWins_rotated() {
        when(repository.compareAndRotate(eq(FID), eq(T), eq(U), eq("j1"), anyString(), eq(NOW))).thenReturn(true);

        Rotation r = service.rotate(T, U, FID, "j1", "raw", EXP);

        assertThat(r.outcome()).isEqualTo(Outcome.ROTATED);
        assertThat(r.familyId()).isEqualTo(FID);
        assertThat(r.jti()).isNotBlank().isNotEqualTo("j1");
        verify(repository, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void rotate_previousJtiInsideGrace_grace_noRevoke() {
        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j2", "j1", NOW.minusSeconds(3), false)));

        Rotation r = service.rotate(T, U, FID, "j1", "raw", EXP);

        assertThat(r.outcome()).isEqualTo(Outcome.GRACE);
        verify(repository, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void rotate_previousJtiAfterGrace_reuse_revokesFamily() {
        when(repository.findById(T, FID)).thenReturn(Optional.of(
                family("j2", "j1", NOW.minus(RefreshTokenRotationService.REUSE_GRACE).minusSeconds(1), false)));

        Rotation r = service.rotate(T, U, FID, "j1", "raw", EXP);

        assertThat(r.outcome()).isEqualTo(Outcome.REUSE_DETECTED);
        verify(repository).revoke(FID, T, U, "reuse", NOW);
    }

    @Test
    void rotate_olderThanPreviousJti_reuse_evenInsideGrace() {
        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j3", "j2", NOW, false)));

        assertThat(service.rotate(T, U, FID, "j1", "raw", EXP).outcome()).isEqualTo(Outcome.REUSE_DETECTED);
        verify(repository).revoke(FID, T, U, "reuse", NOW);
    }

    @Test
    void rotate_revokedFamily_rejected() {
        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j2", "j1", NOW, true)));

        assertThat(service.rotate(T, U, FID, "j1", "raw", EXP).outcome()).isEqualTo(Outcome.REJECTED);
        verify(repository, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void rotate_unknownFamily_rejected() {
        when(repository.findById(T, FID)).thenReturn(Optional.empty());

        assertThat(service.rotate(T, U, FID, "j1", "raw", EXP).outcome()).isEqualTo(Outcome.REJECTED);
    }

    @Test
    void rotate_familyOfOtherTenant_rejectedWithoutRevoking() {
        // Defence in depth: even if the tenant-scoped lookup returned it, ownership is re-checked.
        when(repository.findById("bob", FID)).thenReturn(Optional.of(family("j2", "j1", NOW.minusSeconds(60), false)));

        assertThat(service.rotate("bob", U, FID, "j1", "raw", EXP).outcome()).isEqualTo(Outcome.REJECTED);
        verify(repository, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void rotate_fidWithoutJti_rejected() {
        assertThat(service.rotate(T, U, FID, null, "raw", EXP).outcome()).isEqualTo(Outcome.REJECTED);
        verifyNoInteractions(repository);
    }

    @Test
    void rotate_legacyToken_adoptedIntoHashKeyedFamily() {
        String legacyId = RefreshTokenRotationService.legacyFamilyId("legacy.raw.token");
        when(repository.compareAndRotate(eq(legacyId), eq(T), eq(U), eq("legacy"), anyString(), eq(NOW))).thenReturn(true);

        Rotation r = service.rotate(T, U, null, null, "legacy.raw.token", EXP);

        assertThat(r.outcome()).isEqualTo(Outcome.ROTATED);
        assertThat(r.familyId()).isEqualTo(legacyId).startsWith("legacy-").doesNotContain("legacy.raw.token");
        verify(repository).insertIfAbsent(T, U, legacyId, "legacy", NOW, EXP);
    }

    @Test
    void isUsable_currentOrPreviousInGrace_only() {
        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j2", "j1", NOW.minusSeconds(2), false)));
        assertThat(service.isUsable(T, U, FID, "j2", "raw")).isTrue();
        assertThat(service.isUsable(T, U, FID, "j1", "raw")).isTrue();
        assertThat(service.isUsable(T, U, FID, "j0", "raw")).isFalse();
        assertThat(service.isUsable("bob", U, FID, "j2", "raw")).isFalse();

        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j2", "j1", NOW.minusSeconds(60), false)));
        assertThat(service.isUsable(T, U, FID, "j1", "raw")).isFalse();

        when(repository.findById(T, FID)).thenReturn(Optional.of(family("j2", "j1", NOW, true)));
        assertThat(service.isUsable(T, U, FID, "j2", "raw")).isFalse();
        verify(repository, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void isUsable_legacyNeverRotated_true_unknownFamily_false() {
        when(repository.findById(anyString(), anyString())).thenReturn(Optional.empty());

        assertThat(service.isUsable(T, U, null, null, "legacy.raw.token")).isTrue();
        assertThat(service.isUsable(T, U, FID, "j1", "raw")).isFalse();
    }

    @Test
    void revoke_legacy_materialisesFamilyThenRevokes() {
        String legacyId = RefreshTokenRotationService.legacyFamilyId("legacy.raw.token");

        service.revoke(T, U, null, "legacy.raw.token", EXP);

        verify(repository).insertIfAbsent(T, U, legacyId, "legacy", NOW, EXP);
        verify(repository).revoke(legacyId, T, U, "logout", NOW);
    }
}
