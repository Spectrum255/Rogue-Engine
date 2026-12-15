package spectrum255.rogueengine.tool.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.CentralIslandSettings;
import spectrum255.rogueengine.profile.RuleBinding;
import spectrum255.rogueengine.profile.TerrainBoundary;
import spectrum255.rogueengine.profile.WorldGenTemplate;
import spectrum255.rogueengine.tool.ConfigDraft;

/**
 * The declarative mirror of ConfigDraft. WorldGenTemplateCodec and BoxProfileCodec own the JSON field
 * names; SchemaDriftTest fails the moment this file and those codecs disagree.
 */
public final class ConfigSchema {
	/** Mirrors WorldGenTemplate.GENERATOR_KINDS, which is private in the model. */
	public static final List<String> GENERATOR_KINDS =
			List.of("noise_chaos", "full_chaos", "preset_chaos", "central_island", "map_pool");

	// A root group carries no key: ConfigPath.child("") returns the parent unchanged, so the children land at
	// identity, template, profile, advanced — the same top level the two codecs emit, which is what
	// SchemaDriftTest compares against. The screen title is its heading, so it needs none of its own.
	public static final ConfigNode.Group ROOT = ConfigNode.Group.plain("", List.of(
			identityGroup(),
			templateGroup(),
			profileGroup(),
			advancedGroup()));

	private ConfigSchema() {
	}

	/** Path lookup used by the renderer, the audit and the tests. */
	public static ConfigNode.Leaf leaf(ConfigPath path) {
		ConfigNode found = ROOT.flattenPathMap().get(path);
		if (!(found instanceof ConfigNode.Leaf leaf)) {
			throw new IllegalArgumentException("No such leaf: " + path);
		}
		return leaf;
	}

	public static boolean hasLeaf(ConfigPath path) {
		return ROOT.flattenPathMap().get(path) instanceof ConfigNode.Leaf;
	}

	public static List<ConfigPath> declaredPaths() {
		return ROOT.allPaths();
	}

	public static List<ConfigNode> nodes() {
		return ROOT.flatten();
	}

	private static ConfigNode.Group identityGroup() {
		return ConfigNode.Group.plain("identity", List.of(
				ConfigNode.Leaf.of("pack_name", ValueType.STRING, "rogueengine.config.leaf.identity.pack_name",
						draft -> draft.packName(),
						(draft, value) -> new ConfigDraft(value, draft.namespace(), draft.templateId(),
								draft.profileId(), draft.template(), draft.profile())),
				// namespace is the one name shared by every identifier in the draft, including the generator's.
				ConfigNode.Leaf.of("namespace", ValueType.STRING, "rogueengine.config.leaf.identity.namespace",
						draft -> draft.namespace(),
						(draft, value) -> DraftEdits.withNamespace(draft, value)),
				ConfigNode.Leaf.of("template_id", ValueType.IDENTIFIER,
						"rogueengine.config.leaf.identity.template_id",
						draft -> draft.templateId().toString(),
						(draft, value) -> DraftEdits.withTemplateId(draft, Identifier.parse(value))),
				ConfigNode.Leaf.of("profile_id", ValueType.IDENTIFIER,
						"rogueengine.config.leaf.identity.profile_id",
						draft -> draft.profileId().toString(),
						(draft, value) -> new ConfigDraft(draft.packName(), draft.namespace(), draft.templateId(),
								Identifier.parse(value), draft.template(), draft.profile()))));
	}

	private static ConfigNode.Group templateGroup() {
		List<ConfigNode> leaves = new ArrayList<>(templateScalars());
		leaves.add(rangesGroup());
		leaves.add(presetsList());
		leaves.add(defaultRangeGroup());
		leaves.add(boundaryGroup());
		leaves.add(islandGroup());
		return ConfigNode.Group.plain("template", List.copyOf(leaves));
	}

	/** Task 5 appends the ranges / presets / default_range nodes to this list. */
	private static List<ConfigNode> templateScalars() {
		List<ConfigNode> leaves = new ArrayList<>();
		leaves.add(ConfigNode.Leaf.bounded("schema_version", ValueType.INT,
				"rogueengine.config.leaf.template.schema_version", NumberBounds.of(1, 1),
				draft -> draft.template().schemaVersion(),
				(draft, value) -> DraftEdits.template(draft,
						template -> DraftEdits.withTemplateSchema(template, Integer.parseInt(value)))));
		leaves.add(ConfigNode.Leaf.enumerated("generator_kind", "rogueengine.config.leaf.template.generator_kind",
				GENERATOR_KINDS, draft -> draft.template().generatorKind(),
				(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withKind(template, value))));
		leaves.add(ConfigNode.Leaf.of("base_stem", ValueType.IDENTIFIER,
				"rogueengine.config.leaf.template.base_stem",
				draft -> draft.template().baseStem().toString(),
				(draft, value) -> DraftEdits.template(draft,
						template -> DraftEdits.withBaseStem(template, value))));
		leaves.add(ConfigNode.Leaf.conditional("map_pool", ValueType.IDENTIFIER,
				"rogueengine.config.leaf.template.map_pool", NumberBounds.UNBOUNDED,
				draft -> draft.template().generatorKind().equals("map_pool"),
				draft -> draft.template().mapPoolId() == null ? "" : draft.template().mapPoolId().toString(),
				(draft, value) -> DraftEdits.template(draft,
						template -> DraftEdits.withMapPool(template, value))));
		return List.copyOf(leaves);
	}

