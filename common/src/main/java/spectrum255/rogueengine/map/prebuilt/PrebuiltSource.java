package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * What an imported source area remembers about itself, so a compile can be re-planned after a restart
 * without a world, a data pack or a re-hash of the source files.
 */
public record PrebuiltSource(
		Identifier id,
		String sourceHash,
		BlockPos anchor,
		MapScene.SceneBounds bounds,
		String dimension,
		int sourceDataVersion) {
	public static final String FILE_NAME = "source.json";
	public static final int CURRENT_SCHEMA_VERSION = 1;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private static final Codec<PrebuiltSource> RECORD_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Identifier.CODEC.fieldOf("id").forGetter(PrebuiltSource::id),
			Codec.STRING.fieldOf("source_hash").forGetter(PrebuiltSource::sourceHash),
			BlockPos.CODEC.fieldOf("anchor").forGetter(PrebuiltSource::anchor),
			PrebuiltManifest.BOUNDS_CODEC.fieldOf("bounds").forGetter(PrebuiltSource::bounds),
			Codec.STRING.fieldOf("dimension").forGetter(PrebuiltSource::dimension),
			Codec.INT.fieldOf("source_data_version").forGetter(PrebuiltSource::sourceDataVersion))
			.apply(instance, PrebuiltSource::new));

	public static final Codec<PrebuiltSource> CODEC = RECORD_CODEC;

	public PrebuiltSource {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(sourceHash, "sourceHash");
		Objects.requireNonNull(anchor, "anchor");
		Objects.requireNonNull(bounds, "bounds");
		Objects.requireNonNull(dimension, "dimension");
	}

	public String cacheKey() {
		return PrebuiltManifest.cacheKeyFor(sourceHash, anchor);
	}

	public ResourceKey<Level> dimensionKey() {
		return ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimension));
	}

	public Path directory(Path sourceRoot) {
		return directory(sourceRoot, id);
	}

	public static Path directory(Path sourceRoot, Identifier id) {
		Path root = sourceRoot.toAbsolutePath().normalize();
		// ".." is made of legal identifier characters, so an id read from a command argument or a source.json
		// can name a location above the import root. Normalising first and comparing afterwards is what keeps
		// the staged copy inside the directory the engine owns.
		Path directory = root.resolve(id.getNamespace()).resolve(id.getPath()).normalize();
		if (!directory.startsWith(root)) {
			throw new IllegalArgumentException("Prebuilt source id escapes the import root: " + id);
		}
		return directory;
	}

	public void writeAtomic(Path directory) throws IOException {
		JsonElement encoded = CODEC.encodeStart(JsonOps.INSTANCE, this)
				.getOrThrow(message -> new IOException("Invalid prebuilt source record: " + message));
		AtomicFiles.writeAtomic(directory.resolve(FILE_NAME), GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8));
	}

	public static Optional<PrebuiltSource> read(Path directory) throws IOException {
		byte[] bytes = AtomicFiles.readIfPresent(directory.resolve(FILE_NAME));
		if (bytes == null) {
			return Optional.empty();
		}
		try {
			JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
			return Optional.of(CODEC.parse(JsonOps.INSTANCE, element)
					.getOrThrow(message -> new IOException("invalid record: " + message)));
		} catch (IOException | RuntimeException failure) {
			RogueEngine.LOGGER.warn("Ignoring unusable prebuilt source record in {}: {}", directory,
					failure.getMessage());
			return Optional.empty();
		}
	}

	/** True when the directory carries a source layer at all, which is what a scan has to filter on. */
	public static boolean hasLayer(Path directory) {
		return Files.isDirectory(directory.resolve(ChunkTranslator.Kind.CHUNK.directory()),
				LinkOption.NOFOLLOW_LINKS);
	}
}
