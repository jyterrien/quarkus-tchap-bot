package fr.gouv.tchap.quarkus;

import fr.gouv.tchap.matrix.auth.CredentialStore;
import fr.gouv.tchap.matrix.auth.TokenProvider;
import fr.gouv.tchap.matrix.client.MatrixClient;
import fr.gouv.tchap.matrix.core.auth.FileCredentialStore;
import fr.gouv.tchap.matrix.core.auth.InMemoryCredentialStore;
import fr.gouv.tchap.matrix.core.auth.PasswordTokenProvider;
import fr.gouv.tchap.matrix.core.auth.StaticTokenProvider;
import fr.gouv.tchap.matrix.core.client.CryptoOptions;
import fr.gouv.tchap.matrix.core.client.DefaultMatrixClient;
import fr.gouv.tchap.matrix.core.client.MatrixClientOptions;
import fr.gouv.tchap.matrix.core.crypto.FileCryptoStateStore;
import fr.gouv.tchap.matrix.core.crypto.InMemoryCryptoStateStore;
import fr.gouv.tchap.matrix.core.sync.FileSyncTokenStore;
import fr.gouv.tchap.matrix.core.sync.InMemorySyncTokenStore;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import fr.gouv.tchap.matrix.sync.SyncTokenStore;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import fr.gouv.tchap.matrix.transport.http.HttpTransportOptions;
import fr.gouv.tchap.matrix.transport.http.VertxHttpTransport;
import fr.gouv.tchap.quarkus.config.TchapConfig;
import fr.gouv.tchap.quarkus.crypto.TchapCryptoValidation;
import fr.gouv.tchap.quarkus.events.TchapEventPublisher;
import fr.gouv.tchap.quarkus.events.TchapMessageMapper;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

@ApplicationScoped
public class TchapClientProducer {

	private static final Logger LOG = Logger.getLogger(TchapClientProducer.class);

	/**
	 * Magasin du token de sync selon {@code quarkus.tchap.sync.store}.
	 * {@code @DefaultBean} : une application peut fournir son propre bean
	 * SyncTokenStore (base de données, etc.), qui remplace alors celui-ci.
	 */
	@Produces
	@Singleton
	@DefaultBean
	public SyncTokenStore syncTokenStore(TchapConfig config) {
		return switch (config.sync().store()) {
			case MEMORY -> new InMemorySyncTokenStore();
			case FILE -> new FileSyncTokenStore(Path.of(config.sync().storePath()));
		};
	}

	/**
	 * Magasin des identifiants (mode {@code password}) selon
	 * {@code quarkus.tchap.auth.store}. {@code @DefaultBean} : une application peut
	 * fournir son propre bean CredentialStore, qui remplace alors celui-ci.
	 */
	@Produces
	@Singleton
	@DefaultBean
	public CredentialStore credentialStore(TchapConfig config) {
		return switch (config.auth().store()) {
			case MEMORY -> new InMemoryCredentialStore();
			case FILE -> new FileCredentialStore(Path.of(config.auth().storePath()));
		};
	}

	/**
	 * Magasin de l'état du chiffrement selon {@code quarkus.tchap.crypto.store}.
	 * Créé seulement quand le chiffrement est actif (il n'est demandé que par
	 * {@code Instance#get}). {@code @DefaultBean} : une application peut fournir son
	 * propre bean CryptoStateStore, qui remplace alors celui-ci.
	 */
	@Produces
	@Singleton
	@DefaultBean
	public CryptoStateStore cryptoStateStore(TchapConfig config) {
		return switch (config.crypto().store()) {
			case MEMORY -> new InMemoryCryptoStateStore();
			case FILE -> new FileCryptoStateStore(Path.of(config.crypto().storePath()));
		};
	}

	@Produces
	@Singleton
	public HttpTransport httpTransport(TchapConfig config, Vertx vertx) {
		// Sans synchronisation, pas de long polling : le délai configuré s'applique tel
		// quel
		Duration requestTimeout = config.sync().enabled()
				? effectiveRequestTimeout(config.http().requestTimeout(), config.sync().timeout())
				: config.http().requestTimeout();
		if (requestTimeout.compareTo(config.http().requestTimeout()) > 0) {
			LOG.infof(
					"quarkus.tchap.http.request-timeout raised to %s: it must exceed quarkus.tchap.sync.timeout (%d ms) "
							+ "plus a margin, the /sync long poll keeps the request open",
					requestTimeout, config.sync().timeout());
		}
		return new VertxHttpTransport(vertx, config.homeserverUrl().toString(),
				new HttpTransportOptions(config.http().connectTimeout(), requestTimeout));
	}

	/**
	 * Marge ajoutée à la durée du long polling pour obtenir le délai de requête
	 * minimal.
	 */
	static final Duration SYNC_MARGIN = Duration.ofSeconds(30);

