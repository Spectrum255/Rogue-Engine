package spectrum255.rogueengine.inventory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;

public final class PlayerInventoryStore {
	private final Path root;

	public PlayerInventoryStore(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	public Path root() {
		return root;
	}

	public Path path(UUID playerId, UUID instanceId) {
		try {
			AtomicFiles.verifyManagedPath(root, root.resolve(playerId.toString()).resolve(instanceId + ".dat"));
			return root.resolve(playerId.toString()).resolve(instanceId + ".dat");
		} catch (IOException exception) {
			throw new IllegalArgumentException("Invalid inventory path", exception);
		}
	}

	public Path playerDirectory(UUID playerId) {
		try {
			AtomicFiles.verifyManagedPath(root, root.resolve(playerId.toString()));
			return root.resolve(playerId.toString());
		} catch (IOException exception) {
			throw new IllegalArgumentException("Invalid inventory path", exception);
		}
	}

	public void write(PlayerInventoryRecord record) throws IOException {
		Path target = path(record.playerId(), record.instanceId());
		byte[] previous = AtomicFiles.readIfPresent(target);
		if (previous != null) {
			AtomicFiles.writeAtomic(target.resolveSibling(target.getFileName() + ".bak"), previous);
		}
		AtomicFiles.writeAtomic(target, serialize(record));
	}

	private static byte[] serialize(PlayerInventoryRecord record) throws IOException {
		CompoundTag tag = new CompoundTag();
		tag.putInt("schema_version", record.schemaVersion());
		tag.putString("player_id", record.playerId().toString());
		tag.putString("instance_id", record.instanceId().toString());
		tag.putString("phase", record.phase().name());
		tag.putBoolean("transition_applied", record.transitionApplied());
		tag.putBoolean("has_outside", record.hasOutside());
		tag.put("outside", record.outside().data());
		tag.put("inside", record.inside().data());
		if (record.source() != null) {
			tag.putString("source", record.source().identifier().toString());
		}
		if (record.destination() != null) {
			tag.putString("destination", record.destination().identifier().toString());
		}
		if (record.txSeq() != 0L) {
			tag.putLong("tx_seq", record.txSeq());
		}
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		NbtIo.writeCompressed(tag, output);
		return output.toByteArray();
	}

	/**
	 * The staging file for one transaction: {@code <instance>.pending-<seq>}, in the same player directory as the
	 * live record. Its suffix is disjoint from {@code .dat}, {@code .dat.bak} and {@code .dat.tmp-<uuid>}, so a
	 * staging leftover is never mistaken for a session, a backup, or an atomic-write temporary.
	 */
	public Path stagedPath(UUID playerId, UUID instanceId, long seq) {
		try {
			Path staged = root.resolve(playerId.toString()).resolve(instanceId + ".pending-" + seq);
			AtomicFiles.verifyManagedPath(root, staged);
			return staged;
		} catch (IOException exception) {
			throw new IllegalArgumentException("Invalid staged inventory path", exception);
		}
	}

	/** Writes the steady record to its staging file without touching the live one. */
	public void writeStaged(PlayerInventoryRecord record) throws IOException {
		Path staged = stagedPath(record.playerId(), record.instanceId(), record.txSeq());
		Files.createDirectories(staged.getParent());
		AtomicFiles.writeAtomic(staged, serialize(record));
	}

	/**
	 * Moves a staged transaction onto the live record, and reports whether it landed. It refuses when the live
	 * record already carries a newer transaction id, which is the point of {@code tx_seq}: a settle that raced a
	 * later transfer sees its staging dropped rather than overwriting the newer state, so a stale steady write can
	 * never resurrect an inventory a following transaction already replaced. The staging file is removed either way.
	 */
	public boolean commitStaged(UUID playerId, UUID instanceId, long seq) throws IOException {
		Path staged = stagedPath(playerId, instanceId, seq);
		if (!Files.isRegularFile(staged)) {
			return false;
		}
		byte[] stagedBytes = Files.readAllBytes(staged);
		Path target = path(playerId, instanceId);
		byte[] previous = AtomicFiles.readIfPresent(target);
		try {
			if (previous != null && mainTxSeq(previous) > seq) {
				return false;
			}
			if (previous != null) {
				AtomicFiles.writeAtomic(target.resolveSibling(target.getFileName() + ".bak"), previous);
			}
			AtomicFiles.writeAtomic(target, stagedBytes);
			return true;
		} finally {
			Files.deleteIfExists(staged);
		}
	}

	/** Drops a staged transaction that never committed, leaving no residue behind. */
	public void discardStaged(UUID playerId, UUID instanceId, long seq) throws IOException {
		Files.deleteIfExists(stagedPath(playerId, instanceId, seq));
	}

	/**
	 * Sweeps staged files a crash stranded, the same grace period {@link AtomicFiles#reclaimStaleTemporaries} uses
	 * for {@code .tmp-} leftovers: a staging file lives for the microseconds between its write and its commit, so an
	 * old one belongs to a dead writer. Only {@code .pending-<digits>} names are touched - a live commit is never
	 * older than the deadline.
	 */
	public int reclaimStaleStaged(long olderThanMillis) throws IOException {
		if (!Files.isDirectory(root)) {
			return 0;
		}
		long deadline = System.currentTimeMillis() - olderThanMillis;
		int reclaimed = 0;
		try (var walk = Files.walk(root)) {
			for (Path candidate : (Iterable<Path>) walk::iterator) {
				if (!isStalePending(candidate, deadline)) {
					continue;
				}
				try {
					Files.deleteIfExists(candidate);
					reclaimed++;
				} catch (IOException failure) {
					// Locked by a writer that is still alive; the next sweep catches it.
					continue;
				}
			}
		}
		return reclaimed;
	}

	private static boolean isStalePending(Path candidate, long deadline) throws IOException {
		if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
			return false;
		}
		String name = candidate.getFileName().toString();
		int marker = name.indexOf(".pending-");
		if (marker < 1) {
			return false;
		}
		String seq = name.substring(marker + ".pending-".length());
		if (seq.isEmpty() || !seq.chars().allMatch(Character::isDigit)) {
			return false;
		}
		return Files.getLastModifiedTime(candidate).toMillis() < deadline;
	}

