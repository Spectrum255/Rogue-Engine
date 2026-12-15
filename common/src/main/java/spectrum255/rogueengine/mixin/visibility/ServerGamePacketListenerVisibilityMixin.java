package spectrum255.rogueengine.mixin.visibility;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import spectrum255.rogueengine.dimension.BoxVisibility;

/**
 * Keeps the vanilla "spectate / teleport to entity" packet working while boxes are hidden. The handler iterates
 * {@code this.server.getAllLevels()} to locate the target entity in whatever dimension it lives; filtering that scan
 * would make entities inside a hidden box un-targetable. Redirected to the raw table.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerVisibilityMixin {
	@Redirect(
		method = "handleTeleportToEntityPacket",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;")
	)
	private Iterable<ServerLevel> rogueEngine$rawLevelsForTeleportToEntity(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}
}
