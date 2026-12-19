package fr.gouv.tchap.matrix.core.client;

import static java.lang.System.Logger.Level.INFO;
import static java.lang.System.Logger.Level.WARNING;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import fr.gouv.tchap.matrix.auth.Session;
import fr.gouv.tchap.matrix.auth.TokenProvider;
import fr.gouv.tchap.matrix.client.ClientStatus;
import fr.gouv.tchap.matrix.client.MatrixClient;
import fr.gouv.tchap.matrix.core.auth.DefaultSession;
import fr.gouv.tchap.matrix.core.auth.StaticTokenProvider;
import fr.gouv.tchap.matrix.core.crypto.RoomEncryptionState;
import fr.gouv.tchap.matrix.core.media.DefaultMediaService;
import fr.gouv.tchap.matrix.core.message.DefaultMessageService;
import fr.gouv.tchap.matrix.core.message.UuidTransactionIdGenerator;
import fr.gouv.tchap.matrix.core.room.DefaultMatrixRoom;
import fr.gouv.tchap.matrix.core.room.DefaultRoomService;
import fr.gouv.tchap.matrix.core.sync.SyncEngine;
import fr.gouv.tchap.matrix.core.transport.MatrixHttpApi;
import fr.gouv.tchap.matrix.crypto.CryptoContext;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.media.MediaService;
import fr.gouv.tchap.matrix.message.MessageService;
import fr.gouv.tchap.matrix.room.MatrixRoom;
import fr.gouv.tchap.matrix.room.RoomService;
import fr.gouv.tchap.matrix.sync.SyncHealth;
import fr.gouv.tchap.matrix.sync.SyncTokenStore;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import java.util.Collection;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

public class DefaultMatrixClient implements MatrixClient {

