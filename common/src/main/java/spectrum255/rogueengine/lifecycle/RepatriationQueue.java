package spectrum255.rogueengine.lifecycle;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import net.minecraft.server.level.ServerPlayer;

import spectrum255.rogueengine.persistence.PlayerReferenceScanner;
import spectrum255.rogueengine.runtime.ServerRuntime;

/**
 * The players who logged out inside a box that is going away, and the box each of them has to leave. Same lifecycle
 * as the other engine tables: written by the boot restore for a box that stayed out and by the lifecycle services
 * for a box that is archived or destroyed, dropped when the server stops, and consumed exactly once so a player is
 * repatriated a single time.
 */
public final class RepatriationQueue {
	private static final Map<UUID, UUID> PENDING = new ConcurrentHashMap<>();

	private RepatriationQueue() {
	}

	public static void enqueue(UUID playerId, UUID instanceId) {
		PENDING.put(playerId, instanceId);
	}

	/**
	 * Books everyone the player data still puts inside a box that is going away, so their next join walks them back
	 * out instead of leaving them at box coordinates in the fallback dimension. The online-occupancy checks a box
	 * lifecycle runs cannot see these players: they are not online, but the dimension they logged out in is the one
	 * being unloaded.
	 *
	 * <p>Players who are online are skipped on purpose: their file on disk is whatever the last autosave or quit
	 * left there, and booking a player who has long since moved on to another box would evict them from <em>that</em>
	 * box on their next join. An offline player's file is accurate, and a player who logs in consumes the booking
	 * then and there.</p>
	 *
	 * @return how many players were booked
	 */
	public static int bookStrandedPlayers(ServerRuntime runtime, UUID instanceId) {
		Set<UUID> online = runtime.server().getPlayerList().getPlayers().stream().map(ServerPlayer::getUUID)
				.collect(Collectors.toSet());
		Set<UUID> saved = PlayerReferenceScanner.playersSavedInFamily(runtime.playerDataDirectory(), instanceId);
		saved.removeAll(online);
		for (UUID playerId : saved) {
			enqueue(playerId, instanceId);
		}
		return saved.size();
	}

	public static Optional<UUID> dequeue(UUID playerId) {
		return Optional.ofNullable(PENDING.remove(playerId));
	}

	public static void clear(UUID instanceId) {
		PENDING.values().removeIf(instanceId::equals);
	}

	public static Collection<UUID> pending() {
		return List.copyOf(PENDING.keySet());
	}

	public static void clearAll() {
		PENDING.clear();
	}
}
