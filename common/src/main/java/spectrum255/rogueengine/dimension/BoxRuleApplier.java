package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import net.minecraft.core.HolderLookup;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.PrimaryLevelData;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.RuleBinding;
import spectrum255.rogueengine.profile.RulePack;
import spectrum255.rogueengine.profile.RulePackCatalog;

/**
 * Folds the rule layers into what a box actually plays by: the packs frozen into the profile snapshot first,
 * then the operator's sparse override file. The composition is a pure function so it can be reasoned about
 * without a server, and the apply step is nothing but a copy of a finished plan onto a live level.
 *
 * <p>Nothing here writes the override file. That is {@link PersistedBoxGameRules}, which is the single place a
 * runtime edit is turned into stored state, so a command and the vanilla command cannot disagree.</p>
 */
public final class BoxRuleApplier {
	private final BoxRuleStore store;
	private final Map<ResourceKey<Level>, Plan> active = new ConcurrentHashMap<>();

	public BoxRuleApplier(BoxRuleStore store) {
		this.store = store;
	}

	/**
	 * The merged answer for one box. {@link #overrides()} travels with it because replaying stored state into a
	 * fresh view has to know which entries are replays, and re-reading the file would risk a second, newer truth.
	 */
	public record Plan(Optional<String> difficulty, Map<String, String> dimensionRules, Map<String, String> packRules,
			Optional<EnvironmentAttributeMap> environment, List<RulePack.EntityAttribute> entityAttributes,
			BoxRuleOverrides overrides) {
		public Plan {
			// Iteration order is part of what an operator reads back, so a HashMap would reshuffle the report.
			difficulty = difficulty == null ? Optional.empty() : difficulty;
			environment = environment == null ? Optional.empty() : environment;
			dimensionRules = Collections.unmodifiableMap(new LinkedHashMap<>(dimensionRules));
			// The frozen pack layer, before any operator override. {@link PersistedBoxGameRules} measures an
			// operator edit against this baseline, so it must never carry an override value: recording the merged
			// answer as the baseline makes re-affirming an override look like a return to baseline and deletes it.
			packRules = Collections.unmodifiableMap(new LinkedHashMap<>(packRules));
			entityAttributes = List.copyOf(entityAttributes);
			overrides = overrides == null ? BoxRuleOverrides.EMPTY : overrides;
		}

		/** Modifiers the operator switched off never reach an entity. */
		public List<RulePack.EntityAttribute> effectiveEntityAttributes() {
			List<RulePack.EntityAttribute> out = new ArrayList<>();
			for (RulePack.EntityAttribute entry : entityAttributes) {
				List<RulePack.ModifierSpec> kept = new ArrayList<>();
				for (RulePack.ModifierSpec spec : entry.attributes()) {
					if (!overrides.entityAttributesDisabled().contains(spec.id())) {
						kept.add(spec);
					}
				}
				if (!kept.isEmpty()) {
					out.add(new RulePack.EntityAttribute(entry.target(), entry.applyToPlayer(), kept));
				}
			}
			return List.copyOf(out);
		}

		/**
		 * Every id the packs declare, switched off or not, in declaration order. This is the set an operator's
		 * {@code attribute disable|enable} has to name: an id nobody declared cannot be re-enabled either, so
		 * accepting it would write a switch with no effect and no way back.
		 */
		public Set<Identifier> declaredModifierIds() {
			Set<Identifier> ids = new LinkedHashSet<>();
			for (RulePack.EntityAttribute entry : entityAttributes) {
				for (RulePack.ModifierSpec spec : entry.attributes()) {
					ids.add(spec.id());
				}
			}
			return Collections.unmodifiableSet(ids);
		}
	}

	public static Plan plan(List<RulePack> packs, BoxRuleOverrides overrides) {
		Optional<String> difficulty = Optional.empty();
		Map<String, String> dimensionRules = new LinkedHashMap<>();
		EnvironmentAttributeMap.Builder environment = EnvironmentAttributeMap.builder();
		List<RulePack.EntityAttribute> entityAttributes = new ArrayList<>();
		boolean declaredEnvironment = false;
		for (RulePack pack : packs) {
			if (pack.difficulty().isPresent()) {
				difficulty = pack.difficulty();
			}
			dimensionRules.putAll(pack.readableRules());
			if (pack.environment().isPresent()) {
				environment.putAll(pack.environment().orElseThrow());
				declaredEnvironment = true;
			}
			entityAttributes.addAll(pack.entityAttributes());
		}
		// Snapshot the frozen pack layer before the override pass folds into it, so the apply step can hand
		// PersistedBoxGameRules the true baseline while dimensionRules keeps reporting the effective value.
		Map<String, String> packRules = new LinkedHashMap<>(dimensionRules);
		if (overrides.difficulty().isPresent()) {
			difficulty = overrides.difficulty();
		}
		dimensionRules.putAll(overrides.dimensionRules());
		return new Plan(difficulty, dimensionRules, packRules,
				declaredEnvironment ? Optional.of(environment.build()) : Optional.empty(),
				entityAttributes, overrides);
	}

