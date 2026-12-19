package fr.gouv.tchap.matrix.core.sync;

import static fr.gouv.tchap.matrix.core.HttpTransportMocks.awaitGets;
import static fr.gouv.tchap.matrix.core.HttpTransportMocks.scriptedGet;
import static org.junit.jupiter.api.Assertions.*;

import fr.gouv.tchap.matrix.core.transport.MatrixHttpApi;
import fr.gouv.tchap.matrix.crypto.CryptoContext;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.DecryptionResult;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Traitement des événements chiffrés par {@link SyncEngine}. */
class SyncEngineCryptoTest {

	private static final String CLEAR = "{\"msgtype\":\"m.text\",\"body\":\"hi\","
			+ "\"m.relates_to\":{\"rel_type\":\"m.thread\",\"event_id\":\"$root\"}}";

	/** Service programmable ; trace l'ordre des appels. */
	private static final class FakeCrypto implements CryptoService {
		final List<String> calls = new CopyOnWriteArrayList<>();
		volatile Function<MatrixEvent, CompletionStage<DecryptionResult>> decryptor;
		volatile Function<String, CompletionStage<Void>> syncHandler = json -> CompletableFuture.completedFuture(null);

		@Override
		public String name() {
			return "fake";
		}

		@Override
		public CompletionStage<Void> start(CryptoContext context) {
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public CompletionStage<Void> onSync(String json) {
			calls.add("onSync");
			return syncHandler.apply(json);
		}

		@Override
		public CompletionStage<String> encrypt(String roomId, String eventType, String contentJson) {
			return CompletableFuture.failedFuture(new UnsupportedOperationException());
		}

		@Override
		public CompletionStage<DecryptionResult> decrypt(MatrixEvent encrypted) {
			calls.add("decrypt:" + encrypted.eventId());
			return decryptor.apply(encrypted);
		}

		@Override
		public void close() {
		}
	}

	private static String event(String id, String type) {
		return "{\"event_id\":\"" + id + "\",\"sender\":\"@u:s\",\"type\":\"" + type
				+ "\",\"origin_server_ts\":1,\"content\":{\"algorithm\":\"m.megolm.v1.aes-sha2\",\"ciphertext\":\"x\"}}";
	}

	private static String response(int batch, boolean toDevice, String... events) {
		return "{\"next_batch\":\"s" + batch + "\","
				+ (toDevice ? "\"to_device\":{\"events\":[{\"type\":\"m.room.encrypted\",\"sender\":\"@u:s\"}]}," : "")
				+ "\"rooms\":{\"join\":{\"!r:s\":{\"timeline\":{\"events\":[" + String.join(",", events) + "]}}}}}";
	}

	private static void eventually(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + 5_000_000_000L;
		while (!condition.getAsBoolean()) {
			assertTrue(System.nanoTime() < deadline, "condition not met in time");
			Thread.sleep(10);
		}
	}

	private static SyncEngine engine(HttpTransport transport, FakeCrypto crypto, InMemorySyncTokenStore store,
			List<MatrixEvent> delivered) {
		SyncEngine engine = new SyncEngine(new MatrixHttpApi(transport, "tok"), store, delivered::add, 0, 100);
		engine.useCrypto(crypto);
		return engine;
	}

	private static void runUntilGets(SyncEngine engine, HttpTransport transport, int gets) {
		engine.start().toCompletableFuture().join();
		try {
			awaitGets(transport, gets);
		} finally {
			engine.stop().toCompletableFuture().join();
		}
	}

	@Test
	void decryptedEvent_isDeliveredWithClearTypeContentAndRelations() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture
				.completedFuture(DecryptionResult.decrypted("m.room.message", CLEAR, "curve", "ed"));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 3);

