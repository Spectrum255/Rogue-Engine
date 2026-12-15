package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;

/**
 * Turns an imported source layer into the shared, coordinate-correct prebuilt cache on a background
 * thread. Nothing here runs on the server tick thread: creation only copies the finished product.
 */
public final class PrebuiltCompiler implements AutoCloseable {
	private static final int CHUNK_BLOCKS = 16;
	private static final int SECTION_BLOCKS = 16;
	private static final int PROGRESS_INTERVAL = 64;
	private static final long GATE_POLL_MILLIS = 50L;

	/**
	 * @param sourceHash content hash of the imported region and poi layers, recorded at import time
	 * @param anchor block level shift, chunk aligned and never vertical
	 * @param heightCeiling highest block Y of the intended dimension type when it is already known
	 */
	public record Request(String sourceId, String sourceHash, BlockPos anchor, MapScene.SceneBounds bounds,
			Path sourceDirectory, ResourceKey<Level> dimension, int sourceDataVersion,
			Optional<Integer> heightCeiling) {
		public Request {
			Objects.requireNonNull(sourceId, "sourceId");
			Objects.requireNonNull(sourceHash, "sourceHash");
			Objects.requireNonNull(anchor, "anchor");
			Objects.requireNonNull(bounds, "bounds");
			Objects.requireNonNull(sourceDirectory, "sourceDirectory");
			Objects.requireNonNull(dimension, "dimension");
			Objects.requireNonNull(heightCeiling, "heightCeiling");
		}

		public String cacheKey() {
			return PrebuiltManifest.cacheKeyFor(sourceHash, anchor);
		}

		/** The source absolute bounds expanded to the chunk rectangle that covers them. */
		public List<ChunkPos> chunks() {
			return PrebuiltManifest.chunksWithin(bounds);
		}
	}

	private final Path cacheRoot;
	private final DfuUpgrader upgrader;
	private final BooleanSupplier vanillaReady;
	private final Consumer<PrebuiltManifest> observer;
	private final ExecutorService workers;
	private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
	private final AtomicInteger outstanding = new AtomicInteger();