	private static long mainTxSeq(byte[] mainRecord) {
		try (ByteArrayInputStream input = new ByteArrayInputStream(mainRecord)) {
			return NbtIo.readCompressed(input, NbtAccounter.uncompressedQuota()).getLongOr("tx_seq", 0L);
		} catch (IOException | RuntimeException unreadable) {
			// A main we cannot read is no reason to refuse a good staged record.
			return -1L;
		}
	}

	/**
	 * The sessions this player still has, in file name order. Anything the loop cannot turn into a record is skipped
	 * and logged - a foreign name, a vanished file, a corrupt one - because the callers are the join settlement and
	 * the leave pass, and a listing that fails for one file strands every other box that player has.
	 */
	public List<PlayerInventoryRecord> list(UUID playerId) throws IOException {
		Path directory = playerDirectory(playerId);
		if (!Files.isDirectory(directory)) {
			return List.of();
		}
		try (var files = Files.list(directory)) {
			List<PlayerInventoryRecord> records = new java.util.ArrayList<>();
			for (Path path : files.filter(path -> Files.isRegularFile(path)
					&& path.getFileName().toString().endsWith(".dat")).sorted().toList()) {
				UUID instanceId;
				try {
					instanceId = UUID.fromString(path.getFileName().toString().replaceFirst("\\.dat$", ""));
				} catch (IllegalArgumentException foreign) {
					// A file whose name is not an instance id was not written by this store, and it will not start
					// reading correctly on the next reboot either. Failing the listing over it hands a stranger's
					// drop of output the player's whole settlement, which is the freeze the branch below exists to
					// avoid. playersWithSession skips foreign directories for the same reason.
					RogueEngine.LOGGER.error("Player {} inventory directory holds {}, which is not an instance id; "
							+ "leaving it alone", playerId, path.getFileName());
					continue;
				}
				try {
					Optional<PlayerInventoryRecord> record = read(playerId, instanceId);
					if (record.isEmpty()) {
						// Deleted between the listing and the read - a destroy or a cleanup that won the race. The
						// session is gone rather than broken, so it is reported as gone instead of throwing an
						// unchecked NoSuchElementException out of a method whose callers only catch IOException.
						RogueEngine.LOGGER.warn("Player {} inventory session {} vanished while listing", playerId,
								path.getFileName());
						continue;
					}
					records.add(record.get());
				} catch (IOException unreadable) {
					// One file the disk cannot give back must not freeze the rest of the player's boxes. That
					// session stays pending - its own record is what is wrong - while every other one settles.
					RogueEngine.LOGGER.error("Player {} inventory session {} is unreadable and is left pending",
							playerId, path.getFileName(), unreadable);
				}
			}
			return List.copyOf(records);
		}
	}

