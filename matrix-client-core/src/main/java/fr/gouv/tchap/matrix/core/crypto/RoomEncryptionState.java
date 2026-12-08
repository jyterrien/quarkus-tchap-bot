package fr.gouv.tchap.matrix.core.crypto;

import fr.gouv.tchap.matrix.client.MatrixRequestExecutor;
import fr.gouv.tchap.matrix.exception.MatrixServerException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Un salon est-il chiffré ? Répond par {@code GET .../state/m.room.encryption}.
 *
 * <p>
 * Un salon chiffré le reste : ce résultat est gardé définitivement. Le
 * contraire est gardé {@link #NOT_ENCRYPTED_TTL} seulement, et le client
 * signale par {@link #markEncrypted} chaque événement {@code m.room.encryption}
 * vu dans la synchronisation : la fenêtre pendant laquelle un message partirait
 * en clair dans un salon devenu chiffré est donc de l'ordre de la latence de
 * synchronisation.
 *
 * <p>
 * En cas de doute (erreur réseau ou serveur autre que « introuvable »), la
 * réponse est un échec, jamais « non chiffré » : l'appelant n'envoie rien
 * plutôt que d'envoyer en clair.
 */
public class RoomEncryptionState {

	static final Duration NOT_ENCRYPTED_TTL = Duration.ofSeconds(60);

	private final MatrixRequestExecutor requests;
	private final Supplier<Instant> clock;
	private final Set<String> encrypted = ConcurrentHashMap.newKeySet();
	private final Map<String, Instant> notEncryptedUntil = new ConcurrentHashMap<>();

	public RoomEncryptionState(MatrixRequestExecutor requests) {
		this(requests, Instant::now);
	}

	RoomEncryptionState(MatrixRequestExecutor requests, Supplier<Instant> clock) {
		this.requests = requests;
		this.clock = clock;
	}

	public CompletionStage<Boolean> isEncrypted(String roomId) {
		if (encrypted.contains(roomId)) {
			return CompletableFuture.completedFuture(true);
		}
		Instant until = notEncryptedUntil.get(roomId);
		if (until != null && clock.get().isBefore(until)) {
			return CompletableFuture.completedFuture(false);
		}
		String path = "/_matrix/client/v3/rooms/" + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
				+ "/state/m.room.encryption";
		return requests.request("GET", path, null).handle((body, error) -> {
			if (error == null) {
				markEncrypted(roomId);
				return true;
			}
			Throwable cause = error;
			while (cause instanceof CompletionException && cause.getCause() != null) {
				cause = cause.getCause();
			}
			if (cause instanceof MatrixServerException server && server.statusCode() == 404) {
				notEncryptedUntil.put(roomId, clock.get().plus(NOT_ENCRYPTED_TTL));
				return false;
			}
			throw new CompletionException(cause);
		});
	}

	/** Le salon est chiffré (événement vu dans la synchronisation). Définitif. */
	public void markEncrypted(String roomId) {
		encrypted.add(roomId);
		notEncryptedUntil.remove(roomId);
	}
}
