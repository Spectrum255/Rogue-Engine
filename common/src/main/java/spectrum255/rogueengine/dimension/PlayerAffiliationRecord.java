package spectrum255.rogueengine.dimension;

import java.util.Objects;
import java.util.UUID;

public record PlayerAffiliationRecord(int schemaVersion, UUID playerId, UUID boxInstanceId) {
	public static final int CURRENT_SCHEMA_VERSION = 1;

	public PlayerAffiliationRecord {
		if (schemaVersion != CURRENT_SCHEMA_VERSION) {
			throw new IllegalArgumentException("Unsupported player affiliation schema");
		}
		Objects.requireNonNull(playerId, "playerId");
		Objects.requireNonNull(boxInstanceId, "boxInstanceId");
	}
}