	private static ConfigNode.Group profileGroup() {
		return ConfigNode.Group.plain("profile", List.of(
				ConfigNode.Leaf.bounded("schema_version", ValueType.INT,
						"rogueengine.config.leaf.profile.schema_version",
						NumberBounds.of(1, BoxProfile.CURRENT_SCHEMA),
						draft -> draft.profile().schemaVersion(),
						(draft, value) -> DraftEdits.profile(draft, profile -> DraftEdits.withSchema(profile,
								Integer.parseInt(value)))),
				ConfigNode.Leaf.of("dimension_type", ValueType.IDENTIFIER,
						"rogueengine.config.leaf.profile.dimension_type",
						draft -> draft.profile().dimensionType().toString(),
						(draft, value) -> DraftEdits.profile(draft,
								profile -> DraftEdits.withDimension(profile, value))),
				generatorGroup(),
				seedGroup(),
				spawnChoice(),
				borderGroup(),
				// One spelling at a time: the document either carries the block or it does not, and offering both
				// rows would let an operator set one and watch the other answer back differently after a reload.
				inventoryGroup(),
				independenceGroup(),
				respawnGroup(),
				rulesList()));
	}

	/**
	 * The v4 block. Every leaf inside it raises the document to the floor that can store it, which is why they
	 * write through {@link DraftEdits#withIndependence} rather than rebuilding the profile here.
	 */
	private static ConfigNode.Group independenceGroup() {
		List<String> path = List.of("profile", "independent_dimensions");
		return ConfigNode.Group.conditional("independent_dimensions",
				draft -> draft.profile().schemaVersion() >= BoxProfile.INDEPENDENCE_SCHEMA, List.of(
						ConfigNode.Leaf.of("enabled", ValueType.BOOL, leafKey(path, "enabled"),
								draft -> draft.profile().dimensions().enabled(),
								(draft, value) -> DraftEdits.profile(draft,
										profile -> DraftEdits.withIndependence(profile, Boolean.parseBoolean(value)))),
						familyList(),
						ConfigNode.Group.plain("inventory", List.of(
								ConfigNode.Leaf.of("bring_on_enter", ValueType.BOOL,
										leafKey(path, "inventory.bring_on_enter"),
										draft -> draft.profile().inventory().bringOnEnter(),
										(draft, value) -> DraftEdits.withInventoryFlag(draft, "bring_on_enter", value)),
								ConfigNode.Leaf.of("take_on_exit", ValueType.BOOL,
										leafKey(path, "inventory.take_on_exit"),
										draft -> draft.profile().inventory().takeOnExit(),
										(draft, value) -> DraftEdits.withInventoryFlag(draft, "take_on_exit", value)))),
						ConfigNode.Group.plain("persistence", List.of(
								enumerated(List.of("profile", "independent_dimensions", "persistence"),
										"foreign_saved_data", List.of("keep", "volatile"),
										draft -> draft.profile().dimensions().persistence().foreignSavedData().name()
												.toLowerCase(java.util.Locale.ROOT),
										(draft, value) -> DraftEdits.withPersistenceMode(draft, value)))),
						// visibility is a scalar sibling of enabled, not a nested block, so it reads as a plain leaf.
						enumerated(path, "visibility", List.of("visible", "hidden"),
								draft -> draft.profile().dimensions().visibility().name().toLowerCase(java.util.Locale.ROOT),
								(draft, value) -> DraftEdits.withVisibilityMode(draft, value))));
	}

	/** The roles this box wants around it, edited as a list because any data pack may declare more. */
	private static ConfigNode.ElementList familyList() {
		List<String> path = List.of("profile", "independent_dimensions");
		return ConfigNode.ElementList.of("family",
				draft -> draft.profile().dimensions().family().size(),
				index -> List.of(ConfigNode.Leaf.of("", ValueType.IDENTIFIER, leafKey(path, "family_role"),
						draft -> draft.profile().dimensions().family().get(index).toString(),
						(draft, value) -> DraftEdits.profile(draft,
								profile -> DraftEdits.withFamilyRole(profile, index, value)))),
				draft -> DraftEdits.profile(draft, DraftEdits::appendFamilyRole),
				(draft, index) -> DraftEdits.profile(draft, profile -> DraftEdits.removeFamilyRole(profile, index)));
	}