		assertEquals(1, delivered.size());
		MatrixEvent ev = delivered.get(0);
		assertEquals("$e1", ev.eventId());
		assertEquals("!r:s", ev.roomId());
		assertEquals("@u:s", ev.sender());
		assertEquals("m.room.message", ev.type());
		assertTrue(ev.content().contains("\"body\":\"hi\""));
		assertEquals("$root", ev.threadRootId());
		assertTrue(ev.encrypted());
	}

	@Test
	void onSync_isCalledBeforeDecrypt() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture
				.completedFuture(DecryptionResult.decrypted("m.room.message", CLEAR, null, null));
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), new CopyOnWriteArrayList<>()), transport,
				2);

		assertEquals("onSync", crypto.calls.get(0));
		assertEquals("decrypt:$e1", crypto.calls.get(1));
	}

	@Test
	void unencryptedEvents_areDeliveredWithoutDecryption() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture.failedFuture(new AssertionError("must not be called"));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.message")));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 3);

		assertEquals(1, delivered.size());
		assertEquals("m.room.message", delivered.get(0).type());
		assertFalse(delivered.get(0).encrypted());
		assertFalse(crypto.calls.stream().anyMatch(c -> c.startsWith("decrypt")));
	}

	@Test
	void missingKey_isRetriedAfterToDeviceEvents_andDeliveredOnce() {
		FakeCrypto crypto = new FakeCrypto();
		java.util.concurrent.atomic.AtomicBoolean keyArrived = new java.util.concurrent.atomic.AtomicBoolean();
		crypto.syncHandler = json -> {
			if (json.contains("to_device")) {
				keyArrived.set(true);
			}
			return CompletableFuture.completedFuture(null);
		};
		crypto.decryptor = ev -> CompletableFuture.completedFuture(keyArrived.get()
				? DecryptionResult.decrypted("m.room.message", CLEAR, null, null)
				: DecryptionResult.missingKey("no session"));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		// 1re réponse : l'événement sans clé ; 2e : la clé (to-device), sans nouvel
		// événement
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")), response(2, true));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 5);

		assertEquals(1, delivered.size());
		assertEquals("$e1", delivered.get(0).eventId());
		assertEquals("m.room.message", delivered.get(0).type());
	}

	@Test
	void missingKey_isNotRetriedWithoutToDeviceEvents() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture.completedFuture(DecryptionResult.missingKey("no session"));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")), response(2, false));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 5);

		assertTrue(delivered.isEmpty());
		assertEquals(1, crypto.calls.stream().filter(c -> c.startsWith("decrypt")).count());
	}

	@Test
	void failedDecryption_isNotDelivered_norRetried_andDoesNotBlockOthers() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> "$bad".equals(ev.eventId())
				? CompletableFuture.completedFuture(DecryptionResult.failed("corrupted"))
				: CompletableFuture.completedFuture(DecryptionResult.decrypted("m.room.message", CLEAR, null, null));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(
				response(1, false, event("$bad", "m.room.encrypted"), event("$ok", "m.room.encrypted")),
				response(2, true));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 5);

		assertEquals(List.of("$ok"), delivered.stream().map(MatrixEvent::eventId).toList());
		assertEquals(1, crypto.calls.stream().filter(c -> c.equals("decrypt:$bad")).count());
	}

	@Test
	void decryptException_isTreatedAsFailure_andOtherEventsAreStillDelivered() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> {
			if ("$bad".equals(ev.eventId())) {
				throw new IllegalStateException("boom");
			}
			return CompletableFuture.completedFuture(DecryptionResult.decrypted("m.room.message", CLEAR, null, null));
		};
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(
				response(1, false, event("$bad", "m.room.encrypted"), event("$ok", "m.room.encrypted")));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 3);

		assertEquals(List.of("$ok"), delivered.stream().map(MatrixEvent::eventId).toList());
	}

	@Test
	void unusableClearContent_isDropped() {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture
				.completedFuture(DecryptionResult.decrypted("m.room.message", "not json", null, null));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));

		runUntilGets(engine(transport, crypto, new InMemorySyncTokenStore(), delivered), transport, 3);

		assertTrue(delivered.isEmpty());
	}

	@Test
	void tokenAndLoop_waitForDecryptionToComplete() throws Exception {
		FakeCrypto crypto = new FakeCrypto();
		CompletableFuture<DecryptionResult> gate = new CompletableFuture<>();
		crypto.decryptor = ev -> gate;
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		InMemorySyncTokenStore store = new InMemorySyncTokenStore();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));
		SyncEngine engine = engine(transport, crypto, store, delivered);

		engine.start().toCompletableFuture().join();
		try {
			eventually(() -> crypto.calls.contains("decrypt:$e1"));
			Thread.sleep(200);
			// déchiffrement en cours : rien de livré, token inchangé, pas de 2e /sync
			assertTrue(delivered.isEmpty());
			assertTrue(store.load().toCompletableFuture().join().isEmpty());

			gate.complete(DecryptionResult.decrypted("m.room.message", CLEAR, null, null));
			eventually(() -> !delivered.isEmpty());
			eventually(() -> store.load().toCompletableFuture().join().isPresent());
			assertEquals("s1", store.load().toCompletableFuture().join().get());
		} finally {
			engine.stop().toCompletableFuture().join();
		}
	}

	@Test
	void onSyncFailure_deliversNothing_andKeepsTheToken() throws Exception {
		FakeCrypto crypto = new FakeCrypto();
		crypto.syncHandler = json -> CompletableFuture.failedFuture(new IllegalStateException("crypto down"));
		crypto.decryptor = ev -> CompletableFuture
				.completedFuture(DecryptionResult.decrypted("m.room.message", CLEAR, null, null));
		List<MatrixEvent> delivered = new CopyOnWriteArrayList<>();
		InMemorySyncTokenStore store = new InMemorySyncTokenStore();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));
		SyncEngine engine = engine(transport, crypto, store, delivered);

		engine.start().toCompletableFuture().join();
		try {
			eventually(() -> crypto.calls.contains("onSync"));
			Thread.sleep(200);
			assertTrue(delivered.isEmpty());
			assertTrue(store.load().toCompletableFuture().join().isEmpty());
			assertFalse(crypto.calls.stream().anyMatch(c -> c.startsWith("decrypt")));
		} finally {
			engine.stop().toCompletableFuture().join();
		}
	}

	@Test
	void eventsAreDeliveredOnTheEngineThread_withTheStarterClassLoader_evenIfCryptoCompletesElsewhere()
			throws Exception {
		FakeCrypto crypto = new FakeCrypto();
		crypto.decryptor = ev -> CompletableFuture.supplyAsync(
				() -> DecryptionResult.decrypted("m.room.message", CLEAR, null, null),
				task -> new Thread(task, "crypto-callback").start());
		crypto.syncHandler = json -> CompletableFuture.supplyAsync(() -> null,
				task -> new Thread(task, "crypto-callback").start());
		List<String> threads = new CopyOnWriteArrayList<>();
		List<ClassLoader> loaders = new CopyOnWriteArrayList<>();
		HttpTransport transport = scriptedGet(response(1, false, event("$e1", "m.room.encrypted")));
		SyncEngine engine = new SyncEngine(new MatrixHttpApi(transport, "tok"), new InMemorySyncTokenStore(), ev -> {
			threads.add(Thread.currentThread().getName());
			loaders.add(Thread.currentThread().getContextClassLoader());
		}, 0, 100);
		engine.useCrypto(crypto);
		ClassLoader starterLoader = new ClassLoader(getClass().getClassLoader()) {
		};
		ClassLoader previous = Thread.currentThread().getContextClassLoader();
		Thread.currentThread().setContextClassLoader(starterLoader);
		try {
			engine.start().toCompletableFuture().join();
		} finally {
			Thread.currentThread().setContextClassLoader(previous);
		}
		try {
			eventually(() -> !threads.isEmpty());
		} finally {
			engine.stop().toCompletableFuture().join();
		}

		assertEquals("tchap-sync", threads.get(0));
		assertSame(starterLoader, loaders.get(0));
	}
}