	private static final System.Logger LOG = System.getLogger(DefaultMatrixClient.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final TokenProvider tokens;
	private final MatrixHttpApi api;
	private final AtomicReference<Session> session;
	private final MessageService messageService;
	private final MediaService mediaService;
	private final RoomService roomService;
	private final SyncEngine syncEngine;
	private final AtomicReference<ClientStatus> status = new AtomicReference<>(ClientStatus.NEW);

	/** Null sans chiffrement. */
	private final CryptoOptions cryptoOptions;
	private final CryptoService crypto;
	/** Vrai si le client a créé le service : c'est alors à lui de le fermer. */
	private final boolean cryptoOwned;
	/** Null sans chiffrement. */
	private final Function<String, CompletionStage<Boolean>> encryptionCheck;

	/** Options par défaut : voir {@link MatrixClientOptions#defaults()}. */
	public DefaultMatrixClient(HttpTransport transport, String accessToken, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer) {
		this(transport, accessToken, userId, tokenStore, eventConsumer, MatrixClientOptions.defaults());
	}

	public DefaultMatrixClient(HttpTransport transport, String accessToken, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer, MatrixClientOptions options) {
		this(transport, new StaticTokenProvider(accessToken), userId, tokenStore, eventConsumer, options,
				new DefaultSession(userId, null, accessToken));
	}

	/**
	 * Token géré par un {@link TokenProvider} (connexion par mot de passe,
	 * renouvellement). La session n'est connue qu'après {@link #verifySession()}.
	 */
	public DefaultMatrixClient(HttpTransport transport, TokenProvider tokens, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer, MatrixClientOptions options) {
		this(transport, tokens, userId, tokenStore, eventConsumer, options, new DefaultSession(userId, null, null));
	}

	/**
	 * Avec chiffrement de bout en bout. La session est vérifiée au démarrage
	 * (l'identité cryptographique est liée à l'appareil), puis le service est
	 * démarré avant la synchronisation.
	 *
	 * @throws IllegalStateException
	 *             si aucun service n'est fourni et qu'aucun n'est disponible sur le
	 *             classpath
	 */
	public DefaultMatrixClient(HttpTransport transport, TokenProvider tokens, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer, MatrixClientOptions options, CryptoOptions crypto) {
		this(transport, tokens, userId, tokenStore, eventConsumer, options, new DefaultSession(userId, null, null),
				crypto);
	}

	private DefaultMatrixClient(HttpTransport transport, TokenProvider tokens, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer, MatrixClientOptions options, Session initialSession) {
		this(transport, tokens, userId, tokenStore, eventConsumer, options, initialSession, null);
	}

	private DefaultMatrixClient(HttpTransport transport, TokenProvider tokens, String userId, SyncTokenStore tokenStore,
			Consumer<MatrixEvent> eventConsumer, MatrixClientOptions options, Session initialSession,
			CryptoOptions cryptoOptions) {
		this.tokens = tokens;
		this.api = new MatrixHttpApi(transport, tokens);
		RoomService rooms = new DefaultRoomService(api);
		this.session = new AtomicReference<>(initialSession);

		CryptoService cryptoService = null;
		boolean owned = false;
		RoomEncryptionState encryption = null;
		if (cryptoOptions != null) {
			if (cryptoOptions.service() != null) {
				cryptoService = cryptoOptions.service();
			} else {
				cryptoService = discoverCrypto(cryptoOptions.implementation());
				owned = true;
			}
			encryption = new RoomEncryptionState(api);
		}
		this.cryptoOptions = cryptoOptions;
		this.crypto = cryptoService;
		this.cryptoOwned = owned;

		this.messageService = new DefaultMessageService(api, new UuidTransactionIdGenerator(), encryption,
				cryptoService);
		this.mediaService = new DefaultMediaService(api);
		this.roomService = rooms;

		Consumer<String> inviteHandler = options.autoJoinInvites() ? roomId -> autoJoin(rooms, roomId) : null;
		// Un salon qui devient chiffré : le prochain envoi doit le savoir sans attendre
		RoomEncryptionState encryptionState = encryption;
		this.encryptionCheck = encryptionState == null ? null : encryptionState::isEncrypted;
		Consumer<MatrixEvent> consumer = encryptionState == null ? eventConsumer : ev -> {
			if ("m.room.encryption".equals(ev.type())) {
				encryptionState.markEncrypted(ev.roomId());
			}
			eventConsumer.accept(ev);
		};
		this.syncEngine = new SyncEngine(api, tokenStore, consumer, inviteHandler, options.initialLimit(),
				options.syncTimeoutMs());
		this.syncEngine.useCrypto(cryptoService);
		// Identifiants refusés : le client passe en FAILED (sondes de santé DOWN)
		this.syncEngine.onFatalError(cause -> status
				.updateAndGet(s -> s == ClientStatus.STOPPING || s == ClientStatus.STOPPED ? s : ClientStatus.FAILED));
	}

	/**
	 * Premier service disponible du classpath (ou celui qui porte ce nom). Les
	 * services écartés sont refermés.
	 */
	private static CryptoService discoverCrypto(String implementation) {
		for (ServiceLoader.Provider<CryptoService> provider : ServiceLoader.load(CryptoService.class).stream()
				.toList()) {
			CryptoService candidate;
			try {
				candidate = provider.get();
			} catch (ServiceConfigurationError | RuntimeException e) {
				LOG.log(WARNING, "Cannot load an encryption service: " + e.getMessage(), e);
				continue;
			}
			if (implementation != null && !implementation.equals(candidate.name())) {
				candidate.close();
				continue;
			}
			if (!candidate.isAvailable()) {
				LOG.log(WARNING, "Encryption service {0} is not available here: ignored", candidate.name());
				candidate.close();
				continue;
			}
			LOG.log(INFO, "Using encryption service {0}", candidate.name());
			return candidate;
		}
		throw new IllegalStateException("No available encryption service found on the classpath"
				+ (implementation == null ? "" : " with the name '" + implementation + "'"));
	}

	/**
	 * Charge ou crée l'identité de l'appareil. La session est vérifiée d'abord :
	 * l'identifiant d'appareil donné par le serveur est celui auquel l'identité est
	 * liée.
	 */
	private CompletionStage<Void> startCrypto() {
		return verifySession().thenCompose(verified -> {
			if (verified.deviceId() == null || verified.deviceId().isBlank()) {
				throw new MatrixException(
						"The homeserver returned no device_id: end-to-end encryption needs a session bound to a device");
			}
			return crypto.start(new CryptoContext(verified.userId(), verified.deviceId(), api, cryptoOptions.store(),
					cryptoOptions.storeKey()));
		}).whenComplete((v, ex) -> {
			if (ex != null) {
				LOG.log(WARNING, "Encryption service failed to start", ex);
				status.compareAndSet(ClientStatus.STARTING, ClientStatus.FAILED);
			}
		});
	}

	private void closeOwnedCrypto() {
		if (cryptoOwned) {
			try {
				crypto.close();
			} catch (RuntimeException e) {
				LOG.log(WARNING, "Error while closing the encryption service", e);
			}
		}
	}

	private static void autoJoin(RoomService rooms, String roomId) {
		LOG.log(INFO, "Auto-joining invited room {0}", roomId);
		rooms.join(roomId).whenComplete((v, ex) -> {
			if (ex != null) {
				LOG.log(WARNING, "Auto-join failed for room " + roomId, ex);
			}
		});
	}

	@Override
	public MatrixRoom room(String roomId) {
		return new DefaultMatrixRoom(roomId, messageService, mediaService, encryptionCheck);
	}

	@Override
	public void restrictToRooms(Collection<String> roomIds) {
		syncEngine.setRoomFilter(roomIds);
	}

	@Override
	public CompletionStage<Session> verifySession() {
		return api.whoami().thenCompose(json -> tokens.accessToken().thenApply(accessToken -> {
			JsonNode node;
			try {
				node = MAPPER.readTree(json);
			} catch (Exception e) {
				throw new MatrixException("Invalid whoami response: " + json, e);
			}
			String userId = node.path("user_id").asText(null);
			if (userId == null || userId.isBlank()) {
				throw new MatrixException("Missing user_id in whoami response: " + json);
			}
			Session verified = new DefaultSession(userId, node.path("device_id").asText(null), accessToken);
			session.set(verified);
			return verified;
		}));
	}

	@Override
	public CompletionStage<Void> start() {
		status.set(ClientStatus.STARTING);
		// compareAndSet : une panne définitive survenue pendant le démarrage ne doit
		// pas être écrasée
		// La boucle démarre à la suite d'étapes asynchrones, sur un thread qui n'a pas
		// le chargeur de classes de l'application : c'est celui de l'appelant qui
		// compte
		syncEngine.useContextClassLoader(Thread.currentThread().getContextClassLoader());
		CompletionStage<Void> ready = crypto == null ? CompletableFuture.completedFuture(null) : startCrypto();
		return ready.thenCompose(v -> syncEngine.start())
				.thenRun(() -> status.compareAndSet(ClientStatus.STARTING, ClientStatus.RUNNING));
	}

	@Override
	public CompletionStage<Void> logout() {
		return tokens.logout();
	}

	@Override
	public CompletionStage<Void> stop() {
		status.set(ClientStatus.STOPPING);
		return syncEngine.stop().thenRun(() -> {
			// Après l'arrêt de la synchronisation : plus rien n'appelle le service
			closeOwnedCrypto();
			status.set(ClientStatus.STOPPED);
		});
	}

	@Override
	public MediaService media() {
		return mediaService;
	}

	@Override
	public MessageService messages() {
		return messageService;
	}

	@Override
	public RoomService rooms() {
		return roomService;
	}

	@Override
	public Session session() {
		return session.get();
	}

	@Override
	public ClientStatus status() {
		return status.get();
	}

	@Override
	public SyncHealth syncHealth() {
		return syncEngine.health();
	}
}
