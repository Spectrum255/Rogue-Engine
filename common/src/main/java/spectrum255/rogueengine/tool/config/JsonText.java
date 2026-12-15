package spectrum255.rogueengine.tool.config;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;

/**
 * Whole-subtree JSON as editable text. The two advanced editors are the only way to reach fields the tree
 * cannot express (an inline chunk generator, a datapack that ships a shape this build does not know), so
 * the codecs stay the single authority over what is legal and this class only moves text - where a gate cannot
 * live inside the codec, the authoring reader passed to {@link #read(Function, String, String)} is it.
 */
public final class JsonText {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private JsonText() {
	}

	public static <T> String write(Codec<T> codec, T value) {
		JsonElement json = codec.encodeStart(JsonOps.INSTANCE, value)
				.getOrThrow(problems -> new IllegalArgumentException("Cannot encode this value: " + problems));
		return GSON.toJson(json);
	}

	/** {@code what} names the subtree in the error, because the operator cannot see which editor failed. */
	public static <T> T read(Codec<T> codec, String text, String what) {
		return read(element -> codec.parse(JsonOps.INSTANCE, element), text, what);
	}

	/** For a reader that is not a plain codec, e.g. one that gates a document nested inside the decoded shape. */
	public static <T> T read(Function<JsonElement, DataResult<T>> parse, String text, String what) {
		return parse.apply(parse(text)).getOrThrow(problems -> new IllegalArgumentException("Invalid " + what + ": " + problems));
	}

	public static JsonElement parse(String text) {
		if (text == null || text.isBlank()) {
			throw new IllegalArgumentException("Empty JSON body");
		}
		return JsonParser.parseString(text.trim());
	}

	/** The generator.overrides table. Blank text means an empty table, which is what the codec defaults to. */
	public static Map<String, Double> readNumbers(String text) {
		if (text == null || text.isBlank()) {
			return Map.of();
		}
		JsonElement json = JsonParser.parseString(text.trim());
		if (!json.isJsonObject()) {
			throw new IllegalArgumentException("Expected a JSON object of numbers");
		}
		Map<String, Double> values = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject().entrySet()) {
			if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isNumber()) {
				throw new IllegalArgumentException("generator.overrides." + entry.getKey() + " must be a number");
			}
			values.put(entry.getKey(), entry.getValue().getAsDouble());
		}
		return Map.copyOf(values);
	}

	public static String writeNumbers(Map<String, Double> values) {
		JsonObject json = new JsonObject();
		values.forEach(json::addProperty);
		return GSON.toJson(json);
	}
}