	/**
	 * A pack author can name a difficulty that does not exist, and a box still has to load. So the name is kept
	 * verbatim in the plan (the report shows exactly what was written) and dropped with a warning here.
	 */
	public static Optional<Difficulty> resolvedDifficulty(Plan plan) {
		if (plan.difficulty().isEmpty()) {
			return Optional.empty();
		}
		Optional<Difficulty> resolved = RulePack.parseDifficulty(plan.difficulty().orElseThrow());
		if (resolved.isEmpty()) {
			RogueEngine.LOGGER.warn("Ignoring unknown box difficulty {}", plan.difficulty().orElseThrow());
		}
		return resolved;
	}

	public static void applyDifficulty(PrimaryLevelData levelData, Plan plan) {
		resolvedDifficulty(plan).ifPresent(levelData::setDifficulty);
	}

	/**
	 * Brings the boxes that never chose a difficulty back in line with the world's.
	 *
	 * <p>A box level reads its own {@link PrimaryLevelData}, and the value in it was set when the level opened, so
	 * a later {@code /difficulty} would otherwise leave the box playing a difficulty no layer still describes -
	 * {@link Plan#difficulty()} empty means "the box has no opinion", not "keep whatever this level was built
	 * with". A box that pinned one through a pack or an override keeps it; that pin is the point of the layer.</p>
	 *
	 * <p>Derived satellites are skipped by construction: their level data is the shared {@link
	 * net.minecraft.world.level.storage.DerivedLevelData}, which already answers with the world's value.</p>
	 */
	public void followWorldDifficulty(MinecraftServer server) {
		Difficulty world = server.getWorldData().getDifficulty();
		active.forEach((key, plan) -> {
			if (plan.difficulty().isPresent()) {
				return;
			}
			ServerLevel level = server.getLevel(key);
			if (level != null && level.getLevelData() instanceof PrimaryLevelData levelData) {
				levelData.setDifficulty(world);
			}
		});
	}

	/**
	 * References that no longer resolve are skipped, never fatal: a box the player already built must load even
	 * after the pack that shaped it was withdrawn, and the override file is what they tuned since.
	 */
	public static List<RulePack> packsOf(List<RuleBinding> bindings, Function<Identifier, Optional<RulePack>> lookup) {
		List<RulePack> packs = new ArrayList<>();
		for (RuleBinding binding : bindings) {
			if (binding instanceof RuleBinding.InlinedRulePack inlined) {
				packs.add(inlined.pack());
			} else if (binding instanceof RuleBinding.RuleReference reference) {
				optionalFound(lookup.apply(reference.id()), packs, reference.id());
			}
		}
		return List.copyOf(packs);
	}

	private static void optionalFound(Optional<RulePack> found, List<RulePack> packs, Identifier id) {
		if (found.isPresent()) {
			packs.add(found.orElseThrow());
		} else {
			RogueEngine.LOGGER.warn("Rule pack {} is no longer available; the box keeps the rest of its rules", id);
		}
	}

	public Plan planFor(BoxProfile profile, UUID instanceId, HolderLookup.Provider registries) {
		// The registry is data-pack supplied, so a load must not depend on it: the frozen bindings below need no
		// lookup at all, and a reference whose registry has gone is reported instead of taking the box down.
		Optional<RulePackCatalog> catalog = RulePackCatalog.optionalFrom(registries);
		if (catalog.isEmpty() && profile.rules().stream().anyMatch(RuleBinding.RuleReference.class::isInstance)) {
			RogueEngine.LOGGER.warn("No rule pack registry for instance {}; only its frozen rules and overrides apply",
					instanceId);
		}
		Function<Identifier, Optional<RulePack>> lookup = catalog.isPresent() ? catalog.orElseThrow()::get
				: id -> Optional.empty();
		return plan(packsOf(profile.rules(), lookup), store.read(instanceId));
	}

	public Optional<Plan> activePlan(ResourceKey<Level> key) {
		return Optional.ofNullable(active.get(key));
	}

