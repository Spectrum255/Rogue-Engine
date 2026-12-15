package spectrum255.rogueengine.tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.MapPool;
import spectrum255.rogueengine.map.MapPoolCodec;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.map.MapSceneCodec;
import spectrum255.rogueengine.map.SafeZipExtractor;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.platform.ConfigLayout;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.BoxProfileCodec;
import spectrum255.rogueengine.profile.FamilyRole;
import spectrum255.rogueengine.profile.FamilyRoleCodec;
import spectrum255.rogueengine.profile.RulePack;
import spectrum255.rogueengine.profile.RulePackCodec;
import spectrum255.rogueengine.profile.WorldGenTemplate;
import spectrum255.rogueengine.profile.WorldGenTemplateCodec;

public final class DatapackAuthoringService {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int PACK_FORMAT = 121;
	private final Path datapacksRoot;

	public DatapackAuthoringService(Path datapacksRoot) {
		this.datapacksRoot = Objects.requireNonNull(datapacksRoot, "datapacksRoot").toAbsolutePath().normalize();
	}

	public static Path configRoot() {
		return ConfigLayout.datapacksRoot();
	}

	public Path save(ConfigDraft draft) throws IOException {
		Objects.requireNonNull(draft, "draft");
		draft.validate().getOrThrow();
		Path pack = packRoot(draft.packName());
		AtomicFiles.verifyManagedPath(datapacksRoot, pack);
		Files.createDirectories(pack);
		JsonObject metadata = new JsonObject();
		JsonObject packMetadata = new JsonObject();
		packMetadata.addProperty("pack_format", PACK_FORMAT);
		packMetadata.addProperty("min_format", PACK_FORMAT);
		packMetadata.addProperty("max_format", PACK_FORMAT);
		packMetadata.addProperty("description", "Rogue Engine local datapack");
		metadata.add("pack", packMetadata);
		AtomicFiles.writeAtomic(pack.resolve("pack.mcmeta"),
				(GSON.toJson(metadata) + "\n").getBytes(StandardCharsets.UTF_8));

		JsonElement templateJson = WorldGenTemplateCodec.CODEC.encodeStart(JsonOps.INSTANCE, draft.template())
				.getOrThrow();
		JsonElement profileJson = BoxProfileCodec.CODEC.encodeStart(JsonOps.INSTANCE, draft.profile()).getOrThrow();
		AtomicFiles.writeAtomic(templatePath(pack, draft.templateId()),
				(GSON.toJson(templateJson) + "\n").getBytes(StandardCharsets.UTF_8));
		AtomicFiles.writeAtomic(profilePath(pack, draft.profileId()),
				(GSON.toJson(profileJson) + "\n").getBytes(StandardCharsets.UTF_8));
		return pack;
	}

