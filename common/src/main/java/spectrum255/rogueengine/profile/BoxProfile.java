package spectrum255.rogueengine.profile;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.mojang.serialization.DataResult;

import net.minecraft.resources.Identifier;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkGenerator;

public record BoxProfile(
		int schemaVersion,
		Identifier dimensionType,
		Generator generator,
		Seed seed,
		Spawn spawn,
		Border border,
		IndependentDimensions dimensions,
		RespawnPolicy respawn,
		List<RuleBinding> rules) {
	/** The document version that spells independence as a block rather than as two loose switches. */
	public static final int INDEPENDENCE_SCHEMA = 4;
	public static final int CURRENT_SCHEMA = INDEPENDENCE_SCHEMA;

	public BoxProfile {
		Objects.requireNonNull(dimensionType, "dimensionType");
		Objects.requireNonNull(generator, "generator");
		Objects.requireNonNull(seed, "seed");
		Objects.requireNonNull(spawn, "spawn");
		Objects.requireNonNull(border, "border");
		Objects.requireNonNull(dimensions, "dimensions");
		Objects.requireNonNull(respawn, "respawn");
		rules = List.copyOf(rules == null ? List.of() : rules);
		if (schemaVersion < INDEPENDENCE_SCHEMA) {
			// A document below the floor spells independence through its respawn point and its top level inventory
			// block, so it cannot carry a family. Deriving here means every constructor, including the ones written
			// before the switch existed, lands on one shape instead of two that disagree.
			dimensions = IndependentDimensions.derived(respawn, dimensions.inventory());
		}
	}

	/** The pre-rules shape every existing caller and old JSON keeps, so the field addition is not a breaking edit. */
	public BoxProfile(int schemaVersion, Identifier dimensionType, Generator generator, Seed seed, Spawn spawn,
			Border border, InventoryPolicy inventory) {
		this(schemaVersion, dimensionType, generator, seed, spawn, border, inventory, RespawnPolicy.DEFAULT, List.of());
	}

	public BoxProfile(int schemaVersion, Identifier dimensionType, Generator generator, Seed seed, Spawn spawn,
			Border border, InventoryPolicy inventory, RespawnPolicy respawn) {
		this(schemaVersion, dimensionType, generator, seed, spawn, border, inventory, respawn, List.of());
	}

	public BoxProfile(int schemaVersion, Identifier dimensionType, Generator generator, Seed seed, Spawn spawn,
			Border border, InventoryPolicy inventory, RespawnPolicy respawn, List<RuleBinding> rules) {
		this(schemaVersion, dimensionType, generator, seed, spawn, border,
				IndependentDimensions.derived(respawn, inventory), respawn, rules);
	}

	/** The transfer switches, whichever spelling of the document they came from. */
	public InventoryPolicy inventory() {
		return dimensions.inventory();
	}

	/**
	 * Rebinds the rule list. Adding a rule bumps the schema to the v3 the reference gate demands; removing the
	 * last one deliberately leaves the version alone, because rewriting a stored profile's version backwards
	 * would make an old reader misinterpret a snapshot it already accepted.
	 */
	public BoxProfile withRules(List<RuleBinding> nextRules) {
		List<RuleBinding> next = List.copyOf(nextRules);
		int version = next.stream().anyMatch(RuleBinding.RuleReference.class::isInstance)
				? Math.max(3, schemaVersion)
				: schemaVersion;
		return new BoxProfile(version, dimensionType, generator, seed, spawn, border, dimensions, respawn, next);
	}

	/**
	 * Declares which outside dimensions this box wants as its own. Raising the schema is part of the edit, not a
	 * side effect: below the floor the document has nowhere to keep a family, so the declaration would be written
	 * into the file and stripped on the next read.
	 */
	public BoxProfile withDimensions(IndependentDimensions nextDimensions) {
		return new BoxProfile(Math.max(INDEPENDENCE_SCHEMA, schemaVersion), dimensionType, generator, seed, spawn,
				border, nextDimensions, respawn, rules);
	}

	/** Rewrites only the two transfer switches, which every document version has a place for. */
	public BoxProfile withInventory(InventoryPolicy nextInventory) {
		return new BoxProfile(schemaVersion, dimensionType, generator, seed, spawn, border,
				dimensions.withInventory(nextInventory), respawn, rules);
	}

	/** Re-draws the document at an older floor, which is what strips a family the version cannot carry. */
	public BoxProfile withVersion(int nextSchemaVersion) {
		return new BoxProfile(nextSchemaVersion, dimensionType, generator, seed, spawn, border, dimensions, respawn,
				rules);
	}

	public DataResult<BoxProfile> validate() {
		if (schemaVersion < 1 || schemaVersion > CURRENT_SCHEMA) {
			return DataResult.error(() -> "Unsupported profile schema_version: " + schemaVersion);
		}
		if (generator instanceof TemplateGenerator && schemaVersion < 2) {
			return DataResult.error(() -> "Template generators require profile schema_version 2 or newer");
		}
		// An old reader drops an unknown field without complaining, so a profile that references packs has to
		// declare itself v3 rather than be quietly stripped down to schema 2.
		if (rules.stream().anyMatch(RuleBinding.RuleReference.class::isInstance) && schemaVersion < 3) {
			return DataResult.error(() -> "Rule pack references require profile schema_version 3");
		}
		for (RuleBinding binding : rules) {
			if (binding instanceof RuleBinding.InlinedRulePack inlined) {
				Optional<String> error = inlined.pack().validate();
				if (error.isPresent()) {
					return DataResult.error(() -> "Inlined rule pack is invalid: " + error.get());
				}
			}
		}
		if (!seed.mode().equals("random") && !seed.mode().equals("fixed")) {
			return DataResult.error(() -> "seed.mode must be random or fixed");
		}
		if (seed.mode().equals("fixed") != seed.value().isPresent()) {
			return DataResult.error(() -> "fixed seed requires value and random seed forbids it");
		}
		if (spawn instanceof SearchSpawn search && (search.radius() < 1 || search.radius() > 64)) {
			return DataResult.error(() -> "spawn.radius must be between 1 and 64");
		}
		if (!Double.isFinite(border.centerX()) || !Double.isFinite(border.centerZ())
				|| Math.abs(border.centerX()) > WorldBorder.MAX_CENTER_COORDINATE
				|| Math.abs(border.centerZ()) > WorldBorder.MAX_CENTER_COORDINATE
				|| !Double.isFinite(border.initialSize()) || border.initialSize() < 16.0
				|| border.initialSize() > WorldBorder.MAX_SIZE
				|| !Double.isFinite(border.warningBlocks()) || border.warningBlocks() < 0.0
				|| border.warningBlocks() > border.initialSize() / 2.0) {
			return DataResult.error(() -> "Invalid world border settings");
		}
		if (spawn instanceof FixedSpawn fixed) {
			double halfSize = border.initialSize() / 2.0;
			if (!Double.isFinite(fixed.x()) || !Double.isFinite(fixed.y()) || !Double.isFinite(fixed.z())
					|| Math.abs(fixed.x() - border.centerX()) > halfSize
					|| Math.abs(fixed.z() - border.centerZ()) > halfSize) {
				return DataResult.error(() -> "Fixed spawn must be finite and inside the world border");
			}
		}
		return DataResult.success(this);
	}

	/**
	 * The promises somebody editing a profile has to keep, kept apart from {@link #validate()} because
	 * {@code CODEC} runs that one on the startup path too: a box already in a world has to load even when the
	 * switch it was saved with no longer makes sense, and refusing it there strands the box rather than
	 * teaching anybody anything.
	 */
	public Optional<String> authoringGap() {
		return dimensions.authoringGap(respawn);
	}

	public sealed interface Generator permits StemGenerator, InlineGenerator, TemplateGenerator {
	}
	public record StemGenerator(String kind, Identifier id) implements Generator {
		public StemGenerator {
			if (!"stem".equals(kind)) {
				throw new IllegalArgumentException("generator.kind must be stem");
			}
			Objects.requireNonNull(id, "id");
		}
	}

	public record InlineGenerator(String kind, ChunkGenerator value) implements Generator {
		public InlineGenerator {
			if (!"inline".equals(kind)) {
				throw new IllegalArgumentException("generator.kind must be inline");
			}
			Objects.requireNonNull(value, "value");
		}
	}

	public record TemplateGenerator(String kind, Identifier id, Map<String, Double> overrides, Optional<String> preset)
			implements Generator {
		public TemplateGenerator {
			if (!"template".equals(kind)) {
				throw new IllegalArgumentException("generator.kind must be template");
			}
			Objects.requireNonNull(id, "id");
			Objects.requireNonNull(preset, "preset");
			Objects.requireNonNull(overrides, "overrides");
			overrides = Map.copyOf(overrides);
			for (var entry : overrides.entrySet()) {
				if (entry.getKey().isBlank() || entry.getValue() == null || !Double.isFinite(entry.getValue())) {
					throw new IllegalArgumentException("Template overrides must have non-blank keys and finite values");
				}
			}
		}
	}

	public record Seed(String mode, Optional<Long> value) {
	}

	public sealed interface Spawn permits FixedSpawn, SearchSpawn {
	}

	public record FixedSpawn(String kind, double x, double y, double z, float yaw) implements Spawn {
		public FixedSpawn {
			if (!"fixed".equals(kind)) {
				throw new IllegalArgumentException("spawn.mode must be fixed");
			}
		}
	}

	public record SearchSpawn(String kind, int radius) implements Spawn {
		public SearchSpawn {
			if (!"search".equals(kind)) {
				throw new IllegalArgumentException("spawn.mode must be search");
			}
		}
	}

	public record Border(double centerX, double centerZ, double initialSize, double warningBlocks) {
	}

	public record InventoryPolicy(boolean bringOnEnter, boolean takeOnExit) {
		public static final InventoryPolicy DEFAULT = new InventoryPolicy(true, true);
	}

	/**
	 * Whether the box owns the dimensions around it, which of them, and what a player carries across their doors.
	 *
	 * <p>Disabled keeps the pre-switch behaviour exactly: a portal built inside the box walks into the shared
	 * outside dimension. A family spelled out under a disabled switch survives on purpose, because throwing the
	 * switch off to test something must not cost the operator the list.</p>
	 */
	public record IndependentDimensions(boolean enabled, List<Identifier> family, InventoryPolicy inventory,
			Persistence persistence, Visibility visibility) {
		public IndependentDimensions {
			family = List.copyOf(family);
			inventory = Objects.requireNonNull(inventory, "inventory");
			// Persistence was added under the same v4 floor as the block itself, so a document that never spells
			// it still means the pre-policy behaviour: keep everything the third party wrote next to the box.
			persistence = Objects.requireNonNull(persistence, "persistence");
			// Visibility is the sibling opt-in: absent means the box stays in every whole-server scan, exactly as
			// before the enumeration could be hidden.
			visibility = Objects.requireNonNull(visibility, "visibility");
		}

		/** The three-arg shape every source written before {@link Persistence} existed keeps compiling. */
		public IndependentDimensions(boolean enabled, List<Identifier> family, InventoryPolicy inventory) {
			this(enabled, family, inventory, Persistence.DEFAULT, Visibility.DEFAULT);
		}

		/** The four-arg shape every source written before {@link Visibility} existed keeps compiling. */
		public IndependentDimensions(boolean enabled, List<Identifier> family, InventoryPolicy inventory,
				Persistence persistence) {
			this(enabled, family, inventory, persistence, Visibility.DEFAULT);
		}

		/**
		 * What a document below {@link BoxProfile#INDEPENDENCE_SCHEMA} means. The respawn point was the switch for
		 * the dimensions, and the top level inventory block was the switch for the copies a box kept, so a document
		 * that spelled either one off owned its own inventory even without a respawn point of its own. Deriving
		 * {@code enabled} from both is what keeps the storage layout of {@code 4.7} from reading an already isolated
		 * box as a shared one, which would leave the half it parked behind in a namespace nobody owns any more.
		 */
		public static IndependentDimensions derived(RespawnPolicy respawn, InventoryPolicy inventory) {
			return new IndependentDimensions(respawn.independent() || !InventoryPolicy.DEFAULT.equals(inventory),
					List.of(), inventory, Persistence.DEFAULT, Visibility.DEFAULT);
		}

		public IndependentDimensions withInventory(InventoryPolicy nextInventory) {
			return new IndependentDimensions(enabled, family, nextInventory, persistence, visibility);
		}

		public IndependentDimensions withPersistence(Persistence nextPersistence) {
			return new IndependentDimensions(enabled, family, inventory, nextPersistence, visibility);
		}

		public IndependentDimensions withVisibility(Visibility nextVisibility) {
			return new IndependentDimensions(enabled, family, inventory, persistence, nextVisibility);
		}

		public Optional<String> authoringGap(RespawnPolicy respawn) {
			if (enabled && !respawn.independent()) {
				return Optional.of("independent_dimensions.enabled needs respawn.independent too: a box with its own"
						+ " dimensions has to hold its own respawn point, or a death in a satellite sends the"
						+ " player to whichever box the server opened last");
			}
			if (family.contains(FamilyRole.HOME)) {
				return Optional.of(FamilyRole.HOME + " is the box body itself, not a member of its family");
			}
			if (family.stream().distinct().count() != family.size()) {
				return Optional.of("independent_dimensions.family names the same role twice: " + family);
			}
			return Optional.empty();
		}
	}

	public record RespawnPolicy(boolean independent) {
		public static final RespawnPolicy DEFAULT = new RespawnPolicy(false);
	}

	/**
	 * What the box does with third-party {@code SavedData} written into its own dimension directory. The default
	 * {@code KEEP} matches every pre-policy box byte for byte; {@code VOLATILE} means the mod's entry stays in
	 * memory for the session and is dropped on unload, so the archive carries nothing foreign and a destroyed box
	 * takes no other mod's state with it. Namespaces this mod has to keep alive (vanilla world border, raids,
	 * ender dragon, and anything we write ourselves) are exempted at the policy layer, not here.
	 */
	public record Persistence(ForeignSavedData foreignSavedData) {
		public Persistence {
			foreignSavedData = Objects.requireNonNull(foreignSavedData, "foreignSavedData");
		}

		public static final Persistence DEFAULT = new Persistence(ForeignSavedData.KEEP);
	}

	public enum ForeignSavedData {
		KEEP, VOLATILE
	}

	/**
	 * Whether the box dimensions appear in the server's whole-world enumeration. {@code VISIBLE} (the default) is
	 * byte-for-byte today's behaviour: every {@code getAllLevels()} / {@code levelKeys()} scan, ours or a third
	 * party's, sees the box. {@code HIDDEN} drives the C4 projection, which keeps box dimensions out of those scans
	 * so a third-party dimension picker, broadcast or cleanup sweep stops counting them as shared world. It changes
	 * no network connectivity and no tick/save/close path - those are redirected back to the raw table.
	 */
	public enum Visibility {
		VISIBLE, HIDDEN;

		public static final Visibility DEFAULT = VISIBLE;

		public boolean hidden() {
			return this == HIDDEN;
		}
	}
}
