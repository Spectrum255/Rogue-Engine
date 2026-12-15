package spectrum255.rogueengine.tool.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import net.minecraft.resources.Identifier;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;

import spectrum255.rogueengine.codec.Bounds;
import spectrum255.rogueengine.map.MapPool;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.BoxProfileCodec;
import spectrum255.rogueengine.profile.CentralIslandSettings;
import spectrum255.rogueengine.profile.FamilyRoleCatalog;
import spectrum255.rogueengine.profile.RuleBinding;
import spectrum255.rogueengine.profile.TerrainBoundary;
import spectrum255.rogueengine.profile.WorldGenTemplate;
import spectrum255.rogueengine.profile.WorldGenTemplateCodec;
import spectrum255.rogueengine.tool.ConfigDraft;

/**
 * Reconstruction helpers for the immutable profile records. The schema states each leaf as one read plus
 * one of these calls, so adding a component to a record shows up here in exactly one place.
 */
public final class DraftEdits {
	private DraftEdits() {
	}

	public static ConfigDraft template(ConfigDraft draft, UnaryOperator<WorldGenTemplate> edit) {
		return new ConfigDraft(draft.packName(), draft.namespace(), draft.templateId(), draft.profileId(),
				edit.apply(draft.template()), draft.profile());
	}

	public static ConfigDraft profile(ConfigDraft draft, UnaryOperator<BoxProfile> edit) {
		return new ConfigDraft(draft.packName(), draft.namespace(), draft.templateId(), draft.profileId(),
				draft.template(), edit.apply(draft.profile()));
	}

	/**
	 * The template identifier is written twice in the model - once on the draft and once inside the profile's
	 * generator - and {@link ConfigDraft#validate()} forbids the two from disagreeing, so moving it has to move
	 * both. A plain setter on either copy would leave every rename ending in an error row about a field the
	 * operator was not editing.
	 */
	public static ConfigDraft withTemplateId(ConfigDraft draft, Identifier templateId) {
		ConfigDraft renamed = new ConfigDraft(draft.packName(), templateId.getNamespace(), templateId,
				sameNamespace(draft.profileId(), templateId.getNamespace()), draft.template(), draft.profile());
		return relinkGenerator(renamed, templateId);
	}

	/** The namespace is the one name shared by all three identifiers, so renaming it moves every copy. */
	public static ConfigDraft withNamespace(ConfigDraft draft, String namespace) {
		ConfigDraft renamed = new ConfigDraft(draft.packName(), namespace,
				sameNamespace(draft.templateId(), namespace), sameNamespace(draft.profileId(), namespace),
				draft.template(), draft.profile());
		return relinkGenerator(renamed, sameNamespace(renamed.templateId(), namespace));
	}

	private static ConfigDraft relinkGenerator(ConfigDraft draft, Identifier templateId) {
		if (!(draft.profile().generator() instanceof BoxProfile.TemplateGenerator generator)) {
			// A profile that does not link a template has nothing to keep in step; validate() reports that case.
			return draft;
		}
		return profile(draft, profile -> withGenerator(profile, new BoxProfile.TemplateGenerator("template",
				templateId, generator.overrides(), generator.preset())));
	}

	private static Identifier sameNamespace(Identifier id, String namespace) {
		return Identifier.fromNamespaceAndPath(namespace, id.getPath());
	}

	/**
	 * WorldGenTemplate.validate() couples four fields to generator_kind, so switching a kind has to add what
	 * the new kind requires and drop what became illegal. A plain setter would leave the draft invalid after
	 * every switch, which the tree would report as one red error row with no way out.
	 */
	public static WorldGenTemplate withKind(WorldGenTemplate template, String kind) {
		boolean island = CENTRAL_ISLAND_KIND.equals(kind);
		Identifier mapPool = MAP_POOL_KIND.equals(kind)
				? template.mapPoolId() == null ? DEFAULT_MAP_POOL : template.mapPoolId()
				: null;
		TerrainBoundary boundary = island ? orVoidBoundary(template.terrainBoundary()) : template.terrainBoundary();
		CentralIslandSettings islandSettings = island ? orDefaultIsland(template.island()) : null;
		List<WorldGenTemplate.Preset> presets = PRESET_CHAOS_KIND.equals(kind) && template.presets().isEmpty()
				? appendPreset(template.presets())
				: template.presets();
		return new WorldGenTemplate(template.schemaVersion(), kind, template.baseStem(), template.ranges(), presets,
				mapPool, template.defaultSelection(), boundary, islandSettings);
	}

	public static WorldGenTemplate withTemplateSchema(WorldGenTemplate template, int schemaVersion) {
		return new WorldGenTemplate(schemaVersion, template.generatorKind(), template.baseStem(), template.ranges(),
				template.presets(), template.mapPoolId(), template.defaultSelection(), template.terrainBoundary(),
				template.island());
	}

