package fr.gouv.tchap.quarkus.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import fr.gouv.tchap.matrix.auth.CredentialStore;
import fr.gouv.tchap.matrix.core.auth.InMemoryCredentialStore;
import fr.gouv.tchap.quarkus.config.TchapConfig.AuthConfig.Mode;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Fermeture de la session à l'arrêt, avec l'état du chiffrement conservé. */
class TchapLifecycleLogoutTest {

	private final CredentialStore memory = new InMemoryCredentialStore();
	private final CredentialStore other = mock(CredentialStore.class);

	@Test
	void keptCryptoState_meansNoLogoutByDefault_evenWithAMemoryCredentialStore() {
		assertFalse(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.empty(), memory, true));
	}

	@Test
	void withoutKeptCryptoState_theUsualDefaultsApply() {
		assertTrue(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.empty(), memory, false));
		assertFalse(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.empty(), other, false));
		assertTrue(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.empty(), memory));
	}

	@Test
	void explicitSettingWins() {
		assertTrue(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.of(true), other, true));
		assertFalse(TchapLifecycle.shouldLogout(Mode.PASSWORD, Optional.of(false), memory, false));
	}

	@Test
	void tokenMode_neverLogsOut() {
		assertFalse(TchapLifecycle.shouldLogout(Mode.TOKEN, Optional.of(true), memory, false));
	}
}
