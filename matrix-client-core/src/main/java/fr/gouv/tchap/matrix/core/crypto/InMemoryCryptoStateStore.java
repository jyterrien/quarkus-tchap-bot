package fr.gouv.tchap.matrix.core.crypto;

import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * État du chiffrement en mémoire : perdu à l'arrêt. À réserver aux sessions
 * éphémères (nouvel appareil à chaque démarrage) ; avec un appareil conservé,
 * une identité neuve ne correspondrait plus aux clés publiées sur le serveur.
 * Les valeurs sont copiées à l'entrée et à la sortie.
 */
public class InMemoryCryptoStateStore implements CryptoStateStore {

	private final Map<String, byte[]> entries = new ConcurrentHashMap<>();

	@Override
	public Optional<byte[]> get(String key) {
		byte[] value = entries.get(Objects.requireNonNull(key, "key is required"));
		return value == null ? Optional.empty() : Optional.of(value.clone());
	}

	@Override
	public void put(String key, byte[] value) {
		entries.put(Objects.requireNonNull(key, "key is required"),
				Objects.requireNonNull(value, "value is required").clone());
	}

	@Override
	public void delete(String key) {
		entries.remove(Objects.requireNonNull(key, "key is required"));
	}

	@Override
	public List<String> keys(String prefix) {
		Objects.requireNonNull(prefix, "prefix is required");
		return entries.keySet().stream().filter(k -> k.startsWith(prefix)).toList();
	}
}
