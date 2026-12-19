package fr.gouv.tchap.matrix.core.client;

import static fr.gouv.tchap.matrix.core.HttpTransportMocks.awaitGets;
import static fr.gouv.tchap.matrix.core.HttpTransportMocks.scriptedGet;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import fr.gouv.tchap.matrix.client.ClientStatus;
import fr.gouv.tchap.matrix.core.auth.StaticTokenProvider;
import fr.gouv.tchap.matrix.core.sync.InMemorySyncTokenStore;
import fr.gouv.tchap.matrix.crypto.CryptoContext;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Démarrage et arrêt de {@link DefaultMatrixClient} avec chiffrement. */
class DefaultMatrixClientCryptoTest {

	private static final String WHOAMI = "{\"user_id\":\"@bot:s\",\"device_id\":\"DEV1\"}";

	private final CryptoService crypto = mock(CryptoService.class);
	private final CryptoStateStore store = mock(CryptoStateStore.class);
	private final byte[] key = new byte[32];

	private DefaultMatrixClient client(HttpTransport transport) {
		doReturn(CompletableFuture.completedFuture(null)).when(crypto).start(any());
		doReturn(CompletableFuture.completedFuture(null)).when(crypto).onSync(any());
		return new DefaultMatrixClient(transport, new StaticTokenProvider("tok"), "@bot:s",
				new InMemorySyncTokenStore(), ev -> {
				}, MatrixClientOptions.defaults(), new CryptoOptions(crypto, null, store, key));
	}

	@Test
	void start_verifiesTheSession_thenStartsTheServiceWithTheDeviceIdentity() {
		HttpTransport transport = scriptedGet(WHOAMI, "{\"next_batch\":\"s1\"}");
		DefaultMatrixClient client = client(transport);

		client.start().toCompletableFuture().join();
		try {
			assertEquals(ClientStatus.RUNNING, client.status());
			ArgumentCaptor<CryptoContext> context = ArgumentCaptor.forClass(CryptoContext.class);
			verify(crypto).start(context.capture());
			assertEquals("@bot:s", context.getValue().userId());
			assertEquals("DEV1", context.getValue().deviceId());
			assertSame(store, context.getValue().store());
			assertArrayEquals(key, context.getValue().storeKey());
			assertNotNull(context.getValue().requests());
			awaitGets(transport, 2);
			verify(crypto, org.mockito.Mockito.atLeastOnce()).onSync(any());
		} finally {
			client.stop().toCompletableFuture().join();
		}
	}

	@Test
	void stop_neverClosesAServiceTheApplicationProvided() {
		HttpTransport transport = scriptedGet(WHOAMI, "{\"next_batch\":\"s1\"}");
		DefaultMatrixClient client = client(transport);
		client.start().toCompletableFuture().join();

		client.stop().toCompletableFuture().join();

		verify(crypto, never()).close();
		assertEquals(ClientStatus.STOPPED, client.status());
	}

	@Test
	void serviceFailure_failsTheStart_marksTheClientFailed_andNeverStartsTheSync() {
		HttpTransport transport = scriptedGet(WHOAMI, "{\"next_batch\":\"s1\"}");
		DefaultMatrixClient client = client(transport);
		doReturn(CompletableFuture.failedFuture(new MatrixException("broken"))).when(crypto).start(any());

		CompletionException e = assertThrows(CompletionException.class,
				() -> client.start().toCompletableFuture().join());

		assertInstanceOf(MatrixException.class, e.getCause());
		assertEquals(ClientStatus.FAILED, client.status());
		verify(transport, org.mockito.Mockito.times(1)).get(any(), any());
		verify(crypto, never()).onSync(any());
	}

	@Test
	void missingDeviceId_failsTheStart() {
		HttpTransport transport = scriptedGet("{\"user_id\":\"@bot:s\"}");
		DefaultMatrixClient client = client(transport);

		CompletionException e = assertThrows(CompletionException.class,
				() -> client.start().toCompletableFuture().join());

		assertInstanceOf(MatrixException.class, e.getCause());
		assertEquals(ClientStatus.FAILED, client.status());
		verify(crypto, never()).start(any());
	}

