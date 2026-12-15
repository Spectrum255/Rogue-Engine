package spectrum255.rogueengine.dimension;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import spectrum255.rogueengine.persistence.AtomicFiles;

public final class PlayerAffiliationStore {
	private static final int MAX_FILE_BYTES = 4 * 1024;
	private final Path root;

	public PlayerAffiliationStore(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	public Path root() {
		return root;
	}

	public Path path(UUID playerId) throws IOException {
		Path path = root.resolve(playerId + ".dat");
		AtomicFiles.verifyManagedPath(root, path);
		return path;
	}

	public Optional<PlayerAffiliationRecord> read(UUID playerId) throws IOException {
		Path path = path(playerId);
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
			return Optional.empty();
		}
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_FILE_BYTES) {
			throw new IOException("Invalid player affiliation file: " + path);
		}
		CompoundTag tag;
		try (InputStream input = Files.newInputStream(path)) {
			tag = NbtIo.readCompressed(input, NbtAccounter.create(MAX_FILE_BYTES));
		} catch (IOException exception) {
			throw new IOException("Corrupt player affiliation file: " + path, exception);
		}
		if (tag.getIntOr("schema_version", -1) != PlayerAffiliationRecord.CURRENT_SCHEMA_VERSION) {
			throw new IOException("Unsupported player affiliation schema: " + path);
		}
		try {
			UUID storedPlayer = UUID.fromString(tag.getStringOr("player_uuid", ""));
			UUID storedBox = UUID.fromString(tag.getStringOr("box_uuid", ""));
			if (!playerId.equals(storedPlayer)) {
				throw new IOException("Player affiliation identity mismatch: " + path);
			}
			return Optional.of(new PlayerAffiliationRecord(PlayerAffiliationRecord.CURRENT_SCHEMA_VERSION, storedPlayer,
					storedBox));
		} catch (IllegalArgumentException exception) {
			throw new IOException("Invalid player affiliation file: " + path, exception);
		}
	}

	public void write(PlayerAffiliationRecord record) throws IOException {
		Path target = path(record.playerId());
		Path backup = target.resolveSibling(target.getFileName() + ".bak");
		byte[] previous = AtomicFiles.readIfPresent(target);
		if (previous != null) {
			AtomicFiles.verifyManagedPath(root, backup);
			AtomicFiles.writeAtomic(backup, previous);
		}
		CompoundTag tag = new CompoundTag();
		tag.putInt("schema_version", record.schemaVersion());
		tag.putString("player_uuid", record.playerId().toString());
		tag.putString("box_uuid", record.boxInstanceId().toString());
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		NbtIo.writeCompressed(tag, output);
		if (output.size() > MAX_FILE_BYTES) {
			throw new IOException("Player affiliation record exceeds " + MAX_FILE_BYTES + " bytes");
		}
		AtomicFiles.writeAtomic(target, output.toByteArray());
	}

	public void delete(UUID playerId) throws IOException {
		Path target = path(playerId);
		Files.deleteIfExists(target);
		Files.deleteIfExists(target.resolveSibling(target.getFileName() + ".bak"));
	}
}
