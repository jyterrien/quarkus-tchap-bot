package fr.gouv.tchap.quarkus.config;

import io.quarkus.runtime.annotations.ConfigPhase;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

@ConfigMapping(prefix = "quarkus.tchap")
@ConfigRoot(phase = ConfigPhase.RUN_TIME)
public interface TchapConfig {

	/**
	 * URL du homeserver Tchap (ex: https://matrix.agent.tchap.gouv.fr).
	 */
	@WithName("homeserver-url")
	URI homeserverUrl();

	/**
	 * Token d'accès du bot (fourni par le homeserver). Requis quand
	 * {@code quarkus.tchap.auth.mode=token} (défaut) ; ignoré en mode
	 * {@code password}.
	 */
	@WithName("access-token")
	Optional<String> accessToken();

	/**
	 * Identifiant Matrix du bot (ex: @monbot:tchap.gouv.fr). En mode
	 * {@code password}, c'est l'identifiant de connexion.
	 */
	@WithName("user-id")
	Optional<String> userId();

	/**
	 * Salons nommés : {@code quarkus.tchap.rooms."nom".room=...}. Chaque salon
	 * s'injecte avec {@code @TchapRoomName("nom") TchapRoom} et ses messages
	 * s'observent avec {@code @Observes @TchapRoomName("nom") TchapMessage}. Sans
	 * aucun salon déclaré, le client suit tous les salons du compte.
	 */
	Map<String, RoomConfig> rooms();

	/**
	 * Configuration de l'authentification (token fourni, ou connexion par mot de
	 * passe avec renouvellement automatique).
	 */
	AuthConfig auth();

	/**
	 * Délais des requêtes HTTP vers le homeserver.
	 */
	HttpConfig http();

	/**
	 * Configuration de la synchronisation Matrix.
	 */
	SyncConfig sync();

	/**
	 * Configuration des sondes de santé (/q/health/live et /q/health/ready).
	 */
	HealthConfig health();

	/**
	 * Configuration du comportement du bot.
	 */
	BotConfig bot();

	/**
	 * Configuration du chiffrement de bout en bout.
	 */
	CryptoConfig crypto();

	interface RoomConfig {

		/**
		 * Identifiant (!id:serveur) ou alias (#nom:serveur) du salon.
		 */
		String room();

		/**
		 * Si vrai (défaut), l'application ne démarre pas quand ce salon ne peut pas
		 * être rejoint. Si faux, un avertissement est journalisé et le salon reste
		 * indisponible.
		 */
		@WithDefault("true")
		boolean required();
	}

	interface HttpConfig {

		/**
		 * Délai maximal d'établissement de la connexion au homeserver.
		 */
		@WithName("connect-timeout")
		@WithDefault("30S")
		Duration connectTimeout();

		/**
		 * Délai maximal d'une requête sans qu'aucune donnée n'arrive du serveur. Une
		 * requête qui ne répond pas échoue au bout de ce délai (au lieu de bloquer
		 * indéfiniment) ; l'envoi d'un message échoue alors, et la synchronisation
		 * réessaie. Quand la synchronisation est active, il est relevé automatiquement
		 * à {@code quarkus.tchap.sync.timeout} + 30 s si besoin : le long polling de
		 * {@code /sync} maintient la requête ouverte tout ce temps.
		 */
		@WithName("request-timeout")
		@WithDefault("60S")
		Duration requestTimeout();
	}

	interface AuthConfig {

		/**
		 * {@code token} (défaut) : le token d'accès est fourni
		 * ({@code quarkus.tchap.access-token}) et n'est jamais renouvelé ; s'il expire,
		 * le bot s'arrête en erreur. {@code password} : le bot se connecte avec
		 * {@code quarkus.tchap.user-id} et {@code quarkus.tchap.auth.password}, puis
		 * renouvelle seul son token (refresh token, ou nouvelle connexion).
		 */
		@WithDefault("token")
		Mode mode();

		/**
		 * Mot de passe du bot (mode {@code password}). À fournir par variable
		 * d'environnement ou secret, jamais en clair dans un fichier versionné.
		 */
		Optional<String> password();

		/**
		 * Nom de l'appareil affiché pour la session du bot (mode {@code password}). Par
		 * défaut, le nom de l'application ({@code quarkus.application.name}, soit
		 * l'artifactId du projet) : plusieurs bots d'un même compte ou d'un même
		 * serveur se distinguent ainsi dans la liste des sessions.
		 * {@code quarkus-tchap-bot} si l'application n'a pas de nom. Il n'est envoyé
		 * qu'à la connexion : une session conservée (identifiants sur fichier) garde
		 * son nom d'origine.
		 */
		@WithName("device-name")
		@WithDefault("${quarkus.application.name:quarkus-tchap-bot}")
		String deviceName();

		/**
		 * Stockage des identifiants (token d'accès, refresh token, device) en mode
		 * {@code password}. {@code memory} : nouvelle connexion à chaque démarrage (un
		 * nouvel appareil à chaque fois si le serveur n'en réutilise pas). {@code file}
		 * : voir {@code store-path}. Pour un autre stockage (base de données, etc.),
		 * fournir son propre bean {@code CredentialStore} : il remplace celui de
		 * l'extension.
		 */
		@WithDefault("memory")
		StoreType store();

		/**
		 * Ferme la session sur le serveur à l'arrêt de l'application (mode
		 * {@code password} uniquement) : le token est invalidé et l'appareil disparaît
		 * de la liste des sessions du compte. Par défaut : {@code true} avec
		 * {@code store=memory} (la session ne pourrait de toute façon pas être reprise
		 * au démarrage suivant, et chaque démarrage crée un appareil), {@code false}
		 * sinon (identifiants persistés pour reprendre la session). À laisser à
		 * {@code false} quand la session doit survivre à un redémarrage, par exemple
		 * dans Kubernetes ou avec le chiffrement de bout en bout lié à l'appareil.
		 */
		@WithName("logout-on-shutdown")
		Optional<Boolean> logoutOnShutdown();

