package spectrum255.rogueengine.dimension;

import java.util.UUID;
import java.util.function.Supplier;

import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;

/**
 * The result of trying to bring one box dimension back. A restore that fails on a single box must never take the
 * whole world down, so every failure is reported as a {@link Skipped} the caller can log and walk past instead of an
 * exception that would end up in {@code MinecraftServer.createLevels}.
 */
public sealed interface BoxRestoreOutcome {
	record Loaded(ResourceKey<Level> key) implements BoxRestoreOutcome {
	}

	record Skipped(UUID instanceId, Identifier profileId, ResourceKey<Level> dimension, String reason)
			implements BoxRestoreOutcome {
	}

	/**
	 * Runs the loader and turns any failure into a {@link Skipped}. The loader only hands back the dimension key so
	 * the gate stays testable without a live server level.
	 */
	static BoxRestoreOutcome attempt(BoxDefinition definition, Supplier<ResourceKey<Level>> loader) {
		try {
			ResourceKey<Level> key = loader.get();
			return key == null ? new Skipped(definition.instanceId(), definition.profileId(),
					BoxInstance.dimensionKey(definition.instanceId()), "loader returned no dimension") : new Loaded(key);
		} catch (RuntimeException exception) {
			return skipped(definition, exception);
		}
	}

	static BoxRestoreOutcome skipped(BoxDefinition definition, RuntimeException failure) {
		String message = failure.getMessage();
		return new Skipped(definition.instanceId(), definition.profileId(),
				BoxInstance.dimensionKey(definition.instanceId()),
				message == null || message.isBlank() ? failure.getClass().getSimpleName() : message);
	}
}
