package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.profile.EngineSettings;

/**
 * The caller-attribute access-isolation policy (design B+C). It decides, for a given dimension key and the token of
 * the mod that is asking, whether that caller may resolve or enumerate the dimension at all.
 *
 * <p>Posture: <b>deny-by-default with a whitelist</b>. When {@link #isActive()} the hidden set - every loaded box
 * dimension plus any {@link EngineSettings#isolatedDimensions() operator-declared} key - is invisible to a third-party
 * caller unless its token is {@link #allowsCaller(String) whitelisted}. Vanilla ({@code minecraft}) and this mod
 * ({@code rogueengine}) are always allowed, because the server's own plumbing and our teleport/restore paths resolve
 * those same keys and must keep working; that is what makes turning isolation on leave in-dimension gameplay
 * untouched. The {@link AccessAttribution immediate-caller} model means a mod that merely triggered a vanilla flow is
 * not the classified caller, so legitimate indirect access is unaffected.</p>
 *
 * <p>The honest boundary, which is the reason this is opt-in and default-off: this gates <i>discovery and lookup</i>
 * through the server's dimension accessors. It does not sever a network node that already physically lives inside the
 * box, nor a mod holding {@code ServerPlayer.level()}. Those bypass the accessors entirely; closing them would need
 * entry-block containment, which is deliberately out of scope. This is containment by construction plus a whitelisted
 * informed-access path, not a forced sandbox.</p>
 *
 * <p>State is a cached projection refreshed on box open/unload and on a settings reload, never on a tick, so
 * {@link #isHidden(ResourceKey)} on the hot {@code getLevel} path is a single set lookup and no stack walk unless a
 * hidden key is actually being requested.</p>
 */
public final class IsolationPolicy {
	private static final String MINECRAFT = "minecraft";
	private static final String SELF = RogueEngine.MOD_ID;

	private static volatile boolean enabled = false;
	private static volatile Set<String> exempt = Set.of();
	// Config-declared keys (no server needed to resolve) and box keys (refreshed from the live level map), unioned
	// into the hidden view. Kept apart so a settings reload can rebuild the config half before any box churn.
	private static volatile Set<ResourceKey<Level>> configKeys = Set.of();
	private static volatile Set<ResourceKey<Level>> boxKeys = Set.of();
	private static volatile Set<ResourceKey<Level>> hidden = Set.of();

	private IsolationPolicy() {
	}

	public static boolean isActive() {
		return enabled;
	}

	/** Stores the reloaded policy and rebuilds the hidden view from whatever box keys are already known. */
	public static void updateConfig(EngineSettings settings) {
		enabled = settings.accessIsolationEnabled();
		exempt = Set.copyOf(settings.exemptAccessorMods());
		Set<ResourceKey<Level>> declared = new LinkedHashSet<>();
		for (Identifier id : settings.isolatedDimensions()) {
			declared.add(ResourceKey.create(Registries.DIMENSION, id));
		}
		configKeys = declared;
		recompute();
	}

	/**
	 * Rebuilds the box half of the hidden view from the live level table. Called alongside
	 * {@link BoxVisibility#invalidate(MinecraftServer)} on box open/unload and after a reload enables the policy, so
	 * the caches are populated whenever {@link #isActive()} can be observed by the mixin.
	 */
	public static void refresh(MinecraftServer server) {
		if (!enabled) {
			boxKeys = Set.of();
			recompute();
			return;
		}
		Map<ResourceKey<Level>, ServerLevel> levels = ((MinecraftServerAccessor) server).getLevels();
		Set<ResourceKey<Level>> boxes = new LinkedHashSet<>();
		for (Map.Entry<ResourceKey<Level>, ServerLevel> entry : levels.entrySet()) {
			if (entry.getValue() instanceof RogueBoxLevel) {
				boxes.add(entry.getKey());
			}
		}
		boxKeys = boxes;
		recompute();
	}

	private static void recompute() {
		if (!enabled) {
			hidden = Set.of();
			return;
		}
		Set<ResourceKey<Level>> union = new LinkedHashSet<>(boxKeys);
		union.addAll(configKeys);
		hidden = Set.copyOf(union);
	}

	/** Clears every cached decision so an idle JVM or a stopped server never carries a stale isolation view forward. */
	public static void reset() {
		enabled = false;
		exempt = Set.of();
		configKeys = Set.of();
		boxKeys = Set.of();
		hidden = Set.of();
	}

	/** Is this key hidden from non-whitelisted callers right now? A cheap membership test for the hot {@code getLevel}. */
	public static boolean isHidden(ResourceKey<Level> key) {
		return hidden.contains(key);
	}

	/** The keys hidden at this instant, for diagnostics and the reconciliation tests; empty while inactive. */
	public static Set<ResourceKey<Level>> hiddenDimensionKeys() {
		return hidden;
	}

	/**
	 * May this caller see the whole table? Vanilla and this mod are always allowed; a {@code null} token
	 * (unattributable) and any third party not on the whitelist are not.
	 */
	public static boolean allowsCaller(String callerToken) {
		if (callerToken == null) {
			return false;
		}
		if (callerToken.equals(MINECRAFT) || callerToken.equals(SELF)) {
			return true;
		}
		return exempt.contains(callerToken);
	}

	/**
	 * The single decision the mixin acts on: refuse {@code key} to {@code callerToken} only when the policy is on, the
	 * key is hidden, and the caller is not allowed. Kept free of any server reference so the truth table is unit-testable
	 * with config-declared keys alone.
	 */
	public static boolean denies(ResourceKey<Level> key, String callerToken) {
		if (!enabled) {
			return false;
		}
		if (!hidden.contains(key)) {
			return false;
		}
		return !allowsCaller(callerToken);
	}

	/** The enumeration view handed to a non-whitelisted caller: every loaded level except the hidden ones. */
	public static Iterable<ServerLevel> visibleLevels(MinecraftServer server) {
		List<ServerLevel> visible = new ArrayList<>();
		for (ServerLevel level : ((MinecraftServerAccessor) server).getLevels().values()) {
			if (!hidden.contains(level.dimension())) {
				visible.add(level);
			}
		}
		return visible;
	}

	/** The key view handed to a non-whitelisted caller: every loaded dimension key except the hidden ones. */
	public static Set<ResourceKey<Level>> visibleKeys(MinecraftServer server) {
		Set<ResourceKey<Level>> visible = new LinkedHashSet<>();
		for (ResourceKey<Level> key : ((MinecraftServerAccessor) server).getLevels().keySet()) {
			if (!hidden.contains(key)) {
				visible.add(key);
			}
		}
		return visible;
	}
}