	/** Every loaded plan except the destination's - what a player must be cleaned of when they move in. */
	public Collection<Plan> otherPlans(ResourceKey<Level> key) {
		return active.entrySet().stream().filter(entry -> !entry.getKey().equals(key)).map(Map.Entry::getValue).toList();
	}

	/** Re-reads the override layer so entities entering after the write see the new values. */
	public void refresh(BoxProfile profile, UUID instanceId, ResourceKey<Level> key, HolderLookup.Provider registries) {
		active.computeIfPresent(key, (ignored, previous) -> planFor(profile, instanceId, registries));
	}

	/**
	 * Same re-read for a box that is loaded, plus the level itself: after {@code rule reset} the file is already
	 * back to nothing, but the live view would keep playing the values the operator had tuned. An unloaded box
	 * needs no work here, the file the command wrote is its whole state.
	 *
	 * <p>Difficulty is restored in the same breath as the rules. Both came from the one plan, so resetting only
	 * half of it would leave the level playing a difficulty no layer still describes.</p>
	 */
	public void restoreAfterReset(BoxProfile profile, UUID instanceId, ServerLevel level, MinecraftServer server,
			HolderLookup.Provider registries) {
		ResourceKey<Level> key = level.dimension();
		Plan plan = active.computeIfPresent(key, (ignored, previous) -> planFor(profile, instanceId, registries));
		if (plan == null) {
			return;
		}
		if (BoxRuleViews.viewFor(key).orElse(null) instanceof PersistedBoxGameRules view) {
			view.restoreBaseline(server.getGameRules(), plan.packRules());
		}
		if (level.getLevelData() instanceof PrimaryLevelData levelData) {
			applyDifficulty(levelData, plan);
		}
		// restoreBaseline deliberately keeps tracking off for the whole rebuild, so nothing wrote through the
		// write seam and nothing refilled the caches. The values are back on the snapshot; the latch and the
		// clients have to be told in the same breath or the reset only half lands.
		syncLiveState(level);
	}

	/**
	 * Publishes the box scoped rule view and the composed environment layers. Registration goes last inside the
	 * method, and tracking starts after every replay, so a load can never write back what it only read.
	 *
	 * <p>The trailing {@link #syncLiveState} is what replaces the notification this design suppresses. A replay ran
	 * with tracking off, so neither the spawn latch nor the clients ever heard about the values the box was built
	 * with, and a box whose snapshot turns {@code spawn_monsters} off would keep spawning hostile mobs until
	 * somebody wrote the rule by hand.</p>
	 */
	public void applyView(UUID instanceId, ServerLevel level, Plan plan, MinecraftServer server) {
		GameRules global = server.getGameRules();
		PersistedBoxGameRules view = new PersistedBoxGameRules(global, instanceId, store, () -> syncLiveState(level));
		view.inheritFrom(global);
		view.applySnapshot(plan.packRules());
		view.replayOverrides(plan.overrides());
		BoxRuleViews.register(level.dimension(), view);
		if (plan.environment().isPresent()) {
			// The vanilla constructor already added the default layers; repeating them here and appending a
			// constant layer on top is the documented way to override a key without losing biome or weather data.
			level.setEnvironmentAttributes(EnvironmentAttributeSystem.builder()
					.addDefaultLayers(level)
					.addConstantLayer(plan.environment().orElseThrow())
					.build());
		}
		view.startTracking();
		active.put(level.dimension(), plan);
		syncLiveState(level);
	}

	/**
	 * Re-derives the state vanilla keeps <em>outside</em> {@link GameRules} from what this box now plays by, and
	 * tells the clients inside it about the rules they cached at login. Two caches, because two kinds of reader
	 * never ask the rules again: {@code ServerChunkCache} latches {@code spawnEnemies} and only refills it on
	 * level prepare, on {@code /difficulty} and on the notification this mod suppresses, and the login-packet
	 * flags are not re-sent on a rule change or a dimension transfer.
	 *
	 * <p>Runs on a level, never on the server, which is the whole point of the suppression: a box that changes
	 * its own flags must not drop the waypoints or the respawn behaviour of a player who never entered it.</p>
	 */
	private static void syncLiveState(ServerLevel level) {
		level.setSpawnSettings(level.isSpawningMonsters());
		BoxRuleClientSync.syncLevel(level);
	}

	/**
	 * Takes this box's entity modifiers back off everything still inside it. Has to run while the plan is still
	 * published, so callers put it before {@link #clearView}.
	 */
	public void detachEntities(ServerLevel level) {
		EntityRuleService.detachAll(level, this);
	}

	public void clearView(ResourceKey<Level> key) {
		BoxRuleViews.unregister(key);
		active.remove(key);
	}
}