	@Test
	void withoutServiceOnTheClasspath_constructionFailsClearly() {
		HttpTransport transport = scriptedGet("{}");

		IllegalStateException e = assertThrows(IllegalStateException.class, () -> new DefaultMatrixClient(transport,
				new StaticTokenProvider("tok"), "@bot:s", new InMemorySyncTokenStore(), ev -> {
				}, MatrixClientOptions.defaults(), new CryptoOptions(null, null, store, null)));

		assertTrue(e.getMessage().contains("encryption service"));
	}

	@Test
	void cryptoOptions_neverShowTheKey_andCopyIt() {
		CryptoOptions options = new CryptoOptions(crypto, null, store, key);

		assertFalse(options.toString().contains("0, 0"));
		assertTrue(options.toString().contains("***"));
		key[0] = 9;
		assertEquals(0, options.storeKey()[0]);
		options.storeKey()[1] = 9;
		assertEquals(0, options.storeKey()[1]);
	}

	@Test
	void roomMedia_inAnEncryptedRoom_isRefusedBeforeTheUpload() {
		HttpTransport transport = mock(HttpTransport.class);
		doReturn(CompletableFuture.completedFuture("{\"algorithm\":\"m.megolm.v1.aes-sha2\"}")).when(transport).get(
				org.mockito.ArgumentMatchers.eq("/_matrix/client/v3/rooms/%21r%3As/state/m.room.encryption"), any());
		DefaultMatrixClient client = client(transport);

		CompletionException e = assertThrows(CompletionException.class, () -> client.room("!r:s")
				.sendMedia(new byte[]{1}, "image/png", "p.png", null).toCompletableFuture().join());

		assertInstanceOf(MatrixException.class, e.getCause());
		verify(transport, never()).post(any(), any(), any());
		verify(transport, never()).put(any(), any(), any());
	}

	@Test
	void eventObservers_runWithTheStarterClassLoader_evenWhenTheServiceStartsOnAnotherThread() throws Exception {
		// Le service termine son démarrage sur un thread au chargeur système (pool
		// commun)
		doReturn(CompletableFuture.supplyAsync(() -> (Void) null, task -> {
			Thread thread = new Thread(task, "crypto-callback");
			thread.setContextClassLoader(ClassLoader.getSystemClassLoader());
			thread.start();
		})).when(crypto).start(any());
		doReturn(CompletableFuture.completedFuture(null)).when(crypto).onSync(any());
		List<ClassLoader> loaders = new CopyOnWriteArrayList<>();
		String sync = "{\"next_batch\":\"s1\",\"rooms\":{\"join\":{\"!r:s\":{\"timeline\":{\"events\":["
				+ "{\"event_id\":\"$e1\",\"sender\":\"@u:s\",\"type\":\"m.room.message\",\"origin_server_ts\":1,"
				+ "\"content\":{\"msgtype\":\"m.text\",\"body\":\"hi\"}}]}}}}}";
		HttpTransport transport = scriptedGet(WHOAMI, sync);
		DefaultMatrixClient client = new DefaultMatrixClient(transport, new StaticTokenProvider("tok"), "@bot:s",
				new InMemorySyncTokenStore(), ev -> loaders.add(Thread.currentThread().getContextClassLoader()),
				MatrixClientOptions.defaults(), new CryptoOptions(crypto, null, store, key));
		ClassLoader starterLoader = new ClassLoader(getClass().getClassLoader()) {
		};
		ClassLoader previous = Thread.currentThread().getContextClassLoader();
		Thread.currentThread().setContextClassLoader(starterLoader);
		try {
			client.start().toCompletableFuture().join();
		} finally {
			Thread.currentThread().setContextClassLoader(previous);
		}
		try {
			long deadline = System.nanoTime() + 5_000_000_000L;
			while (loaders.isEmpty() && System.nanoTime() < deadline) {
				Thread.sleep(10);
			}
			assertFalse(loaders.isEmpty());
			assertSame(starterLoader, loaders.get(0));
		} finally {
			client.stop().toCompletableFuture().join();
		}
	}
}