	/**
	 * Délai de requête à appliquer : celui configuré, relevé s'il ne laisse pas la
	 * place au long polling de /sync (durée du long polling + marge). Un délai nul
	 * (désactivé) reste nul.
	 */
	static Duration effectiveRequestTimeout(Duration configured, long syncTimeoutMs) {
		if (configured.isZero()) {
			return configured;
		}
		Duration needed = Duration.ofMillis(syncTimeoutMs).plus(SYNC_MARGIN);
		return configured.compareTo(needed) >= 0 ? configured : needed;
	}

	void disposeTransport(@Disposes HttpTransport transport) {
		transport.close();
	}

	/**
	 * Ferme les magasins créés par l'extension (et eux seuls : un bean fourni par
	 * l'application n'est pas concerné) : les écritures en attente sont terminées
	 * avant l'arrêt, notamment le dernier refresh token.
	 */
	void disposeSyncTokenStore(@Disposes SyncTokenStore store) {
		closeQuietly(store);
	}

	void disposeCredentialStore(@Disposes CredentialStore store) {
		closeQuietly(store);
	}

	void disposeCryptoStateStore(@Disposes CryptoStateStore store) {
		closeQuietly(store);
	}

	private static void closeQuietly(Object store) {
		if (store instanceof AutoCloseable closeable) {
			try {
				closeable.close();
			} catch (Exception e) {
				LOG.warn("Error while closing " + store.getClass().getSimpleName(), e);
			}
		}
	}

	@Produces
	@Singleton
	@Startup
	public MatrixClient matrixClient(TchapConfig config, HttpTransport httpTransport, SyncTokenStore tokenStore,
			CredentialStore credentialStore, TchapEventPublisher publisher, Instance<CryptoService> cryptoServices,
			Instance<CryptoStateStore> cryptoStores) {
		String userId = config.userId().orElse(null);
		TokenProvider tokens;
		// Identifiant du bot pour ignorer ses propres messages : en mode password,
		// celui
		// que le serveur renvoie à la connexion (il peut différer de l'identifiant de
		// connexion configuré)
		Supplier<String> selfId;

		switch (config.auth().mode()) {
			case PASSWORD -> {
				String login = userId;
				String password = config.auth().password().orElse(null);
				if (login == null || password == null) {
					throw new IllegalStateException(
							"quarkus.tchap.user-id and quarkus.tchap.auth.password are required when "
									+ "quarkus.tchap.auth.mode=password");
				}
				PasswordTokenProvider provider = new PasswordTokenProvider(httpTransport, login, password,
						credentialStore, config.auth().deviceName());
				tokens = provider;
				selfId = () -> provider.serverUserId().orElse(login);
			}
			case TOKEN -> {
				String token = config.accessToken()
						.orElseThrow(() -> new IllegalStateException("quarkus.tchap.access-token is required "
								+ "(or set quarkus.tchap.auth.mode=password to log in with a password)"));
				tokens = new StaticTokenProvider(token);
				selfId = () -> userId;
			}
			default -> throw new IllegalStateException("Unsupported auth mode: " + config.auth().mode());
		}

		boolean ignoreSelf = config.bot().ignoreSelfMessages();
		if (ignoreSelf && userId == null) {
			LOG.warn("quarkus.tchap.user-id is not set: quarkus.tchap.bot.ignore-self-messages "
					+ "has no effect and the bot will receive its own messages");
		}

		TchapMessageMapper mapper = new TchapMessageMapper(ignoreSelf, selfId);
		Consumer<MatrixEvent> consumer = ev -> {
			mapper.map(ev).ifPresent(publisher::publish);
			mapper.mapEdit(ev).ifPresent(publisher::publish);
			mapper.mapReaction(ev).ifPresent(publisher::publish);
		};

		MatrixClientOptions options = new MatrixClientOptions(config.sync().initialLimit(), config.sync().timeout(),
				config.bot().autoJoinInvitedRooms());

		CryptoOptions crypto = cryptoOptions(config, cryptoServices, cryptoStores);
		return new DefaultMatrixClient(httpTransport, tokens, userId, tokenStore, consumer, options, crypto);
	}

	/**
	 * Chiffrement de bout en bout : {@code null} s'il est désactivé. Sinon la
	 * configuration est vérifiée (démarrage en échec avec toutes les erreurs), puis
	 * le service est celui de l'application s'il y en a un (jamais fermé par le
	 * client), à défaut celui du classpath.
	 */
	static CryptoOptions cryptoOptions(TchapConfig config, Instance<CryptoService> services,
			Instance<CryptoStateStore> stores) {
		if (!config.crypto().enabled()) {
			return null;
		}
		TchapCryptoValidation.validate(config);
		CryptoService service = services.isUnsatisfied() ? null : services.get();
		return new CryptoOptions(service, config.crypto().implementation().orElse(null), stores.get(),
				TchapCryptoValidation.decodeKey(config));
	}
}