	/**
	 * Rule pack references, edited as a list rather than fixed slots: ElementList already has append/remove
	 * semantics (presets and default_range use them). An inline binding is snapshot content, so its row shows
	 * the binding kind with an empty id and refuses to be written, rather than the tree pretending the pack is
	 * still there under a reference or throwing on the way to the screen.
	 */
	private static ConfigNode.ElementList rulesList() {
		List<String> path = List.of("profile", "rules");
		return new ConfigNode.ElementList("rules",
				draft -> true,
				draft -> draft.profile().rules().size(),
				index -> List.of(
						// bind is pinned the way generator.kind is: the screen never turns a reference into an inline.
						ConfigNode.Leaf.of("bind", ValueType.STRING, leafKey(path, "bind"),
								draft -> draft.profile().rules().get(index) instanceof RuleBinding.RuleReference
											? "reference" : "inline",
								(draft, value) -> draft),
						ConfigNode.Leaf.of("id", ValueType.IDENTIFIER, leafKey(path, "id"),
								draft -> DraftEdits.rulePackId(draft.profile(), index).orElse(""),
								(draft, value) -> DraftEdits.profile(draft,
										profile -> DraftEdits.withRulePackId(profile, index, value)))),
				draft -> DraftEdits.profile(draft, DraftEdits::appendRulePack),
				(draft, index) -> DraftEdits.profile(draft, profile -> DraftEdits.removeRulePack(profile, index)));
	}

	/**
	 * The generator stays pinned to template (spec §6.3), so only preset and overrides are editable.
	 *
	 * <p>The group is drawn only for a template generator. Advanced JSON can legally name a {@code stem} or
	 * {@code inline} one, and every reader below asks the generator for template-only fields, so drawing the group
	 * for those drafts threw while building the row - which crashed the screen on open rather than refusing the
	 * save. {@code ConfigDraft.validate()} is what rejects such a draft, and it still does.</p>
	 */
	private static ConfigNode.Group generatorGroup() {
		List<String> path = List.of("profile", "generator");
		return ConfigNode.Group.conditional("generator", ConfigSchema::linksTemplate, List.of(
				// generator.kind is pinned: ConfigDraft.validate() only accepts a linked TemplateGenerator.
				ConfigNode.Leaf.of("kind", ValueType.STRING, leafKey(path, "kind"),
						draft -> generator(draft).kind(),
						(draft, value) -> draft),
				// The generator's id is the very same string as identity.template_id (validate() couples them), so
				// it stays declared for the codec drift locks and is never drawn a second time.
				ConfigNode.Leaf.conditional("id", ValueType.IDENTIFIER, leafKey(path, "id"), NumberBounds.UNBOUNDED,
						draft -> false,
						draft -> generator(draft).id().toString(),
						(draft, value) -> DraftEdits.withTemplateId(draft, Identifier.parse(value))),
				// The blank first choice is how an operator un-selects a preset; withGeneratorPreset maps it to empty.
				ConfigNode.Leaf.dynamicChoices("preset", leafKey(path, "preset"), ConfigSchema::presetChoices,
						draft -> generator(draft).preset().orElse(""),
						(draft, value) -> DraftEdits.profile(draft,
								profile -> DraftEdits.withGenerator(profile,
										DraftEdits.withGeneratorPreset(generator(draft), value)))),
				// Overrides are a string to double map, rewritten as one table rather than per row.
				new ConfigNode.KeyMap("overrides", draft -> generator(draft).overrides(),
						(draft, values) -> DraftEdits.profile(draft,
								profile -> DraftEdits.withGenerator(profile,
										DraftEdits.withGeneratorOverrides(generator(draft), values))))));
	}

	static BoxProfile.TemplateGenerator generator(ConfigDraft draft) {
		if (draft.profile().generator() instanceof BoxProfile.TemplateGenerator generator) {
			return generator;
		}
		throw new IllegalStateException("The editor only links template generators");
	}

	private static boolean linksTemplate(ConfigDraft draft) {
		return draft.profile().generator() instanceof BoxProfile.TemplateGenerator;
	}

	private static ConfigNode.Group advancedGroup() {
		// Synthetic: a raw subtree can legally contain fields this build's tree never names, so the drift test
		// must not expect them, and the operator must not be told the tree is complete twice over.
		return ConfigNode.Group.synthetic("advanced", List.of(
				ConfigNode.Leaf.of("template_json", ValueType.RAW_JSON,
						"rogueengine.config.leaf.advanced.template_json",
						DraftEdits::templateJson, DraftEdits::withTemplateJson),
				ConfigNode.Leaf.of("profile_json", ValueType.RAW_JSON,
						"rogueengine.config.leaf.advanced.profile_json",
						DraftEdits::profileJson, DraftEdits::withProfileJson)));
	}

