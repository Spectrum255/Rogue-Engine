package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.portal.TeleportTransition;

import spectrum255.rogueengine.dimension.PortalRoutingService;
import spectrum255.rogueengine.dimension.PortalRoutingService.Routing;
import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;

/**
 * Lets the box a player is standing in - or the box that sent them into shared nether - answer this door instead
 * of the world.
 *
 * <p>The whole of the vanilla destination calculation is skipped, so the routing repeats it and only swaps the level
 * it aims at. It runs at HEAD for that reason: a trip whose chunks have not arrived has to say "no destination yet"
 * rather than fall through to whichever dimension the world keeps under {@code minecraft:the_nether}.
 */
@Mixin(NetherPortalBlock.class)
public abstract class NetherPortalRoutingMixin {
	@Inject(method = "getPortalDestination(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;"
			+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/portal/TeleportTransition;",
			at = @At("HEAD"), cancellable = true)
	private void routeThroughBox(ServerLevel source, Entity entity, BlockPos portalPos,
			CallbackInfoReturnable<TeleportTransition> callbackInfo) {
		if (!(entity instanceof ServerPlayer player)) {
			return;
		}
		PortalRoutingService doors = ServerLifecycleHooks.current(source.getServer()).portalRouting();
		Routing routing = doors.routeNether(source, player, portalPos,
				(destination, target, netherLike, border) -> rogueengine$getExitPortal(destination, entity, portalPos,
						target, netherLike, border));
		switch (routing.action()) {
			case VANILLA -> {
				return;
			}
			case DEFER -> callbackInfo.setReturnValue(null);
			case REROUTE -> callbackInfo.setReturnValue(routing.transition());
		}
	}

	@Invoker("getExitPortal")
	protected abstract TeleportTransition rogueengine$getExitPortal(ServerLevel destination, Entity entity,
			BlockPos portalPos, BlockPos target, boolean netherLike, WorldBorder border);
}
