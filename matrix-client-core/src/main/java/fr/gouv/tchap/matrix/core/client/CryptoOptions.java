package fr.gouv.tchap.matrix.core.client;

import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import java.util.Objects;

/**
 * Active le chiffrement de bout en bout du client.
 *
 * @param service
 *            implémentation fournie par l'application (jamais fermée par le
 *            client), ou {@code null} pour prendre celle du classpath (fermée
 *            par le client)
 * @param implementation
 *            nom ({@link CryptoService#name()}) à choisir parmi celles du
 *            classpath, ou {@code null} pour la première disponible ; sans
 *            effet si {@code service} est fourni
 * @param store
 *            persistance de l'état du chiffrement
 * @param storeKey
 *            clé de chiffrement des secrets au repos (32 octets), ou
 *            {@code null} tant que le store n'est pas persistant
 */
public record CryptoOptions(CryptoService service, String implementation, CryptoStateStore store, byte[] storeKey) {

	public CryptoOptions {
		Objects.requireNonNull(store, "store is required");
		storeKey = storeKey == null ? null : storeKey.clone();
	}

	/** Copie défensive. */
	@Override
	public byte[] storeKey() {
		return storeKey == null ? null : storeKey.clone();
	}

	/** Ne montre jamais la clé. */
	@Override
	public String toString() {
		return "CryptoOptions[service=" + (service == null ? "classpath" : service.name()) + ", implementation="
				+ implementation + ", storeKey=" + (storeKey == null ? "none" : "***") + "]";
	}
}