	private static ConfigNode.Group rangesGroup() {
		List<ConfigNode> bounds = new ArrayList<>();
		for (String key : DraftEdits.RANGE_KEYS) {
			NumberBounds limits = DraftEdits.boundsFor(key);
			ValueType type = DraftEdits.isIntegerRange(key) ? ValueType.INT : ValueType.DOUBLE;
			bounds.add(ConfigNode.Leaf.conditional(key + ".min", type,
					"rogueengine.config.leaf.template.ranges." + key + ".min", limits,
					draft -> true,
					draft -> DraftEdits.rangeMin(draft.template().ranges(), key),
					(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withRanges(template,
							DraftEdits.withRange(template.ranges(), key, true, value)))));
			bounds.add(ConfigNode.Leaf.conditional(key + ".max", type,
					"rogueengine.config.leaf.template.ranges." + key + ".max", limits,
					draft -> true,
					draft -> DraftEdits.rangeMax(draft.template().ranges(), key),
					(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withRanges(template,
							DraftEdits.withRange(template.ranges(), key, false, value)))));
		}
		return ConfigNode.Group.plain("ranges", List.copyOf(bounds));
	}

	private static ConfigNode.ElementList presetsList() {
		// spec §6.2: a kind other than preset_chaos has no reason to show a preset list. The literal is
		// deliberate, Task 6 is where DraftEdits.PRESET_CHAOS_KIND starts to exist.
		return new ConfigNode.ElementList("presets",
				draft -> "preset_chaos".equals(draft.template().generatorKind()),
				draft -> draft.template().presets().size(),
				index -> presetElement(index),
				draft -> DraftEdits.template(draft, template -> DraftEdits.withPresets(template,
						DraftEdits.appendPreset(template.presets()))),
				(draft, index) -> DraftEdits.template(draft, template -> DraftEdits.withPresets(template,
						DraftEdits.removePreset(template.presets(), index))));
	}

	private static List<ConfigNode> presetElement(int index) {
		List<ConfigNode> nodes = new ArrayList<>();
		nodes.add(ConfigNode.Leaf.of("name", ValueType.STRING,
				"rogueengine.config.leaf.template.presets.name",
				draft -> draft.template().presets().get(index).name(),
				(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withPresets(template,
						writePreset(template.presets(), index,
								DraftEdits.withPresetName(template.presets().get(index), value))))));
		for (String key : DraftEdits.RANGE_KEYS) {
			ValueType type = DraftEdits.isIntegerRange(key) ? ValueType.INT : ValueType.DOUBLE;
			nodes.add(ConfigNode.Leaf.bounded("parameters." + key, type,
					"rogueengine.config.leaf.template.presets.parameters." + key,
					DraftEdits.boundsFor(key),
					draft -> DraftEdits.parameter(draft.template().presets().get(index).parameters(), key),
					(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withPresets(template,
							writePreset(template.presets(), index, DraftEdits.withPresetParameters(
									template.presets().get(index),
									DraftEdits.withParameter(template.presets().get(index).parameters(), key,
											value)))))));
		}
		return List.copyOf(nodes);
	}

	private static List<WorldGenTemplate.Preset> writePreset(List<WorldGenTemplate.Preset> presets, int index,
			WorldGenTemplate.Preset value) {
		List<WorldGenTemplate.Preset> next = new ArrayList<>(presets);
		next.set(index, value);
		return List.copyOf(next);
	}

	private static ConfigNode.Group defaultRangeGroup() {
		return ConfigNode.Group.conditional("default_range", draft -> true, List.of(
				selectionList("scenes"), selectionList("tags")));
	}

	private static ConfigNode.ElementList selectionList(String key) {
		return ConfigNode.ElementList.of(key,
				draft -> DraftEdits.identifiers(draft.template().defaultSelection(), key).size(),
				index -> List.of(ConfigNode.Leaf.of("", ValueType.IDENTIFIER,
						"rogueengine.config.leaf.template.default_range.entry",
						draft -> DraftEdits.identifiers(draft.template().defaultSelection(), key).get(index).toString(),
						(draft, value) -> DraftEdits.template(draft, template -> DraftEdits.withDefaultSelection(
								template, DraftEdits.withIdentifiers(template.defaultSelection(), key, index,
										value))))),
				draft -> DraftEdits.template(draft, template -> DraftEdits.withDefaultSelection(template,
						DraftEdits.appendIdentifier(template.defaultSelection(), key))),
				(draft, index) -> DraftEdits.template(draft, template -> DraftEdits.withDefaultSelection(template,
						DraftEdits.removeIdentifier(template.defaultSelection(), key, index))));
	}

	private static String leafKey(List<String> parent, String key) {
		return "rogueengine.config.leaf." + String.join(".", parent) + "." + key;
	}

