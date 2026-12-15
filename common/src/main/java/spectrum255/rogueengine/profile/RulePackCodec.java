package spectrum255.rogueengine.profile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Decoder;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.resources.Identifier;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;

/**
 * JSON for rule packs. Field names are owned here; {@code ConfigSchema} mirrors them and SchemaDriftTest fails
 * if the two part ways.
 *
 * <p>Unknown top-level keys are an error rather than a warning because a misspelt rule name that decodes to
 * "absent" would make a pack look applied while it changes nothing.</p>
 */
public final class RulePackCodec {
	private RulePackCodec() {
	}

	private static final Set<String> KNOWN_KEYS = Set.of("schema_version", "difficulty", "dimension_rules",
			"environment", "entity_attributes");

	/**
	 * The wire names are lower case to match the rest of the pack format. An unknown name is reported as a
	 * decode error instead of an exception, so a typo in a data pack surfaces in the {@code /reload} log with
	 * the offending text rather than as a stack trace.
	 */
	private static final Codec<RulePack.TargetKind> TARGET_KIND = Codec.STRING.flatXmap(text -> {
		RulePack.TargetKind kind = kindFromJson(text);
		return kind == null
				? DataResult.error(() -> "Unknown rule pack target kind: " + text + ", expected one of entity_type,"
						+ " entity_tag, all")
				: DataResult.success(kind);
	}, kind -> DataResult.success(switch (kind) {
		case ENTITY_TYPE -> "entity_type";
		case ENTITY_TAG -> "entity_tag";
		case ALL -> "all";
	}));

	private static RulePack.TargetKind kindFromJson(String text) {
		return switch (text.toLowerCase(Locale.ROOT)) {
			case "entity_type" -> RulePack.TargetKind.ENTITY_TYPE;
			case "entity_tag" -> RulePack.TargetKind.ENTITY_TAG;
			case "all" -> RulePack.TargetKind.ALL;
			default -> null;
		};
	}

