package fr.gouv.tchap.matrix.core.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.gouv.tchap.matrix.auth.TokenProvider;
import fr.gouv.tchap.matrix.client.MatrixRequestExecutor;
import fr.gouv.tchap.matrix.core.auth.StaticTokenProvider;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.exception.MatrixServerException;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import fr.gouv.tchap.matrix.transport.TransportRequest;
import fr.gouv.tchap.matrix.transport.TransportResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Adaptateur Matrix au-dessus de HttpTransport. API : sync(), sendMessage(),
 * joinRoom(), joinByIdOrAlias(), leaveRoom(), whoami().
 *
 * Le token d'accès vient d'un {@link TokenProvider}, interrogé à chaque appel.
 * Quand le serveur refuse le token (401 / M_UNKNOWN_TOKEN), la requête est
 * rejouée UNE fois avec le token renouvelé ; un second refus est transmis tel
 * quel.
 *
 * Implémente aussi {@link MatrixRequestExecutor} : les mêmes appels
 * authentifiés (jeton, renouvellement, rejeu) sont offerts à l'implémentation
 * du chiffrement, restreints à l'API client Matrix.
 */
public class MatrixHttpApi implements MatrixRequestExecutor {

	private static final System.Logger LOG = System.getLogger(MatrixHttpApi.class.getName());

	private static final String API_PREFIX = "/_matrix/client/v3";
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final HttpTransport transport;
	private final TokenProvider tokens;

	/** Token fixe : jamais renouvelé. */
	public MatrixHttpApi(HttpTransport transport, String accessToken) {
		this(transport, new StaticTokenProvider(accessToken));
	}

	public MatrixHttpApi(HttpTransport transport, TokenProvider tokens) {
		this.transport = transport;
		this.tokens = tokens;
	}

	/**
	 * Exécute {@code call} avec le token courant ; sur refus du token, renouvelle
	 * puis rejoue une fois.
	 */
	private <T> CompletionStage<T> authed(Function<String, CompletionStage<T>> call) {
		return tokens.accessToken().thenCompose(token -> call.apply(token).exceptionallyCompose(ex -> {
			if (!isTokenRejected(ex)) {
				return CompletableFuture.<T>failedFuture(ex);
			}
			return tokens.renew(token).thenCompose(call);
		}));
	}

	/**
	 * Téléverse un média : {@code POST /_matrix/media/v3/upload}, corps binaire
	 * avec son {@code Content-Type}. Rend le JSON de la réponse
	 * ({@code content_uri}).
	 */
	public CompletionStage<String> uploadMedia(byte[] content, String contentType, String filename) {
		String path = "/_matrix/media/v3/upload"
				+ (filename == null || filename.isBlank() ? "" : "?filename=" + encode(filename));
		return authed(token -> transport.send(TransportRequest.of("POST", path, token).withBody(contentType, content)));
	}

	/**
	 * Télécharge un média. {@code authenticated} choisit l'accès authentifié
	 * ({@code /_matrix/client/v1/media/download}, Matrix 1.11) plutôt que l'ancien
	 * ({@code /_matrix/media/v3/download}).
	 */
	public CompletionStage<TransportResponse> downloadMedia(String serverName, String mediaId, boolean authenticated) {
		String path = (authenticated ? "/_matrix/client/v1/media/download/" : "/_matrix/media/v3/download/")
				+ encode(serverName) + "/" + encode(mediaId);
		return authed(token -> transport.execute(TransportRequest.of("GET", path, token)));
	}

	/** Les appels de {@link #request} sont limités à l'API client. */
	static final String EXECUTOR_PATH_PREFIX = "/_matrix/client/";