	/** The editor type and the tooltip range both come from the table the writer validates against. */
	private static ConfigNode.Leaf bound(List<String> parent, String key, Map<String, DraftEdits.NumberField> numbers,
			Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
		DraftEdits.NumberField field = DraftEdits.field(numbers, key);
		return ConfigNode.Leaf.bounded(key, field.type(), leafKey(parent, key), field.bounds(), read, write);
	}

	private static ConfigNode.Leaf enumerated(List<String> parent, String key, List<String> choices,
			Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
		return ConfigNode.Leaf.enumerated(key, leafKey(parent, key), choices, read, write);
	}

	/** A block slot is a RAW_JSON leaf: BlockState.CODEC takes the bare id and the {id, properties} object alike. */
	private static ConfigNode.Leaf block(List<String> parent, String key,
			Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
		return ConfigNode.Leaf.of(key, ValueType.RAW_JSON, leafKey(parent, key), read, write);
	}

	/** terrain_boundary is a real optional object in the codec, so the group gets a toggle like the codec. */
	private static ConfigNode.Group boundaryGroup() {
		List<String> path = List.of("template", "terrain_boundary");
		return ConfigNode.Group.optional("terrain_boundary",
				draft -> true,
				draft -> boundary(draft) != null,
				// central_island requires a void boundary, so the toggle disappears for that kind.
				DraftEdits::isCentralIsland,
				draft -> DraftEdits.template(draft,
						template -> DraftEdits.withBoundary(template, DraftEdits.defaultBoundary())),
				draft -> DraftEdits.template(draft, template -> DraftEdits.withBoundary(template, null)),
				List.of(
						// The table bounds cover the radii; a centre only has to be finite.
						bound(path, "center_x", DraftEdits.BOUNDARY_NUMBERS,
								draft -> boundaryValue(draft, TerrainBoundary::centerX),
								(draft, value) -> editBoundary(draft,
										boundary -> DraftEdits.withBoundaryNumber(boundary, "center_x", value))),
						bound(path, "center_z", DraftEdits.BOUNDARY_NUMBERS,
								draft -> boundaryValue(draft, TerrainBoundary::centerZ),
								(draft, value) -> editBoundary(draft,
										boundary -> DraftEdits.withBoundaryNumber(boundary, "center_z", value))),
						bound(path, "radius_x", DraftEdits.BOUNDARY_NUMBERS,
								draft -> boundaryValue(draft, TerrainBoundary::radiusX),
								(draft, value) -> editBoundary(draft,
										boundary -> DraftEdits.withBoundaryNumber(boundary, "radius_x", value))),
						bound(path, "radius_z", DraftEdits.BOUNDARY_NUMBERS,
								draft -> boundaryValue(draft, TerrainBoundary::radiusZ),
								(draft, value) -> editBoundary(draft,
										boundary -> DraftEdits.withBoundaryNumber(boundary, "radius_z", value))),
						enumerated(path, "shape", List.of("circle", "ellipse"),
								draft -> boundary(draft) == null ? "" : boundary(draft).shape().getSerializedName(),
								(draft, value) -> editBoundary(draft,
										boundary -> DraftEdits.withBoundaryShape(boundary, value))),
						enumerated(path, "outside_mode", List.of("void", "bedrock_floor"),
									draft -> boundary(draft) == null ? ""
											: boundary(draft).outsideMode().getSerializedName(),
									(draft, value) -> editBoundary(draft,
											boundary -> DraftEdits.withBoundaryOutsideMode(boundary, value)))));
	}

