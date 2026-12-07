package fr.gouv.tchap.matrix.core.transport;

import static fr.gouv.tchap.matrix.core.HttpTransportMocks.answeringEmptyJson;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import fr.gouv.tchap.matrix.exception.MatrixException;
import fr.gouv.tchap.matrix.transport.HttpTransport;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link MatrixHttpApi#request} : appels offerts à l'implémentation du
 * chiffrement.
 */
class MatrixHttpApiRequestTest {

	private final HttpTransport transport = answeringEmptyJson();
	private final MatrixHttpApi api = new MatrixHttpApi(transport, "tok");

	private static void assertRejected(CompletionStage<String> stage) {
		CompletionException e = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
		assertInstanceOf(MatrixException.class, e.getCause());
	}

	@Test
	void get_withoutBody_usesGetWithToken() {
		api.request("GET", "/_matrix/client/v3/keys/changes?from=a&to=b", null).toCompletableFuture().join();

		verify(transport).get("/_matrix/client/v3/keys/changes?from=a&to=b", "tok");
		verifyNoMoreInteractions(transport);
	}

	@Test
	void post_sendsBody() {
		api.request("POST", "/_matrix/client/v3/keys/query", "{\"device_keys\":{}}").toCompletableFuture().join();

		verify(transport).post("/_matrix/client/v3/keys/query", "tok", "{\"device_keys\":{}}");
		verifyNoMoreInteractions(transport);
	}

	@Test
	void put_sendsBody() {
		api.request("PUT", "/_matrix/client/v3/sendToDevice/m.room.encrypted/t1", "{\"messages\":{}}")
				.toCompletableFuture().join();

		verify(transport).put("/_matrix/client/v3/sendToDevice/m.room.encrypted/t1", "tok", "{\"messages\":{}}");
		verifyNoMoreInteractions(transport);
	}

	@Test
	void post_withoutBody_sendsEmptyObject() {
		api.request("POST", "/_matrix/client/v3/keys/upload", null).toCompletableFuture().join();

		verify(transport).post("/_matrix/client/v3/keys/upload", "tok", "{}");
	}

	@Test
	void get_withBody_isRejected() {
		assertRejected(api.request("GET", "/_matrix/client/v3/keys/changes", "{}"));
		verifyNoInteractions(transport);
	}

	@ParameterizedTest
	@ValueSource(strings = {"DELETE", "PATCH", "get", ""})
	void unsupportedMethod_isRejected(String method) {
		assertRejected(api.request(method, "/_matrix/client/v3/sync", null));
		verifyNoInteractions(transport);
	}

	@Test
	void nullMethod_isRejected() {
		assertRejected(api.request(null, "/_matrix/client/v3/sync", null));
		verifyNoInteractions(transport);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "v3/keys/query", "/_matrix/media/v3/upload", "/_synapse/admin/v1/users",
			"//evil.example/_matrix/client/", "/_matrix/client"})
	void pathOutsideClientApi_isRejected(String path) {
		assertRejected(api.request("GET", path, null));
		verifyNoInteractions(transport);
	}

	@Test
	void nullPath_isRejected() {
		assertRejected(api.request("GET", null, null));
		verifyNoInteractions(transport);
	}

	@ParameterizedTest
	@ValueSource(strings = {"/_matrix/client/v3/../../_synapse/admin/v1/users", "/_matrix/client/v3/..",
			"/_matrix/client/v3/%2e%2e/%2E%2e/admin", "/_matrix/client/v3/./sync", "/_matrix/client/v3/a b",
			"/_matrix/client/v3/a\\b", "/_matrix/client/v3/a#frag", "/_matrix/client/v3/a\nb"})
	void dotSegmentsAndForbiddenCharacters_areRejected(String path) {
		assertRejected(api.request("GET", path, null));
		verifyNoInteractions(transport);
	}

	@Test
	void encodedIdentifiersAndDottedTypes_areAccepted() {
		String path = "/_matrix/client/v3/rooms/%21room%3Aserver/send/m.room.encrypted/t.1?x=a%2Fb";
		assertEquals("{}", api.request("PUT", path, "{}").toCompletableFuture().join());
		verify(transport).put(path, "tok", "{}");
	}
}
