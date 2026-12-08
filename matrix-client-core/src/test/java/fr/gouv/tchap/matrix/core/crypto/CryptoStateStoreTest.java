package fr.gouv.tchap.matrix.core.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Contrat de {@link CryptoStateStore}, vérifié sur les deux implémentations. */
class CryptoStateStoreTest {

	@TempDir
	Path dir;

	/** Le magasin à tester : « memory » ou « file » (dans un dossier propre au test). */
	private CryptoStateStore store(String kind) {
		return "memory".equals(kind) ? new InMemoryCryptoStateStore() : new FileCryptoStateStore(dir.resolve("state"));
	}

	private static byte[] bytes(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void putThenGet_returnsTheValue_andAbsentKeysAreEmpty(String kind) {
		CryptoStateStore store = store(kind);

		assertTrue(store.get("olm:account").isEmpty());
		store.put("olm:account", bytes("secret"));

		assertArrayEquals(bytes("secret"), store.get("olm:account").orElseThrow());
		assertTrue(store.get("olm:other").isEmpty());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void put_overwrites(String kind) {
		CryptoStateStore store = store(kind);
		store.put("k", bytes("one"));
		store.put("k", bytes("two, longer"));

		assertArrayEquals(bytes("two, longer"), store.get("k").orElseThrow());
		store.put("k", bytes("x"));
		assertArrayEquals(bytes("x"), store.get("k").orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void emptyValue_isKept(String kind) {
		CryptoStateStore store = store(kind);
		store.put("k", new byte[0]);

		assertArrayEquals(new byte[0], store.get("k").orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void delete_removesTheKey_andIgnoresAbsentOnes(String kind) {
		CryptoStateStore store = store(kind);
		store.put("k", bytes("v"));

		store.delete("k");
		store.delete("never-there");

		assertTrue(store.get("k").isEmpty());
		assertTrue(store.keys("").isEmpty());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void keys_returnsThoseWithThePrefix(String kind) {
		CryptoStateStore store = store(kind);
		store.put("session:a", bytes("1"));
		store.put("session:b", bytes("2"));
		store.put("account", bytes("3"));

		assertEquals(Set.of("session:a", "session:b"), Set.copyOf(store.keys("session:")));
		assertEquals(Set.of("session:a", "session:b", "account"), Set.copyOf(store.keys("")));
		assertTrue(store.keys("nothing").isEmpty());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void unusualKeys_areDistinctAndSafe(String kind) {
		CryptoStateStore store = store(kind);
		List<String> keys = List.of("Key", "key", "../../escape", "a/b\\c", "..", "clé:été:日本", "x".repeat(2_000),
				"with space", "%41");
		for (String key : keys) {
			store.put(key, bytes("v:" + key.length() + key.hashCode()));
		}

		for (String key : keys) {
			assertArrayEquals(bytes("v:" + key.length() + key.hashCode()), store.get(key).orElseThrow(), key);
		}
		assertEquals(Set.copyOf(keys), Set.copyOf(store.keys("")));
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void values_areCopied(String kind) {
		CryptoStateStore store = store(kind);
		byte[] value = bytes("abc");
		store.put("k", value);
		value[0] = 'X';

		byte[] read = store.get("k").orElseThrow();
		assertArrayEquals(bytes("abc"), read);
		read[0] = 'Y';
		assertArrayEquals(bytes("abc"), store.get("k").orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(strings = { "memory", "file" })
	void nullAndEmptyKeys_areRejected(String kind) {
		CryptoStateStore store = store(kind);

		assertThrows(NullPointerException.class, () -> store.get(null));
		assertThrows(NullPointerException.class, () -> store.put(null, new byte[0]));
		assertThrows(NullPointerException.class, () -> store.put("k", null));
		assertThrows(NullPointerException.class, () -> store.keys(null));
		if (store instanceof FileCryptoStateStore) {
			assertThrows(IllegalArgumentException.class, () -> store.put("", new byte[0]));
		}
	}

	@Test
	void file_survivesANewInstance() {
		Path state = dir.resolve("state");
		new FileCryptoStateStore(state).put("olm:account", bytes("pickled"));

		FileCryptoStateStore reopened = new FileCryptoStateStore(state);

		assertArrayEquals(bytes("pickled"), reopened.get("olm:account").orElseThrow());
		assertEquals(List.of("olm:account"), reopened.keys("olm:"));
	}

	@Test
	void file_createsTheDirectoryOnlyOnFirstWrite_andLeavesNoTemporaryFile() throws IOException {
		Path state = dir.resolve("deep/state");
		FileCryptoStateStore store = new FileCryptoStateStore(state);
		assertFalse(Files.exists(state));
		assertTrue(store.get("k").isEmpty());
		assertTrue(store.keys("").isEmpty());
		assertFalse(Files.exists(state));

		store.put("k", bytes("v"));

		try (Stream<Path> files = Files.list(state)) {
			List<String> names = files.map(p -> p.getFileName().toString()).toList();
			assertEquals(1, names.size());
			assertTrue(names.get(0).endsWith(".bin"));
		}
	}

	@Test
	void file_isPrivateToItsOwner() throws IOException {
		Path state = dir.resolve("state");
		new FileCryptoStateStore(state).put("k", bytes("v"));
		assumeTrue(Files.getFileStore(state).supportsFileAttributeView("posix"));

		assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
				PosixFilePermission.OWNER_EXECUTE), Files.getPosixFilePermissions(state));
		try (Stream<Path> files = Files.list(state)) {
			Path file = files.findFirst().orElseThrow();
			assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
					Files.getPosixFilePermissions(file));
		}
	}

	@Test
	void file_ignoresForeignFilesWhenListing() throws IOException {
		Path state = dir.resolve("state");
		FileCryptoStateStore store = new FileCryptoStateStore(state);
		store.put("real", bytes("v"));
		Files.write(state.resolve("garbage.bin"), bytes("not a state file"));
		Files.write(state.resolve("short.bin"), new byte[] { 1 });
		Files.write(state.resolve("notes.txt"), bytes("hello"));

		assertEquals(List.of("real"), store.keys(""));
	}

	@Test
	void file_refusesAFileThatBelongsToAnotherKey() throws IOException {
		Path state = dir.resolve("state");
		FileCryptoStateStore store = new FileCryptoStateStore(state);
		store.put("a", bytes("va"));
		store.put("b", bytes("vb"));
		Path fileOfA;
		Path fileOfB;
		try (Stream<Path> files = Files.list(state)) {
			List<Path> all = files.sorted().toList();
			fileOfA = all.get(0);
			fileOfB = all.get(1);
		}
		// Un fichier recopié sous le nom d'une autre clé ne doit pas être pris pour elle
		byte[] content = Files.readAllBytes(fileOfA);
		Files.write(fileOfB, content);

		assertThrows(java.io.UncheckedIOException.class, () -> {
			store.get("a");
			store.get("b");
		});
	}
}
