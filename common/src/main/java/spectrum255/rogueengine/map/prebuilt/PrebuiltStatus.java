package spectrum255.rogueengine.map.prebuilt;

import com.mojang.serialization.Codec;

import net.minecraft.util.StringRepresentable;

/**
 * Lifecycle of a prebuilt compile. {@link #READY} is terminal: a shared compile is immutable once it is
 * usable, so a changed source or anchor always produces a different cache key instead of an in-place edit.
 */
public enum PrebuiltStatus implements StringRepresentable {
	COMPILING("COMPILING"),
	READY("READY"),
	FAILED("FAILED");

	public static final Codec<PrebuiltStatus> CODEC = StringRepresentable.fromEnum(PrebuiltStatus::values);

	private final String id;

	PrebuiltStatus(String id) {
		this.id = id;
	}

	@Override
	public String getSerializedName() {
		return id;
	}

	public boolean canTransitionTo(PrebuiltStatus next) {
		return switch (this) {
			case COMPILING -> next == READY || next == FAILED;
			// A failure is retried from the raw copy, so it goes back through COMPILING rather than
			// jumping straight to READY with partial output.
			case FAILED -> next == COMPILING;
			case READY -> false;
		};
	}
}
