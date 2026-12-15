package spectrum255.rogueengine.tool.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import net.minecraft.world.level.block.state.BlockState;

/**
 * Text in, text out for the RAW_JSON block leaves. {@code BlockState.CODEC} is used on purpose: it is
 * BlockState.FULL_CODEC plus the Either.left branch, so a bare id and the {id, properties} object are both
 * read, and a default state is written back as the one line id instead of an object. FULL_CODEC would
 * reject the bare id, which is why the shipped worldgen_template/*.json objects all spell out "id".
 */
public final class BlockJson {
	private BlockJson() {
	}

	/** Blank means absent, which is how the optional ore_block slot is cleared. */
	public static BlockState parse(String text) {
		if (text == null || text.isBlank()) {
			return null;
		}
		return BlockState.CODEC.parse(JsonOps.INSTANCE, json(text.trim()))
				.getOrThrow(problems -> new IllegalArgumentException("Not a block state: " + text + " (" + problems + ")"));
	}

	public static String format(BlockState state) {
		if (state == null) {
			return "";
		}
		JsonElement encoded = BlockState.CODEC.encodeStart(JsonOps.INSTANCE, state)
				.getOrThrow(problems -> new IllegalArgumentException("Could not write the block state (" + problems + ")"));
		return encoded.isJsonPrimitive() ? encoded.getAsString() : encoded.toString();
	}

	/** Anything that is not already JSON is treated as a block id, so both accepted shapes stay writable. */
	private static JsonElement json(String text) {
		char first = text.charAt(0);
		if (first == '{' || first == '"') {
			try {
				return JsonParser.parseString(text);
			} catch (RuntimeException exception) {
				throw new IllegalArgumentException("Not JSON: " + text);
			}
		}
		return new JsonPrimitive(text);
	}
}