	/**
	 * Appel authentifié pour un tiers (l'implémentation du chiffrement) :
	 * {@code GET}, {@code POST} ou {@code PUT}, sur un chemin de
	 * {@code /_matrix/client/} seulement. Le tiers ne voit jamais le jeton, et ne
	 * peut pas s'en servir ailleurs (média, API d'administration). Une requête
	 * invalide échoue avec une {@link MatrixException}, comme les autres échecs.
	 */
	@Override
	public CompletionStage<String> request(String method, String path, String jsonBody) {
		return dispatch(method, path, jsonBody).whenComplete((response, error) -> {
			if (error != null) {
				// Le message du serveur seul ne dit pas quelle requête a échoué
				Throwable cause = error;
				while (cause instanceof CompletionException && cause.getCause() != null) {
					cause = cause.getCause();
				}
				LOG.log(System.Logger.Level.WARNING, "Request {0} {1} failed: {2}", method, path, cause.getMessage());
				if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
					LOG.log(System.Logger.Level.DEBUG, "Body of the failed request {0} {1}: {2}", method, path,
							truncate(jsonBody, 500));
				}
			} else if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
				LOG.log(System.Logger.Level.DEBUG, "Request {0} {1} OK", method, path);
			}
		});
	}

	private static String truncate(String text, int max) {
		if (text == null) {
			return "<no body>";
		}
		return text.length() <= max ? text : text.substring(0, max) + "... (" + text.length() + " chars)";
	}

	private CompletionStage<String> dispatch(String method, String path, String jsonBody) {
		final String checked;
		try {
			checked = checkExecutorPath(path);
		} catch (MatrixException e) {
			return CompletableFuture.failedFuture(e);
		}
		String body = jsonBody == null ? "{}" : jsonBody;
		return switch (method == null ? "" : method) {
			case "GET" -> jsonBody == null
					? authed(token -> transport.get(checked, token))
					: CompletableFuture.failedFuture(new MatrixException("A GET request cannot have a body"));
			case "POST" -> authed(token -> transport.post(checked, token, body));
			case "PUT" -> authed(token -> transport.put(checked, token, body));
			default -> CompletableFuture.failedFuture(new MatrixException("Unsupported method: " + method));
		};
	}

	/**
	 * Chemin accepté : sous {@code /_matrix/client/}, sans segment {@code ..} (même
	 * encodé), sans caractère de contrôle, espace, antislash ni fragment. Sans ce
	 * contrôle, un {@code /_matrix/client/v3/../../_synapse/admin/...} sortirait du
	 * périmètre avec le jeton du bot.
	 */
	static String checkExecutorPath(String path) {
		if (path == null || !path.startsWith(EXECUTOR_PATH_PREFIX)) {
			throw new MatrixException("Request path must start with " + EXECUTOR_PATH_PREFIX);
		}
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			if (c <= 0x20 || c == 0x7f || c == '\\' || c == '#') {
				throw new MatrixException("Request path contains a forbidden character");
			}
		}
		int query = path.indexOf('?');
		String pathOnly = (query < 0 ? path : path.substring(0, query)).toLowerCase(Locale.ROOT);
		// Les points d'un identifiant (m.room.message) ne sont jamais encodés
		if (pathOnly.contains("%2e") || pathOnly.contains("/../") || pathOnly.endsWith("/..")
				|| pathOnly.contains("/./") || pathOnly.endsWith("/.")) {
			throw new MatrixException("Request path contains a dot segment");
		}
		return path;
	}

	private static boolean isTokenRejected(Throwable ex) {
		Throwable cause = ex;
		while (cause instanceof CompletionException && cause.getCause() != null) {
			cause = cause.getCause();
		}
		return cause instanceof MatrixServerException server && server.isTokenRejected();
	}

	/** GET /sync, sans filtre. */
	public CompletionStage<String> sync(String since, long timeoutMs) {
		return sync(since, timeoutMs, -1);
	}

	/** GET /sync, filtre d'historique initial seulement. */
	public CompletionStage<String> sync(String since, long timeoutMs, int initialLimit) {
		return sync(since, timeoutMs, initialLimit, List.of());
	}

	/**
	 * GET /sync.
	 *
	 * @param initialLimit
	 *            nombre maximal d'événements de timeline par salon renvoyés lors du
	 *            PREMIER sync (sans {@code since}). 0 = aucun historique. Valeur
	 *            négative = pas de limite imposée. Ignoré dès qu'un {@code since}
	 *            est fourni.
	 * @param roomIds
	 *            si non vide, le serveur ne renvoie que ces salons. Ce filtre est
	 *            envoyé à CHAQUE requête, pas seulement la première.
	 */
	public CompletionStage<String> sync(String since, long timeoutMs, int initialLimit, Collection<String> roomIds) {
		StringBuilder path = new StringBuilder(API_PREFIX).append("/sync?timeout=").append(timeoutMs);
		boolean incremental = since != null && !since.isBlank();
		if (incremental) {
			path.append("&since=").append(encode(since));
		}
		String filter = buildFilter(roomIds, incremental ? -1 : initialLimit);
		if (filter != null) {
			path.append("&filter=").append(encode(filter));
		}
		return authed(token -> transport.get(path.toString(), token));
	}

	/**
	 * Filtre /sync : {"room":{"rooms":[...],"timeline":{"limit":N}}} ; null si
	 * aucune contrainte.
	 */
	private static String buildFilter(Collection<String> roomIds, int timelineLimit) {
		ObjectNode room = MAPPER.createObjectNode();
		if (roomIds != null && !roomIds.isEmpty()) {
			ArrayNode rooms = room.putArray("rooms");
			roomIds.forEach(rooms::add);
		}
		if (timelineLimit >= 0) {
			room.putObject("timeline").put("limit", timelineLimit);
		}
		if (room.isEmpty())
			return null;
		return MAPPER.createObjectNode().set("room", room).toString();
	}

	/** PUT /rooms/{roomId}/send/m.room.message/{txnId} */
	public CompletionStage<String> sendMessage(String roomId, String txnId, String jsonBody) {
		return sendEvent(roomId, "m.room.message", txnId, jsonBody);
	}

	/**
	 * Envoie un événement de type quelconque ({@code m.room.message},
	 * {@code m.reaction}...) : {@code PUT /rooms/{roomId}/send/{type}/{txnId}}.
	 */
	public CompletionStage<String> sendEvent(String roomId, String eventType, String txnId, String jsonBody) {
		String path = API_PREFIX + "/rooms/" + encode(roomId) + "/send/" + encode(eventType) + "/" + encode(txnId);
		return authed(token -> transport.put(path, token, jsonBody));
	}

	/** PUT /rooms/{roomId}/redact/{eventId}/{txnId} */
	public CompletionStage<String> redactEvent(String roomId, String eventId, String txnId, String jsonBody) {
		String path = API_PREFIX + "/rooms/" + encode(roomId) + "/redact/" + encode(eventId) + "/" + encode(txnId);
		return authed(token -> transport.put(path, token, jsonBody));
	}

	/** POST /rooms/{roomId}/join */
	public CompletionStage<String> joinRoom(String roomId) {
		String path = API_PREFIX + "/rooms/" + encode(roomId) + "/join";
		return authed(token -> transport.post(path, token, "{}"));
	}

	/**
	 * POST /join/{roomIdOrAlias} : accepte un identifiant (!id:srv) ou un alias
	 * (#nom:srv). Sans effet si le compte est déjà membre. La réponse contient le
	 * room_id résolu.
	 */
	public CompletionStage<String> joinByIdOrAlias(String roomIdOrAlias) {
		String path = API_PREFIX + "/join/" + encode(roomIdOrAlias);
		return authed(token -> transport.post(path, token, "{}"));
	}

	/** POST /rooms/{roomId}/leave */
	public CompletionStage<String> leaveRoom(String roomId) {
		String path = API_PREFIX + "/rooms/" + encode(roomId) + "/leave";
		return authed(token -> transport.post(path, token, "{}"));
	}

	/** GET /account/whoami : identité (user_id, device_id) associée au token. */
	public CompletionStage<String> whoami() {
		return authed(token -> transport.get(API_PREFIX + "/account/whoami", token));
	}

	private String encode(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8);
	}
}
