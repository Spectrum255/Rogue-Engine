package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;

import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;
import spectrum255.rogueengine.runtime.ServerRuntime;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerTeleportMixin {
	@Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/server/level/ServerPlayer;",
			at = @At("HEAD"), cancellable = true)
	private void openInventoryTransition(TeleportTransition transition, CallbackInfoReturnable<ServerPlayer> callbackInfo) {
		ServerPlayer player = (ServerPlayer) (Object) this;
		ServerRuntime runtime = ServerLifecycleHooks.current(player.level().getServer());
		runtime.affiliations().beforeDimensionChange(player);
		if (!runtime.inventories().beforeTeleport(player, transition)) {
			callbackInfo.setReturnValue(null);
		}
	}

	@Inject(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/server/level/ServerPlayer;",
			at = @At("RETURN"))
	private void settleInventoryTransition(TeleportTransition transition, CallbackInfoReturnable<ServerPlayer> callbackInfo) {
		ServerPlayer player = (ServerPlayer) (Object) this;
		ServerRuntime runtime = ServerLifecycleHooks.current(player.level().getServer());
		boolean accepted = callbackInfo.getReturnValue() != null;
		runtime.inventories().afterTeleport(player, accepted);
		// After the inventory settles: the teleport this hook follows has to finish its own bookkeeping first,
		// and the affiliation only reads where the player ended up.
		runtime.affiliations().afterDimensionChange(player, accepted);
	}
}
