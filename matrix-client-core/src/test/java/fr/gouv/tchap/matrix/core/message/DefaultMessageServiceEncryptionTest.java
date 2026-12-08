package fr.gouv.tchap.matrix.core.message;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import fr.gouv.tchap.matrix.core.crypto.RoomEncryptionState;
import fr.gouv.tchap.matrix.core.transport.MatrixHttpApi;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.exception.MatrixServerException;
import fr.gouv.tchap.matrix.media.MxcUri;
import fr.gouv.tchap.matrix.message.MediaAttachment;
import fr.gouv.tchap.matrix.message.OutgoingMessage;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Envoi dans un salon chiffré : {@link DefaultMessageService} avec chiffrement.
 */
class DefaultMessageServiceEncryptionTest {

	private static final String STATE_PATH = "/_matrix/client/v3/rooms/%21r%3As/state/m.room.encryption";
	private static final String ENCRYPTED = "{\"algorithm\":\"m.megolm.v1.aes-sha2\",\"ciphertext\":\"zzz\"}";

	private final HttpTransport transport = mock(HttpTransport.class);
	private final CryptoService crypto = mock(CryptoService.class);
	private final MatrixHttpApi api = new MatrixHttpApi(transport, "tok");

	private DefaultMessageService service(CryptoService cryptoService) {
		return new DefaultMessageService(api, () -> "txn42", new RoomEncryptionState(api), cryptoService);
	}

	private void roomIsEncrypted() {
		doReturn(CompletableFuture.completedFuture("{\"algorithm\":\"m.megolm.v1.aes-sha2\"}")).when(transport)
				.get(eq(STATE_PATH), any());
	}

	private void roomIsNotEncrypted() {
		doReturn(CompletableFuture.failedFuture(new MatrixServerException("HTTP 404: {}", 404, "M_NOT_FOUND", false)))
				.when(transport).get(eq(STATE_PATH), any());
	}

	private void sendingWorks() {
		doReturn(CompletableFuture.completedFuture("{\"event_id\":\"$sent\"}")).when(transport).put(any(), any(),
				any());
		doReturn(CompletableFuture.completedFuture(ENCRYPTED)).when(crypto).encrypt(any(), any(), any());
	}

	private static Throwable failureOf(CompletionStage<?> stage) {
		CompletionException e = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
		return e.getCause();
	}

	@Test
	void textInEncryptedRoom_isEncryptedAndSentAsEncryptedEvent() {
		roomIsEncrypted();
		sendingWorks();

		String eventId = service(crypto).sendText("!r:s", "secret").toCompletableFuture().join().eventId();

		assertEquals("$sent", eventId);
		ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
		verify(crypto).encrypt(eq("!r:s"), eq("m.room.message"), content.capture());
		assertTrue(content.getValue().contains("\"body\":\"secret\""));
		verify(transport).put(eq("/_matrix/client/v3/rooms/%21r%3As/send/m.room.encrypted/txn42"), eq("tok"),
				eq(ENCRYPTED));
		verify(transport, never()).put(any(), any(), eq(content.getValue()));
	}

	@Test
	void textInClearRoom_isSentAsBefore_withoutEncryption() {
		roomIsNotEncrypted();
		sendingWorks();

		service(crypto).sendText("!r:s", "hello").toCompletableFuture().join();

		verify(crypto, never()).encrypt(any(), any(), any());
		verify(transport).put(eq("/_matrix/client/v3/rooms/%21r%3As/send/m.room.message/txn42"), eq("tok"), any());
	}

	@Test
	void reactionInEncryptedRoom_isEncryptedWithItsOwnType() {
		roomIsEncrypted();
		sendingWorks();

		service(crypto).react("!r:s", "$e", "👍").toCompletableFuture().join();

		verify(crypto).encrypt(eq("!r:s"), eq("m.reaction"), any());
		verify(transport).put(eq("/_matrix/client/v3/rooms/%21r%3As/send/m.room.encrypted/txn42"), eq("tok"),
				eq(ENCRYPTED));
	}

	@Test
	void editInEncryptedRoom_isEncrypted() {
		roomIsEncrypted();
		sendingWorks();

		service(crypto).edit("!r:s", "$e", OutgoingMessage.text("fixed")).toCompletableFuture().join();

		ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
		verify(crypto).encrypt(eq("!r:s"), eq("m.room.message"), content.capture());
		assertTrue(content.getValue().contains("m.replace"));
		verify(transport).put(eq("/_matrix/client/v3/rooms/%21r%3As/send/m.room.encrypted/txn42"), eq("tok"),
				eq(ENCRYPTED));
	}

	@Test
	void redaction_isNeverEncrypted_andDoesNotLookTheRoomUp() {
		sendingWorks();

		service(crypto).redact("!r:s", "$e", "oops").toCompletableFuture().join();

		verify(crypto, never()).encrypt(any(), any(), any());
		verify(transport, never()).get(any(), any());
		verify(transport).put(eq("/_matrix/client/v3/rooms/%21r%3As/redact/%24e/txn42"), eq("tok"), any());
	}

	@Test
	void mediaInEncryptedRoom_isRefused_andNothingIsSent() {
		roomIsEncrypted();
		sendingWorks();
		MediaAttachment media = MediaAttachment.of(new MxcUri("srv", "abc"), "image/png", 10);

		Throwable failure = failureOf(service(crypto).send("!r:s", OutgoingMessage.image("pic", media)));

		assertInstanceOf(MatrixException.class, failure);
		verify(crypto, never()).encrypt(any(), any(), any());
		verify(transport, never()).put(any(), any(), any());
	}

	@Test
	void roomLookupFailure_failsTheSend_insteadOfSendingInClear() {
		doReturn(CompletableFuture.failedFuture(new MatrixServerException("HTTP 500: {}", 500, null, false)))
				.when(transport).get(eq(STATE_PATH), any());
		sendingWorks();

		Throwable failure = failureOf(service(crypto).sendText("!r:s", "secret"));

		assertInstanceOf(MatrixServerException.class, failure);
		verify(transport, never()).put(any(), any(), any());
	}

	@Test
	void encryptedRoomWithoutEncryptionService_failsInsteadOfSendingInClear() {
		roomIsEncrypted();
		sendingWorks();

		Throwable failure = failureOf(service(null).sendText("!r:s", "secret"));

		assertInstanceOf(MatrixException.class, failure);
		verify(transport, never()).put(any(), any(), any());
	}

	@Test
	void encryptionFailure_failsTheSend() {
		roomIsEncrypted();
		sendingWorks();
		doReturn(CompletableFuture.failedFuture(new MatrixException("no session"))).when(crypto).encrypt(any(), any(),
				any());

		Throwable failure = failureOf(service(crypto).sendText("!r:s", "secret"));

		assertInstanceOf(MatrixException.class, failure);
		verify(transport, never()).put(any(), any(), any());
	}
}
