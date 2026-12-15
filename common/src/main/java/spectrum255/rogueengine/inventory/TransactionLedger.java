package spectrum255.rogueengine.inventory;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * The in-memory half of a player's inventory transaction: which sessions still owe a settlement, which bodies were
 * rewritten and are waiting to reach disk, which teleport is being awaited, and whose death this engine owns. It is
 * a pure extraction of the five tables {@link PlayerInventoryService} used to hold inline, so the bookkeeping can be
 * reasoned about and tested apart from the server, the store, and the NBT snapshots.
 *
 * <p>Nothing here decides what a transaction means; {@link InventoryRecoveryPolicy} and {@link BodyFlushPolicy} do
 * that. The ledger only stores and transitions state, and every method is safe to call off the settlement path so a
 * disconnect, a teleport or a death can arm or retire the same keys independently.</p>
 */
public final class TransactionLedger {
	private final Set<UUID> pendingSettlements = ConcurrentHashMap.newKeySet();
	private final Set<UUID> pendingBodyWrites = ConcurrentHashMap.newKeySet();
	private final Map<UUID, ResourceKey<Level>> awaitedTeleports = new ConcurrentHashMap<>();
	private final Set<UUID> managedDeaths = ConcurrentHashMap.newKeySet();
	private final Map<UUID, PlayerInventorySnapshot> deathInventories = new ConcurrentHashMap<>();

	// --- pending settlements -------------------------------------------------

	public void markPendingSettlement(UUID playerId) {
		pendingSettlements.add(playerId);
	}

	public boolean hasPendingSettlement(UUID playerId) {
		return pendingSettlements.contains(playerId);
	}

	public void clearPendingSettlement(UUID playerId) {
		pendingSettlements.remove(playerId);
	}

	// --- pending body writes -------------------------------------------------

	public void markBodyWrite(UUID playerId) {
		pendingBodyWrites.add(playerId);
	}

	public boolean hasPendingBodyWrites() {
		return !pendingBodyWrites.isEmpty();
	}

	/** A snapshot of the players whose bodies still owe a flush, so the caller can filter and then drain it. */
	public Set<UUID> pendingBodyWrites() {
		return Set.copyOf(pendingBodyWrites);
	}

	public void clearBodyWrites() {
		pendingBodyWrites.clear();
	}

	// --- awaited teleports ---------------------------------------------------

	public void awaitTeleport(UUID playerId, ResourceKey<Level> target) {
		awaitedTeleports.put(playerId, target);
	}

	public ResourceKey<Level> awaitedTeleport(UUID playerId) {
		return awaitedTeleports.get(playerId);
	}

	public boolean isAwaitingTeleport(UUID playerId) {
		return awaitedTeleports.containsKey(playerId);
	}

	public void clearAwaitedTeleport(UUID playerId) {
		awaitedTeleports.remove(playerId);
	}

	// --- managed deaths ------------------------------------------------------

	public void markManagedDeath(UUID playerId) {
		managedDeaths.add(playerId);
	}

	public void clearManagedDeath(UUID playerId) {
		managedDeaths.remove(playerId);
	}

	public boolean isManagedDeath(UUID playerId) {
		return managedDeaths.contains(playerId);
	}

	// --- death inventories ---------------------------------------------------

	public void captureDeathInventory(UUID playerId, PlayerInventorySnapshot snapshot) {
		deathInventories.put(playerId, snapshot);
	}

	public PlayerInventorySnapshot releaseDeathInventory(UUID playerId) {
		return deathInventories.remove(playerId);
	}

	/**
	 * Drops everything this ledger holds for a player who left. Their records stay on disk and are resolved again on
	 * the next join, so a disconnect in the middle of a teleport cannot strand a session.
	 */
	public void forget(UUID playerId) {
		clearAwaitedTeleport(playerId);
		clearPendingSettlement(playerId);
		releaseDeathInventory(playerId);
		clearManagedDeath(playerId);
	}
}
