package spectrum255.rogueengine.dimension;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.world.level.storage.LevelData.RespawnData;

public record PlayerRespawnRecord(int schemaVersion, UUID playerId, UUID instanceId,
		Optional<RespawnData> respawnData) {
	public PlayerRespawnRecord {
		if (schemaVersion != 1) {
			throw new IllegalArgumentException("Unsupported player respawn schema");
		}
		Objects.requireNonNull(playerId, "playerId");
		Objects.requireNonNull(instanceId, "instanceId");
		Objects.requireNonNull(respawnData, "respawnData");
	}
}
