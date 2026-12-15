package spectrum255.rogueengine.api;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.FamilyKeys;
import spectrum255.rogueengine.dimension.RogueBoxLevel;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;

/**
 * A read-only door for third-party mods that walk the server's dimensions and need to know which of them belong to
 * a Rogue Engine box. Every method here is a pure read: nothing changes the server's level table, a tick order, or a
 * save. A scan that wants to skip box internals is a one-liner against this API:
 *
 * <pre>{@code
 * for (ServerLevel level : server.getAllLevels()) {
 *     if (RogueEngineApi.isBoxDimension(level)) {
 *         continue;
 *     }
 *     // ... operate on the shared world only
 * }
 * }</pre>
 *
 * <p>The honest boundary: this API makes a box visible to code that asks. It does not, and cannot, sever the
 * already-placed cross-dimension links of storage networks (AE2, Tom's Storage, Flux): those hang off block entities
 * and the level a {@code ServerPlayer} stands in, not off the enumeration this mod hands out. Use it to keep a
 * whole-server sweep, broadcast, or cleanup from touching box internals - not as a network firewall.</p>
 */
public final class RogueEngineApi {
	private RogueEngineApi() {
	}

	/**
	 * Whether this live level is a box dimension. True for a box body and every satellite of a box family alike.
	 * A cheap {@code instanceof}, so it belongs inside a per-level loop.
	 */
	public static boolean isBoxDimension(ServerLevel level) {
		return level instanceof RogueBoxLevel;
	}

	/**
	 * Whether this dimension key names a box dimension, without needing the level to be loaded. The same answer
	 * {@link #isBoxDimension} gives for a live level, decided from the key's shape instead.
	 */
	public static boolean isBoxDimensionKey(ResourceKey<Level> key) {
		return FamilyKeys.isBox(key);
	}

	/**
	 * The box dimensions currently loaded, read from the server's own level table. The instance ids are the boxes
	 * that have at least one member (body or satellite) open right now; a box that stayed out is not listed, because
	 * there is no level to report. Walks the raw table via the accessor rather than {@code getAllLevels()}, so this
	 * stays an accurate inventory of what the mod has open even when C4 hides those dimensions from ordinary scans.
	 */
	public static List<UUID> loadedBoxKeys(MinecraftServer server) {
		List<UUID> boxes = new ArrayList<>();
		for (ServerLevel level : ((MinecraftServerAccessor) server).getLevels().values()) {
			UUID instance = instanceOfLoadedBox(level);
			if (instance != null && !boxes.contains(instance)) {
				boxes.add(instance);
			}
		}
		return List.copyOf(boxes);
	}

	private static UUID instanceOfLoadedBox(ServerLevel level) {
		if (level instanceof RogueBoxLevel box) {
			return box.instanceId();
		}
		return FamilyKeys.instanceOf(level.dimension()).orElse(null);
	}
}