	public static WorldGenTemplate withBaseStem(WorldGenTemplate template, String id) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), Identifier.parse(id),
				template.ranges(), template.presets(), template.mapPoolId(), template.defaultSelection(),
				template.terrainBoundary(), template.island());
	}

	public static WorldGenTemplate withMapPool(WorldGenTemplate template, String id) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				template.ranges(), template.presets(), id.isBlank() ? null : Identifier.parse(id),
				template.defaultSelection(), template.terrainBoundary(), template.island());
	}

	public static WorldGenTemplate withRanges(WorldGenTemplate template, WorldGenTemplate.NoiseRanges ranges) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				ranges, template.presets(), template.mapPoolId(), template.defaultSelection(),
				template.terrainBoundary(), template.island());
	}

	public static WorldGenTemplate withPresets(WorldGenTemplate template,
			List<WorldGenTemplate.Preset> presets) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				template.ranges(), presets, template.mapPoolId(), template.defaultSelection(),
				template.terrainBoundary(), template.island());
	}

	public static WorldGenTemplate withDefaultSelection(WorldGenTemplate template, MapPool.SelectionRange selection) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				template.ranges(), template.presets(), template.mapPoolId(), selection,
				template.terrainBoundary(), template.island());
	}

	public static WorldGenTemplate withBoundary(WorldGenTemplate template, TerrainBoundary boundary) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				template.ranges(), template.presets(), template.mapPoolId(), template.defaultSelection(), boundary,
				template.island());
	}

	public static WorldGenTemplate withIsland(WorldGenTemplate template, CentralIslandSettings island) {
		return new WorldGenTemplate(template.schemaVersion(), template.generatorKind(), template.baseStem(),
				template.ranges(), template.presets(), template.mapPoolId(), template.defaultSelection(),
				template.terrainBoundary(), island);
	}

	public static BoxProfile withSchema(BoxProfile profile, int schemaVersion) {
		return rebuild(profile, schemaVersion, profile.dimensionType(), profile.seed(), profile.spawn(),
				profile.border(), profile.inventory(), profile.respawn());
	}

	public static BoxProfile withDimension(BoxProfile profile, String id) {
		return rebuild(profile, profile.schemaVersion(), Identifier.parse(id), profile.seed(), profile.spawn(),
				profile.border(), profile.inventory(), profile.respawn());
	}

	public static BoxProfile withGenerator(BoxProfile profile, BoxProfile.Generator generator) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), profile.seed(), profile.spawn(),
				profile.border(), profile.inventory(), profile.respawn(), generator);
	}

	public static BoxProfile withSeed(BoxProfile profile, BoxProfile.Seed seed) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), seed, profile.spawn(),
				profile.border(), profile.inventory(), profile.respawn());
	}

	public static BoxProfile withSpawn(BoxProfile profile, BoxProfile.Spawn spawn) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), profile.seed(), spawn,
				profile.border(), profile.inventory(), profile.respawn());
	}

	public static BoxProfile withBorder(BoxProfile profile, BoxProfile.Border border) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), profile.seed(), profile.spawn(),
				border, profile.inventory(), profile.respawn());
	}

	public static BoxProfile withInventory(BoxProfile profile, BoxProfile.InventoryPolicy inventory) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), profile.seed(), profile.spawn(),
				profile.border(), inventory, profile.respawn());
	}

	public static BoxProfile withRespawn(BoxProfile profile, BoxProfile.RespawnPolicy respawn) {
		return rebuild(profile, profile.schemaVersion(), profile.dimensionType(), profile.seed(), profile.spawn(),
				profile.border(), profile.inventory(), respawn);
	}

	/**
	 * The id one binding contributes to the field. Reading stays total: the renderer reseeds every visible leaf
	 * outside any catch (ConfigTreeRenderer.Row#reseed), so throwing here would turn a snapshot profile pasted
	 * into the advanced tab into a screen crash instead of a row that simply has nothing to edit.
	 */
	public static Optional<String> rulePackId(BoxProfile profile, int index) {
		List<RuleBinding> rules = profile.rules();
		if (index < 0 || index >= rules.size()) {
			return Optional.empty();
		}
		return rules.get(index) instanceof RuleBinding.RuleReference reference
				? Optional.of(reference.id().toString())
				: Optional.empty();
	}

	public static BoxProfile appendRulePack(BoxProfile profile) {
		List<RuleBinding> next = new ArrayList<>(profile.rules());
		next.add(new RuleBinding.RuleReference(Identifier.withDefaultNamespace("rulepack")));
		// BoxProfile.withRules owns the version bump: a reference needs v3, and appending without it would leave
		// the draft unsaveable. Dropping the last reference deliberately does not downgrade.
		return profile.withRules(List.copyOf(next));
	}

	public static BoxProfile removeRulePack(BoxProfile profile, int index) {
		List<RuleBinding> next = new ArrayList<>(profile.rules());
		if (index < 0 || index >= next.size()) {
			return profile;
		}
		if (!(next.get(index) instanceof RuleBinding.RuleReference)) {
			throw new IllegalStateException("Materialised rule packs are not editable in the authoring screen");
		}
		next.remove(index);
		return profile.withRules(List.copyOf(next));
	}

	public static BoxProfile withRulePackId(BoxProfile profile, int index, String id) {
		List<RuleBinding> next = new ArrayList<>(profile.rules());
		if (index < 0 || index >= next.size()) {
			return profile;
		}
		// Writing is the opposite of reading: overwriting a frozen pack with a reference would discard the
		// snapshot content, so this fails and the renderer turns it into the leaf's error row.
		if (!(next.get(index) instanceof RuleBinding.RuleReference)) {
			throw new IllegalStateException("Materialised rule packs are not editable in the authoring screen");
		}
		next.set(index, new RuleBinding.RuleReference(Identifier.parse(id)));
		return profile.withRules(List.copyOf(next));
	}

	private static BoxProfile rebuild(BoxProfile profile, int schemaVersion, Identifier dimensionType,
			BoxProfile.Seed seed, BoxProfile.Spawn spawn, BoxProfile.Border border,
			BoxProfile.InventoryPolicy inventory, BoxProfile.RespawnPolicy respawn) {
		return rebuild(profile, schemaVersion, dimensionType, seed, spawn, border, inventory, respawn,
				profile.generator());
	}

	private static BoxProfile rebuild(BoxProfile profile, int schemaVersion, Identifier dimensionType,
			BoxProfile.Seed seed, BoxProfile.Spawn spawn, BoxProfile.Border border,
			BoxProfile.InventoryPolicy inventory, BoxProfile.RespawnPolicy respawn, BoxProfile.Generator generator) {
		// The rule bindings and the family ride along: this is the single funnel every profile edit passes through,
		// so dropping a component here would silently delete an author's work whenever some unrelated leaf is tuned.
		// Only the transfer switches are replaced, and the record decides which spelling their version carries.
		return new BoxProfile(schemaVersion, dimensionType, generator, seed, spawn, border,
				profile.dimensions().withInventory(inventory), respawn, profile.rules());
	}

	/**
	 * The master switch on screen. Turning it on brings the two things that make it work: the respawn point an
	 * independent box owes its deaths to, and the built-in family for a box that never named one, because an
	 * empty list on screen means "no satellites" and an operator who just switched on independence expects the
	 * nether and the end to arrive with it. Turning it off leaves the respawn point alone, since keeping a point
	 * of one's own while sharing the dimensions is a choice a box may well want.
	 */
	public static BoxProfile withIndependence(BoxProfile profile, boolean enabled) {
		List<Identifier> family = enabled && profile.dimensions().family().isEmpty()
				? FamilyRoleCatalog.DEFAULT_FAMILY
				: profile.dimensions().family();
		BoxProfile switched = profile.withDimensions(new BoxProfile.IndependentDimensions(enabled, family,
				profile.inventory(), profile.dimensions().persistence(), profile.dimensions().visibility()));
		return enabled ? withRespawn(switched, new BoxProfile.RespawnPolicy(true)) : switched;
	}

	public static BoxProfile withFamily(BoxProfile profile, List<Identifier> family) {
		return profile.withDimensions(new BoxProfile.IndependentDimensions(profile.dimensions().enabled(), family,
				profile.inventory(), profile.dimensions().persistence(), profile.dimensions().visibility()));
	}

	/**
	 * Swaps only the third-party persistence choice, so the family and transfer switches a box already declared
	 * ride along unchanged. Going through {@link BoxProfile#withDimensions} raises a sub-v4 document the same way
	 * the other independence edits do.
	 */
	public static BoxProfile withPersistence(BoxProfile profile, BoxProfile.Persistence persistence) {
		return profile.withDimensions(profile.dimensions().withPersistence(persistence));
	}

	/** The renderer only offers {@code keep}/{@code volatile}; anything else is a programming error, not user input. */
	public static ConfigDraft withPersistenceMode(ConfigDraft draft, String text) {
		BoxProfile.ForeignSavedData mode = BoxProfile.ForeignSavedData
				.valueOf(text.trim().toUpperCase(java.util.Locale.ROOT));
		return DraftEdits.profile(draft, profile -> DraftEdits.withPersistence(profile,
				new BoxProfile.Persistence(mode)));
	}

	/** Swaps only the whole-server visibility choice, riding along every other independence decision as-is. */
	public static BoxProfile withVisibility(BoxProfile profile, BoxProfile.Visibility visibility) {
		return profile.withDimensions(profile.dimensions().withVisibility(visibility));
	}

	/** The renderer only offers {@code visible}/{@code hidden}; anything else is a programming error, not user input. */
	public static ConfigDraft withVisibilityMode(ConfigDraft draft, String text) {
		BoxProfile.Visibility mode = BoxProfile.Visibility.valueOf(text.trim().toUpperCase(java.util.Locale.ROOT));
		return DraftEdits.profile(draft, profile -> DraftEdits.withVisibility(profile, mode));
	}

	public static BoxProfile withFamilyRole(BoxProfile profile, int index, String id) {
		return withFamily(profile, replaceAt(profile.dimensions().family(), index, Identifier.parse(id)));
	}

	public static BoxProfile appendFamilyRole(BoxProfile profile) {
		List<Identifier> next = new ArrayList<>(profile.dimensions().family());
		next.add(Identifier.withDefaultNamespace("new_role"));
		return withFamily(profile, List.copyOf(next));
	}

	public static BoxProfile removeFamilyRole(BoxProfile profile, int index) {
		return withFamily(profile, removeAt(profile.dimensions().family(), index));
	}

	public static BoxProfile.TemplateGenerator withGeneratorPreset(BoxProfile.TemplateGenerator generator,
			String preset) {
		return new BoxProfile.TemplateGenerator("template", generator.id(), generator.overrides(),
				preset.isBlank() ? Optional.empty() : Optional.of(preset));
	}

	public static BoxProfile.TemplateGenerator withGeneratorOverrides(BoxProfile.TemplateGenerator generator,
			Map<String, Double> overrides) {
		return new BoxProfile.TemplateGenerator("template", generator.id(), overrides, generator.preset());
	}

	/** The only legal generator in a draft, see spec §6.3: ConfigDraft.validate() requires a template link. */
	public static BoxProfile.Generator templateGenerator(ConfigDraft draft) {
		return draft.profile().generator();
	}

	public static List<WorldGenTemplate.Preset> appendPreset(List<WorldGenTemplate.Preset> presets) {
		List<WorldGenTemplate.Preset> next = new ArrayList<>(presets);
		next.add(new WorldGenTemplate.Preset("preset_" + (next.size() + 1),
				new WorldGenTemplate.NoiseParameters(0.0D, 1.0D, 1.0D, 1.0D, 1.0D, 0.0D, 0.0D, 0)));
		return List.copyOf(next);
	}

	public static List<WorldGenTemplate.Preset> removePreset(List<WorldGenTemplate.Preset> presets, int index) {
		List<WorldGenTemplate.Preset> next = new ArrayList<>(presets);
		if (index >= 0 && index < next.size()) {
			next.remove(index);
		}
		return List.copyOf(next);
	}

	/** The eight noise range keys as the codec names them; the schema loops over this list. */
	public static final List<String> RANGE_KEYS =
			List.of("density_offset", "density_scale", "ridge_scale", "continent_scale", "erosion_scale",
					"temperature_shift", "vegetation_shift", "sea_level_offset");

	/** Keys whose bounds must stay strictly positive, per NoiseRanges.validate(). */
	public static final List<String> POSITIVE_RANGE_KEYS =
			List.of("density_scale", "ridge_scale", "continent_scale", "erosion_scale");

	public static final List<String> SHIFT_RANGE_KEYS = List.of("density_offset", "temperature_shift", "vegetation_shift");

	public static boolean isIntegerRange(String key) {
		return key.equals("sea_level_offset");
	}

	public static NumberBounds boundsFor(String key) {
		if (POSITIVE_RANGE_KEYS.contains(key)) {
			return NumberBounds.of(0.0001D, 4.0D);
		}
		if (SHIFT_RANGE_KEYS.contains(key)) {
			return NumberBounds.of(-1.0D, 1.0D);
		}
		if (key.equals("sea_level_offset")) {
			return NumberBounds.of(-64.0D, 64.0D);
		}
		return NumberBounds.UNBOUNDED;
	}

	public static double rangeMin(WorldGenTemplate.NoiseRanges ranges, String key) {
		return switch (key) {
			case "density_offset" -> ranges.densityOffset().min();
			case "density_scale" -> ranges.densityScale().min();
			case "ridge_scale" -> ranges.ridgeScale().min();
			case "continent_scale" -> ranges.continentScale().min();
			case "erosion_scale" -> ranges.erosionScale().min();
			case "temperature_shift" -> ranges.temperatureShift().min();
			case "vegetation_shift" -> ranges.vegetationShift().min();
			default -> ranges.seaLevelOffset().min();
		};
	}

	public static double rangeMax(WorldGenTemplate.NoiseRanges ranges, String key) {
		return switch (key) {
			case "density_offset" -> ranges.densityOffset().max();
			case "density_scale" -> ranges.densityScale().max();
			case "ridge_scale" -> ranges.ridgeScale().max();
			case "continent_scale" -> ranges.continentScale().max();
			case "erosion_scale" -> ranges.erosionScale().max();
			case "temperature_shift" -> ranges.temperatureShift().max();
			case "vegetation_shift" -> ranges.vegetationShift().max();
			default -> ranges.seaLevelOffset().max();
		};
	}

	public static WorldGenTemplate.NoiseRanges withRange(WorldGenTemplate.NoiseRanges ranges, String key,
			boolean min, String text) {
		double value = Double.parseDouble(text);
		if (isIntegerRange(key)) {
			WorldGenTemplate.IntRange current = ranges.seaLevelOffset();
			return replaceRanges(ranges, key, new WorldGenTemplate.IntRange(
					min ? Integer.parseInt(text) : current.min(), min ? current.max() : Integer.parseInt(text)));
		}
		WorldGenTemplate.DoubleRange current = switch (key) {
			case "density_offset" -> ranges.densityOffset();
			case "density_scale" -> ranges.densityScale();
			case "ridge_scale" -> ranges.ridgeScale();
			case "continent_scale" -> ranges.continentScale();
			case "erosion_scale" -> ranges.erosionScale();
			case "temperature_shift" -> ranges.temperatureShift();
			default -> ranges.vegetationShift();
		};
		return replaceRanges(ranges, key, new WorldGenTemplate.DoubleRange(
				min ? value : current.min(), min ? current.max() : value));
	}

	private static WorldGenTemplate.NoiseRanges replaceRanges(WorldGenTemplate.NoiseRanges ranges, String key,
			Object replacement) {
		return switch (key) {
			case "density_offset" -> new WorldGenTemplate.NoiseRanges(
					(WorldGenTemplate.DoubleRange) replacement, ranges.densityScale(), ranges.ridgeScale(),
					ranges.continentScale(), ranges.erosionScale(), ranges.temperatureShift(),
					ranges.vegetationShift(), ranges.seaLevelOffset());
			case "density_scale" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), (WorldGenTemplate.DoubleRange) replacement, ranges.ridgeScale(),
					ranges.continentScale(), ranges.erosionScale(), ranges.temperatureShift(),
					ranges.vegetationShift(), ranges.seaLevelOffset());
			case "ridge_scale" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), (WorldGenTemplate.DoubleRange) replacement,
					ranges.continentScale(), ranges.erosionScale(), ranges.temperatureShift(),
					ranges.vegetationShift(), ranges.seaLevelOffset());
			case "continent_scale" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), ranges.ridgeScale(),
					(WorldGenTemplate.DoubleRange) replacement, ranges.erosionScale(), ranges.temperatureShift(),
					ranges.vegetationShift(), ranges.seaLevelOffset());
			case "erosion_scale" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), ranges.ridgeScale(), ranges.continentScale(),
					(WorldGenTemplate.DoubleRange) replacement, ranges.temperatureShift(), ranges.vegetationShift(),
					ranges.seaLevelOffset());
			case "temperature_shift" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), ranges.ridgeScale(), ranges.continentScale(),
					ranges.erosionScale(), (WorldGenTemplate.DoubleRange) replacement, ranges.vegetationShift(),
					ranges.seaLevelOffset());
			case "vegetation_shift" -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), ranges.ridgeScale(), ranges.continentScale(),
					ranges.erosionScale(), ranges.temperatureShift(), (WorldGenTemplate.DoubleRange) replacement,
					ranges.seaLevelOffset());
			default -> new WorldGenTemplate.NoiseRanges(
					ranges.densityOffset(), ranges.densityScale(), ranges.ridgeScale(), ranges.continentScale(),
					ranges.erosionScale(), ranges.temperatureShift(), ranges.vegetationShift(),
					(WorldGenTemplate.IntRange) replacement);
		};
	}

	public static double parameter(WorldGenTemplate.NoiseParameters parameters, String key) {
		return switch (key) {
			case "density_offset" -> parameters.densityOffset();
			case "density_scale" -> parameters.densityScale();
			case "ridge_scale" -> parameters.ridgeScale();
			case "continent_scale" -> parameters.continentScale();
			case "erosion_scale" -> parameters.erosionScale();
			case "temperature_shift" -> parameters.temperatureShift();
			case "vegetation_shift" -> parameters.vegetationShift();
			default -> parameters.seaLevelOffset();
		};
	}

	public static WorldGenTemplate.NoiseParameters withParameter(WorldGenTemplate.NoiseParameters parameters,
			String key, String text) {
		double value = Double.parseDouble(text);
		return switch (key) {
			case "density_offset" -> new WorldGenTemplate.NoiseParameters(value, parameters.densityScale(),
					parameters.ridgeScale(), parameters.continentScale(), parameters.erosionScale(),
					parameters.temperatureShift(), parameters.vegetationShift(), parameters.seaLevelOffset());
			case "density_scale" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(), value,
					parameters.ridgeScale(), parameters.continentScale(), parameters.erosionScale(),
					parameters.temperatureShift(), parameters.vegetationShift(), parameters.seaLevelOffset());
			case "ridge_scale" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(),
					parameters.densityScale(), value, parameters.continentScale(), parameters.erosionScale(),
					parameters.temperatureShift(), parameters.vegetationShift(), parameters.seaLevelOffset());
			case "continent_scale" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(),
					parameters.densityScale(), parameters.ridgeScale(), value, parameters.erosionScale(),
					parameters.temperatureShift(), parameters.vegetationShift(), parameters.seaLevelOffset());
			case "erosion_scale" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(),
					parameters.densityScale(), parameters.ridgeScale(), parameters.continentScale(), value,
					parameters.temperatureShift(), parameters.vegetationShift(), parameters.seaLevelOffset());
			case "temperature_shift" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(),
					parameters.densityScale(), parameters.ridgeScale(), parameters.continentScale(),
					parameters.erosionScale(), value, parameters.vegetationShift(), parameters.seaLevelOffset());
			case "vegetation_shift" -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(),
					parameters.densityScale(), parameters.ridgeScale(), parameters.continentScale(),
					parameters.erosionScale(), parameters.temperatureShift(), value, parameters.seaLevelOffset());
			default -> new WorldGenTemplate.NoiseParameters(parameters.densityOffset(), parameters.densityScale(),
					parameters.ridgeScale(), parameters.continentScale(), parameters.erosionScale(),
					parameters.temperatureShift(), parameters.vegetationShift(), Integer.parseInt(text));
		};
	}

	public static WorldGenTemplate.Preset withPresetName(WorldGenTemplate.Preset preset, String name) {
		return new WorldGenTemplate.Preset(name, preset.parameters());
	}

	public static WorldGenTemplate.Preset withPresetParameters(WorldGenTemplate.Preset preset,
			WorldGenTemplate.NoiseParameters parameters) {
		return new WorldGenTemplate.Preset(preset.name(), parameters);
	}

	public static WorldGenTemplate.NoiseParameters neutralParameters() {
		WorldGenTemplate.NoiseRanges neutral = WorldGenTemplate.neutralRanges();
		return new WorldGenTemplate.NoiseParameters(neutral.densityOffset().min(), neutral.densityScale().min(),
				neutral.ridgeScale().min(), neutral.continentScale().min(), neutral.erosionScale().min(),
				neutral.temperatureShift().min(), neutral.vegetationShift().min(), neutral.seaLevelOffset().min());
	}

	public static List<Identifier> identifiers(MapPool.SelectionRange selection, String key) {
		return key.equals("scenes") ? selection.sceneIds() : selection.tags();
	}

	public static MapPool.SelectionRange withIdentifiers(MapPool.SelectionRange selection, String key,
			int index, String value) {
		List<Identifier> next = replaceAt(key.equals("scenes") ? selection.sceneIds() : selection.tags(), index,
				Identifier.parse(value));
		return key.equals("scenes")
				? new MapPool.SelectionRange(next, selection.tags())
				: new MapPool.SelectionRange(selection.sceneIds(), next);
	}

	public static MapPool.SelectionRange appendIdentifier(MapPool.SelectionRange selection, String key) {
		List<Identifier> current = key.equals("scenes") ? selection.sceneIds() : selection.tags();
		List<Identifier> next = new ArrayList<>(current);
		next.add(Identifier.withDefaultNamespace("new_entry"));
		return key.equals("scenes")
				? new MapPool.SelectionRange(List.copyOf(next), selection.tags())
				: new MapPool.SelectionRange(selection.sceneIds(), List.copyOf(next));
	}

	public static MapPool.SelectionRange removeIdentifier(MapPool.SelectionRange selection, String key, int index) {
		List<Identifier> next = removeAt(key.equals("scenes") ? selection.sceneIds() : selection.tags(), index);
		return key.equals("scenes")
				? new MapPool.SelectionRange(next, selection.tags())
				: new MapPool.SelectionRange(selection.sceneIds(), next);
	}

	private static List<Identifier> replaceAt(List<Identifier> source, int index, Identifier value) {
		List<Identifier> next = new ArrayList<>(source);
		if (index == next.size()) {
			next.add(value);
		} else {
			next.set(index, value);
		}
		return List.copyOf(next);
	}

	private static List<Identifier> removeAt(List<Identifier> source, int index) {
		List<Identifier> next = new ArrayList<>(source);
		if (index >= 0 && index < next.size()) {
			next.remove(index);
		}
		return List.copyOf(next);
	}

	public static final String MAP_POOL_KIND = "map_pool";

	public static final String CENTRAL_ISLAND_KIND = "central_island";

	public static final String PRESET_CHAOS_KIND = "preset_chaos";

	/** Ships in data/rogueengine/rogueengine/map_pool/example_pool.json, so the default id is never dangling. */
	private static final Identifier DEFAULT_MAP_POOL = Identifier.fromNamespaceAndPath("rogueengine", "example_pool");

	/**
	 * One numeric field of the model: the editor type it needs plus the limits validate() enforces. Kept next to
	 * the writers so a leaf's parser, its range tooltip and its pre-write check cannot drift into three copies.
	 */
	public record NumberField(ValueType type, NumberBounds bounds) {
	}

	public static final Map<String, NumberField> ISLAND_NUMBERS = numberFields(
			CentralIslandSettings.INT_BOUNDS, CentralIslandSettings.DECIMAL_BOUNDS);

	public static final Map<String, NumberField> LAYER_NUMBERS = numberFields(
			CentralIslandSettings.CustomLayers.INT_BOUNDS, CentralIslandSettings.CustomLayers.DECIMAL_BOUNDS);

	public static final Map<String, NumberField> BOUNDARY_NUMBERS = Map.of(
			// TerrainBoundary.validate():61-65: radii are 16..1e6, the centre only has to be finite.
			"center_x", anyDecimal(),
			"center_z", anyDecimal(),
			"radius_x", decimal(16.0D, 1_000_000.0D),
			"radius_z", decimal(16.0D, 1_000_000.0D));

	/**
	 * The editor's ranges are read off the model's own bound tables rather than restated here. Restating them is what
	 * let {@code center_y} keep the overworld's ceiling in the screen after the settings had moved to the absolute
	 * range, which left an author unable to type a number the data pack accepts.
	 */
	private static <T> Map<String, NumberField> numberFields(List<Bounds.IntBound<T>> integers,
			List<Bounds.DecimalBound<T>> decimals) {
		Map<String, NumberField> fields = new LinkedHashMap<>();
		integers.forEach(bound -> fields.put(bound.key(), integer(bound.min(), bound.max())));
		decimals.forEach(bound -> fields.put(bound.key(), decimal(bound.min(), bound.max())));
		return Map.copyOf(fields);
	}

	private static NumberField integer(long min, long max) {
		return new NumberField(ValueType.INT, NumberBounds.of(min, max));
	}

	private static NumberField decimal(double min, double max) {
		return new NumberField(ValueType.DOUBLE, NumberBounds.of(min, max));
	}

	private static NumberField anyDecimal() {
		return new NumberField(ValueType.DOUBLE, NumberBounds.UNBOUNDED);
	}

	/** Names the field when the schema and the table disagree, instead of throwing a bare NullPointerException. */
	public static NumberField field(Map<String, NumberField> numbers, String key) {
		NumberField field = numbers.get(key);
		if (field == null) {
			throw new IllegalArgumentException("Unknown numeric field: " + key);
		}
		return field;
	}

	public static boolean isCentralIsland(ConfigDraft draft) {
		return CENTRAL_ISLAND_KIND.equals(draft.template().generatorKind());
	}

	public static TerrainBoundary defaultBoundary() {
		// The values data/rogueengine/rogueengine/worldgen_template/central_island.json ships.
		return new TerrainBoundary(0.0D, 0.0D, 128.0D, 128.0D, TerrainBoundary.Shape.CIRCLE,
				TerrainBoundary.OutsideMode.VOID);
	}

	/** Keeps whatever the user already tuned, only repairs what central_island would reject. */
	public static TerrainBoundary orVoidBoundary(TerrainBoundary boundary) {
		if (boundary == null) {
			return defaultBoundary();
		}
		TerrainBoundary voided = boundary.outsideMode() == TerrainBoundary.OutsideMode.VOID
				? boundary
				: new TerrainBoundary(boundary.centerX(), boundary.centerZ(), boundary.radiusX(), boundary.radiusZ(),
						boundary.shape(), TerrainBoundary.OutsideMode.VOID);
		if (voided.shape() != TerrainBoundary.Shape.CIRCLE || voided.validate().result().isPresent()) {
			return voided;
		}
		// A circle whose radii differ is illegal, so widen both instead of rejecting the draft.
		double radius = Math.max(16.0D, Math.max(voided.radiusX(), voided.radiusZ()));
		return new TerrainBoundary(voided.centerX(), voided.centerZ(), radius, radius, voided.shape(),
				voided.outsideMode());
	}

	public static CentralIslandSettings defaultIsland() {
		return new CentralIslandSettings(CentralIslandSettings.SurfaceMode.VANILLA_SURFACE, 128, 64, 1.5D, 4.0D,
				0.35D, Optional.empty());
	}

	public static CentralIslandSettings orDefaultIsland(CentralIslandSettings island) {
		return island == null ? defaultIsland() : island;
	}

	/** Mirrors worldgen_template/central_island_layers.json so enabling the group starts legal. */
	public static CentralIslandSettings.CustomLayers defaultCustomLayers() {
		return new CentralIslandSettings.CustomLayers(Blocks.GRASS_BLOCK.defaultBlockState(),
				Blocks.DIRT.defaultBlockState(), Blocks.STONE.defaultBlockState(), 1, 3,
				Optional.of(Blocks.COAL_ORE.defaultBlockState()), 0.02D, 4, 32);
	}

	/** surface_mode=custom_layers requires the block, any other mode forbids it, both by validate(). */
	public static CentralIslandSettings withSurfaceMode(CentralIslandSettings island, String mode) {
		CentralIslandSettings.SurfaceMode surface = bySerializedName(CentralIslandSettings.SurfaceMode.values(), mode,
				"island surface mode");
		Optional<CentralIslandSettings.CustomLayers> layers = surface == CentralIslandSettings.SurfaceMode.CUSTOM_LAYERS
				? Optional.of(island.customLayers().orElseGet(DraftEdits::defaultCustomLayers))
				: Optional.empty();
		return new CentralIslandSettings(surface, island.centerY(), island.maxThickness(), island.bottomTaper(),
				island.surfaceRoughness(), island.edgeNoise(), layers);
	}

	public static CentralIslandSettings withIslandNumber(CentralIslandSettings island, String key, String text) {
		int centerY = island.centerY();
		int maxThickness = island.maxThickness();
		double bottomTaper = island.bottomTaper();
		double surfaceRoughness = island.surfaceRoughness();
		double edgeNoise = island.edgeNoise();
		NumberBounds bounds = field(ISLAND_NUMBERS, key).bounds();
		switch (key) {
			case "center_y" -> centerY = FieldText.requireInt(text, bounds);
			case "max_thickness" -> maxThickness = FieldText.requireInt(text, bounds);
			case "bottom_taper" -> bottomTaper = FieldText.requireDouble(text, bounds);
			case "surface_roughness" -> surfaceRoughness = FieldText.requireDouble(text, bounds);
			case "edge_noise" -> edgeNoise = FieldText.requireDouble(text, bounds);
			default -> throw new IllegalArgumentException("Unknown island number: " + key);
		}
		return new CentralIslandSettings(island.surfaceMode(), centerY, maxThickness, bottomTaper, surfaceRoughness,
				edgeNoise, island.customLayers());
	}

	public static CentralIslandSettings withCustomLayers(CentralIslandSettings island,
			CentralIslandSettings.CustomLayers layers) {
		return new CentralIslandSettings(island.surfaceMode(), island.centerY(), island.maxThickness(),
				island.bottomTaper(), island.surfaceRoughness(), island.edgeNoise(), Optional.of(layers));
	}

	public static CentralIslandSettings.CustomLayers withCustomLayerBlock(
			CentralIslandSettings.CustomLayers layers, String key, String text) {
		BlockState parsed = BlockJson.parse(text);
		return switch (key) {
			// Air is illegal for the three structural slots; failing here beats an invalid draft on save.
			case "top_block" -> new CentralIslandSettings.CustomLayers(requireBlock(parsed, key), layers.soilBlock(),
					layers.rockBlock(), layers.topDepth(), layers.soilDepth(), layers.oreBlock(), layers.oreChance(),
					layers.oreMinDepth(), layers.oreMaxDepth());
			case "soil_block" -> new CentralIslandSettings.CustomLayers(layers.topBlock(),
					requireBlock(parsed, key), layers.rockBlock(), layers.topDepth(), layers.soilDepth(),
					layers.oreBlock(), layers.oreChance(), layers.oreMinDepth(), layers.oreMaxDepth());
			case "rock_block" -> new CentralIslandSettings.CustomLayers(layers.topBlock(), layers.soilBlock(),
					requireBlock(parsed, key), layers.topDepth(), layers.soilDepth(), layers.oreBlock(),
					layers.oreChance(), layers.oreMinDepth(), layers.oreMaxDepth());
			case "ore_block" -> new CentralIslandSettings.CustomLayers(layers.topBlock(), layers.soilBlock(),
					layers.rockBlock(), layers.topDepth(), layers.soilDepth(), Optional.ofNullable(parsed),
					layers.oreChance(), layers.oreMinDepth(), layers.oreMaxDepth());
			default -> throw new IllegalArgumentException("Unknown island block: " + key);
		};
	}

	public static CentralIslandSettings.CustomLayers withCustomLayerNumber(
			CentralIslandSettings.CustomLayers layers, String key, String text) {
		int topDepth = layers.topDepth();
		int soilDepth = layers.soilDepth();
		double oreChance = layers.oreChance();
		int oreMinDepth = layers.oreMinDepth();
		int oreMaxDepth = layers.oreMaxDepth();
		NumberBounds bounds = field(LAYER_NUMBERS, key).bounds();
		switch (key) {
			case "top_depth" -> topDepth = FieldText.requireInt(text, bounds);
			case "soil_depth" -> soilDepth = FieldText.requireInt(text, bounds);
			case "ore_chance" -> oreChance = FieldText.requireDouble(text, bounds);
			case "ore_min_depth" -> oreMinDepth = FieldText.requireInt(text, bounds);
			case "ore_max_depth" -> oreMaxDepth = FieldText.requireInt(text, bounds);
			default -> throw new IllegalArgumentException("Unknown island layer number: " + key);
		}
		return new CentralIslandSettings.CustomLayers(layers.topBlock(), layers.soilBlock(), layers.rockBlock(),
				topDepth, soilDepth, layers.oreBlock(), oreChance, oreMinDepth, oreMaxDepth);
	}

	public static TerrainBoundary withBoundaryNumber(TerrainBoundary boundary, String key, String text) {
		NumberBounds bounds = field(BOUNDARY_NUMBERS, key).bounds();
		return switch (key) {
			case "center_x" -> new TerrainBoundary(FieldText.requireDouble(text, bounds), boundary.centerZ(),
					boundary.radiusX(), boundary.radiusZ(), boundary.shape(), boundary.outsideMode());
			case "center_z" -> new TerrainBoundary(boundary.centerX(), FieldText.requireDouble(text, bounds),
					boundary.radiusX(), boundary.radiusZ(), boundary.shape(), boundary.outsideMode());
			// A circle must keep radius_x == radius_z or validate() rejects the whole template, so editing one
			// circle radius moves the other. An ellipse keeps them apart.
			case "radius_x" -> withRadii(boundary, FieldText.requireDouble(text, bounds), true);
			case "radius_z" -> withRadii(boundary, FieldText.requireDouble(text, bounds), false);
			default -> throw new IllegalArgumentException("Unknown boundary number: " + key);
		};
	}

	private static TerrainBoundary withRadii(TerrainBoundary boundary, double value, boolean editedX) {
		boolean circle = boundary.shape() == TerrainBoundary.Shape.CIRCLE;
		double radiusX = editedX || circle ? value : boundary.radiusX();
		double radiusZ = circle ? value : (editedX ? boundary.radiusZ() : value);
		return new TerrainBoundary(boundary.centerX(), boundary.centerZ(), radiusX, radiusZ, boundary.shape(),
				boundary.outsideMode());
	}

	public static TerrainBoundary withBoundaryShape(TerrainBoundary boundary, String shape) {
		TerrainBoundary.Shape parsed = bySerializedName(TerrainBoundary.Shape.values(), shape, "boundary shape");
		if (parsed == TerrainBoundary.Shape.CIRCLE && boundary.radiusX() != boundary.radiusZ()) {
			return new TerrainBoundary(boundary.centerX(), boundary.centerZ(), boundary.radiusX(),
					boundary.radiusX(), parsed, boundary.outsideMode());
		}
		return new TerrainBoundary(boundary.centerX(), boundary.centerZ(), boundary.radiusX(), boundary.radiusZ(),
				parsed, boundary.outsideMode());
	}

	public static TerrainBoundary withBoundaryOutsideMode(TerrainBoundary boundary, String mode) {
		return new TerrainBoundary(boundary.centerX(), boundary.centerZ(), boundary.radiusX(), boundary.radiusZ(),
				boundary.shape(), bySerializedName(TerrainBoundary.OutsideMode.values(), mode, "boundary outside mode"));
	}

	private static <E extends Enum<E> & StringRepresentable> E bySerializedName(E[] values, String name, String what) {
		for (E value : values) {
			if (value.getSerializedName().equals(name)) {
				return value;
			}
		}
		throw new IllegalArgumentException("Unknown " + what + ": " + name);
	}

	private static BlockState requireBlock(BlockState state, String key) {
		if (state == null || state.isAir()) {
			throw new IllegalArgumentException(key + " needs a block");
		}
		return state;
	}

	public static final Map<String, NumberField> SPAWN_NUMBERS = Map.of(
			// BoxProfile.validate():52-54 mirrors the codec's intRange(1, 64) for a search radius.
			"radius", integer(1, 64),
			// A fixed spawn is judged against the border by validate():63-70, not by a constant.
			"x", anyDecimal(),
			"y", anyDecimal(),
			"z", anyDecimal(),
			// Codec.FLOAT optionalFieldOf("yaw", 0.0F): one turn either way is the honest span.
			"yaw", floatField(-360.0D, 360.0D));

	public static final Map<String, NumberField> BORDER_NUMBERS = Map.of(
			// BoxProfile.validate():47-54 reads WorldBorder's own constants for the reachable extremes.
			"center_x", decimal(-WorldBorder.MAX_CENTER_COORDINATE, WorldBorder.MAX_CENTER_COORDINATE),
			"center_z", decimal(-WorldBorder.MAX_CENTER_COORDINATE, WorldBorder.MAX_CENTER_COORDINATE),
			"initial_size", decimal(16.0D, WorldBorder.MAX_SIZE),
			// validate() additionally caps the warning distance at half the size, which only the writer can judge.
			"warning_blocks", decimalAtLeast(0.0D));

	private static NumberField floatField(double min, double max) {
		return new NumberField(ValueType.FLOAT, NumberBounds.of(min, max));
	}

	private static NumberField decimalAtLeast(double min) {
		return new NumberField(ValueType.DOUBLE, NumberBounds.minOnly(min));
	}

	/** Where a fixed spawn lands when the operator switches from search: the border centre. */
	private static final double DEFAULT_SPAWN_Y = 128.0D;

	/** ConfigDraft.defaultDraft() searches 32 blocks, so switching back does not change the look of a draft. */
	private static final int DEFAULT_SEARCH_RADIUS = 32;

	public static ConfigDraft withSeedMode(ConfigDraft draft, String mode) {
		BoxProfile.Seed seed = draft.profile().seed();
		// validate():38-40 requires a value on a fixed seed and forbids one on a random seed.
		Optional<Long> value = "fixed".equals(mode) ? Optional.of(seed.value().orElse(0L)) : Optional.empty();
		return DraftEdits.profile(draft,
				profile -> DraftEdits.withSeed(profile, new BoxProfile.Seed(mode, value)));
	}

	public static ConfigDraft withSeedValue(ConfigDraft draft, String text) {
		long value = FieldText.requireLong(text, NumberBounds.UNBOUNDED);
		// The leaf is only visible under a fixed seed, so pinning the mode here cannot surprise anyone.
		return DraftEdits.profile(draft, profile -> DraftEdits.withSeed(profile,
				new BoxProfile.Seed("fixed", Optional.of(value))));
	}

	public static ConfigDraft withSpawnMode(ConfigDraft draft, String mode) {
		BoxProfile.Border border = draft.profile().border();
		BoxProfile.Spawn spawn = switch (mode) {
			case "fixed" -> new BoxProfile.FixedSpawn("fixed", border.centerX(), DEFAULT_SPAWN_Y, border.centerZ(),
					0.0F);
			case "search" -> new BoxProfile.SearchSpawn("search", DEFAULT_SEARCH_RADIUS);
			default -> throw new IllegalArgumentException("Unknown spawn mode: " + mode);
		};
		return DraftEdits.profile(draft, profile -> DraftEdits.withSpawn(profile, spawn));
	}

	public static ConfigDraft withSpawnNumber(ConfigDraft draft, String key, String text) {
		NumberBounds bounds = field(SPAWN_NUMBERS, key).bounds();
		if (draft.profile().spawn() instanceof BoxProfile.SearchSpawn search) {
			if (!"radius".equals(key)) {
				throw new IllegalArgumentException(key + " only exists on a fixed spawn");
			}
			int radius = FieldText.requireInt(text, bounds);
			return DraftEdits.profile(draft,
					profile -> DraftEdits.withSpawn(profile, new BoxProfile.SearchSpawn("search", radius)));
		}
		BoxProfile.FixedSpawn fixed = (BoxProfile.FixedSpawn) draft.profile().spawn();
		double x = fixed.x();
		double y = fixed.y();
		double z = fixed.z();
		float yaw = fixed.yaw();
		switch (key) {
			case "x" -> x = FieldText.requireDouble(text, bounds);
			case "y" -> y = FieldText.requireDouble(text, bounds);
			case "z" -> z = FieldText.requireDouble(text, bounds);
			case "yaw" -> yaw = (float) FieldText.requireDouble(text, bounds);
			default -> throw new IllegalArgumentException("Unknown fixed spawn field: " + key);
		}
		BoxProfile.FixedSpawn next = new BoxProfile.FixedSpawn("fixed", x, y, z, yaw);
		return DraftEdits.profile(draft, profile -> DraftEdits.withSpawn(profile, next));
	}

	public static ConfigDraft withBorderNumber(ConfigDraft draft, String key, String text) {
		BoxProfile.Border border = draft.profile().border();
		NumberBounds bounds = field(BORDER_NUMBERS, key).bounds();
		double centerX = border.centerX();
		double centerZ = border.centerZ();
		double initialSize = border.initialSize();
		double warningBlocks = border.warningBlocks();
		switch (key) {
			case "center_x" -> centerX = FieldText.requireDouble(text, bounds);
			case "center_z" -> centerZ = FieldText.requireDouble(text, bounds);
			case "initial_size" -> initialSize = FieldText.requireDouble(text, bounds);
			case "warning_blocks" -> warningBlocks = FieldText.requireDouble(text, bounds);
			default -> throw new IllegalArgumentException("Unknown border field: " + key);
		}
		// Shrinking the border below twice the warning distance would fail validate(), so pull the warning in.
		if (warningBlocks > initialSize / 2.0D) {
			warningBlocks = initialSize / 2.0D;
		}
		BoxProfile.Border next = new BoxProfile.Border(centerX, centerZ, initialSize, warningBlocks);
		return DraftEdits.profile(draft, profile -> DraftEdits.withBorder(profile, next));
	}

	/** The renderer only calls write with text FieldText accepted, so this parse cannot fail. */
	public static ConfigDraft withInventoryFlag(ConfigDraft draft, String key, String text) {
		BoxProfile.InventoryPolicy inventory = draft.profile().inventory();
		boolean value = Boolean.parseBoolean(text);
		BoxProfile.InventoryPolicy next = switch (key) {
			case "bring_on_enter" -> new BoxProfile.InventoryPolicy(value, inventory.takeOnExit());
			case "take_on_exit" -> new BoxProfile.InventoryPolicy(inventory.bringOnEnter(), value);
			default -> throw new IllegalArgumentException("Unknown inventory flag: " + key);
		};
		return DraftEdits.profile(draft, profile -> DraftEdits.withInventory(profile, next));
	}

	public static ConfigDraft withRespawnFlag(ConfigDraft draft, String text) {
		return DraftEdits.profile(draft, profile -> DraftEdits.withRespawn(profile,
				new BoxProfile.RespawnPolicy(Boolean.parseBoolean(text))));
	}

	public static String templateJson(ConfigDraft draft) {
		return JsonText.write(WorldGenTemplateCodec.CODEC, draft.template());
	}

	public static ConfigDraft withTemplateJson(ConfigDraft draft, String text) {
		WorldGenTemplate template = JsonText.read(WorldGenTemplateCodec.CODEC, text, "world generation template");
		// A raw import deliberately skips withKind(): whoever edits JSON owns the coupling rules (spec §6.4).
		return new ConfigDraft(draft.packName(), draft.namespace(), draft.templateId(), draft.profileId(), template,
				draft.profile());
	}

	public static String profileJson(ConfigDraft draft) {
		return JsonText.write(BoxProfileCodec.CODEC, draft.profile());
	}

	public static ConfigDraft withProfileJson(ConfigDraft draft, String text) {
		// The authoring reader rather than the codec: a rule pack inlined with a misspelt top-level key would
		// otherwise be accepted here, written to the pack, and never reported - the box simply lacks that rule.
		BoxProfile profile = JsonText.read(BoxProfileCodec::parseAuthoring, text, "box profile");
		return new ConfigDraft(draft.packName(), draft.namespace(), draft.templateId(), draft.profileId(),
				draft.template(), profile);
	}
}
