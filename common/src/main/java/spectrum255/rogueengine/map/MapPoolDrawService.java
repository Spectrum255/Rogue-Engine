package spectrum255.rogueengine.map;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.persistence.AtomicFiles;

public final class MapPoolDrawService {
	private static final long MIX = 0x9E3779B97F4A7C15L;
	private static final Gson GSON = new Gson();

	private MapPoolDrawService() {
	}

	public static DrawResult draw(MapPool pool, String poolHash, long seed, UUID instanceId, Identifier poolId,
			MapPool.SelectionRange templateRange, SelectionRequest request, Map<Identifier, Set<Identifier>> tagScenes,
			MapPoolDrawState persistedState) {
		pool.validate().getOrThrow();
		Objects.requireNonNull(poolHash, "poolHash");
		Objects.requireNonNull(instanceId, "instanceId");
		Objects.requireNonNull(poolId, "poolId");
		Objects.requireNonNull(templateRange, "templateRange");
		Objects.requireNonNull(request, "request");
		List<MapPool.WeightedScene> candidates = pool.entries().stream()
				.filter(entry -> matches(pool.defaultRange(), entry.sceneId(), tagScenes))
				.filter(entry -> matches(templateRange, entry.sceneId(), tagScenes))
				.filter(entry -> matches(request.toRange(), entry.sceneId(), tagScenes))
				.toList();
		if (candidates.isEmpty()) {
			throw new IllegalArgumentException("Map pool selection range is empty");
		}

		long cycle = 0L;
		List<Identifier> remaining = new ArrayList<>(candidates.stream().map(MapPool.WeightedScene::sceneId).toList());
		if (pool.repeatPolicy() == MapPool.RepeatPolicy.CYCLE_NO_REPEAT && persistedState != null
				&& persistedState.poolId().equals(poolId) && persistedState.poolHash().equals(poolHash)) {
			cycle = persistedState.cycle();
			remaining = new ArrayList<>(persistedState.remaining());
		}

		Set<Identifier> remainingSet = new HashSet<>(remaining);
		List<MapPool.WeightedScene> eligible = candidates.stream()
				.filter(entry -> remainingSet.contains(entry.sceneId()))
				.toList();
		if (eligible.isEmpty()) {
			cycle++;
			remaining = new ArrayList<>(candidates.stream().map(MapPool.WeightedScene::sceneId).toList());
			remainingSet.clear();
			remainingSet.addAll(remaining);
			eligible = candidates;
		}

		long mixedSeed = drawSeed(seed, poolHash, poolId, instanceId, cycle);
		Random random = new Random(mixedSeed);
		MapPool.WeightedScene selected = weighted(eligible, random);
		remaining.remove(selected.sceneId());
		MapSelection selection = new MapSelection(poolId, poolHash, selected.sceneId(), selected.weight(), seed, cycle);
		MapPoolDrawState nextState = new MapPoolDrawState(poolId, poolHash, List.copyOf(remaining), cycle);
		return new DrawResult(selection, nextState);
	}

	/**
	 * The seed the weighted roll reads, which has to carry more than the box seed.
	 *
	 * <p>Every box created from one profile inherits that profile's seed, so seeding a draw with it alone made the
	 * first box, the tenth box and the retry of a failed one all pick the same scene. The instance is what tells two
	 * boxes apart, and the cycle is what tells a pool's second pass from its first: without them {@code cycle_no_repeat}
	 * would replay the same draw order every cycle, which is a permutation rather than a shuffle.</p>
	 */
	static long drawSeed(long seed, String poolHash, Identifier poolId, UUID instanceId, long cycle) {
		long instance = instanceId.getMostSignificantBits()
				^ Long.rotateLeft(instanceId.getLeastSignificantBits(), 32);
		return mix64(seed ^ (poolHash.hashCode() * MIX) ^ (poolId.hashCode() * MIX)
				^ Long.rotateLeft(instance * MIX, 17) ^ Long.rotateLeft(cycle * MIX, 31));
	}

	private static long mix64(long value) {
		value = (value ^ (value >>> 30)) * 0xBF58476D1CE4E5B9L;
		value = (value ^ (value >>> 27)) * 0x94D049BB133111EBL;
		return value ^ (value >>> 31);
	}

	private static boolean matches(MapPool.SelectionRange range, Identifier sceneId, Map<Identifier, Set<Identifier>> tagScenes) {
		if (range.isAll()) {
			return true;
		}
		Set<Identifier> allowed = new HashSet<>(range.sceneIds());
		for (Identifier tag : range.tags()) {
			allowed.addAll(tagScenes.getOrDefault(tag, Set.of()));
		}
		return allowed.contains(sceneId);
	}

	private static MapPool.WeightedScene weighted(List<MapPool.WeightedScene> entries, Random random) {
		long total = entries.stream().mapToLong(MapPool.WeightedScene::weight).sum();
		if (total <= 0) {
			throw new IllegalArgumentException("Map pool total weight must be positive");
		}
		long roll = Math.min(total - 1, (long) (random.nextDouble() * total));
		for (MapPool.WeightedScene entry : entries) {
			roll -= entry.weight();
			if (roll < 0) {
				return entry;
			}
		}
		return entries.getLast();
	}

	public static void saveState(Path file, MapPoolDrawState state) throws IOException {
		Objects.requireNonNull(file, "file");
		Objects.requireNonNull(state, "state");
		JsonObject root = new JsonObject();
		root.addProperty("pool_id", state.poolId().toString());
		root.addProperty("pool_hash", state.poolHash());
		JsonArray remaining = new JsonArray();
		state.remaining().forEach(id -> remaining.add(id.toString()));
		root.add("remaining", remaining);
		root.addProperty("cycle", state.cycle());
		AtomicFiles.writeAtomic(file, GSON.toJson(root).getBytes(StandardCharsets.UTF_8));
	}

	public static Optional<MapPoolDrawState> loadState(Path file, Identifier expectedPoolId) throws IOException {
		Objects.requireNonNull(file, "file");
		Objects.requireNonNull(expectedPoolId, "expectedPoolId");
		byte[] content = AtomicFiles.readIfPresent(file);
		if (content == null) {
			return Optional.empty();
		}
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(new String(content, StandardCharsets.UTF_8));
		} catch (JsonSyntaxException exception) {
			throw new IOException("Corrupt map pool draw state", exception);
		}
		if (!parsed.isJsonObject()) {
			throw new IOException("Invalid map pool draw state");
		}
		JsonObject root = parsed.getAsJsonObject();
		Identifier poolId;
		String poolHash;
		List<Identifier> remaining = new ArrayList<>();
		long cycle;
		try {
			poolId = Identifier.parse(root.get("pool_id").getAsString());
			poolHash = root.get("pool_hash").getAsString();
			for (JsonElement element : root.getAsJsonArray("remaining")) {
				remaining.add(Identifier.parse(element.getAsString()));
			}
			cycle = root.get("cycle").getAsLong();
		} catch (RuntimeException exception) {
			throw new IOException("Malformed map pool draw state", exception);
		}
		if (!poolId.equals(expectedPoolId)) {
			throw new IOException("Map pool draw state ID mismatch");
		}
		return Optional.of(new MapPoolDrawState(poolId, poolHash, List.copyOf(remaining), cycle));
	}

	public record DrawResult(MapSelection selection, MapPoolDrawState nextState) {
	}
}
