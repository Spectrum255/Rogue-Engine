package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.map.MapSceneCatalog;
import spectrum255.rogueengine.platform.ConfigLayout;

/**
 * Decides what has to be prebuilt and hands the work to {@link PrebuiltCompiler}.
 *
 * <p>Two scans exist because the information available differs: right after the mod loads there is no
 * world and no data pack registry, so only the imported source areas can be queued. Once the data packs
 * are loaded the declared PREBUILT scenes are added, which is also where an alternative anchor shows up.
 * Both scans are cheap: the source hash was recorded at import time, so nothing here re-reads a region
 * file, and an already {@code READY} cache is skipped without touching its contents.
 */
public final class PrebuiltScheduler {
	/** Read side of the {@code map_scene} registry, kept small so the scan can be tested without a server. */
	public interface DeclaredScenes {
		Set<Identifier> ids();

		Optional<MapScene> find(Identifier id);
	}

	/**
	 * @param submitted compiles that were queued by this scan
	 * @param alreadyReady sources or scenes that were skipped because the cache is usable
	 * @param unresolved scene ids whose source area was never imported
	 */
	public record ScanResult(int submitted, int alreadyReady, List<String> unresolved,
			Set<String> referencedCacheKeys) {
		public ScanResult {
			unresolved = List.copyOf(unresolved);
			referencedCacheKeys = Set.copyOf(referencedCacheKeys);
		}
	}

	private final Path sourceRoot;
	private final PrebuiltCompiler compiler;
	private volatile ScanResult lastImportScan = new ScanResult(0, 0, List.of(), Set.of());

	public PrebuiltScheduler(Path sourceRoot, PrebuiltCompiler compiler) {
		this.sourceRoot = sourceRoot.toAbsolutePath().normalize();
		this.compiler = Objects.requireNonNull(compiler, "compiler");
	}

	/**
	 * Instance level singleton: the cache lives outside any world, so one scheduler serves every server
	 * start of this JVM and a restart reuses whatever was already compiled.
	 */
	private static volatile PrebuiltScheduler instance;

	public static PrebuiltScheduler instance() {
		PrebuiltScheduler existing = instance;
		if (existing == null) {
			synchronized (PrebuiltScheduler.class) {
				existing = instance;
				if (existing == null) {
					existing = create(ConfigLayout.root());
					instance = existing;
				}
			}
		}
		return existing;
	}

	private static PrebuiltScheduler create(Path instanceRoot) {
		Path prebuiltRoot = instanceRoot.resolve("prebuilt");
		PrebuiltCompiler compiler = new PrebuiltCompiler(prebuiltRoot, DfuUpgrader.forCurrentVersion(),
				DfuUpgrader.vanillaFixerReady(), null);
		return new PrebuiltScheduler(instanceRoot.resolve("prebuilt-source"), compiler);
	}

	/** Test seam: replaces the singleton so a unit test never touches the real instance directory. */
	public static void install(PrebuiltScheduler scheduler) {
		instance = scheduler;
	}

	public PrebuiltCompiler compiler() {
		return compiler;
	}

	public Path sourceRoot() {
		return sourceRoot;
	}

	public Path cacheRoot() {
		return compiler.cacheRoot();
	}

	/**
	 * Mod load entry point. Only the imported source areas are readable this early (no world, no data pack
	 * registry yet), and the scan itself is cheap: a handful of JSON records plus one manifest per cache.
	 */
	public static ScanResult startAtModLoad() {
		PrebuiltScheduler scheduler = instance();
		try {
			ScanResult result = scheduler.scanImportedSources();
			scheduler.lastImportScan = result;
			if (result.submitted() > 0) {
				RogueEngine.LOGGER.info("Queued {} prebuilt compile(s), {} already ready", result.submitted(),
						result.alreadyReady());
			}
			return result;
		} catch (IOException failure) {
			RogueEngine.LOGGER.error("Could not scan the imported prebuilt sources", failure);
			return scheduler.lastImportScan;
		}
	}

	public Path sourceDirectory(Identifier id) {
		return PrebuiltSource.directory(sourceRoot, id);
	}

	/** The imported area behind a scene id, or empty when it was never imported. */
	public Optional<PrebuiltSource> readSource(Identifier id) throws IOException {
		return PrebuiltSource.read(sourceDirectory(id));
	}

