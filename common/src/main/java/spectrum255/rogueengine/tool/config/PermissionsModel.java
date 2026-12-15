package spectrum255.rogueengine.tool.config;

import java.nio.file.Path;
import java.util.List;

import net.minecraft.server.permissions.PermissionLevel;

import spectrum255.rogueengine.command.CommandPermissions;
import spectrum255.rogueengine.command.CommandPermissionsStore;

/**
 * Everything the permissions paragraph of the configuration screen is allowed to draw, decided without a
 * Minecraft instance so that both branches can be tested: the single player one, where the file this client
 * writes is the file the embedded server reads, and the remote one, which a real client can only ever reach
 * in its read only shape (spec §8.1).
 *
 * <p>A page that is not writable carries no levels at all rather than disabled controls holding a guess.
 * This client cannot know what another machine enforces, and the built-in defaults are not it.</p>
 */
public record PermissionsModel(boolean writable, List<LevelOption> nonAdmin, List<LevelOption> admin,
		CommandPermissions edited, String pathText, String reasonKey, List<Object> reasonArguments,
		boolean showDowngradeWarning, boolean dirty) {

	/** The file on disk was rejected and the built-in levels are in force; the page may still repair it. */
	public static final String REASON_INVALID = "rogueengine.config.permissions.invalid";

	/** The levels in force live on a machine this client is only talking to. */
	public static final String REASON_REMOTE = "rogueengine.config.permissions.remote_readonly";

	/** One entry of a level menu: the level itself and the number an operator would write into ops.json. */
	public record LevelOption(PermissionLevel level, int opNumber) {
	}

	/**
	 * @param stored   what the store currently enforces
	 * @param edited   what the operator has selected; ignored when the page is not writable
	 * @param outcome  how the store got to {@code stored}, which decides whether a damaged file is reported
	 * @param writable whether writing the file here would change the levels the server enforces
	 * @param file     the store's file, or null when no server ever ran on this client
	 */
	public static PermissionsModel forRequest(CommandPermissions stored, CommandPermissions edited,
			CommandPermissionsStore.Outcome outcome, boolean writable, Path file) {
		String pathText = file == null ? "" : file.toAbsolutePath().normalize().toString();
		// Order matters: a damaged file is the more important thing to say, and a page that answered read only
		// first would bury it behind a sentence about another machine.
		String reasonKey = null;
		List<Object> reasonArguments = List.of();
		if (outcome == CommandPermissionsStore.Outcome.DEFAULT_INVALID) {
			reasonKey = REASON_INVALID;
			reasonArguments = List.of(pathText);
		} else if (!writable) {
			reasonKey = REASON_REMOTE;
		}
		if (!writable) {
			return new PermissionsModel(false, List.of(), List.of(), null, pathText, reasonKey, reasonArguments,
					false, false);
		}
		return new PermissionsModel(true, optionsFrom(CommandPermissions.MIN_NON_ADMIN_LEVEL),
				optionsFrom(CommandPermissions.MIN_ADMIN_LEVEL), edited, pathText, reasonKey, reasonArguments,
				!edited.adminLevel().equals(PermissionLevel.OWNERS), !edited.equals(stored));
	}

	/**
	 * The floor and OWNERS. Nothing below the floor is offered at all, so the screen cannot produce a file the
	 * store would fail closed on; a level a command block or a data pack function can reach is never a menu
	 * entry to be rejected afterwards.
	 */
	private static List<LevelOption> optionsFrom(PermissionLevel floor) {
		return List.of(new LevelOption(floor, floor.id()),
				new LevelOption(PermissionLevel.OWNERS, PermissionLevel.OWNERS.id()));
	}
}