	public PrebuiltCompiler(Path cacheRoot, DfuUpgrader upgrader, BooleanSupplier vanillaReady,
			Consumer<PrebuiltManifest> observer) {
		this.cacheRoot = cacheRoot.toAbsolutePath().normalize();
		this.upgrader = Objects.requireNonNull(upgrader, "upgrader");
		this.vanillaReady = Objects.requireNonNull(vanillaReady, "vanillaReady");
		this.observer = observer;
		this.workers = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "rogueengine-prebuilt");
			thread.setDaemon(true);
			return thread;
		});
	}

	public Path cacheRoot() {
		return cacheRoot;
	}

	public Path directory(String cacheKey) {
		return cacheRoot.resolve(PrebuiltManifest.requireUsableCacheKey(cacheKey));
	}

	public Optional<PrebuiltManifest> manifest(String cacheKey) throws IOException {
		return PrebuiltManifest.read(directory(cacheKey).resolve(PrebuiltManifest.FILE_NAME));
	}

	public boolean isBusy() {
		return outstanding.get() > 0;
	}

	public int pending() {
		return outstanding.get();
	}

	/** Whether this exact compile is queued or running, without touching the disk. */
	public boolean isQueued(String cacheKey) {
		return inFlight.contains(cacheKey);
	}

	/**
	 * Queues one compile.
	 *
	 * @return true when work was added to the queue, false when the cache is usable or a compile is running
	 */
	public boolean submit(Request request) throws IOException {
		String cacheKey = request.cacheKey();
		Path directory = directory(cacheKey);
		if (isAlreadyCompiled(request, directory)) {
			Diagnostics.trace(Channel.PREBUILT, "compile skipped source={} cacheKey={} (cache already ready)",
					request.sourceId(), cacheKey);
			return false;
		}
		if (!inFlight.add(cacheKey)) {
			Diagnostics.trace(Channel.PREBUILT, "compile skipped source={} cacheKey={} (already queued)",
					request.sourceId(), cacheKey);
			return false;
		}
		int chunks = request.chunks().size();
		outstanding.incrementAndGet();
		Diagnostics.trace(Channel.PREBUILT, "compile queued source={} cacheKey={} chunks={} outstanding={}",
				request.sourceId(), cacheKey, chunks, outstanding.get());
		workers.execute(() -> {
			long startedAt = System.nanoTime();
			try {
				Diagnostics.trace(Channel.PREBUILT, "compile waiting for the vanilla registries source={}",
						request.sourceId());
				waitForVanilla();
				Diagnostics.trace(Channel.PREBUILT, "compile started source={} cacheKey={}", request.sourceId(), cacheKey);
				compile(request, directory);
				Diagnostics.trace(Channel.PREBUILT, "compile done source={} cacheKey={} chunks={} took={}ms",
						request.sourceId(), cacheKey, chunks, Diagnostics.millisSince(startedAt));
			} catch (Throwable failure) {
				Diagnostics.trace(Channel.PREBUILT, "compile failed source={} cacheKey={} after {}ms: {}",
						request.sourceId(), cacheKey, Diagnostics.millisSince(startedAt), describe(failure));
				RogueEngine.LOGGER.warn("Prebuilt compile failed for {}", request.sourceId(), failure);
				markFailed(request, directory, failure);
			} finally {
				inFlight.remove(cacheKey);
				outstanding.decrementAndGet();
			}
		});
		return true;
	}

	private boolean isAlreadyCompiled(Request request, Path directory) throws IOException {
		Path manifestFile = directory.resolve(PrebuiltManifest.FILE_NAME);
		Optional<PrebuiltManifest> existing = PrebuiltManifest.read(manifestFile);
		if (existing.map(PrebuiltManifest::isReady).orElse(false)) {
			return true;
		}
		return loadIndex().isCompiled(request.cacheKey(), () -> Files.exists(manifestFile));
	}

	private void waitForVanilla() throws InterruptedException {
		while (!vanillaReady.getAsBoolean()) {
			if (Thread.interrupted()) {
				throw new InterruptedException("prebuilt compiler stopped");
			}
			Thread.sleep(GATE_POLL_MILLIS);
		}
	}

	private void compile(Request request, Path directory) throws IOException {
		List<ChunkPos> chunks = request.chunks();
		long startedAt = System.nanoTime();
		PrebuiltManifest manifest = PrebuiltManifest.compiling(request.sourceHash(), request.anchor(),
				request.bounds(), request.sourceDataVersion(), chunks.size());
		write(directory, manifest);

		int offsetChunksX = request.anchor().getX() / CHUNK_BLOCKS;
		int offsetChunksZ = request.anchor().getZ() / CHUNK_BLOCKS;
		ChunkTranslator.Summary region = upgrader.upgradeLayer(ChunkTranslator.Kind.CHUNK, request.dimension(),
				layer(request, ChunkTranslator.Kind.CHUNK), directory.resolve("raw").resolve(ChunkTranslator.Kind.CHUNK.directory()),
				directory.resolve(ChunkTranslator.Kind.CHUNK.directory()), chunks, offsetChunksX, offsetChunksZ,
				request.sourceDataVersion(), done -> reportProgress(directory, manifest, done));
		Diagnostics.trace(Channel.PREBUILT, "region layer upgraded source={} translated={} of {} chunks took={}ms",
				request.sourceId(), region.chunksTranslated(), chunks.size(), Diagnostics.millisSince(startedAt));
		if (region.chunksTranslated() == 0) {
			throw new IOException("the source area contains no region data for " + request.sourceId());
		}
		Path poiSource = layer(request, ChunkTranslator.Kind.POI);
		if (Files.isDirectory(poiSource, LinkOption.NOFOLLOW_LINKS)) {
			upgrader.upgradeLayer(ChunkTranslator.Kind.POI, request.dimension(), poiSource,
					directory.resolve("raw").resolve(ChunkTranslator.Kind.POI.directory()),
					directory.resolve(ChunkTranslator.Kind.POI.directory()), chunks, offsetChunksX, offsetChunksZ,
					request.sourceDataVersion(), done -> {
					});
		}
		checkHeight(request, region);
		PrebuiltManifest ready = manifest
				.withMeasuredHeight(region.lowestSectionY(), region.highestContentSectionY())
				.withChunkDone(chunks.size()).toReady();
		write(directory, ready);
		remember(request, ready);
	}

	private Path layer(Request request, ChunkTranslator.Kind kind) {
		return request.sourceDirectory().resolve(kind.directory());
	}

	private void reportProgress(Path directory, PrebuiltManifest base, int done) {
		if (done % PROGRESS_INTERVAL != 0) {
			return;
		}
		try {
			write(directory, base.withChunkDone(done));
		} catch (IOException failure) {
			RogueEngine.LOGGER.warn("Could not record prebuilt progress in {}: {}", directory, failure.getMessage());
		}
	}

	/**
	 * The compile keeps the source {@code Y} values, so terrain above the intended dimension ceiling
	 * would be clipped silently at creation time. Failing here states the measured top instead.
	 */
	private void checkHeight(Request request, ChunkTranslator.Summary region) throws IOException {
		int measuredTop = region.highestContentSectionY() * SECTION_BLOCKS + SECTION_BLOCKS - 1;
		Optional<Integer> ceiling = request.heightCeiling();
		if (ceiling.isPresent() && measuredTop > ceiling.get()) {
			throw new IOException("terrain reaches y=" + measuredTop + " but the target dimension ends at y="
					+ ceiling.get() + "; raise the dimension type height by " + (measuredTop - ceiling.get())
					+ " blocks");
		}
	}

	private void markFailed(Request request, Path directory, Throwable failure) {
		try {
			Files.createDirectories(directory);
			PrebuiltManifest base = PrebuiltManifest.read(directory.resolve(PrebuiltManifest.FILE_NAME))
					.orElseGet(() -> PrebuiltManifest.compiling(request.sourceHash(), request.anchor(),
							request.bounds(), request.sourceDataVersion(), request.chunks().size()));
			if (base.status() == PrebuiltStatus.READY) {
				return;
			}
			PrebuiltManifest failed = base.toFailed(describe(failure));
			write(directory, failed);
			remember(request, failed);
		} catch (IOException | RuntimeException cleanup) {
			RogueEngine.LOGGER.warn("Could not record the prebuilt failure for {}: {}", request.sourceId(),
					cleanup.getMessage());
		}
	}

	private static String describe(Throwable failure) {
		Throwable root = failure;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		String message = root.getMessage();
		return message == null || message.isBlank() ? root.getClass().getSimpleName() : message;
	}

	private void write(Path directory, PrebuiltManifest manifest) throws IOException {
		manifest.writeAtomic(directory.resolve(PrebuiltManifest.FILE_NAME));
		if (observer != null) {
			observer.accept(manifest);
		}
	}

	private PrebuiltIndex loadIndex() {
		try {
			return PrebuiltIndex.read(indexFile()).orElseGet(PrebuiltIndex::empty);
		} catch (IOException failure) {
			RogueEngine.LOGGER.warn("Could not read the prebuilt index: {}", failure.getMessage());
			return PrebuiltIndex.empty();
		}
	}

	private Path indexFile() {
		return cacheRoot.resolve(PrebuiltIndex.FILE_NAME);
	}

	private synchronized void remember(Request request, PrebuiltManifest manifest) {
		try {
			Files.createDirectories(cacheRoot);
			PrebuiltIndex.Entry entry = new PrebuiltIndex.Entry(request.sourceId(), request.sourceHash(),
					request.anchor(), request.cacheKey(), manifest.status(), manifest.chunkTotal(),
					manifest.error(), System.currentTimeMillis());
			loadIndex().withEntry(entry).writeAtomic(indexFile());
		} catch (IOException failure) {
			RogueEngine.LOGGER.warn("Could not update the prebuilt index for {}: {}", request.sourceId(),
					failure.getMessage());
		}
	}

	/**
	 * Removes everything no PREBUILT scene or imported source refers to any more, including directories the
	 * index never heard of and the raw copies inside them.
	 */
	public synchronized List<String> prune(Set<String> referencedCacheKeys) throws IOException {
		PrebuiltIndex index = loadIndex();
		List<String> removed = new ArrayList<>();
		for (PrebuiltIndex.Entry entry : index.entries()) {
			if (referencedCacheKeys.contains(entry.cacheKey())) {
				continue;
			}
			if (!PrebuiltManifest.isUsableCacheKey(entry.cacheKey())) {
				// An index is a file on disk, so a key that is not one directory name is dropped from the index
				// rather than resolved: following it would delete whatever tree it pointed at.
				RogueEngine.LOGGER.warn("Ignoring prebuilt index entry with an unusable cache key: {}",
						entry.cacheKey());
				removed.add(entry.cacheKey());
				continue;
			}
			PrebuiltPlacement.deleteDirectory(directory(entry.cacheKey()));
			removed.add(entry.cacheKey());
		}
		if (Files.isDirectory(cacheRoot)) {
			List<String> directories;
			try (java.util.stream.Stream<Path> children = Files.list(cacheRoot)) {
				directories = children.filter(path -> Files.isDirectory(path))
						.map(path -> path.getFileName().toString()).toList();
			}
			for (String name : directories) {
				if (referencedCacheKeys.contains(name) || removed.contains(name)) {
					continue;
				}
				PrebuiltPlacement.deleteDirectory(cacheRoot.resolve(name));
				removed.add(name);
			}
		}
		if (!removed.isEmpty()) {
			PrebuiltIndex updated = index;
			for (String cacheKey : removed) {
				updated = updated.withoutEntry(cacheKey);
			}
			updated.writeAtomic(indexFile());
		}
		return List.copyOf(removed);
	}

	/** Blocks until every queued compile settled. Used by tests and the smoke script. */
	public boolean awaitIdle(long timeoutMillis) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
		while (outstanding.get() > 0) {
			if (System.nanoTime() >= deadline) {
				return false;
			}
			Thread.sleep(10L);
		}
		return true;
	}

	@Override
	public void close() {
		workers.shutdownNow();
		try {
			workers.awaitTermination(5L, TimeUnit.SECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
