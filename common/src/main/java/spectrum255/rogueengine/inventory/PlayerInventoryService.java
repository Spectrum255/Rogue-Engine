package spectrum255.rogueengine.inventory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.DimensionSeeds;
import spectrum255.rogueengine.dimension.FamilyKeys;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.instance.BoxState;
import spectrum255.rogueengine.map.VanillaPlayerSceneStateAccess;
import spectrum255.rogueengine.mixin.PlayerListSaveInvoker;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.ServerRuntime;

/**
 * Moves player inventories across box sessions as a two phase transaction. The ENTERING and EXITING phases only
 * record the intent, {@code transitionApplied} records that the inventories were really rewritten, and the
 * settlement to a stable phase happens after the teleport finished and takes the mutated body to disk with it.
 * Any teleport that interrupts the sequence - a datapack running {@code /tp @a}, a rejected transition or a
 * crash - therefore leaves a record that {@link InventoryRecoveryPolicy} can resolve exactly once instead of
 * losing or duplicating items.
 */
public final class PlayerInventoryService {
	private final ServerRuntime runtime;
	private final PlayerInventoryStore store;
	private final TransactionLedger ledger = new TransactionLedger();
	// A single monotonic transaction id, shared across every player and box so the store's staging commit can tell a
	// fresh steady write from one a later transition already superseded. Written onto the record, never compared to
	// wall-clock time, so a reboot that restarts the counter cannot resurrect an already-committed staging file.
	private final java.util.concurrent.atomic.AtomicLong txSeq = new java.util.concurrent.atomic.AtomicLong();

	public PlayerInventoryService(ServerRuntime runtime, PlayerInventoryStore store) {
		this.runtime = runtime;
		this.store = store;
	}

	/**
	 * Opens the transaction for a teleport the caller is about to perform. Nothing is applied to the
	 * inventories here; {@link #afterTeleport} settles it once the player really arrived.
	 */
	public boolean beginTeleport(ServerPlayer player, ResourceKey<Level> target) throws IOException {
		assertServerThread();
		ResourceKey<Level> source = player.level().dimension();
		if (source.equals(target)) {
			return false;
		}
		// A box's body and its satellites are one inventory namespace, so nothing of the player's crosses a door
		// here. A transaction opened anyway runs the leave and the enter against the same session record, which
		// flips it to ENTERING with the box's own dimension as its destination; the next move out of a satellite
		// then demands a stable phase from that record, the exception is swallowed by the caller, and the session
		// is left holding an external baseline that clears the player's items on their next visit.
		if (staysInOneBox(source, target)) {
			return false;
		}
		BoxDefinition leaving = isDynamic(source) ? definitionFor(source) : null;
		BoxDefinition entering = isDynamic(target) ? definitionFor(target) : null;
		if (leaving == null && entering == null) {
			return false;
		}
		ledger.awaitTeleport(player.getUUID(), target);
		try {
			// Close whatever an interrupting teleport left half done before opening a new transaction, otherwise
			// the stale record would be settled in the middle of this one and could hand the same items back twice.
			recover(player);
			PlayerInventoryRecord left = leaving == null ? null : beginLeave(player, leaving, target);
			if (entering != null) {
				BoxProfile profile = entering.profile(runtime.server().registryAccess());
				// A box that keeps no copies has no external half to park, so the body is not captured for it.
				beginEnter(player, entering, profile, target,
						profile.dimensions().enabled() ? outsideBaseline(player, left) : PlayerInventorySnapshot.empty());
			}
			return true;
		} catch (Exception exception) {
			abort(player);
			throw exception;
		}
	}

	/**
	 * The inventory the new box session stores as its external half. On a box to box move the old box has not
	 * given anything back yet, so its pending leave record decides instead of what the player happens to wear.
	 */
	private PlayerInventorySnapshot outsideBaseline(ServerPlayer player, PlayerInventoryRecord left) {
		if (left == null) {
			return PlayerInventorySnapshot.capture(player);
		}
		return switch (InventoryTransferPolicy.outsideBaseline(leavePlan(left))) {
			case STORED -> left.outside();
			case EMPTY -> PlayerInventorySnapshot.empty();
			case CURRENT -> PlayerInventorySnapshot.capture(player);
		};
	}

