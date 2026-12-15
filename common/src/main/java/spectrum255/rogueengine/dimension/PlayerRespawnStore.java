package spectrum255.rogueengine.dimension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData.RespawnData;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;

public final class PlayerRespawnStore {
	private static final int MAX_FILE_BYTES = 16 * 1024;
	private final Path root;

	public PlayerRespawnStore(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	public Path path(UUID playerId, UUID instanceId) throws IOException {
		Path path = root.resolve(playerId.toString()).resolve(instanceId + ".dat");
		AtomicFiles.verifyManagedPath(root, path);
		return path;
	}

	public Optional<PlayerRespawnRecord> read(UUID playerId, UUID instanceId) throws IOException {
		Path path = path(playerId, instanceId);
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
			return Optional.empty();
		}
		try {
			return Optional.of(decodeFile(playerId, instanceId, path));
		} catch (IOException corrupt) {
			// write keeps the previous record in a side file, so an unreadable primary is not yet a lost respawn
			// point. Recover it from the backup before the service treats the record as absent and retires it.
			Path backup = backupOf(path);
			if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
				throw corrupt;
			}
			try {
				PlayerRespawnRecord recovered = decodeFile(playerId, instanceId, backup);
				RogueEngine.LOGGER.warn("Player respawn record for {} in {} is unreadable; recovered it from {}",
						playerId, instanceId, backup.getFileName());
				return Optional.of(recovered);
			} catch (IOException backupFailure) {
				backupFailure.addSuppressed(corrupt);
				throw backupFailure;
			}
		}
	}

	private PlayerRespawnRecord decodeFile(UUID playerId, UUID instanceId, Path path) throws IOException {
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_FILE_BYTES) {
			throw new IOException("Invalid player respawn record file: " + path);
		}
		return decode(playerId, instanceId, Files.readAllBytes(path), path);
	}

	private PlayerRespawnRecord decode(UUID playerId, UUID instanceId, byte[] content, Path path) throws IOException {
		CompoundTag tag;
		try (InputStream input = new ByteArrayInputStream(content)) {
			tag = NbtIo.readCompressed(input, NbtAccounter.create(MAX_FILE_BYTES));
		} catch (IOException exception) {
			throw new IOException("Corrupt player respawn record: " + path, exception);
		}
		if (tag.getIntOr("schema_version", -1) != 1) {
			throw new IOException("Unsupported player respawn schema: " + path);
		}
		try {
			UUID storedPlayer = UUID.fromString(tag.getStringOr("player_uuid", ""));
			UUID storedInstance = UUID.fromString(tag.getStringOr("instance_uuid", ""));
			if (!playerId.equals(storedPlayer) || !instanceId.equals(storedInstance)) {
				throw new IOException("Player respawn record identity mismatch: " + path);
			}
			Optional<RespawnData> respawnData = tag.contains("respawn_data")
					? Optional.of(readRespawnData(tag.getCompoundOrEmpty("respawn_data")))
					: Optional.empty();
			return new PlayerRespawnRecord(1, storedPlayer, storedInstance, respawnData);
		} catch (IllegalArgumentException exception) {
			throw new IOException("Invalid player respawn record: " + path, exception);
		}
	}

	public void write(PlayerRespawnRecord record) throws IOException {
		Path target = path(record.playerId(), record.instanceId());
		Path backup = backupOf(target);
		byte[] previous = AtomicFiles.readIfPresent(target);
		// Never promote an unreadable primary over the backup: it is the last recoverable respawn point, exactly
		// the file read() falls back to once the corruption that made the primary unreadable has struck.
		if (previous != null && isReadable(record.playerId(), record.instanceId(), target, previous)) {
			AtomicFiles.verifyManagedPath(root, backup);
			AtomicFiles.writeAtomic(backup, previous);
		}
		CompoundTag tag = new CompoundTag();
		tag.putInt("schema_version", record.schemaVersion());
		tag.putString("player_uuid", record.playerId().toString());
		tag.putString("instance_uuid", record.instanceId().toString());
		record.respawnData().ifPresent(data -> tag.put("respawn_data", writeRespawnData(data)));
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		NbtIo.writeCompressed(tag, output);
		if (output.size() > MAX_FILE_BYTES) {
			throw new IOException("Player respawn record exceeds " + MAX_FILE_BYTES + " bytes");
		}
		AtomicFiles.writeAtomic(target, output.toByteArray());
	}

	private boolean isReadable(UUID playerId, UUID instanceId, Path path, byte[] content) {
		try {
			decode(playerId, instanceId, content, path);
			return true;
		} catch (IOException | RuntimeException exception) {
			return false;
		}
	}

	private static Path backupOf(Path target) {
		return target.resolveSibling(target.getFileName() + ".bak");
	}

	public void delete(UUID playerId, UUID instanceId) throws IOException {
		Path target = path(playerId, instanceId);
		Files.deleteIfExists(target);
		Files.deleteIfExists(backupOf(target));
	}

	/**
	 * Every box with a record still waiting to be handed back, grouped by player. The service indexes this once at
	 * startup rather than remembering moves in memory, because a restart used to erase the only evidence of which
	 * box a player had stepped out of - and with it the respawn point that box was holding for them.
	 *
	 * <p>A name that does not parse as a player or a box is skipped: this walks a directory an operator may have
	 * opened by hand, and one stray folder must not cost a world its boot.
	 */
	public Map<UUID, Set<UUID>> scan() throws IOException {
		Map<UUID, Set<UUID>> open = new HashMap<>();
		if (!Files.isDirectory(root)) {
			return Map.of();
		}
		try (var players = Files.list(root)) {
			for (Path playerDirectory : players.toList()) {
				UUID playerId = parseUuid(playerDirectory.getFileName().toString());
				if (playerId == null || !Files.isDirectory(playerDirectory, LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				Set<UUID> instances = new LinkedHashSet<>();
				try (var records = Files.list(playerDirectory)) {
					for (Path record : records.toList()) {
						UUID instanceId = recordedInstance(record.getFileName().toString());
						if (instanceId != null) {
							instances.add(instanceId);
						}
					}
				}
				if (!instances.isEmpty()) {
					open.put(playerId, instances);
				}
			}
		}
		return Map.copyOf(open);
	}

	private static UUID recordedInstance(String fileName) {
		return fileName.endsWith(".dat") ? parseUuid(fileName.substring(0, fileName.length() - ".dat".length())) : null;
	}

	private static UUID parseUuid(String name) {
		try {
			return UUID.fromString(name);
		} catch (IllegalArgumentException exception) {
			return null;
		}
	}

	private static CompoundTag writeRespawnData(RespawnData data) {
		CompoundTag tag = new CompoundTag();
		tag.putString("dimension", data.dimension().identifier().toString());
		tag.putInt("x", data.pos().getX());
		tag.putInt("y", data.pos().getY());
		tag.putInt("z", data.pos().getZ());
		tag.putFloat("yaw", data.yaw());
		tag.putFloat("pitch", data.pitch());
		return tag;
	}

	private static RespawnData readRespawnData(CompoundTag tag) {
		String dimension = tag.getStringOr("dimension", "");
		if (dimension.isBlank()) {
			throw new IllegalArgumentException("Respawn dimension is missing");
		}
		ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimension));
		BlockPos pos = new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0));
		return RespawnData.of(key, pos, tag.getFloatOr("yaw", 0.0F), tag.getFloatOr("pitch", 0.0F));
	}
}
