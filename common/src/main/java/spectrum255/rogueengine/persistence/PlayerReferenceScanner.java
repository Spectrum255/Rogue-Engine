package spectrum255.rogueengine.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.FamilyKeys;

public final class PlayerReferenceScanner {
	private PlayerReferenceScanner() {
	}

	public static boolean isReferenced(Path playerDataDirectory, ResourceKey<Level> dimension) throws IOException {
		return isReferenced(playerDataDirectory, dimension, Set.of());
	}

	public static boolean isReferenced(Path playerDataDirectory, ResourceKey<Level> dimension, Set<UUID> onlinePlayers)
			throws IOException {
		if (!Files.isDirectory(playerDataDirectory)) {
			return false;
		}
		Set<String> onlineFiles = onlinePlayers.stream().map(id -> id.toString() + ".dat").collect(Collectors.toSet());
		try (Stream<Path> files = Files.list(playerDataDirectory)) {
			for (Path file : files.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".dat"))
					.filter(path -> !onlineFiles.contains(path.getFileName().toString())).toList()) {
				String savedDimension = readSavedDimension(file);
				if (dimension.identifier().toString().equals(savedDimension)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * The players whose saved data still names the dimension. Unlike {@link #isReferenced} this never throws: a file
	 * that cannot be read or is not named after a player is reported and skipped, because the caller is a restore
	 * that has to finish no matter what the player data directory looks like.
	 */
	public static Set<UUID> playersSavedIn(Path playerDataDirectory, ResourceKey<Level> dimension) {
		Set<UUID> players = new HashSet<>();
		if (!Files.isDirectory(playerDataDirectory)) {
			return players;
		}
		try (Stream<Path> files = Files.list(playerDataDirectory)) {
			for (Path file : files.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".dat"))
					.toList()) {
				String name = file.getFileName().toString();
				UUID playerId;
				try {
					playerId = UUID.fromString(name.substring(0, name.length() - ".dat".length()));
				} catch (IllegalArgumentException exception) {
					continue;
				}
				try {
					if (dimension.identifier().toString().equals(readSavedDimension(file))) {
						players.add(playerId);
					}
				} catch (IOException | RuntimeException exception) {
					RogueEngine.LOGGER.warn("Could not read the saved dimension of {}", file, exception);
				}
			}
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not list the player data directory {}", playerDataDirectory, exception);
		}
		return players;
	}

	private static String readSavedDimension(Path file) throws IOException {
		return NbtIo.readCompressed(file, NbtAccounter.uncompressedQuota()).getStringOr("Dimension", "");
	}

	/**
	 * The players whose saved data names <em>any</em> dimension of one box family - the body or any satellite - even
	 * one the server never loaded. A family-wide scan is what an archive or a destroy needs before it unloads the
	 * dimensions: a player who logged out in the box's own nether is invisible to a per-loaded-level check, and
	 * dropping them at box coordinates in the fallback dimension is exactly the harm the repatriation queue exists
	 * to prevent.
	 */
	public static Set<UUID> playersSavedInFamily(Path playerDataDirectory, UUID instanceId) {
		Set<UUID> players = new HashSet<>();
		if (!Files.isDirectory(playerDataDirectory)) {
			return players;
		}
		try (Stream<Path> files = Files.list(playerDataDirectory)) {
			for (Path file : files.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".dat"))
					.toList()) {
				String name = file.getFileName().toString();
				UUID playerId;
				try {
					playerId = UUID.fromString(name.substring(0, name.length() - ".dat".length()));
				} catch (IllegalArgumentException exception) {
					continue;
				}
				try {
					if (addressesFamily(readSavedDimension(file), instanceId)) {
						players.add(playerId);
					}
				} catch (IOException | RuntimeException exception) {
					RogueEngine.LOGGER.warn("Could not read the saved dimension of {}", file, exception);
				}
			}
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not list the player data directory {}", playerDataDirectory, exception);
		}
		return players;
	}

	private static boolean addressesFamily(String savedDimension, UUID instanceId) {
		Identifier dimension = savedDimension.isEmpty() ? null : Identifier.tryParse(savedDimension);
		return dimension != null && FamilyKeys.addressesBox(dimension, instanceId);
	}
}
