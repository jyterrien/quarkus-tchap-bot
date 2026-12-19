package fr.gouv.tchap.quarkus.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import fr.gouv.tchap.quarkus.config.TchapConfig;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TchapCryptoValidationTest {

	private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

	/** Configuration cohérente : jeton, état sur fichier avec clé. */
	private static final class Setup {
		boolean enabled = true;
		boolean sync = true;
		TchapConfig.CryptoConfig.StoreType cryptoStore = TchapConfig.CryptoConfig.StoreType.FILE;
		Optional<String> key = Optional.of(KEY);
		TchapConfig.AuthConfig.Mode mode = TchapConfig.AuthConfig.Mode.TOKEN;
		TchapConfig.AuthConfig.StoreType authStore = TchapConfig.AuthConfig.StoreType.MEMORY;
		Optional<Boolean> logout = Optional.empty();
		TchapConfig.SyncConfig.StoreType syncStore = TchapConfig.SyncConfig.StoreType.FILE;

		TchapConfig build() {
			TchapConfig config = mock(TchapConfig.class);
			TchapConfig.CryptoConfig crypto = mock(TchapConfig.CryptoConfig.class);
			TchapConfig.SyncConfig syncConfig = mock(TchapConfig.SyncConfig.class);
			TchapConfig.AuthConfig auth = mock(TchapConfig.AuthConfig.class);
			when(config.crypto()).thenReturn(crypto);
			when(config.sync()).thenReturn(syncConfig);
			when(config.auth()).thenReturn(auth);
			when(crypto.enabled()).thenReturn(enabled);
			when(crypto.store()).thenReturn(cryptoStore);
			when(crypto.storeKey()).thenReturn(key);
			when(syncConfig.enabled()).thenReturn(sync);
			when(syncConfig.store()).thenReturn(syncStore);
			when(auth.mode()).thenReturn(mode);
			when(auth.store()).thenReturn(authStore);
			when(auth.logoutOnShutdown()).thenReturn(logout);
			return config;
		}
	}

	private static List<String> problems(Setup setup) {
		return TchapCryptoValidation.problems(setup.build());
	}

	@Test
	void coherentConfiguration_hasNoProblem() {
		assertEquals(List.of(), problems(new Setup()));
		assertDoesNotThrow(() -> TchapCryptoValidation.validate(new Setup().build()));
	}

	@Test
	void disabled_isNeverChecked() {
		Setup setup = new Setup();
		setup.enabled = false;
		setup.sync = false;
		setup.key = Optional.empty();

		assertEquals(List.of(), problems(setup));
		assertDoesNotThrow(() -> TchapCryptoValidation.validate(setup.build()));
	}

	@Test
	void withoutSync_isRefused() {
		Setup setup = new Setup();
		setup.sync = false;

		assertEquals(1, problems(setup).size());
		assertTrue(problems(setup).get(0).contains("sync.enabled"));
	}

	@Test
	void fileStoreWithoutKey_isRefused() {
		Setup setup = new Setup();
		setup.key = Optional.empty();

		assertTrue(problems(setup).get(0).contains("store-key is required"));
	}

	@Test
	void malformedKey_isRefused_withoutShowingIt() {
		for (String bad : List.of("not base64 !!", Base64.getEncoder().encodeToString(new byte[16]),
				Base64.getEncoder().encodeToString(new byte[33]), "")) {
			Setup setup = new Setup();
			setup.key = Optional.of(bad);

			List<String> problems = problems(setup);

			assertEquals(1, problems.size(), bad);
			assertTrue(problems.get(0).contains("32 bytes"));
			if (!bad.isEmpty()) {
				assertFalse(problems.get(0).contains(bad));
			}
			IllegalStateException e = assertThrows(IllegalStateException.class,
					() -> TchapCryptoValidation.validate(setup.build()));
			if (!bad.isEmpty()) {
				assertFalse(e.getMessage().contains(bad));
			}
		}
	}

	@Test
	void key_isDecoded_inStandardOrUrlSafeBase64_andTrimmed() {
		byte[] raw = new byte[32];
		for (int i = 0; i < raw.length; i++) {
			raw[i] = (byte) (0xFB - i);
		}
		for (String encoded : List.of(Base64.getEncoder().encodeToString(raw),
				"  " + Base64.getUrlEncoder().encodeToString(raw) + "\n")) {
			Setup setup = new Setup();
			setup.key = Optional.of(encoded);

			assertArrayEquals(raw, TchapCryptoValidation.decodeKey(setup.build()), encoded);
		}
	}

	@Test
	void decodeKey_isNullWithoutKey() {
		Setup setup = new Setup();
		setup.key = Optional.empty();

		assertNull(TchapCryptoValidation.decodeKey(setup.build()));
	}

	@Test
	void memoryStore_isOnlyForANewDeviceAtEachStart() {
		Setup tokenMode = new Setup();
		tokenMode.cryptoStore = TchapConfig.CryptoConfig.StoreType.MEMORY;
		tokenMode.key = Optional.empty();
		assertEquals(1, problems(tokenMode).size());
		assertTrue(problems(tokenMode).get(0).contains("memory"));

		Setup keptDevice = new Setup();
		keptDevice.cryptoStore = TchapConfig.CryptoConfig.StoreType.MEMORY;
		keptDevice.key = Optional.empty();
		keptDevice.mode = TchapConfig.AuthConfig.Mode.PASSWORD;
		keptDevice.authStore = TchapConfig.AuthConfig.StoreType.FILE;
		assertEquals(1, problems(keptDevice).size());

		Setup ephemeral = new Setup();
		ephemeral.cryptoStore = TchapConfig.CryptoConfig.StoreType.MEMORY;
		ephemeral.key = Optional.empty();
		ephemeral.mode = TchapConfig.AuthConfig.Mode.PASSWORD;
		ephemeral.authStore = TchapConfig.AuthConfig.StoreType.MEMORY;
		assertEquals(List.of(), problems(ephemeral));
	}

	@Test
	void explicitLogoutWithKeptState_isRefused() {
		Setup setup = new Setup();
		setup.mode = TchapConfig.AuthConfig.Mode.PASSWORD;
		setup.authStore = TchapConfig.AuthConfig.StoreType.FILE;
		setup.logout = Optional.of(true);

		assertEquals(1, problems(setup).size());
		assertTrue(problems(setup).get(0).contains("logout-on-shutdown"));

		setup.logout = Optional.of(false);
		assertEquals(List.of(), problems(setup));
	}

	@Test
	void allProblemsAreReportedTogether() {
		Setup setup = new Setup();
		setup.sync = false;
		setup.key = Optional.empty();

		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> TchapCryptoValidation.validate(setup.build()));

		assertTrue(e.getMessage().contains("sync.enabled"));
		assertTrue(e.getMessage().contains("store-key"));
	}

	@Test
	void keptStateWithANewDeviceAtEachStart_isOnlyAWarning() {
		Setup setup = new Setup();
		setup.mode = TchapConfig.AuthConfig.Mode.PASSWORD;
		setup.authStore = TchapConfig.AuthConfig.StoreType.MEMORY;

		assertEquals(List.of(), problems(setup));
		assertEquals(1, TchapCryptoValidation.warnings(setup.build()).size());
		assertDoesNotThrow(() -> TchapCryptoValidation.validate(setup.build()));
		assertEquals(List.of(), TchapCryptoValidation.warnings(new Setup().build()));
	}

	@Test
	void memorySyncToken_withEncryption_isOnlyAWarning() {
		Setup setup = new Setup();
		setup.syncStore = TchapConfig.SyncConfig.StoreType.MEMORY;

		assertEquals(List.of(), problems(setup));
		List<String> warnings = TchapCryptoValidation.warnings(setup.build());
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).contains("sync.store"));
		assertDoesNotThrow(() -> TchapCryptoValidation.validate(setup.build()));

		setup.enabled = false;
		assertEquals(List.of(), TchapCryptoValidation.warnings(setup.build()));
	}
}
