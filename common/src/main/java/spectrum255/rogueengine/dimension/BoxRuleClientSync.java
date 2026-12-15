package spectrum255.rogueengine.dimension;

import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Pushes the rules a client cannot re-read out of the box it is standing in.
 *
 * <p>Most rules are read through {@code ServerLevel#getGameRules}, which this mod forks per box, so a client that
 * asks again gets the box's answer. Four do not work that way. Vanilla folds {@code reduced_debug_info},
 * {@code limited_crafting} and {@code immediate_respawn} into the login packet and never mentions them again -
 * not on a rule change, not on a dimension transfer - so the client keeps playing whatever it was handed when it
 * joined, which is the server wide value. {@code locator_bar} is the read-side exception: the waypoint manager
 * checks {@code player.level().getGameRules()} itself, so a box already controls it, but the connections that
 * exist at the moment of a change only react when something else moves, because the notification that would have
 * reacted is the server wide one this mod suppresses.</p>
 *
 * <p>So the box has to send what vanilla would have broadcast, scoped to the players of that one level. The three
 * flags travel as the same packets vanilla uses, and a player who moves from a box into the overworld gets the
 * server wide values back the same way, because the exit door reads the level they arrive in.</p>
 *
 * <p>Pushes are deduped per player against the last signature this class sent. Every entity door in
 * {@code ServerLevelRuleMixin} funnels here, and a dimension change walks more than one of them, so without the
 * dedupe a single transfer would repeat the same three packets. A respawn builds a new {@code ServerPlayer}, so
 * the entry simply vanishes with the old object and the fresh one is pushed again - which is what a respawn needs
 * anyway, since vanilla does not re-send the flags there either.</p>
 */
public final class BoxRuleClientSync {
	private static final Map<ServerPlayer, Integer> LAST_SIGNATURE = new WeakHashMap<>();

	private BoxRuleClientSync() {
	}

	/**
	 * Re-syncs everyone inside one level after its rules moved. Called from the write seam in
	 * {@link PersistedBoxGameRules}, so a box tuning its own flags never touches a client that stayed outside it.
	 */
	public static void syncLevel(ServerLevel level) {
		GameRules rules = level.getGameRules();
		for (ServerPlayer player : level.players()) {
			pushFlags(level, player, rules);
		}
		syncLocatorBar(level, rules);
	}

	/** Re-syncs one entity that just became part of {@code level}; does nothing for anything that is not a player. */
	public static void syncEntity(ServerLevel level, Entity entity) {
		if (entity instanceof ServerPlayer player) {
			pushFlags(level, player, level.getGameRules());
		}
	}

	/**
	 * What the three login-cached flags and the locator bar look like for this level, packed into one int so a
	 * player can be remembered by value rather than by packet count.
	 */
	private static void pushFlags(ServerLevel level, ServerPlayer player, GameRules rules) {
		if (player.connection == null) {
			return;
		}
		boolean reducedDebugInfo = rules.get(GameRules.REDUCED_DEBUG_INFO);
		boolean limitedCrafting = rules.get(GameRules.LIMITED_CRAFTING);
		boolean immediateRespawn = rules.get(GameRules.IMMEDIATE_RESPAWN);
		int signature = bit(reducedDebugInfo) | bit(limitedCrafting) << 1 | bit(immediateRespawn) << 2;
		Integer previous = LAST_SIGNATURE.get(player);
		if (previous != null && previous == signature) {
			return;
		}
		LAST_SIGNATURE.put(player, signature);
		player.connection.send(new ClientboundEntityEventPacket(player,
				(byte)(reducedDebugInfo ? EntityEvent.REDUCED_DEBUG_INFO : EntityEvent.FULL_DEBUG_INFO)));
		player.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.LIMITED_CRAFTING,
				limitedCrafting ? 1.0F : 0.0F));
		player.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.IMMEDIATE_RESPAWN,
				immediateRespawn ? 1.0F : 0.0F));
	}

	/**
	 * The locator bar half, run once per level rather than per player: switching it off is a level-wide teardown in
	 * vanilla, and switching it on only asks each player to look for the transmitters they can now see.
	 */
	private static void syncLocatorBar(ServerLevel level, GameRules rules) {
		ServerWaypointManager waypoints = level.getWaypointManager();
		if (rules.get(GameRules.LOCATOR_BAR)) {
			level.players().forEach(waypoints::updatePlayer);
		} else {
			waypoints.breakAllConnections();
		}
	}

	private static int bit(boolean value) {
		return value ? 1 : 0;
	}
}
