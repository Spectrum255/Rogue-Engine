package spectrum255.rogueengine.inventory;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

public record PlayerInventoryRecord(
		int schemaVersion,
		UUID playerId,
		UUID instanceId,
		Phase phase,
		boolean transitionApplied,
		boolean hasOutside,
		PlayerInventorySnapshot outside,
		PlayerInventorySnapshot inside,
		ResourceKey<Level> source,
		ResourceKey<Level> destination,
		long txSeq) {
	public static final int CURRENT_SCHEMA_VERSION = 2;

	public PlayerInventoryRecord {
		if (schemaVersion != CURRENT_SCHEMA_VERSION) {
			throw new IllegalArgumentException("Unsupported inventory record schema");
		}
		Objects.requireNonNull(playerId, "playerId");
		Objects.requireNonNull(instanceId, "instanceId");
		Objects.requireNonNull(phase, "phase");
		Objects.requireNonNull(outside, "outside");
		Objects.requireNonNull(inside, "inside");
		if ((phase == Phase.IDLE || phase == Phase.INSIDE) && transitionApplied) {
			throw new IllegalArgumentException("Stable inventory phases cannot be marked as applied transitions");
		}
	}

	/**
	 * The ten-argument shape every caller written before {@code tx_seq} existed keeps, reading the absent
	 * transaction id as 0. A stored record that never spelled {@code tx_seq} also parses back here, so a session
	 * opened before the counter is indistinguishable from a fresh one.</p>
	 */
	public PlayerInventoryRecord(int schemaVersion, UUID playerId, UUID instanceId, Phase phase,
			boolean transitionApplied, boolean hasOutside, PlayerInventorySnapshot outside,
			PlayerInventorySnapshot inside, ResourceKey<Level> source, ResourceKey<Level> destination) {
		this(schemaVersion, playerId, instanceId, phase, transitionApplied, hasOutside, outside, inside, source,
				destination, 0L);
	}

	public boolean isPending() {
		return phase == Phase.ENTERING || phase == Phase.EXITING;
	}

	/**
	 * A structural self-check a settled record should never fail, read as a reason rather than a throw because the
	 * settlement loop must not die on one bad row. The constructor already forbids an applied stable phase, so what
	 * is left to catch is corruption or a half write: a transition marked applied that names no destination could not
	 * have completed the move it claims, and trusting it would hand items to the wrong door.
	 */
	public Optional<String> inconsistencyReason() {
		if (transitionApplied && destination == null) {
			return Optional.of("an applied transition with no destination dimension");
		}
		return Optional.empty();
	}

	public enum Phase {
		IDLE,
		ENTERING,
		INSIDE,
		EXITING
	}

	public static ResourceKey<Level> dimension(String value) {
		return ResourceKey.create(Registries.DIMENSION, net.minecraft.resources.Identifier.parse(value));
	}
}
