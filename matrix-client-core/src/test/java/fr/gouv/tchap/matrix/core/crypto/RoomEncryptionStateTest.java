package fr.gouv.tchap.matrix.core.crypto;

import static org.junit.jupiter.api.Assertions.*;

import fr.gouv.tchap.matrix.client.MatrixRequestExecutor;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.exception.MatrixServerException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RoomEncryptionStateTest {

	private final List<String> requests = new ArrayList<>();
	private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
	private volatile CompletionStage<String> answer = CompletableFuture.completedFuture("{}");

	private final MatrixRequestExecutor executor = (method, path, body) -> {
		requests.add(method + " " + path);
		return answer;
	};
	private final RoomEncryptionState state = new RoomEncryptionState(executor, now::get);

	private static MatrixServerException server(int status) {
		return new MatrixServerException("HTTP " + status + ": {}", status, null, false);
	}

	private static Throwable failureOf(CompletionStage<?> stage) {
		CompletionException e = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
		return e.getCause();
	}

	@Test
	void roomWithEncryptionState_isEncrypted_andKnownForever() {
		assertTrue(state.isEncrypted("!r:s").toCompletableFuture().join());
		now.set(now.get().plus(Duration.ofDays(1)));
		assertTrue(state.isEncrypted("!r:s").toCompletableFuture().join());

		assertEquals(List.of("GET /_matrix/client/v3/rooms/%21r%3As/state/m.room.encryption"), requests);
	}

	@Test
	void notFound_meansNotEncrypted_andIsRememberedBrieflyOnly() {
		answer = CompletableFuture.failedFuture(server(404));

		assertFalse(state.isEncrypted("!r:s").toCompletableFuture().join());
		assertFalse(state.isEncrypted("!r:s").toCompletableFuture().join());
		assertEquals(1, requests.size());

		now.set(now.get().plus(RoomEncryptionState.NOT_ENCRYPTED_TTL).plusSeconds(1));
		assertFalse(state.isEncrypted("!r:s").toCompletableFuture().join());
		assertEquals(2, requests.size());
	}

	@Test
	void markEncrypted_overridesTheNegativeAnswerWithoutAnyRequest() {
		answer = CompletableFuture.failedFuture(server(404));
		assertFalse(state.isEncrypted("!r:s").toCompletableFuture().join());

		state.markEncrypted("!r:s");

		assertTrue(state.isEncrypted("!r:s").toCompletableFuture().join());
		assertEquals(1, requests.size());
	}

	@Test
	void serverError_failsInsteadOfAnsweringNotEncrypted_andIsNotRemembered() {
		answer = CompletableFuture.failedFuture(server(500));

		assertInstanceOf(MatrixServerException.class, failureOf(state.isEncrypted("!r:s")));
		assertInstanceOf(MatrixServerException.class, failureOf(state.isEncrypted("!r:s")));
		assertEquals(2, requests.size());
	}

	@Test
	void otherErrors_failToo() {
		answer = CompletableFuture.failedFuture(new MatrixException("network down"));

		assertInstanceOf(MatrixException.class, failureOf(state.isEncrypted("!r:s")));
	}

	@Test
	void roomsAreIndependent() {
		state.markEncrypted("!a:s");
		answer = CompletableFuture.failedFuture(server(404));

		assertTrue(state.isEncrypted("!a:s").toCompletableFuture().join());
		assertFalse(state.isEncrypted("!b:s").toCompletableFuture().join());
	}
}