	public Path exportZip(String packName, Path target) throws IOException {
		Path source = packRoot(packName);
		if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Local datapack does not exist: " + packName);
		}
		Path normalizedTarget = target.toAbsolutePath().normalize();
		if (normalizedTarget.startsWith(source)) {
			throw new IOException("ZIP export target must be outside the datapack directory");
		}
		Files.createDirectories(normalizedTarget.getParent());
		try (ZipArchiveOutputStream output = new ZipArchiveOutputStream(normalizedTarget.toFile());
				Stream<Path> paths = Files.walk(source)) {
			List<Path> files = paths.filter(Files::isRegularFile).sorted().toList();
			for (Path file : files) {
				AtomicFiles.verifyManagedPath(source, file);
				if (Files.isSymbolicLink(file)) {
					throw new IOException("Symbolic links are not allowed in datapack exports");
				}
				String name = source.relativize(file).toString().replace('\\', '/');
				output.putArchiveEntry(new ZipArchiveEntry(name));
				Files.copy(file, output);
				output.closeArchiveEntry();
			}
		}
		return normalizedTarget;
	}

	public void importZip(Path zip, String packName) throws IOException {
		Path target = packRoot(packName);
		if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Local datapack already exists: " + packName);
		}
		Path staging = datapacksRoot.resolve(".import-" + UUID.randomUUID());
		AtomicFiles.verifyManagedPath(datapacksRoot, staging);
		List<String> unreadable = new ArrayList<>();
		try {
			Set<String> allowed = allowedZipEntries(zip);
			SafeZipExtractor.extract(zip, staging, allowed);
			validateMetadata(staging);
			Map<Identifier, WorldGenTemplate> templates = readTemplates(staging, unreadable);
			Map<Identifier, BoxProfile> profiles = readProfiles(staging, unreadable);
			Map<Identifier, RulePack> rulePacks = readRulePacks(staging, unreadable);
			readFamilyRoles(staging, unreadable);
			// Shapes only, never references. A map file that its own codec refuses is wrong wherever it sits, and the
			// dynamic registry load turns it into a whole-reload failure that names the registry rather than the pack.
			// Whether a scene id a pool names actually exists is not decidable here: box creation resolves rule packs,
			// pools and scenes through `server.reloadableRegistries()`, which also contains the built-in objects that
			// ship in the mod jar and any pack in the world's own datapacks directory - none of which this store can
			// see. Refusing an import over a reference that resolves fine at placement is the worse failure.
			readMapScenes(staging, unreadable);
			readMapPools(staging, unreadable);
			if (!unreadable.isEmpty()) {
				throw new IOException("ZIP has unreadable Rogue Engine files: " + String.join("; ", unreadable));
			}
			if (templates.isEmpty() && profiles.isEmpty() && rulePacks.isEmpty()) {
				throw new IOException("ZIP contains no Rogue Engine templates, profiles or rule packs");
			}
			Files.createDirectories(datapacksRoot);
			AtomicFiles.moveDirectoryWithRetry(staging, target);
		} catch (IOException exception) {
			throw exception;
		} catch (RuntimeException exception) {
			throw new IOException("Invalid local datapack: " + exception.getMessage(), exception);
		} finally {
			deleteTree(staging);
		}
	}

	/**
	 * The library listing. A file the codec refuses is warned about and skipped rather than thrown: this feeds the
	 * config screen's choices, which are read while the screen opens, so one broken pack would make every readable
	 * one unreachable and leave no way to fix it from inside the game. Import is strict about the same files - see
	 * {@link #importZip}.
	 */
	public Map<Identifier, WorldGenTemplate> templates() {
		try {
			return readTemplates(datapacksRoot, new ArrayList<>());
		} catch (IOException exception) {
			throw new java.io.UncheckedIOException(exception);
		}
	}

	public Map<Identifier, BoxProfile> profiles() {
		try {
			return readProfiles(datapacksRoot, new ArrayList<>());
		} catch (IOException exception) {
			throw new java.io.UncheckedIOException(exception);
		}
	}

	public Map<Identifier, RulePack> rulePacks() {
		try {
			return readRulePacks(datapacksRoot, new ArrayList<>());
		} catch (IOException exception) {
			throw new java.io.UncheckedIOException(exception);
		}
	}

	public Map<Identifier, FamilyRole> familyRoles() {
		try {
			return readFamilyRoles(datapacksRoot, new ArrayList<>());
		} catch (IOException exception) {
			throw new java.io.UncheckedIOException(exception);
		}
	}

	private Path packRoot(String packName) throws IOException {
		if (packName == null || !packName.matches("[a-z0-9_-]+")) {
			throw new IOException("Invalid datapack name");
		}
		Path root = datapacksRoot.resolve(packName);
		AtomicFiles.verifyManagedPath(datapacksRoot, root);
		return root;
	}

	private static Path templatePath(Path pack, Identifier id) {
		return pack.resolve("data").resolve(id.getNamespace()).resolve("rogueengine")
				.resolve("worldgen_template").resolve(id.getPath() + ".json");
	}

	private static Path profilePath(Path pack, Identifier id) {
		return pack.resolve("data").resolve(id.getNamespace()).resolve("rogueengine")
				.resolve("profile").resolve(id.getPath() + ".json");
	}

	/**
	 * Which profile file belongs to a template. The authoring layout names the file after the profile rather than
	 * after the template - {@code profile/<profile_id>.json} - so the pairing has to come out of the data: the
	 * profile whose generator references this template. Empty is the honest answer that no profile exists for it
	 * yet, which is the only case a caller may replace with starter defaults; matching on the template's own id
	 * instead silently substituted defaults for every profile an author had renamed.
	 */
	public static Optional<Identifier> profileIdFor(Map<Identifier, BoxProfile> profiles, Identifier templateId) {
		return profiles.entrySet().stream()
				.filter(entry -> entry.getValue().generator() instanceof BoxProfile.TemplateGenerator generator
						&& generator.id().equals(templateId))
				.map(Map.Entry::getKey)
				.findFirst();
	}

	private static Set<String> allowedZipEntries(Path zip) throws IOException {
		Set<String> allowed = new java.util.HashSet<>();
		try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(zip.toFile())) {
			var entries = archive.entries();
			while (entries.hasMoreElements()) {
				String name = entries.nextElement().getName();
				// Everything the exporter ships, not the three folders this screen happens to edit. A pack carries
				// its map pool, the scene structures that pool names, tags and functions too, and a file dropped on
				// import is invisible: the box reads as "no such map pool" only when it is placed, and a rule pack
				// dropped reads as "this box has no rules". Anything outside the pack layout - the zip a macOS
				// Finder leaves behind, a README an author keeps beside it - is not pack content and stays out.
				// SafeZipExtractor judges the names themselves, so nothing here has to.
				if (isPackContent(name)) {
					allowed.add(name);
				}
			}
		}
		return allowed;
	}

	private static boolean isPackContent(String entryName) {
		if (entryName.endsWith("/")) {
			return false;
		}
		return entryName.equals("pack.mcmeta") || entryName.equals("pack.png")
				|| entryName.startsWith("data/") || entryName.startsWith("assets/");
	}

	private static void validateMetadata(Path pack) throws IOException {
		Path metadata = pack.resolve("pack.mcmeta");
		if (!Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Local datapack is missing pack.mcmeta");
		}
		JsonElement root = JsonParser.parseString(Files.readString(metadata, StandardCharsets.UTF_8));
		if (!(root instanceof JsonObject object) || !(object.get("pack") instanceof JsonObject packObject)
				|| packObject.get("pack_format").getAsInt() != PACK_FORMAT) {
			throw new IOException("Unsupported local datapack format");
		}
	}

	private static Map<Identifier, WorldGenTemplate> readTemplates(Path root, List<String> failures)
			throws IOException {
		return readFiles(root, "worldgen_template", WorldGenTemplateCodec.CODEC, failures);
	}

	private static Map<Identifier, BoxProfile> readProfiles(Path root, List<String> failures) throws IOException {
		// The authoring gate, not the plain codec: a profile whose inlined rule pack carries a misspelt top-level
		// key is a pack that does something other than what its author wrote, and this store is where packs are
		// still fixable. Stored profiles keep decoding ungated through BoxProfileCodec.CODEC at startup.
		return readFiles(root, "profile", BoxProfileCodec::parseAuthoring, failures);
	}

	/**
	 * Rule packs are read through {@link RulePackCodec#parse} rather than the bare codec: a data class silently
	 * dropping an unknown key would turn a misspelt rule into "this pack changes nothing", which is exactly the
	 * failure the pack format is meant to refuse.
	 */
	private static Map<Identifier, RulePack> readRulePacks(Path root, List<String> failures) throws IOException {
		return readFiles(root, "rulepack", RulePackCodec::parse, failures);
	}

	/**
	 * Family roles are read through {@link FamilyRoleCodec#parse} for the same reason rule packs are: an entry with
	 * a misspelt field would decode into vanilla's own shape and look applied.
	 */
	private static Map<Identifier, FamilyRole> readFamilyRoles(Path root, List<String> failures) throws IOException {
		return readFiles(root, "family_role", FamilyRoleCodec::parse, failures);
	}

	/**
	 * Map scenes and pools are checked on the way in only. The config screen lists neither, so unlike the three
	 * libraries above there is no dropdown to keep readable, and an import is the one moment where refusing a broken
	 * map file is cheaper than carrying it to placement.
	 */
	private static Map<Identifier, MapScene> readMapScenes(Path root, List<String> failures) throws IOException {
		return readFiles(root, "map_scene", MapSceneCodec.CODEC, failures);
	}

	private static Map<Identifier, MapPool> readMapPools(Path root, List<String> failures) throws IOException {
		return readFiles(root, "map_pool", MapPoolCodec.CODEC, failures);
	}

	private static <T> Map<Identifier, T> readFiles(Path root, String registryFolder,
			com.mojang.serialization.Codec<T> codec, List<String> failures) throws IOException {
		return readFiles(root, registryFolder, json -> codec.parse(JsonOps.INSTANCE, json), failures);
	}

	private static <T> Map<Identifier, T> readFiles(Path root, String registryFolder,
			Function<JsonElement, DataResult<T>> parse, List<String> failures) throws IOException {
		Map<Identifier, T> result = new LinkedHashMap<>();
		if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
			return result;
		}
		List<Path> packDirectories;
		if (Files.isDirectory(root.resolve("data"), LinkOption.NOFOLLOW_LINKS)) {
			packDirectories = List.of(root);
		} else {
			try (Stream<Path> packs = Files.list(root)) {
				packDirectories = packs.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
						.filter(path -> !path.getFileName().toString().startsWith("."))
						.sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
			}
		}
		for (Path pack : packDirectories) {
			Path data = pack.resolve("data");
			if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			try (Stream<Path> paths = Files.walk(data)) {
				List<Path> files = paths.filter(Files::isRegularFile)
						.filter(path -> path.toString().replace('\\', '/')
								.contains("/rogueengine/" + registryFolder + "/"))
						.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList();
				for (Path file : files) {
					try {
						AtomicFiles.verifyManagedPath(pack, file);
						Identifier id = resourceId(data, file, registryFolder);
						JsonElement json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
						result.putIfAbsent(id, parse.apply(json).getOrThrow());
					} catch (IOException | RuntimeException exception) {
						// One broken file must not take the whole library with it. The listing feeds the config
						// screen's dropdown, and losing every readable pack because one author left a stray comma
						// is a worse outcome than a warning that names the file. Callers that must be strict -
						// importZip refuses a partly unreadable archive - pass a collector and check it.
						failures.add(registryFolder + "/" + file.getFileName() + ": " + exception.getMessage());
						RogueEngine.LOGGER.warn("Skipping unreadable Rogue Engine {} file {}", registryFolder, file,
								exception);
					}
				}
			}
		}
		return result;
	}

	private static Identifier resourceId(Path dataRoot, Path file, String registryFolder) {
		Path relative = dataRoot.relativize(file);
		String namespace = relative.getName(0).toString();
		if (relative.getNameCount() < 4 || !"rogueengine".equals(relative.getName(1).toString())
				|| !registryFolder.equals(relative.getName(2).toString())) {
			throw new IllegalArgumentException("Invalid Rogue Engine resource path: " + relative);
		}
		String path = relative.subpath(3, relative.getNameCount()).toString().replace('\\', '/');
		path = path.substring(0, path.length() - ".json".length());
		return Identifier.fromNamespaceAndPath(namespace, path);
	}

	/**
	 * Drops the staging tree. Runs from a {@code finally} after the import attempt, so it must not throw: a locked
	 * temp file on Windows would replace the reason the import failed with a delete error, and the leftover lives
	 * under a random {@code .import-} name that nothing reads.
	 */
	private static void deleteTree(Path root) {
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(root)) {
			int left = 0;
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				try {
					Files.deleteIfExists(path);
				} catch (IOException exception) {
					left++;
				}
			}
			if (left > 0) {
				RogueEngine.LOGGER.warn("Left {} entries of the staging tree {} behind", left, root);
			}
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not walk the staging tree {}", root, exception);
		}
	}
}