	private static final Codec<RulePack.Target> TARGET_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			TARGET_KIND.fieldOf("kind").forGetter(RulePack.Target::kind),
			Identifier.CODEC.optionalFieldOf("id").forGetter(RulePack.Target::id))
			.apply(instance, RulePack.Target::new));

	private static final Codec<RulePack.ModifierSpec> MODIFIER_CODEC = RecordCodecBuilder.create(instance -> instance
			.group(Identifier.CODEC.fieldOf("id").forGetter(RulePack.ModifierSpec::id),
					Identifier.CODEC.fieldOf("attribute").forGetter(RulePack.ModifierSpec::attribute),
					Codec.DOUBLE.fieldOf("amount").forGetter(RulePack.ModifierSpec::amount),
					AttributeModifier.Operation.CODEC.fieldOf("operation").forGetter(RulePack.ModifierSpec::operation))
			.apply(instance, RulePack.ModifierSpec::new));

	private static final Codec<RulePack.EntityAttribute> ENTITY_ATTRIBUTE_CODEC = RecordCodecBuilder
			.create(instance -> instance.group(
					TARGET_CODEC.fieldOf("target").forGetter(RulePack.EntityAttribute::target),
					Codec.BOOL.optionalFieldOf("apply_to_player", false)
							.forGetter(RulePack.EntityAttribute::applyToPlayer),
					MODIFIER_CODEC.listOf().fieldOf("attributes").forGetter(RulePack.EntityAttribute::attributes))
					.apply(instance, RulePack.EntityAttribute::new));

	/**
	 * Identifiers on the wire, plain strings in the model: the map feeds {@code GameRule.getIdentifier()}
	 * lookups and the config screen as text, and keeping the model stringly typed avoids a second representation
	 * that could disagree with what {@link RulePack#validate()} checks.
	 */
	private static final Codec<Map<String, String>> RULE_MAP = Codec.unboundedMap(Identifier.CODEC, Codec.STRING)
			.xmap(map -> {
				Map<String, String> ordered = new LinkedHashMap<>();
				map.forEach((key, value) -> ordered.put(key.toString(), value));
				return ordered;
			}, map -> {
				Map<Identifier, String> out = new LinkedHashMap<>();
				map.forEach((key, value) -> out.put(Identifier.parse(key), value));
				return out;
			});

	private static final Codec<RulePack> SHAPE = RecordCodecBuilder.create(instance -> instance.group(
			Codec.intRange(1, RulePack.CURRENT_SCHEMA).fieldOf("schema_version").forGetter(RulePack::schemaVersion),
			Codec.STRING.optionalFieldOf("difficulty").forGetter(RulePack::difficulty),
			RULE_MAP.optionalFieldOf("dimension_rules", Map.of()).forGetter(RulePack::dimensionRules),
			EnvironmentAttributeMap.CODEC.optionalFieldOf("environment").forGetter(RulePack::environment),
			ENTITY_ATTRIBUTE_CODEC.listOf().optionalFieldOf("entity_attributes", List.of())
					.forGetter(RulePack::entityAttributes))
			.apply(instance, RulePack::new));

	public static final Codec<RulePack> CODEC = SHAPE.flatXmap(pack -> {
		Optional<String> error = pack.validate();
		return error.<DataResult<RulePack>>map(message -> DataResult.error(() -> "Invalid rule pack: " + message))
				.orElseGet(() -> DataResult.success(pack));
	}, pack -> DataResult.success(pack));

	/**
	 * Rejects unknown top-level keys, which {@code RecordCodecBuilder} silently drops. Runs on the raw element
	 * before the shape decode so the message names the key the author mistyped.
	 */
	public static DataResult<RulePack> parse(JsonElement element) {
		Optional<String> unknown = unknownTopLevelKey(element);
		return unknown.<DataResult<RulePack>>map(message -> DataResult.error(() -> message))
				.orElseGet(() -> CODEC.parse(JsonOps.INSTANCE, element));
	}

	/**
	 * The gate on its own, for a rule pack that arrives inside somebody else's document - a profile inlines one -
	 * where the surrounding codec has to stay as lenient as the stored format demands.
	 */
	public static Optional<String> unknownTopLevelKey(JsonElement element) {
		if (element instanceof JsonObject object) {
			for (String key : object.keySet()) {
				if (!KNOWN_KEYS.contains(key)) {
					return Optional.of("Unknown rule pack field \"" + key + "\", known fields are "
							+ KNOWN_KEYS.stream().sorted().toList());
				}
			}
		}
		return Optional.empty();
	}

	/**
	 * The codec the data pack registry loads with: {@link #CODEC} plus the unknown key gate above.
	 *
	 * <p>The gate needs the raw element, which only the decoder callback sees: a {@code flatXmap} on the shape is
	 * handed the already decoded record, by which point a misspelt key is indistinguishable from an absent one.
	 * Encoding is delegated to the shape untouched, so anything that re-encodes a loaded pack sees exactly what it
	 * saw before, and the gate only runs where the input actually is JSON.</p>
	 *
	 * <p>Deliberately not used by {@code BoxProfileCodec.CODEC}: a stored profile is re-read at startup, and
	 * refusing to decode one would strand the box it belongs to. The gate belongs to the authoring reads instead
	 * - {@code BoxProfileCodec.parseAuthoring} applies it to an inlined {@code "pack"} on the way in, where
	 * nothing is stored yet and refusing is the only way a misspelt key stops becoming a rule that never
	 * existed.</p>
	 */
	public static final Codec<RulePack> REGISTRY_CODEC = Codec.of(SHAPE, new Decoder<RulePack>() {
		@Override
		public <T> DataResult<Pair<RulePack, T>> decode(DynamicOps<T> ops, T input) {
			// The element decides, not the ops: a data pack registry wraps JsonOps in RegistryOps, so comparing the
			// ops against JsonOps.INSTANCE would switch the gate off on the only path it is written for.
			DataResult<RulePack> decoded = input instanceof JsonElement json
					? RulePackCodec.parse(json)
					: CODEC.parse(ops, input);
			return decoded.map(pack -> new Pair<>(pack, input));
		}
	});
}
