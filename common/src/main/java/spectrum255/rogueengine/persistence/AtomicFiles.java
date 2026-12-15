package spectrum255.rogueengine.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class AtomicFiles {
	// Windows rejects a concurrent MoveFileEx against the same target with AccessDeniedException, so
	// writes to one path are serialized inside this JVM. Entries are reference counted and dropped once
	// the last writer leaves, otherwise every path ever written would stay in the map forever.
	private static final ConcurrentHashMap<Path, LockRef> TARGET_LOCKS = new ConcurrentHashMap<>();

	// A handle held outside this JVM (indexer, backup agent, file-system filter) blocks the replacement
	// just as long as it stays open, so the move is retried for a bounded window before giving up.
	private static final int MOVE_ATTEMPTS = 10;
	private static final long MOVE_RETRY_MILLIS = 50L;

	private static final class LockRef {
		private final Object lock = new Object();
		private int waiters;
	}

	private AtomicFiles() {
	}

	public static void writeAtomic(Path target, byte[] content) throws IOException {
		Path normalizedTarget = target.toAbsolutePath().normalize();
		LockRef reference = TARGET_LOCKS.compute(normalizedTarget, (key, existing) -> {
			LockRef value = existing == null ? new LockRef() : existing;
			value.waiters++;
			return value;
		});
		try {
			synchronized (reference.lock) {
				Files.createDirectories(normalizedTarget.getParent());
				Path temporary = normalizedTarget.resolveSibling(normalizedTarget.getFileName() + ".tmp-" + UUID.randomUUID());
				try {
					try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
						ByteBuffer buffer = ByteBuffer.wrap(content);
						while (buffer.hasRemaining()) {
							channel.write(buffer);
						}
						channel.force(true);
					}
					moveWithRetry(temporary, normalizedTarget);
				} catch (IOException exception) {
					deleteTemporary(temporary, exception);
					throw exception;
				}
			}
		} finally {
			TARGET_LOCKS.computeIfPresent(normalizedTarget, (key, value) -> --value.waiters == 0 ? null : value);
		}
	}

	/**
	 * Reads {@code target}, or returns {@code null} when it does not exist. A handle held outside this
	 * JVM blocks the read exactly like it blocks the move, so sharing violations are retried too.
	 */
	public static byte[] readIfPresent(Path target) throws IOException {
		Path normalizedTarget = target.toAbsolutePath().normalize();
		for (int attempt = 1; ; attempt++) {
			try {
				return Files.readAllBytes(normalizedTarget);
			} catch (NoSuchFileException missing) {
				return null;
			} catch (AccessDeniedException failure) {
				if (attempt >= MOVE_ATTEMPTS) {
					throw failure;
				}
				try {
					Thread.sleep(MOVE_RETRY_MILLIS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw failure;
				}
			}
		}
	}

	/**
	 * Always throws {@code original}, so a cleanup failure can never replace the failure that caused it.
	 */
	static void deleteTemporary(Path temporary, IOException original) throws IOException {
		try {
			Files.deleteIfExists(temporary);
		} catch (IOException cleanupFailure) {
			original.addSuppressed(cleanupFailure);
		}
		throw original;
	}

	static void moveWithRetry(Path source, Path target) throws IOException {
		for (int attempt = 0; attempt < MOVE_ATTEMPTS; attempt++) {
			try {
				Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				return;
			} catch (AccessDeniedException failure) {
				// Windows reports both ERROR_SHARING_VIOLATION and ERROR_ACCESS_DENIED as AccessDeniedException.
				// Anything else (missing source, atomic move unsupported, full disk) can never succeed on a
				// retry, so it propagates immediately.
				if (attempt + 1 == MOVE_ATTEMPTS) {
					throw failure;
				}
				try {
					Thread.sleep(MOVE_RETRY_MILLIS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw failure;
				}
			}
		}
	}

	/**
	 * Deletes a file or an empty directory, retrying the short window in which a handle that was just
	 * closed still blocks the removal. Only sharing violations are retried: a missing file is success and
	 * anything else will not improve on a second attempt.
	 */
	public static void deleteWithRetry(Path target) throws IOException {
		Path normalizedTarget = target.toAbsolutePath().normalize();
		for (int attempt = 1; ; attempt++) {
			try {
				Files.deleteIfExists(normalizedTarget);
				return;
			} catch (NoSuchFileException missing) {
				return;
			} catch (DirectoryNotEmptyException | AccessDeniedException failure) {
				if (failure instanceof DirectoryNotEmptyException || attempt >= MOVE_ATTEMPTS) {
					throw failure;
				}
				sleepBeforeRetry(failure);
			}
		}
	}

	private static void sleepBeforeRetry(IOException failure) throws IOException {
		try {
			Thread.sleep(MOVE_RETRY_MILLIS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw failure;
		}
	}

	public static void verifyManagedPath(Path root, Path candidate) throws IOException {
		Path normalizedRoot = root.toAbsolutePath().normalize();
		// The root is the operator's own choice, so only a plain symlink is refused there; a linked world folder
		// is a deployment they picked, not something an archive or an id argument smuggled in.
		rejectSymbolicLink(normalizedRoot);
		verifyContained(normalizedRoot, candidate);
	}

	/**
	 * Containment for a root that may itself be a link, which is every root the operator picked rather than a name
	 * this mod composed. Only the segments under it are walked, because that is the part an archive entry, an
	 * identifier, or a command argument controls.
	 */
	public static void verifyContained(Path root, Path candidate) throws IOException {
		Path normalizedRoot = root.toAbsolutePath().normalize();
		Path normalizedCandidate = candidate.toAbsolutePath().normalize();
		if (!normalizedCandidate.startsWith(normalizedRoot)) {
			throw new IOException("Path escapes managed root: " + normalizedCandidate);
		}
		Path current = normalizedRoot;
		for (Path segment : normalizedRoot.relativize(normalizedCandidate)) {
			current = current.resolve(segment);
			rejectReparsePoint(current);
		}
	}

	public static void moveDirectorySameVolume(Path source, Path target) throws IOException {
		Path normalizedSource = source.toAbsolutePath().normalize();
		Path normalizedTarget = target.toAbsolutePath().normalize();
		if (!Files.isDirectory(normalizedSource, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Source directory does not exist: " + normalizedSource);
		}
		if (Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Target already exists: " + normalizedTarget);
		}
		rejectReparsePoint(normalizedSource);
		Files.createDirectories(normalizedTarget.getParent());
		FileStore sourceStore = Files.getFileStore(normalizedSource);
		FileStore targetStore = Files.getFileStore(normalizedTarget.getParent());
		if (!sourceStore.equals(targetStore)) {
			throw new IOException("Source and target are on different volumes");
		}
		moveDirectoryWithRetry(normalizedSource, normalizedTarget);
	}

	/**
	 * Renames a directory. A handle held on any file inside the tree blocks the rename with
	 * AccessDeniedException exactly like it blocks a file replacement, so the same bounded retry applies.
	 */
	public static void moveDirectoryWithRetry(Path source, Path target) throws IOException {
		for (int attempt = 1; ; attempt++) {
			try {
				Files.move(source, target);
				return;
			} catch (AccessDeniedException failure) {
				if (attempt >= MOVE_ATTEMPTS) {
					throw failure;
				}
				try {
					Thread.sleep(MOVE_RETRY_MILLIS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw failure;
				}
			}
		}
	}

	/**
	 * Deletes {@code <name>.tmp-<uuid>} leftovers under {@code root}. A kill between the write and the move strands
	 * them, nothing reads them, and only an operator walking the tree ever notices. A temporary lives for
	 * microseconds, so anything older than {@code olderThanMillis} belongs to a dead writer; a directory we cannot
	 * walk is reported through the returned failure rather than treated as clean.
	 */
	public static int reclaimStaleTemporaries(Path root, long olderThanMillis) throws IOException {
		Path normalizedRoot = root.toAbsolutePath().normalize();
		if (!Files.isDirectory(normalizedRoot)) {
			return 0;
		}
		long deadline = System.currentTimeMillis() - olderThanMillis;
		int[] reclaimed = new int[1];
		try (var walk = Files.walk(normalizedRoot)) {
			for (Path candidate : (Iterable<Path>) walk::iterator) {
				String name = candidate.getFileName().toString();
				int marker = name.indexOf(".tmp-");
				if (marker < 1 || name.length() - marker != ".tmp-".length() + 36) {
					continue;
				}
				try {
					if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
							&& Files.getLastModifiedTime(candidate).toMillis() < deadline) {
						Files.deleteIfExists(candidate);
						reclaimed[0]++;
					}
				} catch (IOException failure) {
					// A locked leftover belongs to a writer that is still alive; skip it, the next sweep gets it.
					continue;
				}
			}
		}
		return reclaimed[0];
	}

	private static void rejectSymbolicLink(Path path) throws IOException {
		if (Files.isSymbolicLink(path)) {
			throw new IOException("Symbolic links are not allowed: " + path);
		}
	}

	private static void rejectReparsePoint(Path path) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		rejectSymbolicLink(path);
		// A Windows junction is a reparse point that Files.isSymbolicLink does not report, and comparing a path
		// with its own real path proves nothing, because opening a junction already yields the target and the two
		// file keys agree. The name is what gives it away: a real child lives under its real parent at exactly its
		// own last segment.
		Path parent = path.getParent();
		if (parent == null || !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		if (!path.toRealPath().equals(parent.toRealPath().resolve(path.getFileName()))) {
			throw new IOException("Reparse points are not allowed: " + path);
		}
	}
}