		/**
		 * Chemin du fichier des identifiants quand {@code store=file}. Il contient des
		 * secrets : le créer hors du dépôt, lisible par son seul propriétaire.
		 */
		@WithName("store-path")
		@WithDefault(".tchap/credentials.json")
		String storePath();

		enum Mode {
			TOKEN, PASSWORD
		}

		enum StoreType {
			MEMORY, FILE
		}
	}

	interface SyncConfig {

		/**
		 * Active ou désactive la synchronisation automatique. Désactivée, le bot peut
		 * envoyer des messages mais ne reçoit aucun événement.
		 */
		@WithDefault("true")
		boolean enabled();

		/**
		 * Timeout en millisecondes pour les requêtes /sync (long polling).
		 */
		@WithDefault("30000")
		long timeout();

		/**
		 * Nombre d'événements d'historique livrés par salon au premier sync (0 = ne
		 * rejouer aucun ancien message).
		 */
		@WithName("initial-limit")
		@WithDefault("0")
		int initialLimit();

		/**
		 * Type de stockage du token de synchronisation. {@code memory} : perdu à chaque
		 * redémarrage. {@code file} : voir {@code store-path}. Pour un autre stockage
		 * (base de données, etc.), fournir son propre bean {@code SyncTokenStore} : il
		 * remplace celui de l'extension.
		 */
		@WithDefault("memory")
		StoreType store();

		/**
		 * Chemin du fichier du token quand {@code store=file}.
		 */
		@WithName("store-path")
		@WithDefault(".tchap/sync-token")
		String storePath();

		enum StoreType {
			MEMORY, FILE
		}
	}

	interface HealthConfig {

		/**
		 * Durée maximale sans réponse /sync réussie avant que la sonde de liveness
		 * passe à DOWN (boucle de synchronisation bloquée ou homeserver injoignable
		 * depuis trop longtemps). Doit être nettement supérieure à
		 * {@code quarkus.tchap.sync.timeout} (long polling). Une orchestration qui
		 * redémarre le conteneur sur liveness DOWN le fera après cette durée.
		 */
		@WithName("sync-max-silence")
		@WithDefault("2M")
		Duration syncMaxSilence();
	}

	interface BotConfig {

		/**
		 * Ignore les messages envoyés par le bot lui-même.
		 */
		@WithName("ignore-self-messages")
		@WithDefault("true")
		boolean ignoreSelfMessages();

		/**
		 * Rejoint automatiquement les salons auxquels le bot est invité. Attention :
		 * tout utilisateur pouvant inviter le bot peut alors lui faire rejoindre un
		 * salon.
		 */
		@WithName("auto-join-invited-rooms")
		@WithDefault("false")
		boolean autoJoinInvitedRooms();
	}

	interface CryptoConfig {

		/**
		 * Active le chiffrement de bout en bout (Olm/Megolm) : les messages reçus des
		 * salons chiffrés sont déchiffrés, ceux qu'on y envoie sont chiffrés. Demande
		 * la synchronisation active et une implémentation du chiffrement sur le
		 * classpath (ou un bean {@code CryptoService} fourni par l'application).
		 * L'identité cryptographique est liée à l'appareil : il doit rester le même
		 * d'un démarrage à l'autre quand {@code store=file}.
		 */
		@WithDefault("false")
		boolean enabled();

		/**
		 * Nom de l'implémentation à utiliser (ex. {@code wasm-jvm}) quand plusieurs
		 * sont sur le classpath ; à défaut, la première disponible. Sans effet si
		 * l'application fournit son propre bean {@code CryptoService}.
		 */
		Optional<String> implementation();

		/**
		 * Stockage de l'état du chiffrement (identité de l'appareil, sessions, clés de
		 * salon). {@code file} (défaut) : voir {@code store-path} ; l'appareil doit
		 * être conservé (mode {@code token}, ou mode {@code password} avec
		 * {@code auth.store=file}). {@code memory} : état perdu à l'arrêt, donc réservé
		 * au mode {@code password} avec {@code auth.store=memory} (nouvel appareil à
		 * chaque démarrage). Pour un autre stockage, fournir son propre bean
		 * {@code CryptoStateStore} : il remplace celui de l'extension.
		 */
		@WithDefault("file")
		StoreType store();

		/**
		 * Répertoire de l'état du chiffrement quand {@code store=file}. Il contient les
		 * clés de l'appareil : le créer hors du dépôt, réservé à son propriétaire, et
		 * ne jamais le partager entre deux instances.
		 */
		@WithName("store-path")
		@WithDefault(".tchap/crypto")
		String storePath();

		/**
		 * Clé de chiffrement des secrets de l'état (32 octets encodés en base64, par
		 * exemple {@code openssl rand -base64 32}). Obligatoire avec
		 * {@code store=file}. À fournir par variable d'environnement ou secret, jamais
		 * en clair dans un fichier versionné, ni stockée à côté de l'état. La perdre
		 * revient à perdre l'identité de l'appareil.
		 */
		@WithName("store-key")
		Optional<String> storeKey();

		/**
		 * Délai maximal de démarrage du bot quand le chiffrement est actif : il couvre
		 * le chargement du module de chiffrement, la création de l'identité et la
		 * publication des clés, en plus de la connexion.
		 */
		@WithName("start-timeout")
		@WithDefault("2M")
		Duration startTimeout();

		enum StoreType {
			MEMORY, FILE
		}
	}
}