	/** Every imported source area that still has a readable record. */
	public List<PrebuiltSource> importedSources() throws IOException {
		return List.copyOf(loadImportedSources(new ArrayList<>()).values());
	}

	/** Queues the compile of one imported area; false when it is already usable or still running. */
	public boolean queueImportedSource(PrebuiltSource source) {
		try {
			return compiler.submit(request(source, source.anchor(), source.bounds()));
		} catch (IOException failure) {
			RogueEngine.LOGGER.warn("Could not queue the prebuilt compile of {}: {}", source.id(),
					failure.getMessage());
			return false;
		}
	}

	/** Queues every imported source area with its own recorded anchor: the mod load pass. */
	public ScanResult scanImportedSources() throws IOException {
		List<String> unresolved = new ArrayList<>();
		Set<String> referenced = new LinkedHashSet<>();
		int submitted = 0;
		int ready = 0;
		for (PrebuiltSource source : loadImportedSources(unresolved).values()) {
			referenced.add(source.cacheKey());
			if (queueImportedSource(source)) {
				submitted++;
			} else {
				ready++;
			}
		}
		return new ScanResult(submitted, ready, unresolved, referenced);
	}

	/** Queues every PREBUILT scene the data packs declare: the world entry and reload pass. */
	public ScanResult scanDeclaredScenes(DeclaredScenes scenes) throws IOException {
		Map<String, PrebuiltSource> imported = loadImportedSources(new ArrayList<>());
		List<String> unresolved = new ArrayList<>();
		Set<String> referenced = new LinkedHashSet<>();
		int submitted = 0;
		int ready = 0;
		for (Identifier id : scenes.ids()) {
			MapScene scene = scenes.find(id).orElse(null);
			if (scene == null || scene.source().kind() != MapScene.SourceKind.PREBUILT) {
				continue;
			}
			Identifier sourceId = scene.prebuiltId();
			PrebuiltSource source = imported.get(sourceId.toString());
			if (source == null) {
				unresolved.add(sourceId.toString());
				continue;
			}
			referenced.add(PrebuiltManifest.cacheKeyFor(source.sourceHash(), scene.anchor()));
			if (compiler.submit(request(source, scene.anchor(), scene.bounds()))) {
				submitted++;
			} else {
				ready++;
			}
		}
		return new ScanResult(submitted, ready, unresolved, referenced);
	}

	/** Convenience overload for the reload hook: adapts the {@code map_scene} registry to the scan input. */
	public ScanResult scanDeclaredScenes(MapSceneCatalog catalog) throws IOException {
		return scanDeclaredScenes(new DeclaredScenes() {
			@Override
			public Set<Identifier> ids() {
				return catalog.ids();
			}

			@Override
			public Optional<MapScene> find(Identifier id) {
				return catalog.get(id);
			}
		});
	}

	private PrebuiltCompiler.Request request(PrebuiltSource source, BlockPos anchor, MapScene.SceneBounds bounds) {
		return new PrebuiltCompiler.Request(source.id().toString(), source.sourceHash(), anchor, bounds,
				source.directory(sourceRoot), source.dimensionKey(), source.sourceDataVersion(), Optional.empty());
	}

	private Map<String, PrebuiltSource> loadImportedSources(List<String> unresolved) throws IOException {
		Map<String, PrebuiltSource> found = new LinkedHashMap<>();
		if (!Files.isDirectory(sourceRoot, LinkOption.NOFOLLOW_LINKS)) {
			return found;
		}
		List<Path> records;
		try (Stream<Path> paths = Files.walk(sourceRoot, 4)) {
			records = paths.filter(path -> path.getFileName().toString().equals(PrebuiltSource.FILE_NAME))
					.map(path -> path.getParent())
					.toList();
		}
		for (Path directory : records) {
			Optional<PrebuiltSource> source = PrebuiltSource.read(directory);
			if (source.isEmpty()) {
				unresolved.add(sourceRoot.relativize(directory).toString());
				continue;
			}
			if (!PrebuiltSource.hasLayer(directory)) {
				RogueEngine.LOGGER.warn("Prebuilt source {} has no region layer and is skipped", source.get().id());
				unresolved.add(source.get().id().toString());
				continue;
			}
			found.put(source.get().id().toString(), source.get());
		}
		return found;
	}
}
