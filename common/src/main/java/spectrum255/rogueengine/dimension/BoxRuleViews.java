package spectrum255.rogueengine.dimension;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;

import spectrum255.rogueengine.RogueEngine;

/**
 * The per-box rule views a running box reads. Deliberately the same shape and the same guard as
 * {@link DimensionSeeds}: a static table keyed by dimension, only Rogue Engine box dimensions may enter it,
 * and the whole table is dropped when the server stops.
 */
public final class BoxRuleViews {
	private static final Map<ResourceKey<Level>, GameRules> VIEWS = new ConcurrentHashMap<>();

	private BoxRuleViews() {
	}

	public static void register(ResourceKey<Level> key, GameRules rules) {
		Identifier id = key.identifier();
		if (!RogueEngine.MOD_ID.equals(id.getNamespace()) || !id.getPath().startsWith("instance/")) {
			throw new IllegalArgumentException("Only Rogue Engine dimensions can register rule views");
		}
		VIEWS.put(key, Objects.requireNonNull(rules, "rules"));
	}

	public static void unregister(ResourceKey<Level> key) {
		VIEWS.remove(key);
	}

	public static Optional<GameRules> viewFor(ResourceKey<Level> key) {
		return Optional.ofNullable(VIEWS.get(key));
	}

	/** Whether a box exists on this server at all, which is the gate the hooks that run on every world check first. */
	public static boolean isEmpty() {
		return VIEWS.isEmpty();
	}

	public static void clear() {
		VIEWS.clear();
	}
}