	private static ConfigNode.Group islandGroup() {
		List<String> path = List.of("template", "island");
		return ConfigNode.Group.optional("island",
				DraftEdits::isCentralIsland,
				draft -> island(draft) != null,
				// Required by the model whenever it is visible, so there is nothing to toggle off.
				draft -> true,
				draft -> DraftEdits.template(draft,
						template -> DraftEdits.withIsland(template, DraftEdits.defaultIsland())),
				draft -> DraftEdits.template(draft, template -> DraftEdits.withIsland(template, null)),
				List.of(
						enumerated(path, "surface_mode", List.of("vanilla_surface", "custom_layers"),
								draft -> islandValue(draft, settings -> settings.surfaceMode().getSerializedName()),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withSurfaceMode(island, value))),
						bound(path, "center_y", DraftEdits.ISLAND_NUMBERS, draft -> islandValue(draft, CentralIslandSettings::centerY),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withIslandNumber(island, "center_y", value))),
						bound(path, "max_thickness", DraftEdits.ISLAND_NUMBERS,
								draft -> islandValue(draft, CentralIslandSettings::maxThickness),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withIslandNumber(island, "max_thickness", value))),
						bound(path, "bottom_taper", DraftEdits.ISLAND_NUMBERS,
								draft -> islandValue(draft, CentralIslandSettings::bottomTaper),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withIslandNumber(island, "bottom_taper", value))),
						bound(path, "surface_roughness", DraftEdits.ISLAND_NUMBERS,
								draft -> islandValue(draft, CentralIslandSettings::surfaceRoughness),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withIslandNumber(island, "surface_roughness", value))),
						bound(path, "edge_noise", DraftEdits.ISLAND_NUMBERS,
								draft -> islandValue(draft, CentralIslandSettings::edgeNoise),
								(draft, value) -> editIsland(draft,
										island -> DraftEdits.withIslandNumber(island, "edge_noise", value))),
						customLayersGroup()));
	}

	private static ConfigNode.Group customLayersGroup() {
		List<String> path = List.of("template", "island", "custom_layers");
		return ConfigNode.Group.optional("custom_layers",
				ConfigSchema::surfaceIsCustom,
				draft -> layers(draft) != null,
				// validate() requires the block whenever surface_mode is custom_layers, so no toggle either.
				draft -> true,
				// Never reached while required, kept because Group.optional needs a function pair.
				draft -> draft,
				draft -> draft,
				List.of(
						block(path, "top_block", draft -> blockText(draft, CentralIslandSettings.CustomLayers::topBlock),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerBlock(layers, "top_block", value))),
						block(path, "soil_block",
								draft -> blockText(draft, CentralIslandSettings.CustomLayers::soilBlock),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerBlock(layers, "soil_block", value))),
						block(path, "rock_block",
								draft -> blockText(draft, CentralIslandSettings.CustomLayers::rockBlock),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerBlock(layers, "rock_block", value))),
						bound(path, "top_depth", DraftEdits.LAYER_NUMBERS,
								draft -> layerValue(draft, CentralIslandSettings.CustomLayers::topDepth),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerNumber(layers, "top_depth", value))),
						bound(path, "soil_depth", DraftEdits.LAYER_NUMBERS,
								draft -> layerValue(draft, CentralIslandSettings.CustomLayers::soilDepth),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerNumber(layers, "soil_depth", value))),
						// The only absent-able block slot: blank text clears the Optional.
						block(path, "ore_block", draft -> blockText(draft,
								layers -> layers.oreBlock().orElse(null)),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerBlock(layers, "ore_block", value))),
						bound(path, "ore_chance", DraftEdits.LAYER_NUMBERS,
								draft -> layerValue(draft, CentralIslandSettings.CustomLayers::oreChance),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerNumber(layers, "ore_chance", value))),
						bound(path, "ore_min_depth", DraftEdits.LAYER_NUMBERS,
								draft -> layerValue(draft, CentralIslandSettings.CustomLayers::oreMinDepth),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerNumber(layers, "ore_min_depth", value))),
						bound(path, "ore_max_depth", DraftEdits.LAYER_NUMBERS,
								draft -> layerValue(draft, CentralIslandSettings.CustomLayers::oreMaxDepth),
								(draft, value) -> editLayers(draft,
										layers -> DraftEdits.withCustomLayerNumber(layers, "ore_max_depth", value)))));
	}

	private static TerrainBoundary boundary(ConfigDraft draft) {
		return draft.template().terrainBoundary();
	}

	private static CentralIslandSettings island(ConfigDraft draft) {
		return draft.template().island();
	}

	private static CentralIslandSettings.CustomLayers layers(ConfigDraft draft) {
		CentralIslandSettings island = island(draft);
		return island == null ? null : island.customLayers().orElse(null);
	}

	private static boolean surfaceIsCustom(ConfigDraft draft) {
		CentralIslandSettings island = island(draft);
		return island != null && island.surfaceMode() == CentralIslandSettings.SurfaceMode.CUSTOM_LAYERS;
	}

	private static Object boundaryValue(ConfigDraft draft, Function<TerrainBoundary, Object> getter) {
		TerrainBoundary boundary = boundary(draft);
		return boundary == null ? 0.0D : getter.apply(boundary);
	}

	private static Object islandValue(ConfigDraft draft, Function<CentralIslandSettings, Object> getter) {
		CentralIslandSettings island = island(draft);
		return island == null ? 0 : getter.apply(island);
	}

	private static Object layerValue(ConfigDraft draft,
			Function<CentralIslandSettings.CustomLayers, Object> getter) {
		CentralIslandSettings.CustomLayers layers = layers(draft);
		return layers == null ? 0 : getter.apply(layers);
	}

	private static String blockText(ConfigDraft draft,
			Function<CentralIslandSettings.CustomLayers, BlockState> getter) {
		CentralIslandSettings.CustomLayers layers = layers(draft);
		return layers == null ? "" : BlockJson.format(getter.apply(layers));
	}

	private static ConfigDraft editBoundary(ConfigDraft draft, UnaryOperator<TerrainBoundary> edit) {
		TerrainBoundary boundary = boundary(draft);
		return boundary == null ? draft : DraftEdits.template(draft,
				template -> DraftEdits.withBoundary(template, edit.apply(boundary)));
	}

	private static ConfigDraft editIsland(ConfigDraft draft, UnaryOperator<CentralIslandSettings> edit) {
		CentralIslandSettings island = island(draft);
		return island == null ? draft : DraftEdits.template(draft,
				template -> DraftEdits.withIsland(template, edit.apply(island)));
	}

	private static ConfigDraft editLayers(ConfigDraft draft,
			UnaryOperator<CentralIslandSettings.CustomLayers> edit) {
		CentralIslandSettings island = island(draft);
		CentralIslandSettings.CustomLayers layers = layers(draft);
		return island == null || layers == null ? draft : DraftEdits.template(draft,
				template -> DraftEdits.withIsland(template, DraftEdits.withCustomLayers(island, edit.apply(layers))));
	}

	private static List<String> presetChoices(ConfigDraft draft) {
		List<String> choices = new ArrayList<>();
		choices.add("");
		draft.template().presets().forEach(preset -> choices.add(preset.name()));
		return List.copyOf(choices);
	}

	private static ConfigNode.Group seedGroup() {
		List<String> path = List.of("profile", "seed");
		return ConfigNode.Group.plain("seed", List.of(
					enumerated(path, "mode", List.of("random", "fixed"),
							draft -> draft.profile().seed().mode(),
							DraftEdits::withSeedMode),
					// validate() forbids a value on a random seed, so the leaf only exists under a fixed one.
					ConfigNode.Leaf.conditional("value", ValueType.LONG, leafKey(path, "value"),
							NumberBounds.UNBOUNDED, draft -> "fixed".equals(draft.profile().seed().mode()),
							draft -> draft.profile().seed().value().orElse(0L),
							DraftEdits::withSeedValue)));
	}

	/** spawn is the one sealed union in the model, so it is the one place a Choice node is used. */
	private static ConfigNode.Choice spawnChoice() {
		List<String> path = List.of("profile", "spawn");
		return ConfigNode.Choice.of("spawn", "mode",
					draft -> draft.profile().spawn() instanceof BoxProfile.FixedSpawn ? "fixed" : "search",
					Map.of(
							"fixed", List.of(
									bound(path, "x", DraftEdits.SPAWN_NUMBERS,
											draft -> fixedSpawnValue(draft, BoxProfile.FixedSpawn::x),
											(draft, value) -> DraftEdits.withSpawnNumber(draft, "x", value)),
										bound(path, "y", DraftEdits.SPAWN_NUMBERS,
												draft -> fixedSpawnValue(draft, BoxProfile.FixedSpawn::y),
												(draft, value) -> DraftEdits.withSpawnNumber(draft, "y", value)),
										bound(path, "z", DraftEdits.SPAWN_NUMBERS,
												draft -> fixedSpawnValue(draft, BoxProfile.FixedSpawn::z),
												(draft, value) -> DraftEdits.withSpawnNumber(draft, "z", value)),
										bound(path, "yaw", DraftEdits.SPAWN_NUMBERS,
												draft -> fixedSpawnValue(draft, BoxProfile.FixedSpawn::yaw),
												(draft, value) -> DraftEdits.withSpawnNumber(draft, "yaw", value))),
							"search", List.of(
									bound(path, "radius", DraftEdits.SPAWN_NUMBERS, ConfigSchema::searchRadius,
											(draft, value) -> DraftEdits.withSpawnNumber(draft, "radius", value)))),
					DraftEdits::withSpawnMode);
	}

	private static ConfigNode.Group borderGroup() {
		List<String> path = List.of("profile", "border");
		return ConfigNode.Group.plain("border", List.of(
					bound(path, "center_x", DraftEdits.BORDER_NUMBERS,
							draft -> draft.profile().border().centerX(),
							(draft, value) -> DraftEdits.withBorderNumber(draft, "center_x", value)),
					bound(path, "center_z", DraftEdits.BORDER_NUMBERS,
							draft -> draft.profile().border().centerZ(),
							(draft, value) -> DraftEdits.withBorderNumber(draft, "center_z", value)),
					bound(path, "initial_size", DraftEdits.BORDER_NUMBERS,
							draft -> draft.profile().border().initialSize(),
							(draft, value) -> DraftEdits.withBorderNumber(draft, "initial_size", value)),
					bound(path, "warning_blocks", DraftEdits.BORDER_NUMBERS,
							draft -> draft.profile().border().warningBlocks(),
							(draft, value) -> DraftEdits.withBorderNumber(draft, "warning_blocks", value))));
	}

	/**
	 * inventory and respawn are optional objects whose model side is never null, so they are plain groups:
	 * the drift fixture writes them non-default so the codec emits every one of their keys.
	 *
	 * <p>From v4 up the doors live inside {@code independent_dimensions.inventory} instead, and this top level
	 * group has nothing left to show: an edit here would be written to a key the document no longer carries.</p>
	 */
	private static ConfigNode.Group inventoryGroup() {
		List<String> path = List.of("profile", "inventory");
		return ConfigNode.Group.conditional("inventory",
				draft -> draft.profile().schemaVersion() < BoxProfile.INDEPENDENCE_SCHEMA, List.of(
						ConfigNode.Leaf.of("bring_on_enter", ValueType.BOOL, leafKey(path, "bring_on_enter"),
								draft -> draft.profile().inventory().bringOnEnter(),
								(draft, value) -> DraftEdits.withInventoryFlag(draft, "bring_on_enter", value)),
						ConfigNode.Leaf.of("take_on_exit", ValueType.BOOL, leafKey(path, "take_on_exit"),
								draft -> draft.profile().inventory().takeOnExit(),
								(draft, value) -> DraftEdits.withInventoryFlag(draft, "take_on_exit", value))));
	}

	private static ConfigNode.Group respawnGroup() {
		List<String> path = List.of("profile", "respawn");
		return ConfigNode.Group.plain("respawn", List.of(
					ConfigNode.Leaf.of("independent", ValueType.BOOL, leafKey(path, "independent"),
							draft -> draft.profile().respawn().independent(),
							(draft, value) -> DraftEdits.withRespawnFlag(draft, value))));
	}

	private static Object fixedSpawnValue(ConfigDraft draft,
			Function<BoxProfile.FixedSpawn, Object> getter) {
		return draft.profile().spawn() instanceof BoxProfile.FixedSpawn fixed ? getter.apply(fixed) : 0.0D;
	}

	private static Object searchRadius(ConfigDraft draft) {
		return draft.profile().spawn() instanceof BoxProfile.SearchSpawn search ? search.radius() : 0;
	}

	/**
	 * Every declared path except the synthetic advanced group. Do not read this as "the paths the codecs
	 * write": the identity group names ConfigDraft's own components, which no codec serialises, so
	 * SchemaDriftTest compares it against the encoded field paths with identity exempted and pinned
	 * against the record components instead.
	 */
	public static List<ConfigPath> comparablePaths() {
		Map<ConfigPath, ConfigNode> nodes = ROOT.flattenPathMap();
		List<ConfigPath> out = new ArrayList<>();
		for (Map.Entry<ConfigPath, ConfigNode> entry : nodes.entrySet()) {
			// The unkeyed root is the draft object itself, which no codec path names.
			if (entry.getKey().isRoot()) {
				continue;
			}
			if (!entry.getValue().synthetic() && !ancestorIsSynthetic(nodes, entry.getKey())) {
				out.add(entry.getKey());
			}
		}
		return List.copyOf(out);
	}

	/**
	 * Heading keys for the containers, derived the way the renderer derives them so the two can never drift.
	 * The unkeyed root and the leaves are excluded: the root has the screen title and a leaf owns its
	 * {@link ConfigNode.Leaf#langKey()}, which is not always its path (default_range shares one key).
	 */
	public static List<String> headingKeys() {
		Map<ConfigPath, ConfigNode> nodes = ROOT.flattenPathMap();
		Set<ConfigNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		List<String> out = new ArrayList<>();
		for (Map.Entry<ConfigPath, ConfigNode> entry : nodes.entrySet()) {
			ConfigNode node = entry.getValue();
			// collectInto registers a Choice twice (itself, then its discriminator), so the first path seen
			// wins — insertion order is declaration order because the sink is a LinkedHashMap.
			if (node instanceof ConfigNode.Leaf || node.key().isEmpty() || !seen.add(node)) {
				continue;
			}
			out.add(node.headingKey(entry.getKey()));
		}
		return List.copyOf(out);
	}

	/**
	 * Which groups start folded. Only the top level is named: the first group stays open so the screen has
	 * something to read the moment it appears, and everything below a group is expanded until the operator
	 * closes it. Stateless and MC free so the rule can be unit tested.
	 */
	public static Set<ConfigPath> defaultCollapsedPaths() {
		Set<ConfigPath> collapsed = new LinkedHashSet<>();
		List<ConfigNode> children = ROOT.children();
		for (int index = 1; index < children.size(); index++) {
			collapsed.add(ConfigPath.of(children.get(index).key()));
		}
		return Set.copyOf(collapsed);
	}

	private static boolean ancestorIsSynthetic(Map<ConfigPath, ConfigNode> nodes, ConfigPath path) {
		return path.ancestors().stream().map(nodes::get).filter(java.util.Objects::nonNull)
				.anyMatch(ConfigNode::synthetic);
	}
}
