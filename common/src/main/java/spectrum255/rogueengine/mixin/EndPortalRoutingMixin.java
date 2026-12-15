package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.EndPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;

import spectrum255.rogueengine.dimension.PortalRoutingService;
import spectrum255.rogueengine.dimension.PortalRoutingService.Routing;
import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;

/**
 * Keeps a box's own end inside the box.
 *
 * <p>Unlike the nether portal, nothing here has to be rebuilt from the destination: the routing repeats the two
 * short branches of this method itself, because the vanilla one is written around {@code dimension == END} and a
 * satellite is not that key. Coming back out lands on the respawn point the box holds rather than on the door the
 * player came through, which is what saves a box body from having an exit platform built into it.
 */
@Mixin(EndPortalBlock.class)
public abstract class EndPortalRoutingMixin {
	@Inject(method = "getPortalDestination(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;"
			+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/portal/TeleportTransition;",
			at = @At("HEAD"), cancellable = true)
	private void routeThroughBox(ServerLevel source, Entity entity, BlockPos portalPos,
			CallbackInfoReturnable<TeleportTransition> callbackInfo) {
		if (!(entity instanceof ServerPlayer player)) {
			return;
		}
		PortalRoutingService doors = ServerLifecycleHooks.current(source.getServer()).portalRouting();
		Routing routing = doors.routeEnd(source, player, portalPos);
		switch (routing.action()) {
			case VANILLA -> {
				return;
			}
			case DEFER -> callbackInfo.setReturnValue(null);
			case REROUTE -> callbackInfo.setReturnValue(routing.transition());
		}
	}
}
