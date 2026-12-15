package spectrum255.rogueengine.dimension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.CustomSpawner;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.level.storage.ServerLevelData;

/**
 * The one {@link ServerLevel} this mod builds. {@link DimensionService} is the only product path that constructs a
 * level by hand, and every one of those levels is a box dimension, so the subclass <em>is</em> the identity: "is
 * this a box?" becomes a single {@code instanceof} instead of parsing the {@code instance/<hex>/<role>} key shape
 * out of the dimension id on every hot check.
 *
 * <p>The three added fields carry what the key shape already encoded but at a cost: {@link #instanceId()} the owning
 * box, {@link #boxSeed()} the box seed handed to {@link DimensionSeeds} (the {@code super} seed is the obfuscated
 * one, which is not the same number), and {@link #roleOf()} the family role for a satellite and empty for the body.
 * {@link FamilyKeys} stays the authority for offline lookups where no live object exists; this class only removes
 * the parse from the paths that already hold the level.</p>
 *
 * <p>Deliberately not yet overridden: {@code getDataStorage()} arrives with the persistence gate in the next step,
 * and {@code getSeed()} stays on the existing {@link DimensionSeeds} path until whether the {@code ServerLevel}
 * constructor reads it is confirmed against the mapped source.</p>
 */
public final class RogueBoxLevel extends ServerLevel {
	private final UUID instanceId;
	private final long boxSeed;
	private final Optional<Identifier> role;
	private GatedSavedDataStorage gate;

	public RogueBoxLevel(MinecraftServer server, Executor executor,
			LevelStorageSource.LevelStorageAccess storageSource, ServerLevelData levelData, ResourceKey<Level> key,
			LevelStem stem, boolean managingStatusEffects, long obfuscatedSeed, List<CustomSpawner> spawners,
			boolean keepSpawnLoaded, UUID instanceId, long boxSeed, Optional<Identifier> role) {
		super(server, executor, storageSource, levelData, key, stem, managingStatusEffects, obfuscatedSeed, spawners,
				keepSpawnLoaded);
		this.instanceId = instanceId;
		this.boxSeed = boxSeed;
		this.role = role;
	}

	/** The box that owns this dimension, body or satellite alike. */
	public UUID instanceId() {
		return instanceId;
	}

	/** The box seed, not the obfuscated {@link ServerLevel} seed the world was actually generated from. */
	public long boxSeed() {
		return boxSeed;
	}

	/** The family role a satellite was cloned from, empty for the box body. */
	public Optional<Identifier> roleOf() {
		return role;
	}

	/**
	 * Swaps in the persistence gate over the storage {@code ServerLevel} already built. Idempotent, and it is
	 * called by {@link DimensionService} once the profile for this box is known: the level itself is constructed
	 * before the profile choice is applied, and {@code Raids}/{@code EnderDragonFight} touch the storage during
	 * that constructor, so until the gate exists {@link #getDataStorage()} hands back the real one unchanged.
	 */
	public void installPersistenceGate(BoxPersistencePolicy policy) {
		if (needsInstall(gate)) {
			gate = new GatedSavedDataStorage(super.getDataStorage(), policy);
		}
	}

	/** The hot override: one null check and one field read once the gate is installed, vanilla before that. */
	@Override
	public SavedDataStorage getDataStorage() {
		return resolveStorage(gate, super.getDataStorage());
	}

	/**
	 * The fail-open decision, pulled out so it can be asserted without a running server: before the gate exists
	 * (the {@code ServerLevel} constructor, which touches the storage for its raids and dragon fight) the real
	 * storage answers; after, the same wrapper answers every time.
	 */
	static SavedDataStorage resolveStorage(GatedSavedDataStorage gate, SavedDataStorage real) {
		return gate != null ? gate : real;
	}

	/** Installing is idempotent: a second profile reload must not re-wrap the wrapper or reset its accounting. */
	static boolean needsInstall(GatedSavedDataStorage gate) {
		return gate == null;
	}

	/**
	 * The VOLATILE third-party {@code SavedData} ids this box kept out of its folder this session, empty when no
	 * gate was installed. {@link DimensionService} turns this into the one INFO line an author gets on unload.
	 */
	public List<Identifier> droppedVolatileSavedData() {
		GatedSavedDataStorage installed = gate;
		return installed == null ? List.of() : installed.droppedVolatileIds();
	}
}
