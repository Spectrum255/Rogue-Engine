package spectrum255.rogueengine.codec;

import java.util.Optional;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Decoder;
import com.mojang.serialization.DynamicOps;

/**
 * The unknown-key gate a data pack registry entry loads behind.
 *
 * <p>{@code RecordCodecBuilder} ignores a field it does not know about, so {@code "strurcture_id"} decodes as
 * {@code structure_id} being absent. For a registry entry that is the worst possible outcome: the document looks
 * fine, the screen shows the default, and the author never finds out their edit did nothing. Refusing the whole
 * entry costs one reload and saves that hunt.</p>
 *
 * <p>The gate has to run on the raw element, which only a decoder callback sees - by the time a {@code flatXmap}
 * gets the decoded record, a misspelt key and a missing key are the same thing. Encoding is delegated untouched,
 * so anything that re-encodes a loaded entry sees exactly what it saw before.</p>
 */
public final class RegistryGate {
	private RegistryGate() {
	}

	/**
	 * @param what what the document is called, so the refusal reads "Unknown map pool field ..." rather than
	 *        naming a type nobody saw in the file
	 */
	public static <T> Codec<T> withKnownFields(Codec<T> codec, Set<String> known, String what) {
		return Codec.of(codec, new Decoder<T>() {
			@Override
			public <A> DataResult<Pair<T, A>> decode(DynamicOps<A> ops, A input) {
				// The element and not the ops decides, because a data pack registry does not hand the codec
				// {@code JsonOps.INSTANCE}: it wraps it in {@code RegistryOps} so {@code dimension_type} and friends
				// can resolve. Testing the ops identity would leave the gate switched off on exactly the path it is
				// written for, and an author would never hear about the key they misspelt.
				DataResult<T> decoded = input instanceof JsonElement json
						? unknownField(json, known, what).<DataResult<T>>map(message -> DataResult.error(() -> message))
								.orElseGet(() -> codec.parse(ops, input))
						: codec.parse(ops, input);
				return decoded.map(value -> new Pair<>(value, input));
			}
		});
	}

	public static Optional<String> unknownField(JsonElement element, Set<String> known, String what) {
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
}
