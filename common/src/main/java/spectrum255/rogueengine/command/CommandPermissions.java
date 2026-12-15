package spectrum255.rogueengine.command;

import java.util.function.Function;

import com.mojang.datafixers.util.Either;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionSet;

/**
 * The command levels the server operator picked in config/rogueengine/permissions.json. Defaults
 * reproduce the levels that used to be hard coded, so an absent file changes nothing.
 */
public record CommandPermissions(int schemaVersion, PermissionLevel nonAdminLevel, PermissionLevel adminLevel) {
	public static final int SCHEMA_VERSION = 1;

	/**
	 * The floors. A command block and a data pack function only ever reach GAMEMASTERS, so lowering an
	 * admin command below that would let a world download hand out a level nobody asked for.
	 */
	public static final PermissionLevel MIN_NON_ADMIN_LEVEL = PermissionLevel.MODERATORS;
	public static final PermissionLevel MIN_ADMIN_LEVEL = PermissionLevel.GAMEMASTERS;

	/** The levels used when a field is absent, which are the levels this mod used to hard code. */
	public static final PermissionLevel DEFAULT_NON_ADMIN_LEVEL = PermissionLevel.MODERATORS;
	public static final PermissionLevel DEFAULT_ADMIN_LEVEL = PermissionLevel.OWNERS;

	public static final CommandPermissions DEFAULT = new CommandPermissions(
			SCHEMA_VERSION, DEFAULT_NON_ADMIN_LEVEL, DEFAULT_ADMIN_LEVEL);

	public enum Role { NON_ADMIN, ADMIN }

	/**
	 * Names and bare numbers are both accepted. The integer branch is bounded by the field's floor on
	 * purpose: PermissionLevel.INT_CODEC clamps out-of-range values, which would turn a typo into a
	 * silently widened permission instead of a rejected file.
	 */
	private static Codec<PermissionLevel> levelCodec(PermissionLevel floor) {
		return Codec.either(PermissionLevel.CODEC, Codec.intRange(floor.id(), PermissionLevel.OWNERS.id()))
				.xmap(either -> either.map(Function.identity(), PermissionLevel::byId),
						level -> Either.left(level));
	}

	public static final Codec<CommandPermissions> CODEC = RecordCodecBuilder.<CommandPermissions>create(instance -> instance.group(
			Codec.intRange(SCHEMA_VERSION, SCHEMA_VERSION)
					.optionalFieldOf("schema_version", SCHEMA_VERSION)
					.forGetter(CommandPermissions::schemaVersion),
			levelCodec(MIN_NON_ADMIN_LEVEL)
					.optionalFieldOf("non_admin_command_level", DEFAULT_NON_ADMIN_LEVEL)
					.forGetter(CommandPermissions::nonAdminLevel),
			levelCodec(MIN_ADMIN_LEVEL)
					.optionalFieldOf("admin_command_level", DEFAULT_ADMIN_LEVEL)
					.forGetter(CommandPermissions::adminLevel))
			.apply(instance, CommandPermissions::new))
			.validate(CommandPermissions::validate);

	public DataResult<CommandPermissions> validate() {
		if (schemaVersion != SCHEMA_VERSION) {
			return DataResult.error(() -> "Unsupported command permissions schema_version: " + schemaVersion);
		}
		if (!nonAdminLevel.isEqualOrHigherThan(MIN_NON_ADMIN_LEVEL)) {
			return DataResult.error(() -> "non_admin_command_level must be " + MIN_NON_ADMIN_LEVEL.getSerializedName()
					+ " or higher, got " + nonAdminLevel.getSerializedName());
		}
		if (!adminLevel.isEqualOrHigherThan(MIN_ADMIN_LEVEL)) {
			return DataResult.error(() -> "admin_command_level must be " + MIN_ADMIN_LEVEL.getSerializedName()
					+ " or higher, got " + adminLevel.getSerializedName());
		}
		return DataResult.success(this);
	}

	public PermissionLevel level(CommandPermissions.Role role) {
		return role == CommandPermissions.Role.ADMIN ? adminLevel : nonAdminLevel;
	}

	public Permission permission(CommandPermissions.Role role) {
		return new Permission.HasCommandLevel(level(role));
	}

	/** The one place configuration meets vanilla's permission check, so no call site can drift. */
	public boolean allows(PermissionSet source, CommandPermissions.Role role) {
		return source.hasPermission(permission(role));
	}
}
