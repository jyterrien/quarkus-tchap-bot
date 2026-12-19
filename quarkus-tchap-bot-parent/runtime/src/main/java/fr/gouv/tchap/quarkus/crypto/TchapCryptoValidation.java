package fr.gouv.tchap.quarkus.crypto;

import fr.gouv.tchap.quarkus.config.TchapConfig;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.jboss.logging.Logger;

/**
 * Cohérence de la configuration du chiffrement, vérifiée au démarrage : une
 * erreur ici évite de perdre l'identité de l'appareil, ou de démarrer un bot
 * qui ne recevrait jamais les clés. Sans dépendance à CDI : testable sans
 * démarrer Quarkus.
 */
public final class TchapCryptoValidation {

	/** Taille de la clé de chiffrement des secrets au repos. */
	public static final int STORE_KEY_BYTES = 32;

	private static final Logger LOG = Logger.getLogger(TchapCryptoValidation.class);

	private static final String KEY_FORMAT = "quarkus.tchap.crypto.store-key must be " + STORE_KEY_BYTES
			+ " bytes encoded in base64 (for example: openssl rand -base64 " + STORE_KEY_BYTES + ")";

	private TchapCryptoValidation() {
	}

	/**
	 * Sans effet si le chiffrement est désactivé.
	 *
	 * @throws IllegalStateException
	 *             avec toutes les erreurs de configuration
	 */
	public static void validate(TchapConfig config) {
		List<String> problems = problems(config);
		if (!problems.isEmpty()) {
			throw new IllegalStateException(
					"Invalid end-to-end encryption configuration:\n - " + String.join("\n - ", problems));
		}
		for (String warning : warnings(config)) {
			LOG.warn(warning);
		}
	}

	/** Erreurs de configuration ; vide si le chiffrement est désactivé. */
	static List<String> problems(TchapConfig config) {
		List<String> problems = new ArrayList<>();
		TchapConfig.CryptoConfig crypto = config.crypto();
		if (!crypto.enabled()) {
			return problems;
		}
		if (!config.sync().enabled()) {
			problems.add("quarkus.tchap.crypto.enabled requires quarkus.tchap.sync.enabled=true: "
					+ "without /sync, room keys and device lists are never received");
		}
		boolean file = crypto.store() == TchapConfig.CryptoConfig.StoreType.FILE;
		if (file && crypto.storeKey().isEmpty()) {
			problems.add("quarkus.tchap.crypto.store-key is required when quarkus.tchap.crypto.store=file ("
					+ STORE_KEY_BYTES + " random bytes, base64)");
		}
		if (crypto.storeKey().isPresent()) {
			try {
				decode(crypto.storeKey().get());
			} catch (IllegalStateException e) {
				problems.add(e.getMessage());
			}
		}
		if (!file && !isNewDeviceAtEachStart(config)) {
			problems.add("quarkus.tchap.crypto.store=memory loses the device identity at shutdown, so it needs a new "
					+ "device at each start (quarkus.tchap.auth.mode=password with quarkus.tchap.auth.store=memory): "
					+ "with a kept device, a new identity would not match the keys already published");
		}
		if (file && config.auth().logoutOnShutdown().orElse(false)) {
			problems.add("quarkus.tchap.auth.logout-on-shutdown=true deletes the device at shutdown, while "
					+ "quarkus.tchap.crypto.store=file keeps keys bound to it");
		}
		return problems;
	}

	/**
	 * Configurations suspectes mais peut-être voulues : une application peut
	 * fournir son propre magasin d'identifiants, que la configuration ne montre
	 * pas.
	 */
	static List<String> warnings(TchapConfig config) {
		List<String> warnings = new ArrayList<>();
		TchapConfig.CryptoConfig crypto = config.crypto();
		if (crypto.enabled() && crypto.store() == TchapConfig.CryptoConfig.StoreType.FILE
				&& isNewDeviceAtEachStart(config)) {
			warnings.add(
					"The encryption state is kept (quarkus.tchap.crypto.store=file) but the bot logs in with a new "
							+ "device at each start (auth.mode=password, auth.store=memory): the kept keys belong to a "
							+ "previous device. Use quarkus.tchap.auth.store=file, or provide your own CredentialStore.");
		}
		if (crypto.enabled() && config.sync().store() == TchapConfig.SyncConfig.StoreType.MEMORY) {
			warnings.add("quarkus.tchap.sync.store=memory: the sync token is lost at each restart while the encryption "
					+ "state is kept, so the bot restarts from a full sync and may miss device changes that happened "
					+ "while it was stopped. Use quarkus.tchap.sync.store=file with the encryption.");
		}
		return warnings;
	}

	private static boolean isNewDeviceAtEachStart(TchapConfig config) {
		return config.auth().mode() == TchapConfig.AuthConfig.Mode.PASSWORD
				&& config.auth().store() == TchapConfig.AuthConfig.StoreType.MEMORY;
	}

	/**
	 * La clé configurée, décodée ; {@code null} si elle n'est pas configurée.
	 *
	 * @throws IllegalStateException
	 *             si elle n'est pas du bon format (sans jamais la reproduire)
	 */
	public static byte[] decodeKey(TchapConfig config) {
		return config.crypto().storeKey().map(TchapCryptoValidation::decode).orElse(null);
	}

	private static byte[] decode(String text) {
		String trimmed = text.trim();
		byte[] key;
		try {
			key = Base64.getDecoder().decode(trimmed);
		} catch (IllegalArgumentException e) {
			try {
				key = Base64.getUrlDecoder().decode(trimmed);
			} catch (IllegalArgumentException e2) {
				throw new IllegalStateException(KEY_FORMAT);
			}
		}
		if (key.length != STORE_KEY_BYTES) {
			Arrays.fill(key, (byte) 0);
			throw new IllegalStateException(KEY_FORMAT);
		}
		return key;
	}
}
