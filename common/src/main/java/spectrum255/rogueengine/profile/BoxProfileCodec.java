package spectrum255.rogueengine.profile;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.datafixers.util.Either;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.resources.Identifier;
import net.minecraft.world.level.chunk.ChunkGenerator;

import spectrum255.rogueengine.codec.RegistryGate;

public final class BoxProfileCodec {
	private BoxProfileCodec() {
	}

	private record GeneratorShape(
			String kind,
			Optional<Identifier> id,
			Optional<ChunkGenerator> value,
			Map<String, Double> overrides,
			Optional<String> preset) {
	}

	private static final Codec<GeneratorShape> GENERATOR_SHAPE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("kind").forGetter(GeneratorShape::kind),
			Identifier.CODEC.optionalFieldOf("id").forGetter(GeneratorShape::id),
			ChunkGenerator.CODEC.optionalFieldOf("value").forGetter(GeneratorShape::value),
			Codec.unboundedMap(Codec.STRING, Codec.DOUBLE).optionalFieldOf("overrides", Map.of())
					.forGetter(GeneratorShape::overrides),
			Codec.STRING.optionalFieldOf("preset").forGetter(GeneratorShape::preset))
			.apply(instance, GeneratorShape::new));

	private static final Codec<BoxProfile.Generator> GENERATOR_CODEC = GENERATOR_SHAPE_CODEC.flatXmap(
			shape -> switch (shape.kind()) {
				case "stem" -> shape.id()
						.map(id -> DataResult.success(new BoxProfile.StemGenerator("stem", id)))
						.orElseGet(() -> DataResult.error(() -> "stem generator requires id"));
				case "inline" -> shape.value()
						.map(value -> DataResult.success(new BoxProfile.InlineGenerator("inline", value)))
						.orElseGet(() -> DataResult.error(() -> "inline generator requires value"));
				case "template" -> {
					try {
						yield shape.id()
								.map(id -> DataResult.success(new BoxProfile.TemplateGenerator(
									"template", id, shape.overrides(), shape.preset())))
								.orElseGet(() -> DataResult.error(() -> "template generator requires id"));
					} catch (IllegalArgumentException exception) {
						yield DataResult.error(exception::getMessage);
					}
				}
				default -> DataResult.error(() -> "Unknown generator.kind: " + shape.kind());
			},
			generator -> DataResult.success(switch (generator) {
				case BoxProfile.StemGenerator stem -> new GeneratorShape(
						stem.kind(), Optional.of(stem.id()), Optional.empty(), Map.of(), Optional.empty());
				case BoxProfile.InlineGenerator inline -> new GeneratorShape(
						inline.kind(), Optional.empty(), Optional.of(inline.value()), Map.of(), Optional.empty());
				case BoxProfile.TemplateGenerator template -> new GeneratorShape(
						template.kind(), Optional.of(template.id()), Optional.empty(), template.overrides(), template.preset());
			}));

	private static final Codec<BoxProfile.Seed> SEED_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("mode").forGetter(BoxProfile.Seed::mode),
			Codec.LONG.optionalFieldOf("value").forGetter(BoxProfile.Seed::value))
			.apply(instance, BoxProfile.Seed::new));

	private static DataResult<String> checkSpawnMode(String expected, String mode) {
		return expected.equals(mode)
				? DataResult.success(mode)
				: DataResult.error(() -> "spawn.mode must be " + expected + ", not " + mode);
	}

	/**
	 * Each branch of {@link #SPAWN_CODEC} checks the discriminator it was picked for. The records themselves reject
	 * a mismatched kind, and an exception thrown inside {@code Codec.either} escapes the decode result rather than
	 * falling through to the other branch: {@code {"mode":"search","x":…,"y":…,"z":…}} used to end a profile load as
	 * an {@code IllegalArgumentException} stack trace instead of a field error the author can act on.
	 */
	private static final Codec<String> FIXED_MODE = Codec.STRING.comapFlatMap(mode -> checkSpawnMode("fixed", mode),
			mode -> mode);

	private static final Codec<String> SEARCH_MODE = Codec.STRING.comapFlatMap(mode -> checkSpawnMode("search", mode),
			mode -> mode);

	private static final Codec<BoxProfile.FixedSpawn> FIXED_SPAWN_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			FIXED_MODE.fieldOf("mode").forGetter(BoxProfile.FixedSpawn::kind),
			Codec.DOUBLE.fieldOf("x").forGetter(BoxProfile.FixedSpawn::x),
			Codec.DOUBLE.fieldOf("y").forGetter(BoxProfile.FixedSpawn::y),
			Codec.DOUBLE.fieldOf("z").forGetter(BoxProfile.FixedSpawn::z),
			Codec.FLOAT.optionalFieldOf("yaw", 0.0F).forGetter(BoxProfile.FixedSpawn::yaw))
			.apply(instance, BoxProfile.FixedSpawn::new));

	private static final Codec<BoxProfile.SearchSpawn> SEARCH_SPAWN_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			SEARCH_MODE.fieldOf("mode").forGetter(BoxProfile.SearchSpawn::kind),
			Codec.intRange(1, 64).fieldOf("radius").forGetter(BoxProfile.SearchSpawn::radius))
			.apply(instance, BoxProfile.SearchSpawn::new));

	private static final Codec<BoxProfile.Spawn> SPAWN_CODEC = Codec
			.either(FIXED_SPAWN_CODEC, SEARCH_SPAWN_CODEC)
			.xmap(either -> either.map(left -> left, right -> right),
					spawn -> spawn instanceof BoxProfile.FixedSpawn fixed
							? Either.left(fixed)
							: Either.right((BoxProfile.SearchSpawn) spawn));

	private static final Codec<BoxProfile.Border> BORDER_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.DOUBLE.fieldOf("center_x").forGetter(BoxProfile.Border::centerX),
			Codec.DOUBLE.fieldOf("center_z").forGetter(BoxProfile.Border::centerZ),
			Codec.DOUBLE.fieldOf("initial_size").forGetter(BoxProfile.Border::initialSize),
			Codec.DOUBLE.fieldOf("warning_blocks").forGetter(BoxProfile.Border::warningBlocks))
			.apply(instance, BoxProfile.Border::new));

	private static final Codec<BoxProfile.InventoryPolicy> INVENTORY_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.BOOL.optionalFieldOf("bring_on_enter", true).forGetter(BoxProfile.InventoryPolicy::bringOnEnter),
			Codec.BOOL.optionalFieldOf("take_on_exit", true).forGetter(BoxProfile.InventoryPolicy::takeOnExit))
			.apply(instance, BoxProfile.InventoryPolicy::new));

	private static final Codec<BoxProfile.RespawnPolicy> RESPAWN_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.BOOL.optionalFieldOf("independent", false).forGetter(BoxProfile.RespawnPolicy::independent))
			.apply(instance, BoxProfile.RespawnPolicy::new));

	/** The policy accepts either case and surrounding space so a hand edited file is not refused on cosmetics. */
	private static final Codec<BoxProfile.ForeignSavedData> FOREIGN_SAVED_DATA_CODEC = Codec.STRING.comapFlatMap(
			raw -> switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
				case "keep" -> DataResult.success(BoxProfile.ForeignSavedData.KEEP);
				case "volatile" -> DataResult.success(BoxProfile.ForeignSavedData.VOLATILE);
				default -> DataResult.error(() -> "persistence.foreign_saved_data must be keep or volatile, got "
						+ raw);
			},
			mode -> mode.name().toLowerCase(java.util.Locale.ROOT));

	private static final Codec<BoxProfile.Persistence> PERSISTENCE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			FOREIGN_SAVED_DATA_CODEC.optionalFieldOf("foreign_saved_data", BoxProfile.ForeignSavedData.KEEP)
					.forGetter(BoxProfile.Persistence::foreignSavedData))
			.apply(instance, BoxProfile.Persistence::new));

	/** The policy accepts either case and surrounding space so a hand edited file is not refused on cosmetics. */
	private static final Codec<BoxProfile.Visibility> VISIBILITY_CODEC = Codec.STRING.comapFlatMap(
			raw -> switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
				case "visible" -> DataResult.success(BoxProfile.Visibility.VISIBLE);
				case "hidden" -> DataResult.success(BoxProfile.Visibility.HIDDEN);
				default -> DataResult.error(() -> "visibility must be visible or hidden, got " + raw);
			},
			mode -> mode.name().toLowerCase(java.util.Locale.ROOT));

	private static final Set<String> INDEPENDENCE_KEYS = Set.of("enabled", "family", "inventory", "persistence",
			"visibility");
	private static final Set<String> INVENTORY_KEYS = Set.of("bring_on_enter", "take_on_exit");
	private static final Set<String> PERSISTENCE_KEYS = Set.of("foreign_saved_data");

	/**
	 * The family a v4 document writes. An omitted {@code family} and an empty one mean different things: the first
	 * says "the roles this mod ships", the second says "no satellites", and reading them alike would hand every box
	 * that was deliberately left alone a nether and an end on the next save.
	 */
	private record IndependenceShape(boolean enabled, Optional<List<Identifier>> family,
			BoxProfile.InventoryPolicy inventory, BoxProfile.Persistence persistence, BoxProfile.Visibility visibility) {
	}

	private static final Codec<BoxProfile.IndependentDimensions> INDEPENDENCE_CODEC =
			RecordCodecBuilder.<IndependenceShape>create(instance -> instance.group(
					Codec.BOOL.optionalFieldOf("enabled", false).forGetter(IndependenceShape::enabled),
					Identifier.CODEC.listOf().optionalFieldOf("family").forGetter(IndependenceShape::family),
					INVENTORY_CODEC.optionalFieldOf("inventory", BoxProfile.InventoryPolicy.DEFAULT)
							.forGetter(IndependenceShape::inventory),
					PERSISTENCE_CODEC.optionalFieldOf("persistence", BoxProfile.Persistence.DEFAULT)
							.forGetter(IndependenceShape::persistence),
					VISIBILITY_CODEC.optionalFieldOf("visibility", BoxProfile.Visibility.DEFAULT)
							.forGetter(IndependenceShape::visibility))
					.apply(instance, IndependenceShape::new))
					.xmap(shape -> new BoxProfile.IndependentDimensions(shape.enabled(),
							shape.family().orElseGet(() -> shape.enabled()
									? FamilyRoleCatalog.DEFAULT_FAMILY
									: List.of()),
							shape.inventory(), shape.persistence(), shape.visibility()),
							dimensions -> new IndependenceShape(dimensions.enabled(),
									Optional.of(dimensions.family()), dimensions.inventory(), dimensions.persistence(),
									dimensions.visibility()));

	private record BindingShape(String bind, Optional<Identifier> id, Optional<RulePack> pack) {
	}

	private static final Codec<BindingShape> BINDING_SHAPE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("bind").forGetter(BindingShape::bind),
			Identifier.CODEC.optionalFieldOf("id").forGetter(BindingShape::id),
			RulePackCodec.CODEC.optionalFieldOf("pack").forGetter(BindingShape::pack))
			.apply(instance, BindingShape::new));

	/**
	 * Object form for both bindings, with the bare {@code "ns:name"} spelling accepted on read because that is
	 * what an author types. Encoding is total (object form) so a partial string codec is never asked to write.
	 */
	private static final Codec<RuleBinding> RULE_CODEC = Codec.withAlternative(
			BINDING_SHAPE_CODEC.flatXmap(
					shape -> switch (shape.bind()) {
						case "reference" -> shape.id()
								.map(id -> DataResult.<RuleBinding>success(new RuleBinding.RuleReference(id)))
								.orElseGet(() -> DataResult.error(() -> "a rule reference needs id"));
						case "inline" -> shape.pack()
								.map(pack -> DataResult.<RuleBinding>success(new RuleBinding.InlinedRulePack(pack)))
								.orElseGet(() -> DataResult.error(() -> "an inlined rule pack needs pack"));
						default -> DataResult.error(() -> "Unknown rules.bind: " + shape.bind());
					},
					binding -> DataResult.success(switch (binding) {
						case RuleBinding.RuleReference reference -> new BindingShape("reference",
								Optional.of(reference.id()), Optional.empty());
						case RuleBinding.InlinedRulePack inlined -> new BindingShape("inline", Optional.empty(),
								Optional.of(inlined.pack()));
					})),
			Identifier.CODEC.xmap(RuleBinding.RuleReference::new, RuleBinding.RuleReference::id));

	/** The two halves of the record: the shape every version shares, and the part v4 spells differently. */
	/**
	 * The document as written, before the two spellings of independence are reconciled: {@code inventory} and
	 * {@code independent_dimensions} are both optional here because which one a profile carries is a question
	 * about its version, not about the model.
	 */
	private record ProfileShape(int schemaVersion, Identifier dimensionType, BoxProfile.Generator generator,
			BoxProfile.Seed seed, BoxProfile.Spawn spawn, BoxProfile.Border border,
			Optional<BoxProfile.IndependentDimensions> dimensions, Optional<BoxProfile.InventoryPolicy> legacyInventory,
			BoxProfile.RespawnPolicy respawn, Optional<List<RuleBinding>> rules) {
	}

	private static final Codec<ProfileShape> SHAPE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.intRange(1, BoxProfile.CURRENT_SCHEMA).fieldOf("schema_version").forGetter(ProfileShape::schemaVersion),
			Identifier.CODEC.fieldOf("dimension_type").forGetter(ProfileShape::dimensionType),
			GENERATOR_CODEC.fieldOf("generator").forGetter(ProfileShape::generator),
			SEED_CODEC.fieldOf("seed").forGetter(ProfileShape::seed),
			SPAWN_CODEC.fieldOf("spawn").forGetter(ProfileShape::spawn),
			BORDER_CODEC.fieldOf("border").forGetter(ProfileShape::border),
			INDEPENDENCE_CODEC.optionalFieldOf("independent_dimensions").forGetter(ProfileShape::dimensions),
			INVENTORY_CODEC.optionalFieldOf("inventory").forGetter(ProfileShape::legacyInventory),
			RESPAWN_CODEC.optionalFieldOf("respawn", BoxProfile.RespawnPolicy.DEFAULT).forGetter(ProfileShape::respawn),
			Codec.list(RULE_CODEC).optionalFieldOf("rules").forGetter(ProfileShape::rules))
			.apply(instance, ProfileShape::new));

	/**
	 * One profile, two spellings: a v4 document names the block, an older one implies it from the respawn point
	 * and the top level inventory. A document that carries the block under an older version is raised to the
	 * floor instead of being read as if it said nothing, because losing the family on the way in would delete it
	 * from the file the next save writes.
	 */
	private static BoxProfile assemble(ProfileShape shape) {
		int version = shape.dimensions().isPresent()
				? Math.max(BoxProfile.INDEPENDENCE_SCHEMA, shape.schemaVersion())
				: shape.schemaVersion();
		BoxProfile.IndependentDimensions dimensions = shape.dimensions().orElseGet(() -> BoxProfile.IndependentDimensions
				.derived(shape.respawn(), shape.legacyInventory().orElse(BoxProfile.InventoryPolicy.DEFAULT)));
		return new BoxProfile(version, shape.dimensionType(), shape.generator(), shape.seed(), shape.spawn(),
				shape.border(), dimensions, shape.respawn(), shape.rules().orElseGet(List::of));
	}

	private static ProfileShape disassemble(BoxProfile profile) {
		// Below the floor the block has no place in the document, so the switches go back where an older reader
		// looks for them. Encoding is what the authoring writer and the config screen both store with.
		boolean spelled = profile.schemaVersion() >= BoxProfile.INDEPENDENCE_SCHEMA;
		return new ProfileShape(profile.schemaVersion(), profile.dimensionType(), profile.generator(), profile.seed(),
				profile.spawn(), profile.border(),
				spelled ? Optional.of(profile.dimensions()) : Optional.empty(),
				spelled ? Optional.empty() : Optional.of(profile.inventory()), profile.respawn(),
				profile.rules().isEmpty() ? Optional.<List<RuleBinding>>empty() : Optional.of(profile.rules()));
	}

	public static final Codec<BoxProfile> CODEC = SHAPE_CODEC.xmap(BoxProfileCodec::assemble,
			BoxProfileCodec::disassemble).validate(BoxProfile::validate);

	/**
	 * The read a datapack profile is registered behind, which is the one an author edits for real: a {@code "borders"}
	 * key decodes as no border at all, and the box runs without one until someone notices.
	 *
	 * <p>{@link #CODEC} stays ungated beside it because the same document is read back from a frozen snapshot at
	 * startup, where a refusal strands the box instead of teaching anyone anything - {@code BoxDefinition} and
	 * {@code ProfileSnapshot} both go through {@code CODEC}, and nothing that stores a profile uses this one.</p>
	 */
	public static final Codec<BoxProfile> REGISTRY_CODEC = RegistryGate.withKnownFields(CODEC,
			Set.of("schema_version", "dimension_type", "generator", "seed", "spawn", "border",
					"independent_dimensions", "inventory", "respawn", "rules"),
			"box profile");

	/**
	 * The authoring-side read of a profile document: {@link #CODEC} plus the rule-pack unknown-key gate on every
	 * inlined {@code "pack"}, the family block's own gates, and the promises a person editing a profile keeps
	 * ({@link BoxProfile#authoringGap()}).
	 *
	 * <p>{@code CODEC} stays ungated because a stored profile is decoded again at startup and one refusal there
	 * strands the box whose snapshot it is. Authoring is the opposite case: the text came from someone who can
	 * still fix it, and a key misspelt inside an inlined pack otherwise lands in the pack as a rule that
	 * silently never applied.</p>
	 */
	public static DataResult<BoxProfile> parseAuthoring(JsonElement element) {
		Optional<String> gap = inlinedRulePackGap(element).or(() -> independenceGap(element));
		if (gap.isPresent()) {
			return DataResult.error(gap::get);
		}
		return CODEC.parse(JsonOps.INSTANCE, element).flatMap(profile -> profile.authoringGap()
				.<DataResult<BoxProfile>>map(message -> DataResult.error(() -> message))
				.orElseGet(() -> DataResult.success(profile)));
	}

	/**
	 * The version/block agreement and the block's own unknown keys, both of which only the raw document can
	 * answer: by the time a profile is assembled the field a typo hid is already the default value, and a family
	 * written into a document the version cannot carry would be stripped on the next read.
	 */
	private static Optional<String> independenceGap(JsonElement element) {
		if (!(element instanceof JsonObject profile)) {
			return Optional.empty();
		}
		OptionalInt declared = declaredVersion(profile);
		JsonElement block = profile.get("independent_dimensions");
		if (block == null) {
			if (declared.isPresent() && declared.getAsInt() >= BoxProfile.INDEPENDENCE_SCHEMA) {
				return Optional.of(missingIndependence(declared.getAsInt()));
			}
			return Optional.empty();
		}
		if (declared.isPresent() && declared.getAsInt() < BoxProfile.INDEPENDENCE_SCHEMA) {
			return Optional.of("independent_dimensions needs profile schema_version " + BoxProfile.INDEPENDENCE_SCHEMA
					+ " or newer, this document declares " + declared.getAsInt());
		}
		Optional<String> unknown = unknownIn(block, INDEPENDENCE_KEYS, "independent_dimensions");
		if (unknown.isPresent()) {
			return unknown;
		}
		JsonObject object = block instanceof JsonObject cast ? cast : null;
		Optional<String> inventoryGap = unknownIn(object == null ? null : object.get("inventory"), INVENTORY_KEYS,
				"independent_dimensions.inventory");
		if (inventoryGap.isPresent()) {
			return inventoryGap;
		}
		return unknownIn(object == null ? null : object.get("persistence"), PERSISTENCE_KEYS,
				"independent_dimensions.persistence");
	}

	private static String missingIndependence(int version) {
		return "a profile at schema_version " + version + " has to declare independent_dimensions, which is where"
				+ " the switch to own the dimensions around the box now lives";
	}

	private static OptionalInt declaredVersion(JsonObject profile) {
		JsonElement version = profile.get("schema_version");
		return version != null && version.isJsonPrimitive() && version.getAsJsonPrimitive().isNumber()
				? OptionalInt.of(version.getAsInt())
				: OptionalInt.empty();
	}

	private static Optional<String> unknownIn(JsonElement element, Set<String> known, String what) {
		if (element instanceof JsonObject object) {
			for (String key : object.keySet()) {
				if (!known.contains(key)) {
					return Optional.of("Unknown " + what + " field \"" + key + "\", known fields are "
							+ known.stream().sorted().toList());
				}
			}
		}
		return Optional.empty();
	}

	/**
	 * Reads {@code rules[].pack} off the raw document rather than off the decoded profile: the field the gate
	 * cares about is exactly the one the decode has already dropped.
	 */
	private static Optional<String> inlinedRulePackGap(JsonElement element) {
		if (!(element instanceof JsonObject profile) || !(profile.get("rules") instanceof JsonArray rules)) {
			return Optional.empty();
		}
		for (JsonElement rule : rules) {
			if (!(rule instanceof JsonObject binding) || !(binding.get("pack") instanceof JsonElement pack)) {
				continue;
			}
			JsonElement bind = binding.get("bind");
			if (bind != null && bind.isJsonPrimitive() && "inline".equals(bind.getAsString())) {
				Optional<String> unknown = RulePackCodec.unknownTopLevelKey(pack);
				if (unknown.isPresent()) {
					return unknown;
				}
			}
		}
		return Optional.empty();
	}
}
