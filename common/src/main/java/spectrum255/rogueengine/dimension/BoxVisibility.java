package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;

/**
 * The hidden-enumeration projection (design C4). When {@link #isActive() active} the visibility mixin hands
 * {@link MinecraftServer#getAllLevels()} and {@link MinecraftServer#levelKeys()} a filtered view that omits every
 * box dimension, so third-party whole-server scans - a dimension-picker GUI, a broadcast, a cleanup sweep - stop
 * counting box interiors as part of the shared world.
 *
 * <p>The honest boundary, stated again because it is the reason this is opt-in and default-off: hiding the
 * enumeration does NOT sever cross-dimension storage networks (AE2, Tom's Storage, Flux). Those hang off placed block
 * entities and the level a player stands in, not off these two methods. C4 buys scan-invisibility and a quieter
 * operational surface; it is not a network firewall.</p>
 *
 * <p>While inactive - the default, and every save that never selects {@code visibility: hidden} - every hook below
 * short-circuits to {@code null}, the mixin injections leave the vanilla return untouched, and the redirects hand back
 * the raw table: byte-for-byte the current behaviour, at the cost of one volatile read.</p>
 *
 * <p>The projection is cached, not recomputed per call. It is rebuilt only on a box open or unload (see
 * {@link #invalidate(MinecraftServer)}), never on a tick, so {@code getAllLevels()} in a hot scan stays a single
 * field read. The {@link #project} helper is pure over dimension keys so the reconciliation contract holds without a
 * live server.</p>
 */
public final class BoxVisibility {
	private static volatile boolean active = false;
	private static volatile List<ServerLevel> visibleLevels = List.of();
	private static volatile Set<ResourceKey<Level>> visibleKeys = Set.of();
	// Remembered only for the reconciliation log; the filtered enumeration returns the visible view, not this.
	private static volatile Set<ResourceKey<Level>> hiddenKeys = Set.of();

	private BoxVisibility() {
	}

	public static boolean isActive() {
		return active;
	}

	/**
	 * Flips the master switch. Turning it off drops the cached projection so the next {@link #isActive()}-guarded
	 * read cannot serve a stale view; turning it on leaves the caches empty until the first {@link #invalidate}.
	 */
	public static void setActive(boolean value) {
		if (active == value) {
			return;
		}
		active = value;
		if (!value) {
			visibleLevels = List.of();
			visibleKeys = Set.of();
			hiddenKeys = Set.of();
		}
	}

	/**
	 * Rebuilds the projection from the live level table. A no-op while inactive, so an ordinary server pays nothing.
	 * Called after a box dimension is added to or removed from the server's level map.
	 */
	public static void invalidate(MinecraftServer server) {
		if (!active) {
			return;
		}
		Map<ResourceKey<Level>, ServerLevel> levels = ((MinecraftServerAccessor) server).getLevels();
		Projection projection = project(levels.keySet(), key -> levels.get(key) instanceof RogueBoxLevel);
		if (projection.visible().size() + projection.hidden().size() != levels.size()) {
			// The projection stopped matching the table: something added or removed a level without a rebuild. Keep
			// serving the freshly-derived view and warn once; a silent divergence would quietly hide or leak a box.
			RogueEngine.LOGGER.warn("Box visibility projection {}+{} does not match the {} loaded levels; rebuilt it",
					projection.visible().size(), projection.hidden().size(), levels.size());
		}
		List<ServerLevel> visible = new ArrayList<>();
		for (ResourceKey<Level> key : projection.visible()) {
			ServerLevel level = levels.get(key);
			if (level != null) {
				visible.add(level);
			}
		}
		visibleLevels = List.copyOf(visible);
		visibleKeys = projection.visible();
		hiddenKeys = projection.hidden();
	}

	/**
	 * The filtered level view for the mixin hook, or {@code null} when the caller must fall through to the vanilla
	 * return (inactive). Returning the cached immutable list also satisfies any caller that casts the
	 * {@code Iterable} to a {@code Collection}.
	 */
	public static Iterable<ServerLevel> filteredLevels() {
		return active ? visibleLevels : null;
	}

	/** The filtered key view for the mixin hook, or {@code null} to leave the vanilla return untouched. */
	public static Set<ResourceKey<Level>> filteredKeys() {
		return active ? visibleKeys : null;
	}

	/**
	 * The raw table, bypassing the filtered {@code getAllLevels()}: every structural and behavioural internal caller
	 * the visibility mixin redirects must still see the box levels, or the server stops ticking, saving, closing or
	 * distance-managing its own dimensions.
	 */
	public static Iterable<ServerLevel> unfilteredLevels(MinecraftServer server) {
		return ((MinecraftServerAccessor) server).getLevels().values();
	}

	public static Set<ResourceKey<Level>> unfilteredKeys(MinecraftServer server) {
		return ((MinecraftServerAccessor) server).getLevels().keySet();
	}

	/** The box instance ids currently hidden from scans, for diagnostics; empty while inactive. */
	public static Set<ResourceKey<Level>> hiddenDimensionKeys() {
		return hiddenKeys;
	}

	/**
	 * Pure split of a key set into kept and hidden by a predicate, preserving encounter order. Isolated so the
	 * reconciliation invariant (visible + hidden == all, no key in both) is verifiable without a live server.
	 */
	static Projection project(Collection<ResourceKey<Level>> keys, Predicate<ResourceKey<Level>> isHidden) {
		Set<ResourceKey<Level>> visible = new LinkedHashSet<>();
		Set<ResourceKey<Level>> hidden = new LinkedHashSet<>();
		for (ResourceKey<Level> key : keys) {
			if (isHidden.test(key)) {
				hidden.add(key);
			} else {
				visible.add(key);
			}
		}
		return new Projection(visible, hidden);
	}

	record Projection(Set<ResourceKey<Level>> visible, Set<ResourceKey<Level>> hidden) {
	}
}