	/**
	 * The players who still hold a session of one box, in directory name order. Only the directory layout is
	 * read, never the record contents: a destroy must not fail because some unrelated player's record is
	 * corrupt, and the caller only needs to know whom to notify.
	 */
	public List<UUID> playersWithSession(UUID instanceId) throws IOException {
		if (!Files.isDirectory(root)) {
			return List.of();
		}
		try (var directories = Files.list(root)) {
			List<UUID> players = new java.util.ArrayList<>();
			for (Path directory : directories.filter(Files::isDirectory).sorted().toList()) {
				UUID playerId;
				try {
					playerId = UUID.fromString(directory.getFileName().toString());
				} catch (IllegalArgumentException exception) {
					// Not a player directory, so it cannot hold a session of this box.
					continue;
				}
				if (Files.isRegularFile(directory.resolve(instanceId + ".dat"))) {
					players.add(playerId);
				}
			}
			return List.copyOf(players);
		}
	}

	/**
	 * The session this box holds for this player. An unreadable record falls back to the {@code .bak} the previous
	 * write parked: throwing instead strands the player outright, because the settlement loop that runs on join
	 * stops at this file and their box contents then exist in neither the body nor the record. A backup that is
	 * itself unreadable rethrows the original reason with the backup's failure attached, since the first one is
	 * what somebody has to fix.
	 */
	public Optional<PlayerInventoryRecord> read(UUID playerId, UUID instanceId) throws IOException {
		Path target = path(playerId, instanceId);
		if (!Files.exists(target)) {
			return Optional.empty();
		}
		try {
			return Optional.of(parse(target, playerId, instanceId));
		} catch (IOException corrupt) {
			Path backup = target.resolveSibling(target.getFileName() + ".bak");
			if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
				throw corrupt;
			}
			try {
				PlayerInventoryRecord recovered = parse(backup, playerId, instanceId);
				RogueEngine.LOGGER.error("Player {} box {} inventory record {} is unreadable, using the previous copy {}",
						playerId, instanceId, target, backup);
				return Optional.of(recovered);
			} catch (IOException backupFailure) {
				corrupt.addSuppressed(backupFailure);
				throw corrupt;
			}
		}
	}

	private static PlayerInventoryRecord parse(Path target, UUID playerId, UUID instanceId) throws IOException {
		CompoundTag tag;
		try {
			tag = NbtIo.readCompressed(target, NbtAccounter.uncompressedQuota());
		} catch (IOException exception) {
			throw new IOException("Corrupt player inventory record: " + target, exception);
		}
		int schemaVersion = tag.getIntOr("schema_version", -1);
		if (schemaVersion < 1 || schemaVersion > PlayerInventoryRecord.CURRENT_SCHEMA_VERSION) {
			throw new IOException("Unsupported player inventory schema: " + target);
		}
		try {
			UUID storedPlayer = UUID.fromString(tag.getStringOr("player_id", ""));
			UUID storedInstance = UUID.fromString(tag.getStringOr("instance_id", ""));
			if (!playerId.equals(storedPlayer) || !instanceId.equals(storedInstance)) {
				throw new IOException("Player inventory record identity mismatch: " + target);
			}
			PlayerInventoryRecord.Phase phase = PlayerInventoryRecord.Phase.valueOf(tag.getStringOr("phase", ""));
			boolean transitionApplied = schemaVersion >= 2 && tag.getBooleanOr("transition_applied", false);
			boolean hasOutside = tag.getBooleanOr("has_outside", false);
			PlayerInventorySnapshot outside = new PlayerInventorySnapshot(tag.getCompoundOrEmpty("outside"));
			PlayerInventorySnapshot inside = new PlayerInventorySnapshot(tag.getCompoundOrEmpty("inside"));
			ResourceKey<Level> source = tag.contains("source")
					? PlayerInventoryRecord.dimension(tag.getStringOr("source", "")) : null;
			ResourceKey<Level> destination = tag.contains("destination")
					? PlayerInventoryRecord.dimension(tag.getStringOr("destination", "")) : null;
			long txSeq = tag.getLongOr("tx_seq", 0L);
			return new PlayerInventoryRecord(PlayerInventoryRecord.CURRENT_SCHEMA_VERSION, storedPlayer, storedInstance,
					phase, transitionApplied, hasOutside, outside, inside, source, destination, txSeq);
		} catch (IllegalArgumentException exception) {
			throw new IOException("Invalid player inventory record: " + target, exception);
		}
	}
}
