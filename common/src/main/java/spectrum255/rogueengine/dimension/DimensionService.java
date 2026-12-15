package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.VillageSiege;
import net.minecraft.world.entity.npc.CatSpawner;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTraderSpawner;
import net.minecraft.world.level.CustomSpawner;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.PatrolSpawner;
import net.minecraft.world.level.levelgen.PhantomSpawner;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.world.level.storage.WorldData;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.platform.LevelLifecycleBus;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.FamilyRole;
import spectrum255.rogueengine.profile.FamilyRoleCatalog;

public final class DimensionService {
	private final MinecraftServer server;
	private final Map<ResourceKey<Level>, ServerLevel> levels;
	private final BoxRuleApplier rules;

	public DimensionService(MinecraftServer server, BoxRuleApplier rules) {
		this.server = server;
		this.levels = ((MinecraftServerAccessor) server).getLevels();
		this.rules = rules;
	}

	public BoxRuleApplier rules() {
		return rules;
	}

	public ServerLevel create(BoxDefinition definition) {
		return load(definition);
	}

	public ServerLevel load(BoxDefinition definition) {
		if (!server.isSameThread()) {
			throw new IllegalStateException("Dimension lifecycle operations must run on the server thread");
		}
		ResourceKey<Level> key = BoxInstance.dimensionKey(definition.instanceId());
		if (levels.containsKey(key)) {
			throw new IllegalStateException("Dimension is already loaded: " + key);
		}
		BoxProfile profile = definition.profile(server.registryAccess());
		LevelStem stem = parseStem(definition.levelStemJson());
		// Difficulty has to land on the level data this box gets before the level exists: the level reads it from
		// here, and this is the one place a per-box difficulty can be set without a mixin. The lookup is the
		// reloadable one because that is where the data-pack supplied rule packs live, same as at creation.
		BoxRuleApplier.Plan rulePlan = rules.planFor(profile, definition.instanceId(),
				server.reloadableRegistries().lookup());
		return open(definition, key, stem, ownLevelData(key, profile, rulePlan), List.of(
				new PhantomSpawner(),
				new PatrolSpawner(),
				new CatSpawner(),
				new VillageSiege(),
				new WanderingTraderSpawner(server.getDataStorage())), definition.seed(), rulePlan, profile);
	}

	/**
	 * The dimension one family role names, built the first time something actually walks through a door into it -
	 * never at creation, because a box whose players only ever fight in its body should not pay for two more
	 * dimensions on disk.
	 *
	 * <p>Nothing about a member is invented here. Its {@link LevelStem} is the cloned source's, its level data is
	 * the shared {@link DerivedLevelData} when the role says so, which is how vanilla builds a nether, and its
	 * spawner list is empty, which is also vanilla's. The body's five spawners do not come along: a wandering
	 * trader spawner is handed the server's storage, so a satellite that carried one would trade trader data
	 * between boxes that never met.</p>
	 */
	public ServerLevel ensureMember(BoxDefinition definition, Identifier roleId) {
		if (!server.isSameThread()) {
			throw new IllegalStateException("Dimension lifecycle operations must run on the server thread");
		}
		UUID instanceId = definition.instanceId();
		ResourceKey<Level> key = FamilyKeys.member(instanceId, roleId);
		ServerLevel loaded = levels.get(key);
		if (loaded != null) {
			return loaded;
		}
		BoxProfile profile = definition.profile(server.registryAccess());
		if (!profile.dimensions().enabled()) {
			throw new IllegalStateException("Box " + instanceId + " shares the outside dimensions and has no member "
					+ roleId);
		}
		if (!profile.dimensions().family().contains(roleId)) {
			throw new IllegalStateException("Box " + instanceId + " never declared the family role " + roleId);
		}
		FamilyRole role = FamilyRoleCatalog.from(server.reloadableRegistries().lookup()).get(roleId)
				.orElseThrow(() -> new IllegalStateException("Family role is not registered: " + roleId));
		LevelStem boxStem = parseStem(definition.levelStemJson());
		LevelStem stem = role.cloning().levelStem() ? findStem(role.source()) : boxStem;
		if (!role.cloning().dimensionType()) {
			stem = new LevelStem(boxStem.type(), stem.generator());
		}
		// PER_BOX is the whole point of a family: two boxes with the same role clone the same shape of dimension and
		// still grow different caves. SHARED is the role asking to be the original, seed included.
		long seed = role.cloning().reseed() == FamilyRole.Reseed.PER_BOX
				? definition.seed()
				: server.overworld().getSeed();
		BoxRuleApplier.Plan rulePlan = rules.planFor(profile, instanceId, server.reloadableRegistries().lookup());
		// A derived member reads the difficulty the server carries, exactly like vanilla's nether does, and there is
		// nowhere per-box to write it: applyDifficulty only speaks PrimaryLevelData.
		ServerLevelData levelData = role.cloning().derivedData()
				? new DerivedLevelData(server.getWorldData(), server.getWorldData().overworldData())
				: ownLevelData(key, profile, rulePlan);
		return open(definition, key, stem, levelData, List.of(), seed, rulePlan, profile);
	}

