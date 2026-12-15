package spectrum255.rogueengine.mixin.visibility;

import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.BoxVisibility;

/**
 * Keeps {@code /execute in <box>} and command dimension resolution working while boxes are hidden. The command source
 * exposes {@link CommandSourceStack#levels()} (backed by {@code server.levelKeys()}) so selectors and {@code in <dim>}
 * can name a box dimension; filtering it would make hidden boxes unreachable from commands. Redirected to the raw keys.
 */
@Mixin(CommandSourceStack.class)
public abstract class CommandSourceStackVisibilityMixin {
	@Redirect(
		method = "levels",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;levelKeys()Ljava/util/Set;")
	)
	private Set<ResourceKey<Level>> rogueEngine$rawKeysForCommands(MinecraftServer server) {
		return BoxVisibility.unfilteredKeys(server);
	}
}
