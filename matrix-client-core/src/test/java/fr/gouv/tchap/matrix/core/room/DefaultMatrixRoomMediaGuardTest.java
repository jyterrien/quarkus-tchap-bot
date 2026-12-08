package fr.gouv.tchap.matrix.core.room;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.exception.MatrixServerException;
import fr.gouv.tchap.matrix.media.MediaService;
import fr.gouv.tchap.matrix.message.MessageReceipt;
import fr.gouv.tchap.matrix.message.MessageService;
import fr.gouv.tchap.matrix.message.OutgoingMessage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Une pièce jointe n'est jamais téléversée en clair pour un salon chiffré. */
class DefaultMatrixRoomMediaGuardTest {

	private final MessageService messages = mock(MessageService.class);
	private final MediaService media = mock(MediaService.class);
	private final byte[] file = {1, 2, 3};

	private DefaultMatrixRoom room(Function<String, CompletionStage<Boolean>> check) {
		doReturn(CompletableFuture.completedFuture(OutgoingMessage.text("pic"))).when(media).prepareMessage(any(),
				any(), any(), any());
		doReturn(CompletableFuture.completedFuture(new MessageReceipt("$sent"))).when(messages).send(any(), any());
		return new DefaultMatrixRoom("!r:s", messages, media, check);
	}

	private static Throwable failureOf(CompletionStage<?> stage) {
		CompletionException e = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
		return e.getCause();
	}

	@Test
	void encryptedRoom_refusesBeforeAnyUpload() {
		DefaultMatrixRoom room = room(id -> CompletableFuture.completedFuture(true));

		Throwable failure = failureOf(room.sendMedia(file, "image/png", "pic.png", null));

		assertInstanceOf(MatrixException.class, failure);
		verify(media, never()).prepareMessage(any(), any(), any(), any());
		verify(media, never()).upload(any(), any(), any());
		verify(messages, never()).send(any(), any());
	}

	@Test
	void clearRoom_uploadsAndSends() {
		DefaultMatrixRoom room = room(id -> CompletableFuture.completedFuture(false));

		MessageReceipt receipt = room.sendMedia(file, "image/png", "pic.png", null).toCompletableFuture().join();

		assertEquals("$sent", receipt.eventId());
		verify(media).prepareMessage(file, "image/png", "pic.png", null);
	}

	@Test
	void unknownEncryption_refusesBeforeAnyUpload() {
		DefaultMatrixRoom room = room(
				id -> CompletableFuture.failedFuture(new MatrixServerException("HTTP 500: {}", 500, null, false)));

		Throwable failure = failureOf(room.sendMedia(file, "image/png", "pic.png", null));

		assertInstanceOf(MatrixServerException.class, failure);
		verify(media, never()).prepareMessage(any(), any(), any(), any());
	}

	@Test
	void theCheckIsAskedForThisRoom() {
		String[] asked = new String[1];
		DefaultMatrixRoom room = room(id -> {
			asked[0] = id;
			return CompletableFuture.completedFuture(false);
		});

		room.sendMedia(file, "image/png", "pic.png", null).toCompletableFuture().join();

		assertEquals("!r:s", asked[0]);
	}

	@Test
	void withoutCheck_behavesAsBefore() {
		DefaultMatrixRoom room = room(null);

		room.sendMedia(file, "image/png", "pic.png", null).toCompletableFuture().join();

		verify(media).prepareMessage(file, "image/png", "pic.png", null);
	}
}
