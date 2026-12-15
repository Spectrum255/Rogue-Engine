package spectrum255.rogueengine.profile;

import java.util.Locale;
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

/**
 * JSON for family roles. Field names are owned here; the config screen's descriptor mirrors them and
 * {@code ConfigSchemaTest} fails if the two part ways.
 *
 * <p>Unknown keys are an error rather than a warning at both nesting levels: a misspelt field inside
 * {@code "clone"} decodes back to vanilla's own shape, which is exactly what a fix that never happened looks
 * like.</p>
 */
public final class FamilyRoleCodec {
	private static final Set<String> KEYS = Set.of("schema_version", "source", "counterpart", "portals", "clone",
			"gate");
	private static final Set<String> CLONE_KEYS = Set.of("level_stem", "dimension_type", "derived_data", "reseed");

	private FamilyRoleCodec() {
	}

	/**
	 * Identifiers and tags on one wire string, because an author writes the block they stood on: {@code #} in front
	 * means a block tag, so a pack that adds its own portal block to a tag joins the routing without code.
	 *
	 * <p>The halves are checked by hand rather than left to {@code tryParse}, which reads an empty path as a
	 * trailing separator it is willing to forgive; a door naming nothing would be a role nobody can walk into.</p>
	 */
	private static final Codec<FamilyRole.Portal> PORTAL = Codec.STRING.flatXmap(text -> {
		boolean tag = text.startsWith("#");
		String name = tag ? text.substring(1) : text;
		int separator = name.indexOf(':');
		String namespace = separator < 0 ? "minecraft" : name.substring(0, separator);
		String path = separator < 0 ? name : name.substring(separator + 1);
		if (namespace.isEmpty() || path.isEmpty() || !Identifier.isValidNamespace(namespace)
				|| !Identifier.isValidPath(path)) {
			return DataResult.error(() -> "Not a block identifier or a block tag: " + text);
		}
		return DataResult.success(new FamilyRole.Portal(tag, Identifier.fromNamespaceAndPath(namespace, path)));
	}, portal -> DataResult.success(portal.toString()));

	private static final Codec<FamilyRole.Reseed> RESEED = Codec.STRING.flatXmap(text -> {
		FamilyRole.Reseed mode = switch (text.toLowerCase(Locale.ROOT)) {
			case "per_box" -> FamilyRole.Reseed.PER_BOX;
			case "shared" -> FamilyRole.Reseed.SHARED;
			default -> null;
		};
		return mode == null
				? DataResult.error(() -> "Unknown reseed mode: " + text + ", expected per_box or shared")
				: DataResult.success(mode);
	}, mode -> DataResult.success(switch (mode) {
		case PER_BOX -> "per_box";
		case SHARED -> "shared";
	}));

	private static final Codec<FamilyRole.Clone> CLONE = RecordCodecBuilder.create(instance -> instance.group(
			Codec.BOOL.optionalFieldOf("level_stem", true).forGetter(FamilyRole.Clone::levelStem),
			Codec.BOOL.optionalFieldOf("dimension_type", true).forGetter(FamilyRole.Clone::dimensionType),
			Codec.BOOL.optionalFieldOf("derived_data", true).forGetter(FamilyRole.Clone::derivedData),
			RESEED.optionalFieldOf("reseed", FamilyRole.Reseed.PER_BOX).forGetter(FamilyRole.Clone::reseed))
			.apply(instance, FamilyRole.Clone::new));

	private static final Codec<FamilyRole> SHAPE = RecordCodecBuilder.create(instance -> instance.group(
			Codec.intRange(1, FamilyRole.CURRENT_SCHEMA).fieldOf("schema_version").forGetter(FamilyRole::schemaVersion),
			Identifier.CODEC.fieldOf("source").forGetter(FamilyRole::source),
			Identifier.CODEC.fieldOf("counterpart").forGetter(FamilyRole::counterpart),
			PORTAL.listOf().fieldOf("portals").forGetter(FamilyRole::portals),
			CLONE.optionalFieldOf("clone", FamilyRole.Clone.DEFAULT).forGetter(FamilyRole::cloning),
			Identifier.CODEC.optionalFieldOf("gate").forGetter(FamilyRole::gate))
			.apply(instance, FamilyRole::new));

	public static final Codec<FamilyRole> CODEC = SHAPE.flatXmap(role -> {
		Optional<String> error = role.validate();
		return error.<DataResult<FamilyRole>>map(message -> DataResult.error(() -> "Invalid family role: " + message))
				.orElseGet(() -> DataResult.success(role));
	}, role -> DataResult.success(role));

	/** {@link #CODEC} plus the unknown key gate, which only the raw element can answer. */
	public static DataResult<FamilyRole> parse(JsonElement element) {
		Optional<String> unknown = unknownKeys(element);
		return unknown.<DataResult<FamilyRole>>map(message -> DataResult.error(() -> message))
				.orElseGet(() -> CODEC.parse(JsonOps.INSTANCE, element));
	}

	public static Optional<String> unknownKeys(JsonElement element) {
		Optional<String> top = unknownIn(element, KEYS, "family role");
		if (top.isPresent()) {
			return top;
		}
		return unknownIn(element instanceof JsonObject object ? object.get("clone") : null, CLONE_KEYS,
				"family role clone");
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
	 * The codec the data pack registry loads with. Kept separate from {@code BoxProfileCodec}'s stored decoding for
	 * the same reason {@code RulePackCodec} keeps them apart: a profile that names a role is re-read at startup,
	 * and refusing it there would strand the box rather than teach anybody anything.
	 */
	public static final Codec<FamilyRole> REGISTRY_CODEC = Codec.of(SHAPE, new Decoder<FamilyRole>() {
		@Override
		public <T> DataResult<Pair<FamilyRole, T>> decode(DynamicOps<T> ops, T input) {
			// The element decides, not the ops: a data pack registry wraps JsonOps in RegistryOps, so comparing the
			// ops against JsonOps.INSTANCE would switch the gate off on the only path it is written for.
			DataResult<FamilyRole> decoded = input instanceof JsonElement json
					? FamilyRoleCodec.parse(json)
					: CODEC.parse(ops, input);
			return decoded.map(role -> new Pair<>(role, input));
		}
	});
}
