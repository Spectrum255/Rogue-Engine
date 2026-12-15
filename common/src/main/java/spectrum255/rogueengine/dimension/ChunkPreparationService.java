package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.SpawnSafety;
import spectrum255.rogueengine.profile.EngineSettings;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.PerformanceBudget;
import spectrum255.rogueengine.runtime.PerformanceMetrics;

public final class ChunkPreparationService {
	private final Supplier<EngineSettings> settings;
	private final PerformanceMetrics metrics;
	private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
	private final Map<TicketKey, Integer> ticketReferences = new ConcurrentHashMap<>();

	public ChunkPreparationService(Supplier<EngineSettings> settings) {
		this(settings, new PerformanceMetrics());
	}

	public ChunkPreparationService(Supplier<EngineSettings> settings, PerformanceMetrics metrics) {
		this.settings = settings;
		this.metrics = metrics;
	}

	@FunctionalInterface
	public interface TeleportCompletion {
		void complete(BlockPos target);
	}

	public void prepare(ServerPlayer player, ServerLevel level, BlockPos target, int radius, TeleportCompletion completion) {
		prepare(player, level, target, radius, true, completion);
	}

	/**
	 * Starts preparing a teleport. A newer request for the same player supersedes the previous one instead of
	 * failing, because datapacks and other mods can move players at any time and a stale preparation must never
	 * teleport them somewhere they no longer asked for.
	 */
	public void prepare(ServerPlayer player, ServerLevel level, BlockPos target, int radius, boolean searchSafeSpawn,
			TeleportCompletion completion) {
		UUID playerId = player.getUUID();
		cancel(playerId);
		ChunkPos center = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);
		EngineSettings current = settings.get();
		Pending task = new Pending(player, level, target, radius, completion,
				current.preloadChunksPerTick(), current.preloadTimeoutSeconds(), current.preloadTickBudgetMs());
		task.searching = searchSafeSpawn;
		task.positions = searchSafeSpawn ? List.of(center) : preloadPositions(center, radius);
		acquireTicket(level, center, Math.max(1, radius));
		pending.put(playerId, task);
		Diagnostics.trace(Channel.PREPARATION, "start player={} dimension={} target={} radius={} chunks={} perTick={} budgetMs={} timeout={}s",
				playerId, level.dimension().identifier(), target, radius, task.positions.size(),
				task.chunksPerTick, task.tickBudgetMs, task.timeoutSeconds);
	}

	public boolean cancel(UUID playerId) {
		Pending task = pending.remove(playerId);
		if (task == null) {
			return false;
		}
		Diagnostics.trace(Channel.PREPARATION, "cancelled player={} at chunk {}/{} after {}ms", playerId, task.index,
				task.positions.size(), Diagnostics.millisSince(task.startedAt));
		task.cancelled = true;
		releaseTicket(task);
		return true;
	}

	/**
	 * Whether a teleport is still on its way into any of these dimensions. Called with a whole box family rather
	 * than one level: isolating the dimensions around a box means an in-flight load into its nether is just as much
	 * a reason not to archive the box as a load into the box itself.
	 */
	public boolean hasPending(Collection<ServerLevel> levels) {
		return pending.values().stream().anyMatch(task -> levels.contains(task.level));
	}

	/**
	 * Whether a player already has chunks on their way. A portal that keeps being refused must not restart the same
	 * load every tick, because restarting resets the timeout and the load never finishes.
	 */
	public boolean isPending(UUID playerId) {
		return pending.containsKey(playerId);
	}

	public void tick() {
		for (Pending task : List.copyOf(pending.values())) {
			if (task.cancelled || pending.get(task.player.getUUID()) != task) {
				continue;
			}
			UUID playerId = task.player.getUUID();
			try {
				task.ticks++;
				if (task.player.isRemoved() || task.player.level().getServer() == null
						|| task.level.getServer() == null || task.level.getServer().getLevel(task.level.dimension()) != task.level) {
					throw new IllegalStateException("Target player or dimension is no longer available");
				}
				if (System.nanoTime() - task.startedAt > task.timeoutSeconds * 1_000_000_000L) {
					throw new IllegalStateException("Spawn chunk preparation timed out");
				}
				int started = 0;
				PerformanceBudget tickBudget = new PerformanceBudget(task.tickBudgetMs, System::nanoTime);
				while (started < task.chunksPerTick && task.index < task.positions.size() && tickBudget.allowsMore()) {
					ChunkPos chunk = task.positions.get(task.index);
					// getChunkNow answers only a chunk that is already full and in memory, and never waits. The
					// getChunkFuture/getChunk pair is the trap here: called from this thread both run managedBlock
					// and wait for generation to finish, which turned a 25 chunk preload into one 18 second server
					// stall that timed the teleporting player's connection out.
					ChunkAccess ready = task.level.getChunkSource().getChunkNow(chunk.x(), chunk.z());
					if (ready == null) {
						// No holder yet, or not full yet - including the "Unloaded chunk" state of a box whose
						// players were just evacuated and reset. The ticket taken for this task pulls the chunk
						// back, so this is work still on its way and the task waits for the next tick.
						task.unloadedWaits++;
						if (task.unloadedReportedAt != task.index) {
							task.unloadedReportedAt = task.index;
							Diagnostics.trace(Channel.PREPARATION,
									"chunk {} of {} not ready yet, waiting on the ticket player={}",
									chunk, task.positions.size(), playerId);
						}
						break;
					}
					started++;
					if (task.searching) {
						task.target = findSafeSpawn(task.level, chunk);
						task.searching = false;
						task.positions = preloadPositions(new ChunkPos(task.target.getX() >> 4, task.target.getZ() >> 4), task.radius);
						task.index = 0;
					} else {
						task.index++;
					}
				}
				if (!task.searching && task.index >= task.positions.size() && settle(task)) {
					metrics.recordPreparation(System.nanoTime() - task.startedAt, true);
					Diagnostics.trace(Channel.PREPARATION, "ready player={} dimension={} spawn={} ticks={} waited={}ms unloadedWaits={}",
							playerId, task.level.dimension().identifier(), task.target, task.ticks,
							Diagnostics.millisSince(task.startedAt), task.unloadedWaits);
					task.completion.complete(task.target);
				}
			} catch (Exception exception) {
				if (!settle(task)) {
					// The task was already dropped, which means the failure came after the preparation reported -
					// the player has no task left to retry and no message to read, so this line is the only trace.
					RogueEngine.LOGGER.error("Teleport preparation into {} for {} failed after its task was already dropped",
							task.level.dimension().identifier(), playerId, exception);
					// A superseded or cancelled task normally means the player already moved, so only the case where
					// they never reached the target box gets a chat line; without it an enter that silently did not
					// happen is visible only in the server log.
					if (!task.player.isRemoved() && !task.level.dimension().equals(task.player.level().dimension())) {
						task.player.sendSystemMessage(Component.literal(
								"Teleport preparation stopped before you arrived. Nothing was lost; try entering again."));
					}
					continue;
				}
				metrics.recordPreparation(System.nanoTime() - task.startedAt, false);
				// Not gated on the developer switch: a preparation that gave up is a player visible failure, and
				// without this line the only trace of it is the chat message they may already have walked away from.
				RogueEngine.LOGGER.warn("Teleport preparation into {} for {} gave up after {}ms ({}): {}",
						task.level.dimension().identifier(), playerId, Diagnostics.millisSince(task.startedAt),
						exception.getClass().getSimpleName(), exception.getMessage());
				Diagnostics.trace(Channel.PREPARATION, "failed player={} dimension={} ticks={} chunks={}/{} waited={}ms unloadedWaits={}",
						playerId, task.level.dimension().identifier(), task.ticks, task.index, task.positions.size(),
						Diagnostics.millisSince(task.startedAt), task.unloadedWaits);
				task.player.sendSystemMessage(Component.literal("Teleport preparation failed: " + exception.getMessage()));
			}
		}
	}

	/**
	 * Drops the task before it can report anything, so a teleport that was superseded or cancelled while its
	 * chunks were loading never reaches the completion that would move the player again.
	 */
	private boolean settle(Pending task) {
		if (!pending.remove(task.player.getUUID(), task)) {
			return false;
		}
		task.cancelled = true;
		releaseTicket(task);
		return true;
	}

	private List<ChunkPos> preloadPositions(ChunkPos center, int radius) {
		List<ChunkPos> positions = new ArrayList<>();
		for (int x = -radius; x <= radius; x++) {
			for (int z = -radius; z <= radius; z++) {
				positions.add(new ChunkPos(center.x() + x, center.z() + z));
			}
		}
		return List.copyOf(positions);
	}

	private BlockPos findSafeSpawn(ServerLevel level, ChunkPos chunk) {
		int minY = level.getMinY();
		int maxY = level.getMaxY();
		int startY = Math.max(minY + 1, Math.min(maxY - 3, level.getChunkSource().getGenerator().getSpawnHeight(level)));
		for (int y = startY; y < maxY - 1; y++) {
			BlockPos pos = new BlockPos(chunk.getMiddleBlockX(), y, chunk.getMiddleBlockZ());
			if (SpawnSafety.isSafe(level, pos)) {
				return pos;
			}
		}
		for (int y = minY + 1; y < startY; y++) {
			BlockPos pos = new BlockPos(chunk.getMiddleBlockX(), y, chunk.getMiddleBlockZ());
			if (SpawnSafety.isSafe(level, pos)) {
				return pos;
			}
		}
		throw new IllegalStateException("No safe spawn found in chunk " + chunk);
	}

	private void acquireTicket(ServerLevel level, ChunkPos center, int radius) {
		TicketKey key = new TicketKey(level.dimension(), center, radius);
		if (ticketReferences.merge(key, 1, Integer::sum) == 1) {
			level.getChunkSource().addTicketWithRadius(TicketType.PLAYER_LOADING, center, radius);
		}
	}

	private void releaseTicket(Pending task) {
		int radius = Math.max(1, task.radius);
		TicketKey key = new TicketKey(task.level.dimension(), task.center, radius);
		Integer remaining = ticketReferences.computeIfPresent(key, (ignored, count) -> count <= 1 ? null : count - 1);
		if (remaining == null) {
			task.level.getChunkSource().removeTicketWithRadius(TicketType.PLAYER_LOADING, task.center, radius);
		}
	}

	private record TicketKey(ResourceKey<Level> dimension, ChunkPos center, int radius) {
	}

	private static final class Pending {
		private final ServerPlayer player;
		private final ServerLevel level;
		private final ChunkPos center;
		private final int radius;
		private final TeleportCompletion completion;
		private final int chunksPerTick;
		private final int timeoutSeconds;
		private final int tickBudgetMs;
		private final long startedAt = System.nanoTime();
		private boolean cancelled;
		private BlockPos target;
		private List<ChunkPos> positions;
		private int index;
		private boolean searching;
		private int ticks;
		private int unloadedWaits;
		private int unloadedReportedAt = -1;

		private Pending(ServerPlayer player, ServerLevel level, BlockPos target, int radius, TeleportCompletion completion,
				int chunksPerTick, int timeoutSeconds, int tickBudgetMs) {
			this.player = player;
			this.level = level;
			this.center = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);
			this.target = target;
			this.radius = radius;
			this.completion = completion;
			this.chunksPerTick = chunksPerTick;
			this.timeoutSeconds = timeoutSeconds;
			this.tickBudgetMs = tickBudgetMs;
		}
	}
}
