package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;

/**
 * Exposes {@code PlayerList.save(ServerPlayer)}, which vanilla keeps protected with no public getter for
 * {@code PlayerDataStorage}. The inventory settlement only needs to persist the players whose bodies it actually
 * rewrote this tick, and {@code saveAll} would instead gzip every online player through a five-minute clock it does
 * not share with us. The invoker turns the flush from O(all online) into O(changed), so it is registered in the
 * shared mixin set and guarded by the {@code defaultRequire: 1} injector contract: a target that drifts away fails
 * startup rather than silently reverting to the old path.
 */
@Mixin(PlayerList.class)
public interface PlayerListSaveInvoker {
	@Invoker("save")
	void rogueEngine$savePlayer(ServerPlayer player);
}
