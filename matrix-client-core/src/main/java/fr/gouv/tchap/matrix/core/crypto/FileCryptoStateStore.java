package fr.gouv.tchap.matrix.core.crypto;

import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * État du chiffrement dans un répertoire, un fichier par clé.
 *
 * <p>
 * Le nom du fichier est l'empreinte SHA-256 de la clé : toute clé est admise
 * (longueur, majuscules, séparateurs, {@code ..}), sans collision sur les
 * systèmes de fichiers qui ignorent la casse. La clé est écrite en tête du
 * fichier, d'où {@link #keys} la relit. Format : longueur de la clé (4 octets),
 * clé (UTF-8), valeur.
 *
 * <p>
 * Les valeurs sont opaques : ce magasin ne les chiffre pas, c'est le service de
 * chiffrement qui protège les secrets (voir {@code CryptoContext#storeKey()}).
 * Répertoire et fichiers sont créés lisibles par leur seul propriétaire quand
 * le système le permet. Écriture atomique (fichier temporaire, synchronisé sur
 * disque, puis renommage) : un arrêt brutal laisse l'ancienne ou la nouvelle
 * valeur, jamais un fichier tronqué.
 *
 * <p>
 * Pensé pour un seul processus par répertoire : deux bots sur le même
 * répertoire se corrompraient mutuellement leurs sessions.
 */
public class FileCryptoStateStore implements CryptoStateStore {

	private static final System.Logger LOG = System.getLogger(FileCryptoStateStore.class.getName());
	private static final String SUFFIX = ".bin";
	private static final String TMP_SUFFIX = ".tmp";
	/**
	 * Borne de lecture d'une clé : un fichier étranger ne fait pas allouer plus.
	 */
	private static final int MAX_KEY_BYTES = 64 * 1024;

	private final Path directory;

	public FileCryptoStateStore(Path directory) {
		this.directory = Objects.requireNonNull(directory, "directory is required").toAbsolutePath();
	}

	@Override
	public synchronized Optional<byte[]> get(String key) {
		Path file = fileOf(key);
		try {
			if (!Files.exists(file)) {
				return Optional.empty();
			}
			byte[] content = Files.readAllBytes(file);
			byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
			int header = 4 + keyBytes.length;
			if (content.length < header || ByteBuffer.wrap(content).getInt() != keyBytes.length
					|| !java.util.Arrays.equals(content, 4, header, keyBytes, 0, keyBytes.length)) {
				throw new IOException("unexpected content: not the file of this key");
			}
			return Optional.of(java.util.Arrays.copyOfRange(content, header, content.length));
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot read crypto state file " + file, e);
		}
	}

	@Override
	public synchronized void put(String key, byte[] value) {
		Objects.requireNonNull(value, "value is required");
		Path file = fileOf(key);
		Path tmp = file.resolveSibling(file.getFileName() + TMP_SUFFIX);
		byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
		ByteBuffer content = ByteBuffer.allocate(4 + keyBytes.length + value.length);
		content.putInt(keyBytes.length).put(keyBytes).put(value).flip();
		try {
			createPrivateDirectory();
			Files.deleteIfExists(tmp);
			createPrivateFile(tmp);
			try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
				while (content.hasRemaining()) {
					channel.write(content);
				}
				channel.force(true);
			}
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot write crypto state file " + file, e);
		}
	}

	@Override
	public synchronized void delete(String key) {
		Path file = fileOf(key);
		try {
			Files.deleteIfExists(file);
			Files.deleteIfExists(file.resolveSibling(file.getFileName() + TMP_SUFFIX));
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot delete crypto state file " + file, e);
		}
	}

	@Override
	public synchronized List<String> keys(String prefix) {
		Objects.requireNonNull(prefix, "prefix is required");
		List<String> keys = new ArrayList<>();
		if (!Files.isDirectory(directory)) {
			return keys;
		}
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
			for (Path file : files) {
				String key = readKey(file);
				if (key != null && key.startsWith(prefix)) {
					keys.add(key);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot list crypto state directory " + directory, e);
		}
		return keys;
	}

	/**
	 * Clé inscrite en tête d'un fichier ; null (et avertissement) s'il n'en est pas
	 * un.
	 */
	private static String readKey(Path file) {
		try (InputStream in = Files.newInputStream(file); DataInputStream data = new DataInputStream(in)) {
			int length = data.readInt();
			if (length <= 0 || length > MAX_KEY_BYTES || length > Files.size(file) - 4) {
				throw new IOException("invalid key length");
			}
			String key = new String(data.readNBytes(length), StandardCharsets.UTF_8);
			return file.getFileName().toString().equals(name(key)) ? key : null;
		} catch (IOException e) {
			LOG.log(System.Logger.Level.WARNING, "Ignoring {0} in the crypto state directory: {1}", file.getFileName(),
					e.getMessage());
			return null;
		}
	}

	private Path fileOf(String key) {
		Objects.requireNonNull(key, "key is required");
		if (key.isEmpty()) {
			throw new IllegalArgumentException("key must not be empty");
		}
		return directory.resolve(name(key));
	}

	private static String name(String key) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest) + SUFFIX;
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is not available", e);
		}
	}

	/** rwx------ quand le système est POSIX ; sinon permissions par défaut. */
	private void createPrivateDirectory() throws IOException {
		if (Files.isDirectory(directory)) {
			return;
		}
		try {
			Files.createDirectories(directory,
					PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
		} catch (UnsupportedOperationException e) {
			Files.createDirectories(directory);
		}
	}

	/** rw------- quand le système est POSIX ; sinon permissions par défaut. */
	private static void createPrivateFile(Path path) throws IOException {
		try {
			Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		} catch (UnsupportedOperationException e) {
			Files.createFile(path);
		}
	}
}