	public boolean beforeTeleport(ServerPlayer player, TeleportTransition transition) {
		UUID playerId = player.getUUID();
		ResourceKey<Level> source = player.level().dimension();
		ResourceKey<Level> target = transition.newLevel().dimension();
		TeleportArbitrationPolicy.Decision decision = TeleportArbitrationPolicy.evaluate(target,
				ledger.awaitedTeleport(playerId), inventoryNamespace(source).equals(inventoryNamespace(target)));
		if (decision != TeleportArbitrationPolicy.Decision.SUPERSEDE) {
			return true;
		}
		try {
			ledger.clearAwaitedTeleport(playerId);
			if (runtime.preparation().cancel(playerId)) {
				RogueEngine.LOGGER.info("Dropped queued box teleport for {} after an external teleport", playerId);
			}
			settle(player);
			beginTeleport(player, target);
			return true;
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Inventory transition could not be opened for {} and the teleport proceeds untracked",
					playerId, exception);
			abort(player);
			return true;
		}
	}

	public void afterTeleport(ServerPlayer player, boolean accepted) {
		if (accepted) {
			runtime.playerStates().commitEntry(new VanillaPlayerSceneStateAccess(player));
			runtime.respawns().afterDimensionTransition(player);
		}
		// Only the teleport that carried the player into the awaited dimension retires the intent, so a move
		// nested inside the vanilla transition cannot make our own arrival look like an external one.
		if (TeleportArbitrationPolicy.fulfillsTransaction(ledger.awaitedTeleport(player.getUUID()), player.level().dimension())) {
			ledger.clearAwaitedTeleport(player.getUUID());
		}
		try {
			settle(player);
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to settle inventory transition for {}", player.getUUID(), exception);
		}
	}

	/**
	 * Resolves every pending record of the player against the dimension they currently occupy. Used both to
	 * finish a teleport and to repair a transaction that an interrupting teleport or a crash left behind.
	 */
	public void recover(ServerPlayer player) {
		ledger.markPendingSettlement(player.getUUID());
		try {
			settle(player);
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to recover inventory records for {}", player.getUUID(), exception);
		}
	}

	public void recoverOnJoin(ServerPlayer player) {
		ledger.clearAwaitedTeleport(player.getUUID());
		recover(player);
		runtime.server().schedule(runtime.server().wrapRunnable(() -> recoverOrphanedBoxSession(player)));
	}

	/**
	 * Hands back the sessions of boxes that disappeared, without waiting for the player to rejoin. The awaited
	 * teleport intent is deliberately left alone: unlike a fresh join, this player may be in the middle of one,
	 * and {@link #recoverOrphanedBoxSession} already stands down while it is.
	 */
	public void settleStrandedSessions(ServerPlayer player) {
		assertServerThread();
		recover(player);
		recoverOrphanedBoxSession(player);
	}

	/**
	 * Returns the parked external inventories of a destroyed box to the players who are online. The records stay
	 * in the store - the quarantine only took copies - so offline players are settled by {@link #recoverOnJoin}
	 * instead. Called once the destroy has committed, and never allowed to undo it: a single player's failure is
	 * reported and the rest still get their items.
	 */
	public void returnSessionsOfDestroyedBox(UUID instanceId) {
		assertServerThread();
		List<UUID> affected;
		try {
			affected = store.playersWithSession(instanceId);
		} catch (IOException exception) {
			RogueEngine.LOGGER.error("Could not list the inventory sessions of destroyed box {}", instanceId, exception);
			return;
		}
		for (UUID playerId : affected) {
			ServerPlayer player = runtime.server().getPlayerList().getPlayer(playerId);
			if (player == null) {
				continue;
			}
			try {
				settleStrandedSessions(player);
			} catch (Exception exception) {
				RogueEngine.LOGGER.error("Could not return the inventory of player {} from destroyed box {}",
						playerId, instanceId, exception);
			}
		}
		RogueEngine.LOGGER.info("Box {} destroyed: {} player inventory session(s) retained for return",
				instanceId, affected.size());
	}

	/**
	 * Drops the in-memory transaction state of a player who left. Their records stay on disk and are resolved
	 * again by {@link #recoverOnJoin}, so a disconnect in the middle of a teleport cannot strand a session.
	 */
	public void forget(ServerPlayer player) {
		ledger.forget(player.getUUID());
	}

	private void settle(ServerPlayer player) throws IOException {
		UUID playerId = player.getUUID();
		if (!ledger.hasPendingSettlement(playerId)) {
			return;
		}
		ResourceKey<Level> current = player.level().dimension();
		for (PlayerInventoryRecord record : InventoryRecoveryPolicy.staleTransactions(store.list(playerId))) {
			Optional<String> inconsistent = record.inconsistencyReason();
			if (inconsistent.isPresent()) {
				// A row that describes an impossible transaction is skipped rather than resolved: trusting it could
				// hand items to the wrong door, and one bad record must not freeze the rest of the player's boxes.
				RogueEngine.LOGGER.error("Skipping inconsistent inventory record for player {} box {}: {}", playerId,
						record.instanceId(), inconsistent.get());
				continue;
			}
			resolve(player, record, current);
		}
		ledger.clearPendingSettlement(playerId);
		flushBodies();
	}

	private void resolve(ServerPlayer player, PlayerInventoryRecord record, ResourceKey<Level> current) throws IOException {
		InventoryRecoveryPolicy.Outcome outcome = InventoryRecoveryPolicy.recover(record.phase(), record.transitionApplied(),
				InventoryRecoveryPolicy.isInsideBox(record, current), isDynamic(current), record.hasOutside());
		switch (outcome.action()) {
			case NONE -> write(player, record.instanceId(), outcome.phase(), false, record.hasOutside(), record.outside(),
					record.inside(), stableSource(record, outcome.phase()), stableDestination(record, outcome.phase()));
			case APPLY_OUTSIDE -> {
				transfer(player, record, outcome.phase(), record.inside(), () -> record.outside().apply(player));
				announceDestroyedReturn(player, record.instanceId());
			}
			case APPLY_INSIDE -> transfer(player, record, outcome.phase(), record.inside(),
					() -> applyInside(player, record));
			case APPLY_LEAVE_COMPLETION -> completeLeave(player, record, outcome.phase());
		}
		if (outcome.phase() == PlayerInventoryRecord.Phase.IDLE && record.phase() == PlayerInventoryRecord.Phase.ENTERING) {
			runtime.respawns().discardEntry(player, record.instanceId());
			runtime.playerStates().rollbackEntry(new VanillaPlayerSceneStateAccess(player));
		}
	}

	private void beginEnter(ServerPlayer player, BoxDefinition definition, BoxProfile profile,
			ResourceKey<Level> destination, PlayerInventorySnapshot outside) throws IOException {
		PlayerInventoryRecord existing = store.read(player.getUUID(), definition.instanceId()).orElse(null);
		InventoryTransferPolicy.Plan plan = InventoryTransferPolicy.enter(profile.inventory(), existing != null,
				profile.dimensions().enabled());
		PlayerInventorySnapshot inside = existing == null ? PlayerInventorySnapshot.empty() : existing.inside();
		write(player, definition.instanceId(), PlayerInventoryRecord.Phase.ENTERING, false, plan.saveOutside(),
				plan.saveOutside() ? outside : PlayerInventorySnapshot.empty(), inside,
				player.level().dimension(), destination);
		runtime.respawns().captureEntry(player, definition);
		runtime.playerStates().prepareEntry(new VanillaPlayerSceneStateAccess(player), definition.sceneSnapshot());
	}

	private PlayerInventoryRecord beginLeave(ServerPlayer player, BoxDefinition definition, ResourceKey<Level> target)
			throws IOException {
		PlayerInventoryRecord existing = store.read(player.getUUID(), definition.instanceId())
				.orElseThrow(() -> new IllegalStateException("No inventory session exists for this box"));
		if (existing.phase() != PlayerInventoryRecord.Phase.INSIDE) {
			throw new IllegalStateException("Player is not in a stable box inventory session");
		}
		return write(player, definition.instanceId(), PlayerInventoryRecord.Phase.EXITING, false, existing.hasOutside(),
				existing.outside(), PlayerInventorySnapshot.capture(player), BoxInstance.dimensionKey(definition.instanceId()),
				target);
	}

	private void applyInside(ServerPlayer player, PlayerInventoryRecord record) {
		if (record.hasOutside()) {
			record.inside().apply(player);
		} else if (!record.inside().isEmpty()) {
			record.inside().mergeInto(player, player.level(), player.blockPosition());
		}
	}

	private void completeLeave(ServerPlayer player, PlayerInventoryRecord record, PlayerInventoryRecord.Phase target)
			throws IOException {
		InventoryTransferPolicy.Plan plan = leavePlan(record);
		transfer(player, record, target, plan.saveInside() ? record.inside() : PlayerInventorySnapshot.empty(), () -> {
			if (plan.restoreOutside()) {
				record.outside().apply(player);
			} else if (plan.clearIfNoOutside()) {
				PlayerInventorySnapshot.empty().apply(player);
			}
			if (plan.mergeInside() && !record.inside().isEmpty()) {
				record.inside().mergeInto(player, player.level(), player.blockPosition());
			}
		});
		announceDestroyedReturn(player, record.instanceId());
	}

	/**
	 * Marks the transfer applied, performs it, then records the stable phase. The marker goes first because the
	 * body is not something a record can take back: a write that failed <em>after</em> the mutation left an
	 * unflagged record describing work that had already happened, and the retry merged the box contents a second
	 * time. Marking first means a failed write leaves an untouched body and a transfer the record still owes.
	 */
	private void transfer(ServerPlayer player, PlayerInventoryRecord record, PlayerInventoryRecord.Phase phase,
			PlayerInventorySnapshot inside, Runnable mutation) throws IOException {
		long seq = txSeq.incrementAndGet();
		// The marker still goes first and lands durably on the live record: the body is not something a record can
		// take back, so a write that failed after the mutation would otherwise describe work already done. The one
		// addition is that the marker now carries the transaction id, so a later steady commit can be recognised.
		write(player, record.instanceId(), record.phase(), true, record.hasOutside(), record.outside(), inside,
				record.source(), record.destination(), seq);
		mutation.run();
		// The steady phase is staged next to the live record and committed under the same id, so a settle that raced
		// a newer transition (whose marker already bumped the live tx_seq past this one) drops its staging instead of
		// resurrecting an inventory that move replaced. Crash-window semantics match a direct write: the marker is
		// durable before the mutation, and the commit either lands whole or the record stays marked-applied for
		// recovery to finish.
		PlayerInventoryRecord steady = new PlayerInventoryRecord(PlayerInventoryRecord.CURRENT_SCHEMA_VERSION,
				player.getUUID(), record.instanceId(), phase, false, record.hasOutside(), record.outside(), inside,
				stableSource(record, phase), stableDestination(record, phase), seq);
		store.writeStaged(steady);
		store.commitStaged(player.getUUID(), record.instanceId(), seq);
		// The record of what the body now holds is durable, the body itself is not yet.
		ledger.markBodyWrite(player.getUUID());
	}

	/**
	 * Persists the bodies that {@link #transfer} rewrote. Vanilla only saves playerdata on its own clock - every
	 * 6000 ticks, so up to five minutes, plus quit and shutdown - and a crash inside that window resurrects the
	 * pre-transfer inventory underneath a record that already describes the transfer, so recovery hands the same
	 * items back twice or leaves the box contents in the player's bag. Rather than {@code saveAll} every online
	 * player, the flush walks only the pending bodies that are still connected through {@code PlayerList.save}
	 * (exposed by {@link PlayerListSaveInvoker}), turning the write from O(all online) into O(changed).
	 */
	private void flushBodies() {
		if (!ledger.hasPendingBodyWrites()) {
			return;
		}
		PlayerList playerList = runtime.server().getPlayerList();
		Set<UUID> toFlush = BodyFlushPolicy.select(ledger.pendingBodyWrites(),
				playerId -> playerList.getPlayer(playerId) != null);
		PlayerListSaveInvoker invoker = (PlayerListSaveInvoker) playerList;
		for (UUID playerId : toFlush) {
			ServerPlayer online = playerList.getPlayer(playerId);
			if (online != null) {
				invoker.rogueEngine$savePlayer(online);
			}
		}
		// A pending body for a player who logged out needs no flush: their disconnect already saved the body, and the
		// record on disk is what the next join settles from, so the whole pending set is drained here.
		ledger.clearBodyWrites();
		for (UUID playerId : toFlush) {
			Diagnostics.trace(Channel.TRANSFER, "playerdata written after settlement player={}", playerId);
		}
	}

	private InventoryTransferPolicy.Plan leavePlan(PlayerInventoryRecord record) {
		// A destroyed box can never be entered again, so its half is void and the parked external inventory is
		// handed back. This is decided before the profile is read: take_on_exit must not confiscate items that
		// were the player's own property.
		if (isDestroyed(record.instanceId())) {
			return InventoryTransferPolicy.destroyedBox(record.hasOutside());
		}
		BoxDefinition definition = runtime.journal().definition(record.instanceId()).orElse(null);
		if (definition != null) {
			return definition.tryProfile(runtime.server().registryAccess())
					.map(profile -> InventoryTransferPolicy.leave(profile.inventory(), record.hasOutside(),
							profile.dimensions().enabled()))
					// The frozen profile can no longer be decoded: hand back whatever was parked, and never clear a
					// player without an external snapshot, because their body is then their own property.
					.orElseGet(() -> InventoryTransferPolicy.destroyedBox(record.hasOutside()));
		}
		// The box is gone, so the same salvage plan applies.
		return InventoryTransferPolicy.destroyedBox(record.hasOutside());
	}

	private boolean isDestroyed(UUID instanceId) {
		return runtime.boxes().get(instanceId).map(BoxInstance::state).orElse(null) == BoxState.DESTROYED;
	}

	/**
	 * Tells the player that a box they never formally left is gone and their external inventory is back. An
	 * ordinary leave stays silent, so the predicate is the destroyed state rather than the phase.
	 */
	private void announceDestroyedReturn(ServerPlayer player, UUID instanceId) {
		if (!isDestroyed(instanceId)) {
			return;
		}
		String boxName = runtime.boxes().get(instanceId).map(BoxInstance::name).orElse(instanceId.toString());
		player.sendSystemMessage(Component.literal("Your items from the destroyed box \"" + boxName
				+ "\" were returned. Items that belonged to that box were discarded."));
		RogueEngine.LOGGER.info("Returned the external inventory of player {} from destroyed box {}",
				player.getUUID(), instanceId);
	}

	/**
	 * A box that vanished with the session still open is the one case a stranded record means the player lost
	 * access to their items, so it is counted apart from the ordinary "waiting for the next join" ones.
	 */
	private void warnRemainingStranded(ServerPlayer player) throws IOException {
		long remaining = store.list(player.getUUID()).stream()
				.filter(record -> record.phase() == PlayerInventoryRecord.Phase.INSIDE && isDestroyed(record.instanceId()))
				.count();
		if (remaining > 0) {
			RogueEngine.LOGGER.warn("Player {} still has {} box session(s) open in destroyed boxes", player.getUUID(),
					remaining);
		}
	}

	private static ResourceKey<Level> stableSource(PlayerInventoryRecord record, PlayerInventoryRecord.Phase phase) {
		if (phase == PlayerInventoryRecord.Phase.IDLE) {
			return null;
		}
		return record.phase() == PlayerInventoryRecord.Phase.EXITING ? record.destination() : record.source();
	}

	private static ResourceKey<Level> stableDestination(PlayerInventoryRecord record, PlayerInventoryRecord.Phase phase) {
		if (phase == PlayerInventoryRecord.Phase.IDLE) {
			return null;
		}
		return record.phase() == PlayerInventoryRecord.Phase.EXITING ? record.source() : record.destination();
	}

	private PlayerInventoryRecord write(ServerPlayer player, UUID instanceId, PlayerInventoryRecord.Phase phase, boolean applied,
			boolean hasOutside, PlayerInventorySnapshot outside, PlayerInventorySnapshot inside, ResourceKey<Level> source,
			ResourceKey<Level> destination) throws IOException {
		return write(player, instanceId, phase, applied, hasOutside, outside, inside, source, destination,
				txSeq.incrementAndGet());
	}

	private PlayerInventoryRecord write(ServerPlayer player, UUID instanceId, PlayerInventoryRecord.Phase phase, boolean applied,
			boolean hasOutside, PlayerInventorySnapshot outside, PlayerInventorySnapshot inside, ResourceKey<Level> source,
			ResourceKey<Level> destination, long seq) throws IOException {
		PlayerInventoryRecord record = new PlayerInventoryRecord(PlayerInventoryRecord.CURRENT_SCHEMA_VERSION,
				player.getUUID(), instanceId, phase, applied, hasOutside, outside, inside, source, destination, seq);
		ledger.markPendingSettlement(player.getUUID());
		store.write(record);
		return record;
	}

	/**
	 * Closes whatever a teleport left open without waiting for the player to move again. Called when an external
	 * teleport supersedes a queued box teleport.
	 */
	private void abort(ServerPlayer player) {
		ledger.clearAwaitedTeleport(player.getUUID());
		try {
			settle(player);
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to close inventory transaction for {}", player.getUUID(), exception);
		}
	}

	private void recoverOrphanedBoxSession(ServerPlayer player) {
		UUID playerId = player.getUUID();
		if (runtime.server().getPlayerList().getPlayer(playerId) != player || isDynamic(player.level().dimension())
				|| ledger.isAwaitingTeleport(playerId)) {
			return;
		}
		try {
			List<PlayerInventoryRecord> closable = new ArrayList<>();
			for (PlayerInventoryRecord record : InventoryRecoveryPolicy.orphanedSessions(store.list(playerId),
					player.level().dimension())) {
				BoxDefinition strandedBox = definitionFor(record.destination());
				if (strandedBox != null && ownsInventory(strandedBox)) {
					// A box that keeps no copies has nothing stranded: its record is a booking, and closing it would
					// capture the body as a half nobody parks.
					closable.add(record);
				}
			}
			if (closable.size() > 1) {
				// Which one to close first is decided by file order, and the choice is not free: closing one hands
				// back that box's outside baseline, and the next pass would capture those very items as the other
				// box's contents. Guessing loses a box, so this reports and waits for the operator.
				RogueEngine.LOGGER.warn("Player {} has {} box sessions open at once: {}; settling none", playerId,
						closable.size(), closable.stream().map(record -> record.destination() + "/" + record.instanceId())
								.toList());
				return;
			}
			for (PlayerInventoryRecord record : closable) {
				// The pass above ran without an awaited teleport, but beginTeleport is deliberately left alone for a
				// mid-flight move (see settleStrandedSessions): stand down rather than close a session the new
				// transaction is about to touch, keeping that record the single owner of the player's property.
				if (ledger.isAwaitingTeleport(playerId)) {
					return;
				}
				beginLeave(player, definitionFor(record.destination()), player.level().dimension());
				settle(player);
				warnRemainingStranded(player);
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to recover orphaned box inventory session for {}", playerId, exception);
		}
	}

	/**
	 * Completes a leave immediately instead of waiting for a teleport, used before a managed death where the
	 * respawn drops have to see the restored inventory right away.
	 */
	public void leaveNow(ServerPlayer player, ResourceKey<Level> target) throws IOException {
		assertServerThread();
		BoxDefinition definition = definitionFor(player.level().dimension());
		if (definition == null) {
			return;
		}
		recover(player);
		beginLeave(player, definition, target);
		for (PlayerInventoryRecord record : InventoryRecoveryPolicy.staleTransactions(store.list(player.getUUID()))) {
			if (record.inconsistencyReason().isPresent()) {
				RogueEngine.LOGGER.error("Skipping inconsistent inventory record for player {} box {}: {}",
						player.getUUID(), record.instanceId(), record.inconsistencyReason().get());
				continue;
			}
			if (record.instanceId().equals(definition.instanceId())) {
				completeLeave(player, record, PlayerInventoryRecord.Phase.IDLE);
			}
		}
		flushBodies();
	}

	/**
	 * Takes ownership of a box death, and answers whether this engine manages it.
	 *
	 * <p>Suppression is armed <em>before</em> the transition is attempted, not after it succeeds. Vanilla drops the
	 * body between {@code die()} and the respawn, and whatever lands on that floor belongs to no record: a transition
	 * that threw after {@link #beginLeave} had parked the box copy into the session would scatter items the next join
	 * hands back a second time, and one that threw earlier scatters them into a dimension the fallback respawn is
	 * already leaving. Armed first, the session record stays the single owner of the player's property - the same
	 * bargain {@link #transfer} strikes with its applied marker, where the record owes the transfer and the body is
	 * not the truth - and the next join settles from it. A transition that failed is still a managed death.</p>
	 *
	 * <p>The capture follows the attempt rather than preceding it: what the body holds at the moment of death is
	 * whatever the transition left, and that is the body the respawn has to be handed back. When the transition
	 * threw, nothing is captured and the respawn keeps the instance vanilla built - safer than overwriting it with a
	 * snapshot taken from a body whose record this method could not finish writing.</p>
	 */
	public boolean beforeDeath(ServerPlayer player) {
		if (!isDynamic(player.level().dimension())) {
			return false;
		}
		ledger.markManagedDeath(player.getUUID());
		try {
			if (runtime.respawns().shouldUseFallback(player)) {
				TeleportTransition transition = runtime.respawns().forcedReturnTransition(player);
				leaveNow(player, transition.newLevel().dimension());
			}
			ledger.captureDeathInventory(player.getUUID(), PlayerInventorySnapshot.capture(player));
		} catch (Exception exception) {
			// The flag stays set, which is the whole point. Reporting the failure as "unmanaged" is what turned a
			// broken record into lost items: the loot mixin reads that flag, so the drops would have scattered a
			// body this method had already rewritten.
			RogueEngine.LOGGER.error("Managed box death inventory transition failed for {}; its drops stay suppressed"
					+ " because the session record still owns them", player.getUUID(), exception);
		}
		return true;
	}

	public void afterRespawn(ServerPlayer player, boolean alive) {
		ledger.clearManagedDeath(player.getUUID());
		if (alive) {
			return;
		}
		PlayerInventorySnapshot snapshot = ledger.releaseDeathInventory(player.getUUID());
		if (snapshot != null) {
			snapshot.apply(player);
		}
	}

	public boolean shouldSuppressDeathLoot(ServerPlayer player) {
		return ledger.isManagedDeath(player.getUUID());
	}

	public Path storeRoot() {
		return store.root();
	}

	/**
	 * The box a dimension belongs to, body or satellite alike.
	 *
	 * <p>The instance UUID is written into the key, so this is a direct lookup rather than the scan of every box
	 * the server holds that it used to be. Both changes matter: a satellite of a family resolved to {@code null}
	 * under the old body-equality match, which silently disabled respawn settlement and affiliation for a player
	 * standing in a box's own nether, and a linear scan runs once per dimension change of every player.</p>
	 */
	public BoxDefinition definitionFor(ResourceKey<Level> dimension) {
		Optional<UUID> instanceId = FamilyKeys.instanceOf(dimension);
		if (instanceId.isEmpty() || runtime.boxes().get(instanceId.get()).isEmpty()) {
			return null;
		}
		return runtime.journal().definition(instanceId.get()).orElse(null);
	}

	private static boolean isDynamic(ResourceKey<Level> dimension) {
		return DimensionSeeds.seedFor(dimension).isPresent();
	}

	/**
	 * The box body and its satellites are one family, so a door between them moves nobody's inventory.
	 *
	 * <p>Compared on the family the key names, not on the dimension a record was opened for: the two ends of an
	 * ordinary leave are different namespaces, and merging them here would stop every exit from opening the
	 * transaction that hands the player their own items back.</p>
	 */
	private static boolean staysInOneBox(ResourceKey<Level> source, ResourceKey<Level> target) {
		Optional<UUID> box = FamilyKeys.instanceOf(source);
		return box.isPresent() && box.equals(FamilyKeys.instanceOf(target));
	}

	/**
	 * Which half of the inventory a body belongs to while it stands in this dimension: its box when that box keeps
	 * copies of its own, the outside otherwise. Shared space and a box that shares the world's dimensions both read
	 * as the outside, which is what lets a move between two of them leave an open session alone instead of
	 * re-capturing the baseline the session holds.
	 */
	private Optional<UUID> inventoryNamespace(ResourceKey<Level> dimension) {
		BoxDefinition definition = definitionFor(dimension);
		if (definition == null || !ownsInventory(definition)) {
			return Optional.empty();
		}
		return FamilyKeys.instanceOf(dimension);
	}

	/**
	 * Whether a box keeps its own half of a player's inventory, which is the inventory side of owning its
	 * dimensions. A profile that can no longer be decoded keeps its copies: the alternative is to write an outside
	 * baseline over content this mod parked on the box's behalf.
	 */
	private boolean ownsInventory(BoxDefinition definition) {
		return definition.tryProfile(runtime.server().registryAccess())
				.map(profile -> profile.dimensions().enabled())
				.orElse(true);
	}

	private void assertServerThread() {
		if (!runtime.server().isSameThread()) {
			throw new IllegalStateException("Inventory transitions must run on the server thread");
		}
	}
}