	/**
	 * The box's own level data for one of its dimensions: the spawn the profile promised, in the dimension being
	 * opened, and the difficulty the rule plan decided. Built before the level exists because the level reads both
	 * from here, and this is the only place either can be set without a mixin.
	 */
	private PrimaryLevelData ownLevelData(ResourceKey<Level> key, BoxProfile profile, BoxRuleApplier.Plan rulePlan) {
		WorldData worldData = server.getWorldData();
		PrimaryLevelData levelData = new PrimaryLevelData(
				worldData.getLevelSettings(),
				PrimaryLevelData.SpecialWorldProperty.NONE,
				worldData.worldGenSettingsLifecycle());
		levelData.setInitialized(true);
		if (profile.spawn() instanceof BoxProfile.FixedSpawn fixed) {
			levelData.setSpawn(new LevelData.RespawnData(new GlobalPos(key, BoxEntryTarget.block(fixed)), fixed.yaw(), 0.0F));
		} else {
			levelData.setSpawn(new LevelData.RespawnData(new GlobalPos(key, BlockPos.ZERO), 0.0F, 0.0F));
		}
		BoxRuleApplier.applyDifficulty(levelData, rulePlan);
		return levelData;
	}

	private LevelStem parseStem(String levelStemJson) {
		return LevelStem.CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, server.registryAccess()),
				JsonParser.parseString(levelStemJson)).getOrThrow();
	}

	/** The dimension the role clones, read from the registry that the world packs define it in. */
	private LevelStem findStem(Identifier dimensionId) {
		return server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).listElements()
				.filter(holder -> holder.key().identifier().equals(dimensionId))
				.findFirst()
				.map(Holder::value)
				.orElseThrow(() -> new IllegalStateException("The family role clones a dimension that does not exist: "
						+ dimensionId));
	}

	/** Opens one dimension of a box and hands it everything the box decided about it. */
	private ServerLevel open(BoxDefinition definition, ResourceKey<Level> key, LevelStem stem,
			ServerLevelData levelData, List<CustomSpawner> spawners, long seed, BoxRuleApplier.Plan rulePlan,
			BoxProfile profile) {
		// Register the seed this level is actually built with, not the box seed. A SHARED satellite is opened with
		// the overworld seed, and ServerLevelSeedMixin answers getSeed from this table, so writing definition.seed()
		// here would report a seed different from the terrain that generated. The body path passes definition.seed(),
		// so its registration is unchanged.
		DimensionSeeds.register(key, seed);
		ServerLevel level;
		try {
			level = new RogueBoxLevel(
					server,
					((MinecraftServerAccessor) server).getExecutor(),
					((MinecraftServerAccessor) server).getStorageSource(),
					levelData,
					key,
					stem,
					false,
					BiomeManager.obfuscateSeed(seed),
					spawners,
					false,
					definition.instanceId(),
					seed,
					FamilyKeys.roleOf(key));
		} catch (RuntimeException exception) {
			DimensionSeeds.unregister(key);
			throw exception;
		}
		// Install the persistence gate now that the box's profile is in hand. The level is already built (and
		// vanilla already touched the storage for its raids and dragon fight during that build, unfiltered), so
		// from here on a third party's SavedData for this dimension is kept or dropped by the profile's choice.
		((RogueBoxLevel) level).installPersistenceGate(
				BoxPersistencePolicy.from(profile.dimensions().persistence().foreignSavedData()));
		level.getWorldBorder().setCenter(profile.border().centerX(), profile.border().centerZ());
		level.getWorldBorder().setSize(profile.border().initialSize());
		level.getWorldBorder().setWarningBlocks((int) Math.round(profile.border().warningBlocks()));
		levels.put(key, level);
		// A profile that opts into hidden enumeration flips the coarse C4 switch and refreshes the filtered
		// projection the visibility mixin serves to third-party whole-server scans. Rebuild only here and in
		// unload, never on a tick, so a hot getAllLevels scan stays a single cached field read.
		if (profile.dimensions().visibility().hidden()) {
			BoxVisibility.setActive(true);
		}
		BoxVisibility.invalidate(server);
		// Keep the isolation hidden-set's box half in step with the level table. Cheap no-op when the policy is off
		// (it clears and short-circuits), so an idle server pays nothing; a live box is added on open and removed on
		// unload so a not-yet-opened or already-closed box is never advertised as hidden.
		IsolationPolicy.refresh(server);
		try {
			rules.applyView(definition.instanceId(), level, rulePlan, server);
			LevelLifecycleBus.fireLoad(server, level);
		} catch (RuntimeException exception) {
			rules.clearView(key);
			levels.remove(key);
			DimensionSeeds.unregister(key);
			try {
				level.close();
			} catch (IOException closeException) {
				exception.addSuppressed(closeException);
			}
			throw exception;
		}
		return level;
	}

	public void unload(ServerLevel level) throws IOException {
		if (!server.isSameThread()) {
			throw new IllegalStateException("Dimension lifecycle operations must run on the server thread");
		}
		level.save(null, true, false);
		levels.remove(level.dimension());
		// Drop the unloaded box from the filtered projection so a hidden box that no longer exists stops being
		// counted (and, if it was the last hidden box, an idle scan simply sees the raw table next rebuild).
		BoxVisibility.invalidate(server);
		// Same reason as on open: the isolation hidden-set must stop advertising a dimension that is gone.
		IsolationPolicy.refresh(server);
		// Before the plan is dropped below, and before the unload listeners run: the entities still in here are the
		// last chance to take the box's own modifiers off them.
		rules.detachEntities(level);
		LevelLifecycleBus.fireUnload(server, level);
		try {
			level.close();
		} finally {
			DimensionSeeds.unregister(level.dimension());
			rules.clearView(level.dimension());
		}
		// The author's only clue that the box deliberately kept someone else's data off disk. Read from the gate's
		// own accounting (unaffected by close), and swallowed: an unclean box must never fail the unload chain.
		try {
			if (level instanceof RogueBoxLevel box) {
				java.util.List<Identifier> dropped = box.droppedVolatileSavedData();
				if (!dropped.isEmpty()) {
					RogueEngine.LOGGER.info("Box {} dropped {} volatile SavedData entries: {}",
							level.dimension().identifier(), dropped.size(), dropped);
				}
			}
		} catch (RuntimeException accounting) {
			// Ignored on purpose: this is a courtesy line, not part of teardown.
		}
	}

	public ServerLevel get(ResourceKey<Level> key) {
		return levels.get(key);
	}

	/**
	 * Every dimension of one box that is actually loaded, the body first.
	 *
	 * <p>Read off the map this service owns rather than off the profile's declared family, because the question
	 * every caller asks is "is anyone or anything still in this box", and an unloaded satellite cannot hold a
	 * player. Deriving it from the declaration instead would also make the answer shift under a data pack reload
	 * that edits the family of a running box.</p>
	 */
	public List<ServerLevel> loadedFamily(UUID instanceId) {
		List<ServerLevel> family = new ArrayList<>();
		for (ResourceKey<Level> key : familyKeys(levels.keySet(), instanceId)) {
			ServerLevel level = levels.get(key);
			if (level != null) {
				family.add(level);
			}
		}
		return List.copyOf(family);
	}

	/**
	 * Which of the loaded dimension keys belong to one box, in the order the family is walked: the body first, so a
	 * caller that stops at the first hit stops on the dimension that holds the scene, and the members after it in
	 * whatever order the map happens to hold them.
	 */
	static List<ResourceKey<Level>> familyKeys(Collection<ResourceKey<Level>> loaded, UUID instanceId) {
		List<ResourceKey<Level>> family = new ArrayList<>();
		ResourceKey<Level> body = FamilyKeys.body(instanceId);
		if (loaded.contains(body)) {
			family.add(body);
		}
		for (ResourceKey<Level> key : loaded) {
			if (FamilyKeys.isMemberOf(key, instanceId)) {
				family.add(key);
			}
		}
		return List.copyOf(family);
	}

	/** Members first, body last: whatever still reads the box as running sees it standing until the end. */
	public void unloadFamily(UUID instanceId) throws IOException {
		List<ServerLevel> family = loadedFamily(instanceId);
		for (int index = family.size() - 1; index >= 0; index--) {
			unload(family.get(index));
		}
	}

	/**
	 * Where vanilla will read a dimension from. A prebuilt box has to be staged here before the level is
	 * created, because the game only loads chunk files lazily and a directory written afterwards would be
	 * shadowed by the empty chunks it already handed out.
	 */
	public Path directory(ResourceKey<Level> key) {
		return ((MinecraftServerAccessor) server).getStorageSource().getDimensionPath(key);
	}
}
