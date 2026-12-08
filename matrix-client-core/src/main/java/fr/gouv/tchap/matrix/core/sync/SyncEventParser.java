package fr.gouv.tchap.matrix.core.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Parse la réponse /sync et extrait les événements timeline et les invitations.
 * Livraison at-least-once : la déduplication par event_id est faite par
 * SyncEngine.
 */
public class SyncEventParser {

	private final ObjectMapper mapper;

	public SyncEventParser(ObjectMapper mapper) {
		this.mapper = mapper;
	}

	public String extractNextBatch(String json) {
		try {
			return mapper.readTree(json).path("next_batch").asText(null);
		} catch (Exception e) {
			throw new RuntimeException("Invalid /sync response", e);
		}
	}

	/** Identifiants des salons où l'utilisateur est invité (rooms.invite). */
	public List<String> parseInvitedRoomIds(String json) {
		try {
			List<String> roomIds = new ArrayList<>();
			mapper.readTree(json).path("rooms").path("invite").fieldNames().forEachRemaining(roomIds::add);
			return roomIds;
		} catch (Exception e) {
			throw new RuntimeException("Invalid /sync response", e);
		}
	}

	/**
	 * Racine du thread d'un événement : {@code content.m.relates_to.event_id} quand
	 * {@code rel_type} vaut {@code m.thread}. Les autres relations (réponse simple,
	 * édition, réaction) ne sont pas des threads. Null si absent.
	 */
	private static String threadRootOf(JsonNode content) {
		JsonNode relatesTo = content.path("m.relates_to");
		if (!"m.thread".equals(relatesTo.path("rel_type").asText(null)))
			return null;
		JsonNode root = relatesTo.path("event_id");
		return root.isTextual() && !root.asText().isBlank() ? root.asText() : null;
	}

	/**
	 * Événement visé par une réponse :
	 * {@code content.m.relates_to.m.in_reply_to.event_id}. Dans un thread, la
	 * relation de réponse sert aussi de repli aux clients sans threads
	 * ({@code is_falling_back: true}) : ce n'est alors pas une vraie réponse. Null
	 * si absent.
	 */
	private static String replyToOf(JsonNode content) {
		JsonNode relatesTo = content.path("m.relates_to");
		if (relatesTo.path("is_falling_back").asBoolean(false))
			return null;
		JsonNode target = relatesTo.path("m.in_reply_to").path("event_id");
		return target.isTextual() && !target.asText().isBlank() ? target.asText() : null;
	}

	/**
	 * Message remplacé par une édition : {@code content.m.relates_to.event_id}
	 * quand {@code rel_type} vaut {@code m.replace}. Null si absent.
	 */
	private static String replacesOf(JsonNode content) {
		JsonNode relatesTo = content.path("m.relates_to");
		if (!"m.replace".equals(relatesTo.path("rel_type").asText(null)))
			return null;
		JsonNode target = relatesTo.path("event_id");
		return target.isTextual() && !target.asText().isBlank() ? target.asText() : null;
	}

	/**
	 * Vrai si la réponse porte des événements to-device : c'est par eux que
	 * arrivent les clés de salon, qui peuvent débloquer des événements en attente.
	 */
	public boolean hasToDeviceEvents(String json) {
		try {
			JsonNode events = mapper.readTree(json).path("to_device").path("events");
			return events.isArray() && !events.isEmpty();
		} catch (Exception e) {
			throw new RuntimeException("Invalid /sync response", e);
		}
	}

	/**
	 * Événement clair reconstruit à partir de l'événement chiffré reçu et de son
	 * contenu déchiffré : identifiant, salon, expéditeur et date viennent de
	 * l'enveloppe (le serveur), le type et le contenu du déchiffrement. Les
	 * relations (thread, réponse, édition) sont relues dans le contenu clair : à
	 * l'extérieur, elles ne sont pas fiables. L'événement rendu est marqué
	 * {@link MatrixEvent#encrypted() chiffré}.
	 *
	 * @throws IllegalArgumentException
	 *             si le type manque ou si le contenu n'est pas un objet JSON
	 */
	public MatrixEvent decrypted(MatrixEvent envelope, String type, String contentJson) {
		if (type == null || type.isBlank()) {
			throw new IllegalArgumentException("Decrypted event has no type");
		}
		JsonNode content;
		try {
			content = mapper.readTree(contentJson);
		} catch (Exception e) {
			throw new IllegalArgumentException("Decrypted content is not valid JSON", e);
		}
		if (content == null || !content.isObject()) {
			throw new IllegalArgumentException("Decrypted content is not a JSON object");
		}
		return new MatrixEvent(envelope.eventId(), envelope.roomId(), envelope.sender(), type, content.toString(),
				envelope.timestamp(), threadRootOf(content), replyToOf(content), replacesOf(content), true);
	}

	public List<MatrixEvent> parseEvents(String json) {
		List<MatrixEvent> events = new ArrayList<>();
		try {
			JsonNode root = mapper.readTree(json);
			JsonNode join = root.path("rooms").path("join");
			if (join.isMissingNode())
				return events;

			join.properties().forEach(roomEntry -> {
				String roomId = roomEntry.getKey();
				JsonNode timeline = roomEntry.getValue().path("timeline").path("events");
				if (!timeline.isArray())
					return;
				for (JsonNode ev : timeline) {
					String eventId = ev.path("event_id").asText(null);
					if (eventId == null)
						continue;
					String sender = ev.path("sender").asText(null);
					String type = ev.path("type").asText(null);
					long ts = ev.path("origin_server_ts").asLong(0L);
					JsonNode content = ev.path("content");
					events.add(new MatrixEvent(eventId, roomId, sender, type, content.toString(),
							Instant.ofEpochMilli(ts), threadRootOf(content), replyToOf(content), replacesOf(content)));
				}
			});
		} catch (Exception e) {
			throw new RuntimeException("Invalid /sync response", e);
		}
		return events;
	}
}
