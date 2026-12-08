package fr.gouv.tchap.matrix.core.message;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.gouv.tchap.matrix.core.crypto.RoomEncryptionState;
import fr.gouv.tchap.matrix.core.transport.MatrixHttpApi;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.message.MessageReceipt;
import fr.gouv.tchap.matrix.message.MediaAttachment;
import fr.gouv.tchap.matrix.message.MessageService;
import fr.gouv.tchap.matrix.message.OutgoingMessage;
import fr.gouv.tchap.matrix.message.TransactionIdGenerator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public class DefaultMessageService implements MessageService {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final MatrixHttpApi api;
	private final TransactionIdGenerator txnGenerator;

	/** Null sans chiffrement : tout part en clair, comme avant. */
	private final RoomEncryptionState encryption;
	private final CryptoService crypto;

	public DefaultMessageService(MatrixHttpApi api, TransactionIdGenerator txnGenerator) {
		this(api, txnGenerator, null, null);
	}

	/**
	 * Avec chiffrement : dans un salon chiffré, messages, éditions et réactions
	 * partent en {@code m.room.encrypted} (les suppressions ne sont jamais
	 * chiffrées). Si la nature du salon ne peut être établie, l'envoi échoue.
	 */
	public DefaultMessageService(MatrixHttpApi api, TransactionIdGenerator txnGenerator, RoomEncryptionState encryption,
			CryptoService crypto) {
		this.api = api;
		this.txnGenerator = txnGenerator;
		this.encryption = encryption;
		this.crypto = crypto;
	}

	/**
	 * Envoie un événement de salon, chiffré si le salon l'est. {@code attachment} :
	 * le contenu référence un fichier déjà téléversé, en clair : les pièces jointes
	 * chiffrées ne sont pas gérées, l'envoi dans un salon chiffré est donc refusé
	 * plutôt que de laisser croire que le fichier est protégé.
	 */
	private CompletionStage<String> sendRoomEvent(String roomId, String eventType, String txnId, String contentJson,
			boolean attachment) {
		if (encryption == null) {
			return api.sendEvent(roomId, eventType, txnId, contentJson);
		}
		return encryption.isEncrypted(roomId).thenCompose(encrypted -> {
			if (!encrypted) {
				return api.sendEvent(roomId, eventType, txnId, contentJson);
			}
			if (attachment) {
				return CompletableFuture.<String>failedFuture(new MatrixException(
						"Sending a media message to an encrypted room is not supported: the file would be stored unencrypted"));
			}
			if (crypto == null) {
				return CompletableFuture.<String>failedFuture(
						new MatrixException("Room " + roomId + " is encrypted but no encryption service is available"));
			}
			return crypto.encrypt(roomId, eventType, contentJson).thenCompose(
					encryptedContent -> api.sendEvent(roomId, "m.room.encrypted", txnId, encryptedContent));
		});
	}

	@Override
	public CompletionStage<MessageReceipt> sendText(String roomId, String body) {
		return send(roomId, OutgoingMessage.text(body));
	}

	@Override
	public CompletionStage<MessageReceipt> sendNotice(String roomId, String body) {
		return send(roomId, OutgoingMessage.notice(body));
	}

	@Override
	public CompletionStage<MessageReceipt> sendTextInThread(String roomId, String threadRootId, String body) {
		return send(roomId, OutgoingMessage.text(body).inThread(requireThreadRoot(threadRootId)));
	}

	@Override
	public CompletionStage<MessageReceipt> sendNoticeInThread(String roomId, String threadRootId, String body) {
		return send(roomId, OutgoingMessage.notice(body).inThread(requireThreadRoot(threadRootId)));
	}

	@Override
	public CompletionStage<MessageReceipt> send(String roomId, OutgoingMessage message) {
		Objects.requireNonNull(message, "message is required");
		String txnId = txnGenerator.next();
		return sendRoomEvent(roomId, "m.room.message", txnId, toContent(message).toString(), message.media() != null)
				.thenApply(response -> new MessageReceipt(extractEventId(response)));
	}

	@Override
	public CompletionStage<MessageReceipt> edit(String roomId, String eventId, OutgoingMessage newContent) {
		requireText(eventId, "eventId");
		Objects.requireNonNull(newContent, "newContent is required");
		if (newContent.replyToEventId() != null || newContent.threadRootId() != null) {
			throw new IllegalArgumentException("An edit cannot change the reply or thread relation of a message");
		}
		if (newContent.type().isMedia()) {
			throw new IllegalArgumentException("Editing a media message is not supported");
		}
		String txnId = txnGenerator.next();
		return sendRoomEvent(roomId, "m.room.message", txnId, toEditContent(eventId, newContent).toString(), false)
				.thenApply(response -> new MessageReceipt(extractEventId(response)));
	}

	@Override
	public CompletionStage<MessageReceipt> react(String roomId, String eventId, String key) {
		requireText(eventId, "eventId");
		requireText(key, "key");
		String txnId = txnGenerator.next();
		ObjectNode content = MAPPER.createObjectNode();
		ObjectNode relatesTo = content.putObject("m.relates_to");
		relatesTo.put("rel_type", "m.annotation");
		relatesTo.put("event_id", eventId);
		relatesTo.put("key", key);
		return sendRoomEvent(roomId, "m.reaction", txnId, content.toString(), false)
				.thenApply(response -> new MessageReceipt(extractEventId(response)));
	}

	@Override
	public CompletionStage<MessageReceipt> redact(String roomId, String eventId, String reason) {
		requireText(eventId, "eventId");
		String txnId = txnGenerator.next();
		ObjectNode content = MAPPER.createObjectNode();
		if (reason != null && !reason.isBlank()) {
			content.put("reason", reason);
		}
		return api.redactEvent(roomId, eventId, txnId, content.toString())
				.thenApply(response -> new MessageReceipt(extractEventId(response)));
	}

	/**
	 * Contenu {@code m.room.message}. Ordre des champs : msgtype, body, format et
	 * formatted_body, puis m.relates_to.
	 */
	static ObjectNode toContent(OutgoingMessage message) {
		ObjectNode content = baseContent(message);
		addRelation(content, message);
		return content;
	}

	/**
	 * msgtype, body, format + formatted_body s'il y a une version HTML, puis, pour
	 * un message média, url, filename et info.
	 */
	private static ObjectNode baseContent(OutgoingMessage message) {
		ObjectNode content = MAPPER.createObjectNode().put("msgtype", message.type().msgtype()).put("body",
				message.body());
		if (message.formattedBody() != null) {
			content.put("format", "org.matrix.custom.html").put("formatted_body", message.formattedBody());
		}
		if (message.media() != null) {
			addMedia(content, message.media());
		}
		return content;
	}

	/**
	 * Contenu d'un média : {@code url}, {@code filename} (Matrix 1.10, permet à
	 * {@code body} d'être une légende) et {@code info} (mimetype, size, w, h,
	 * duration), chaque champ seulement s'il est connu.
	 */
	private static void addMedia(ObjectNode content, MediaAttachment media) {
		content.put("url", media.url());
		if (media.filename() != null) {
			content.put("filename", media.filename());
		}
		ObjectNode info = MAPPER.createObjectNode();
		if (media.mimeType() != null) {
			info.put("mimetype", media.mimeType());
		}
		if (media.size() != null) {
			info.put("size", media.size());
		}
		if (media.width() != null) {
			info.put("w", media.width());
		}
		if (media.height() != null) {
			info.put("h", media.height());
		}
		if (media.durationMs() != null) {
			info.put("duration", media.durationMs());
		}
		if (!info.isEmpty()) {
			content.set("info", info);
		}
	}

	/**
	 * Édition : le nouveau contenu est dans {@code m.new_content} ; le contenu de
	 * premier niveau est un repli (« * texte ») pour les clients qui ne gèrent pas
	 * les éditions.
	 */
	static ObjectNode toEditContent(String replacedEventId, OutgoingMessage newContent) {
		ObjectNode content = MAPPER.createObjectNode().put("msgtype", newContent.type().msgtype()).put("body",
				"* " + newContent.body());
		if (newContent.formattedBody() != null) {
			content.put("format", "org.matrix.custom.html").put("formatted_body", "* " + newContent.formattedBody());
		}
		content.set("m.new_content", baseContent(newContent));
		ObjectNode relatesTo = content.putObject("m.relates_to");
		relatesTo.put("rel_type", "m.replace");
		relatesTo.put("event_id", replacedEventId);
		return content;
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + " is required");
		}
	}

	/**
	 * Relations (Matrix 1.4) :
	 * <ul>
	 * <li>réponse simple : {@code m.in_reply_to} seul ;</li>
	 * <li>thread seul : {@code m.thread} avec une réponse de repli
	 * ({@code is_falling_back: true}) vers la racine, faute de connaître le dernier
	 * message du thread : les clients sans threads l'affichent comme une réponse à
	 * la racine ;</li>
	 * <li>réponse dans un thread : {@code m.thread} avec {@code m.in_reply_to}
	 * pointant vraiment le message visé ({@code is_falling_back: false}).</li>
	 * </ul>
	 */
	private static void addRelation(ObjectNode content, OutgoingMessage message) {
		String root = message.threadRootId();
		String replyTo = message.replyToEventId();
		if (root == null && replyTo == null) {
			return;
		}
		ObjectNode relatesTo = content.putObject("m.relates_to");
		if (root == null) {
			relatesTo.putObject("m.in_reply_to").put("event_id", replyTo);
			return;
		}
		relatesTo.put("rel_type", "m.thread");
		relatesTo.put("event_id", root);
		relatesTo.put("is_falling_back", replyTo == null);
		relatesTo.putObject("m.in_reply_to").put("event_id", replyTo == null ? root : replyTo);
	}

	private static String requireThreadRoot(String threadRootId) {
		if (threadRootId == null || threadRootId.isBlank()) {
			throw new IllegalArgumentException("threadRootId is required");
		}
		return threadRootId;
	}

	private static String extractEventId(String response) {
		try {
			JsonNode eventId = MAPPER.readTree(response).path("event_id");
			if (!eventId.isTextual() || eventId.asText().isBlank()) {
				throw new MatrixException("Missing event_id in send response: " + response);
			}
			return eventId.asText();
		} catch (MatrixException e) {
			throw e;
		} catch (Exception e) {
			throw new MatrixException("Invalid send response: " + response, e);
		}
	}
}
