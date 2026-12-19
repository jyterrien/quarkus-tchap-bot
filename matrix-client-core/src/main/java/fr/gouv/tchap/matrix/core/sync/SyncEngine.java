package fr.gouv.tchap.matrix.core.sync;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.gouv.tchap.matrix.core.transport.MatrixHttpApi;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.DecryptionResult;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import fr.gouv.tchap.matrix.exception.AuthenticationException;
import fr.gouv.tchap.matrix.exception.RateLimitException;
import fr.gouv.tchap.matrix.sync.SyncHealth;
import fr.gouv.tchap.matrix.sync.SyncTokenStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Boucle de long polling /sync. Livraison at-least-once avec déduplication par
 * event_id sur une fenêtre bornée. Journalisation via System.Logger : aucune
 * dépendance, et redirigé automatiquement vers le logging de Quarkus (JBoss
 * LogManager) quand le module tourne dans Quarkus.
 *
 * <p>
 * Avec un {@link CryptoService} ({@link #useCrypto}), chaque réponse est
 * traitée dans cet ordre : {@code onSync} (les clés de salon arrivent avec les
 * messages), réexamen des événements en attente de clé, déchiffrement puis
 * livraison des nouveaux événements, un à un pour garder l'ordre. Le token
 * n'avance et la boucle ne repart qu'une fois tout cela terminé : un arrêt en
 * cours de route fait rejouer la réponse, sans perdre d'événement.
 */
public class SyncEngine {

	private static final System.Logger LOG = System.getLogger(SyncEngine.class.getName());

	public static final long DEFAULT_SYNC_TIMEOUT_MS = 30_000;

	/**
	 * Nombre d'event_id mémorisés pour la déduplication (les plus anciens sont
	 * oubliés).
	 */
	static final int DEFAULT_DEDUP_CAPACITY = 10_000;

	/** Délai avant nouvel essai après une erreur quelconque. */
	private static final long RETRY_DELAY_MS = 5_000;

	/** Bornes appliquées au délai demandé par le serveur lors d'un 429. */
	private static final long MIN_RATE_LIMIT_DELAY_MS = 1_000;
	private static final long MAX_RATE_LIMIT_DELAY_MS = 300_000;

	/** Type des événements à déchiffrer. */
	private static final String ENCRYPTED_TYPE = "m.room.encrypted";

	/** Réponse déjà terminée, pour les étapes sans travail. */
	private static final CompletionStage<Void> DONE = CompletableFuture.completedFuture(null);

	/** Délai maximal d'une opération du chiffrement (onSync, decrypt). */
	static final Duration CRYPTO_TIMEOUT = Duration.ofSeconds(60);

	/** Événements en attente de clé : nombre et âge maximaux. */
	static final int MAX_PENDING = 1_000;
	static final Duration PENDING_MAX_AGE = Duration.ofMinutes(10);

	/** Événement chiffré dont la clé n'est pas encore arrivée. */
	private record Pending(MatrixEvent event, Instant since) {
	}

	private final MatrixHttpApi api;
	private final SyncTokenStore tokenStore;
	private final Consumer<MatrixEvent> eventConsumer;
	private final Consumer<String> inviteConsumer; // null = invitations ignorées
	private final SyncEventParser parser;
	private final int initialLimit;
	private final long syncTimeoutMs;
	private final Set<String> processedEventIds;

	private final AtomicBoolean running = new AtomicBoolean(false);
	/**
	 * Incrémentée à chaque start() et stop() : une requête lancée par une boucle
	 * précédente (arrêtée, ou arrêtée puis redémarrée) ne doit plus rien modifier à
	 * son retour — ni livrer d'événements, ni compter d'échec, ni relancer une
	 * seconde boucle.
	 */
	private final AtomicLong generation = new AtomicLong();
	private volatile ScheduledExecutorService executor;
	private volatile String currentToken;

	// Santé de la boucle (voir health())
	private volatile Instant startedAt;
	private volatile Instant lastSuccess;
	private volatile String lastError;
	private final AtomicInteger consecutiveFailures = new AtomicInteger();

	/**
	 * Appelé une fois si la boucle s'arrête d'elle-même sur une erreur définitive.
	 */
	private volatile Consumer<Throwable> fatalErrorHandler = t -> {
	};

	/**
	 * Salons suivis. Vide = tous les salons du compte. Remplacé atomiquement,
	 * jamais modifié.
	 */
	private volatile Set<String> roomFilter = Collections.emptySet();

	/** Null = pas de chiffrement. Jamais fermé par le moteur. */
	private volatile CryptoService crypto;

	/** Null : celui du thread qui appelle {@link #start()}. */
	private volatile ClassLoader contextLoader;

	/**
	 * Chargeur de classes du thread de la boucle, et donc des observers qu'elle
	 * déclenche. À fixer quand {@link #start()} peut être appelé depuis un thread
	 * qui n'a pas celui de l'application (suite d'une étape asynchrone, pool
	 * commun).
	 */
	public void useContextClassLoader(ClassLoader loader) {
		this.contextLoader = loader;
	}

	/**
	 * Événements chiffrés dont la clé manque, rejoués quand des événements
	 * to-device arrivent. Non persistés : perdus à l'arrêt du processus.
	 */
	private final Deque<Pending> pending = new ConcurrentLinkedDeque<>();

	public SyncEngine(MatrixHttpApi api, SyncTokenStore tokenStore, Consumer<MatrixEvent> eventConsumer) {
		this(api, tokenStore, eventConsumer, 0);
	}

	public SyncEngine(MatrixHttpApi api, SyncTokenStore tokenStore, Consumer<MatrixEvent> eventConsumer,
			int initialLimit) {
		this(api, tokenStore, eventConsumer, null, initialLimit, DEFAULT_SYNC_TIMEOUT_MS);
	}

	/**
	 * @param inviteConsumer
	 *            reçoit l'id de chaque salon où le bot est invité ; peut être null
	 * @param syncTimeoutMs
	 *            durée du long polling, en millisecondes (&gt; 0)
	 */
	public SyncEngine(MatrixHttpApi api, SyncTokenStore tokenStore, Consumer<MatrixEvent> eventConsumer,
			Consumer<String> inviteConsumer, int initialLimit, long syncTimeoutMs) {
		this(api, tokenStore, eventConsumer, inviteConsumer, initialLimit, syncTimeoutMs, DEFAULT_DEDUP_CAPACITY);
	}

	/** Visible pour les tests : capacité de dédup configurable. */
	SyncEngine(MatrixHttpApi api, SyncTokenStore tokenStore, Consumer<MatrixEvent> eventConsumer, int initialLimit,
			int dedupCapacity) {
		this(api, tokenStore, eventConsumer, null, initialLimit, DEFAULT_SYNC_TIMEOUT_MS, dedupCapacity);
	}

	SyncEngine(MatrixHttpApi api, SyncTokenStore tokenStore, Consumer<MatrixEvent> eventConsumer,
			Consumer<String> inviteConsumer, int initialLimit, long syncTimeoutMs, int dedupCapacity) {
		if (dedupCapacity < 1) {
			throw new IllegalArgumentException("dedupCapacity must be >= 1");
		}
		if (syncTimeoutMs <= 0) {
			throw new IllegalArgumentException("syncTimeoutMs must be > 0, was " + syncTimeoutMs);
		}
		this.api = api;
		this.tokenStore = tokenStore;
		this.eventConsumer = eventConsumer;
		this.inviteConsumer = inviteConsumer;
		this.initialLimit = initialLimit;
		this.syncTimeoutMs = syncTimeoutMs;
		this.parser = new SyncEventParser(new ObjectMapper());
		this.processedEventIds = boundedSet(dedupCapacity);
	}

	/**
	 * Ensemble thread-safe à taille bornée : le plus ancien élément est évincé en
	 * premier.
	 */
	private static Set<String> boundedSet(int capacity) {
		return Collections.newSetFromMap(Collections.synchronizedMap(new LinkedHashMap<String, Boolean>() {
			@Override
			protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
				return size() > capacity;
			}
		}));
	}

	public CompletionStage<Void> start() {
		if (!running.compareAndSet(false, true))
			return CompletableFuture.completedFuture(null);
		// Le thread de la boucle reçoit le chargeur de classes de celui qui démarre
		// (Quarkus : celui de l'application) : les observers qu'il déclenche en ont
		// besoin pour retrouver les classes de l'extension
		ClassLoader contextLoader = this.contextLoader != null
				? this.contextLoader
				: Thread.currentThread().getContextClassLoader();
		return tokenStore.load().thenCompose(opt -> {
			currentToken = opt.orElse(null);
			lastSuccess = null;
			lastError = null;
			consecutiveFailures.set(0);
			startedAt = Instant.now();
			generation.incrementAndGet();
			executor = Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "tchap-sync");
				t.setDaemon(true);
				t.setContextClassLoader(contextLoader);
				return t;
			});
			schedule(0);
			return CompletableFuture.completedFuture(null);
		});
	}

	public CompletionStage<Void> stop() {
		running.set(false);
		generation.incrementAndGet();
		ScheduledExecutorService ex = executor;
		if (ex != null)
			ex.shutdownNow();
		return CompletableFuture.completedFuture(null);
	}

	/**
	 * Visible pour les tests : permet d'observer le délai demandé sans attendre
	 * réellement.
	 */
	void schedule(long delayMs) {
		if (!running.get())
			return;
		try {
			executor.schedule(this::doSync, delayMs, TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException e) {
			// arrêt concurrent : l'executor est déjà fermé, rien à faire
			LOG.log(DEBUG, "Sync not rescheduled: engine is stopping");
		}
	}

	/**
	 * Déclare la boucle arrêtée par une erreur définitive (ex. identifiants
	 * refusés) : plus aucune requête, et {@code handler} est prévenu pour que le
	 * client passe en échec.
	 */
	public void onFatalError(Consumer<Throwable> handler) {
		this.fatalErrorHandler = handler == null ? t -> {
		} : handler;
	}

	private void fail(Throwable cause) {
		LOG.log(ERROR, "Sync stopped: " + cause.getMessage(), cause);
		running.set(false);
		ScheduledExecutorService ex = executor;
		if (ex != null)
			ex.shutdownNow();
		fatalErrorHandler.accept(cause);
	}

	/**
	 * Vrai tant que la boucle de la génération {@code gen} est la boucle active.
	 */
	private boolean isCurrent(long gen) {
		return running.get() && generation.get() == gen;
	}

	private void doSync() {
		if (!running.get())
			return;
		final long gen = generation.get();
		api.sync(currentToken, syncTimeoutMs, initialLimit, roomFilter).thenCompose(response -> {
			if (isCurrent(gen)) {
				return handleResponse(response, gen);
			}
			LOG.log(DEBUG, "Sync response ignored: engine stopped");
			return DONE;
		}).exceptionally(ex -> {
			Throwable cause = unwrap(ex);
			if (!isCurrent(gen)) {
				// Arrêt en cours : la requête de long polling est coupée avec le transport.
				// Ce n'est pas un échec de synchronisation.
				LOG.log(DEBUG, "Sync interrupted by shutdown: {0}", describe(cause));
				return null;
			}
			consecutiveFailures.incrementAndGet();
			lastError = describe(cause);
			if (cause instanceof AuthenticationException) {
				// Identifiants refusés : réessayer ne servirait à rien, et marteler le serveur
				// (nouveau login toutes les 5 s) risque de verrouiller le compte
				fail(cause);
				return null;
			}
			long delay = retryDelayMs(cause);
			if (cause instanceof RateLimitException) {
				LOG.log(WARNING, "Rate limited by homeserver, retrying in " + delay + " ms");
			} else {
				LOG.log(WARNING, "Sync failed, retrying in " + delay + " ms", cause);
			}
			schedule(delay);
			return null;
		});
	}

	/**
	 * Traite une réponse /sync. Sans chiffrement, tout est synchrone. Avec, chaque
	 * étape attend la précédente ; une panne (onSync, réponse invalide) fait
	 * échouer l'ensemble, et la même réponse est redemandée avec le token précédent
	 * : les événements déjà livrés sont écartés par la déduplication.
	 */
	private CompletionStage<Void> handleResponse(String response, long gen) {
		String nextBatch = parser.extractNextBatch(response);
		if (nextBatch == null || nextBatch.isBlank()) {
			completeCycle();
			return DONE;
		}
		List<MatrixEvent> events = parser.parseEvents(response);
		LOG.log(DEBUG, "Sync OK: next_batch={0}, {1} event(s)", nextBatch, events.size());
		CryptoService service = crypto;
		// Le chiffrement voit la réponse avant tout événement : les clés de salon
		// arrivent dans le même /sync que les messages qu'elles ouvrent
		CompletionStage<Void> prepared = service == null ? DONE : withCryptoTimeout(service.onSync(response));
		return prepared.thenCompose(v -> {
			expirePending();
			return service != null && !pending.isEmpty() && parser.hasToDeviceEvents(response)
					? retryPending(service, gen)
					: DONE;
		}).thenCompose(v -> processEvents(service, events, gen)).thenRun(() -> {
			if (!isCurrent(gen)) {
				// Arrêt (ou redémarrage) pendant le traitement : ni token, ni nouvelle boucle
				LOG.log(DEBUG, "Sync response abandoned: engine stopped");
				return;
			}
			handleInvites(response);
			currentToken = nextBatch;
			tokenStore.save(nextBatch).exceptionally(ex -> {
				LOG.log(WARNING, "Could not save sync token", unwrap(ex));
				return null;
			});
			completeCycle();
		});
	}

	/** Réponse traitée jusqu'au bout : la boucle progresse. */
	private void completeCycle() {
		lastSuccess = Instant.now();
		lastError = null;
		consecutiveFailures.set(0);
		schedule(0);
	}

	/**
	 * Active le chiffrement : les événements {@code m.room.encrypted} sont
	 * déchiffrés avant livraison. À appeler avant {@link #start()} ; {@code null}
	 * le désactive. Le moteur ne ferme jamais le service.
	 */
	public void useCrypto(CryptoService crypto) {
		this.crypto = crypto;
	}

	/** Livre les événements un à un, dans l'ordre de la réponse. */
	private CompletionStage<Void> processEvents(CryptoService service, List<MatrixEvent> events, long gen) {
		CompletionStage<Void> chain = DONE;
		for (MatrixEvent ev : events) {
			chain = chain.thenCompose(v -> processEvent(service, ev, gen));
		}
		return chain;
	}

	private CompletionStage<Void> processEvent(CryptoService service, MatrixEvent ev, long gen) {
		// Le serveur filtre déjà ; on ne se fie pas à lui pour l'isolation par salon
		if (!isCurrent(gen) || !isWatched(ev.roomId()) || processedEventIds.contains(ev.eventId())) {
			return DONE;
		}
		if (service == null || !ENCRYPTED_TYPE.equals(ev.type())) {
			processedEventIds.add(ev.eventId());
			deliver(ev);
			return DONE;
		}
		return attemptDecrypt(service, ev).thenAccept(result -> {
			if (!isCurrent(gen)) {
				// Pas marqué traité : la réponse sera rejouée
				return;
			}
			// Marqué traité seulement ici : un événement abandonné par un arrêt reste
			// livrable au prochain démarrage
			processedEventIds.add(ev.eventId());
			switch (result.status()) {
				case DECRYPTED -> deliverDecrypted(ev, result);
				case MISSING_KEY -> enqueue(ev);
				case FAILED -> LOG.log(WARNING, "Cannot decrypt event {0} in room {1}: {2}", ev.eventId(), ev.roomId(),
						result.error());
			}
		});
	}

	/** Réexamine les événements en attente : une clé vient peut-être d'arriver. */
	private CompletionStage<Void> retryPending(CryptoService service, long gen) {
		CompletionStage<Void> chain = DONE;
		for (Pending item : List.copyOf(pending)) {
			chain = chain.thenCompose(v -> {
				if (!isCurrent(gen) || !pending.contains(item)) {
					return DONE;
				}
				return attemptDecrypt(service, item.event()).thenAccept(result -> {
					if (!isCurrent(gen)) {
						return;
					}
					switch (result.status()) {
						case DECRYPTED -> {
							pending.remove(item);
							deliverDecrypted(item.event(), result);
						}
						case MISSING_KEY -> {
							// toujours pas de clé : reste en attente
						}
						case FAILED -> {
							pending.remove(item);
							LOG.log(WARNING, "Cannot decrypt event {0} in room {1}: {2}", item.event().eventId(),
									item.event().roomId(), result.error());
						}
					}
				});
			});
		}
		return chain;
	}

	/**
	 * Déchiffre un événement. N'échoue jamais : une exception ou un dépassement de
	 * délai deviennent un {@link DecryptionResult.Status#FAILED}, pour qu'un
	 * événement illisible ne bloque pas les suivants.
	 */
	private CompletionStage<DecryptionResult> attemptDecrypt(CryptoService service, MatrixEvent ev) {
		try {
			return withCryptoTimeout(service.decrypt(ev)).handle((result, ex) -> {
				if (ex != null) {
					return DecryptionResult.failed(describe(unwrap(ex)));
				}
				return result != null ? result : DecryptionResult.failed("no decryption result");
			});
		} catch (RuntimeException e) {
			return CompletableFuture.completedFuture(DecryptionResult.failed(describe(e)));
		}
	}

	private void deliverDecrypted(MatrixEvent envelope, DecryptionResult result) {
		MatrixEvent clear;
		try {
			clear = parser.decrypted(envelope, result.eventType(), result.contentJson());
		} catch (RuntimeException e) {
			LOG.log(WARNING, "Decrypted event {0} in room {1} is unusable: {2}", envelope.eventId(), envelope.roomId(),
					e.getMessage());
			return;
		}
		deliver(clear);
	}

	/**
	 * Borne la durée d'une opération du chiffrement : un service bloqué fait
	 * échouer la réponse (nouvel essai) au lieu de figer la boucle. La copie évite
	 * de modifier le futur de l'appelé.
	 */
	private <T> CompletionStage<T> withCryptoTimeout(CompletionStage<T> stage) {
		return onEngineThread(
				stage.toCompletableFuture().copy().orTimeout(CRYPTO_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
	}

	/**
	 * Reprend le traitement sur le thread de la boucle. Le chiffrement termine ses
	 * étapes sur ses propres threads (pool commun, délai d'attente) : sans ce
	 * retour, la livraison des événements s'y ferait, avec un chargeur de classes
	 * qui ne voit pas celui de l'application, et sans l'ordre ni l'isolation que
	 * donne un thread unique.
	 */
	private <T> CompletionStage<T> onEngineThread(CompletionStage<T> stage) {
		ScheduledExecutorService ex = executor;
		if (ex == null) {
			return stage;
		}
		CompletableFuture<T> resumed = new CompletableFuture<>();
		stage.whenComplete((value, error) -> {
			try {
				ex.execute(() -> {
					if (error != null) {
						resumed.completeExceptionally(error);
					} else {
						resumed.complete(value);
					}
				});
			} catch (RejectedExecutionException e) {
				// Moteur arrêté : la réponse est abandonnée
				resumed.completeExceptionally(error != null ? error : e);
			}
		});
		return resumed;
	}

	private void enqueue(MatrixEvent ev) {
		while (pending.size() >= MAX_PENDING) {
			Pending dropped = pending.pollFirst();
			if (dropped == null) {
				break;
			}
			LOG.log(WARNING, "Too many events waiting for a key: dropping event {0}", dropped.event().eventId());
		}
		pending.addLast(new Pending(ev, Instant.now()));
		LOG.log(DEBUG, "Event {0} waits for its room key", ev.eventId());
	}

	private void expirePending() {
		Instant limit = Instant.now().minus(PENDING_MAX_AGE);
		pending.removeIf(item -> {
			boolean expired = item.since().isBefore(limit);
			if (expired) {
				LOG.log(WARNING, "No key received for event {0} in room {1}: giving up", item.event().eventId(),
						item.event().roomId());
			}
			return expired;
		});
	}

	/**
	 * Instantané de la santé de la boucle. Une boucle bloquée (requête qui ne rend
	 * jamais la main) se reconnaît à une {@code lastSuccess} qui vieillit sans
	 * qu'aucune erreur ne soit comptée.
	 */
	public SyncHealth health() {
		return new SyncHealth(startedAt, lastSuccess, consecutiveFailures.get(), lastError);
	}

	private static String describe(Throwable t) {
		String message = t.getMessage();
		String text = t.getClass().getSimpleName() + (message == null ? "" : ": " + message);
		return text.length() > 200 ? text.substring(0, 200) + "…" : text;
	}

	/**
	 * Isole le consumer : une exception de l'application ne doit pas casser la
	 * boucle.
	 */
	private void deliver(MatrixEvent ev) {
		try {
			eventConsumer.accept(ev);
		} catch (Exception e) {
			LOG.log(ERROR, "Event consumer failed for event " + ev.eventId() + " in room " + ev.roomId(), e);
		}
	}

	private void handleInvites(String response) {
		if (inviteConsumer == null)
			return;
		for (String roomId : parser.parseInvitedRoomIds(response)) {
			if (!isWatched(roomId))
				continue;
			try {
				inviteConsumer.accept(roomId);
			} catch (Exception e) {
				LOG.log(ERROR, "Invite handler failed for room " + roomId, e);
			}
		}
	}

	/**
	 * Délai avant le prochain essai : pour un 429, le délai demandé par le serveur
	 * (borné entre 1 s et 5 min) ; sinon un délai fixe de 5 s.
	 */
	static long retryDelayMs(Throwable cause) {
		if (cause instanceof RateLimitException rl) {
			return Math.min(Math.max(rl.retryAfterMillis(), MIN_RATE_LIMIT_DELAY_MS), MAX_RATE_LIMIT_DELAY_MS);
		}
		return RETRY_DELAY_MS;
	}

	private static Throwable unwrap(Throwable t) {
		while (t instanceof CompletionException && t.getCause() != null) {
			t = t.getCause();
		}
		return t;
	}

	/**
	 * Restreint le suivi à ces salons (identifiants résolus). Collection vide :
	 * tous les salons. Pris en compte dès le prochain /sync ; peut être appelé
	 * avant ou après start().
	 */
	public void setRoomFilter(Collection<String> roomIds) {
		this.roomFilter = roomIds == null || roomIds.isEmpty()
				? Collections.emptySet()
				: Collections.unmodifiableSet(new LinkedHashSet<>(roomIds));
	}

	private boolean isWatched(String roomId) {
		Set<String> filter = roomFilter;
		return filter.isEmpty() || filter.contains(roomId);
	}

	public boolean isRunning() {
		return running.get();
	}
}
