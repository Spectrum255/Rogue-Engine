package spectrum255.rogueengine.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.platform.ConfigLayout;
import spectrum255.rogueengine.tool.config.FieldText;

/**
 * Holds the live command levels, read from the server local config/rogueengine/permissions.json.
 * Everything about this file is fail closed: a missing, damaged or out-of-range file falls back to the
 * built-in defaults rather than blocking startup or widening a permission. The file is deliberately not
 * part of any data pack, so a downloaded map pack cannot lower who is allowed to destroy a box.
 */
public final class CommandPermissionsStore {
	public static final String FILE_NAME = "permissions.json";

	public enum Outcome { FILE, DEFAULT_MISSING, DEFAULT_INVALID }

	private static volatile CommandPermissionsStore instance = new CommandPermissionsStore(null);

	private final Path file;
	private final AtomicReference<CommandPermissions> current = new AtomicReference<>(CommandPermissions.DEFAULT);
	private volatile Outcome outcome = Outcome.DEFAULT_MISSING;

	private CommandPermissionsStore(Path file) {
		this.file = file;
	}

	/** The command tree is built before the server starts, so this must always answer something usable. */
	public static CommandPermissionsStore instance() {
		return instance;
	}

	public static Path defaultFile() {
		return ConfigLayout.root().resolve(FILE_NAME);
	}

	public static synchronized CommandPermissionsStore create(Path file) {
		CommandPermissionsStore store = new CommandPermissionsStore(file);
		store.reload();
		instance = store;
		return store;
	}

	/** Test seam: null restores the built-in defaults. */
	public static synchronized void use(CommandPermissionsStore store) {
		instance = store == null ? new CommandPermissionsStore(null) : store;
	}

	/**
	 * The store the screen writes through. {@link #instance()} can still hold a null file when
	 * {@code SERVER_STARTING} never ran - a client that opens the configuration screen first - and this is
	 * the one place that backfills a store on the default file instead of reporting a failed write.
	 */
	public static synchronized CommandPermissionsStore localOrCreate() {
		CommandPermissionsStore current = instance;
		return current.file != null ? current : create(defaultFile());
	}

	public Path file() {
		return file;
	}

	public CommandPermissions current() {
		return current.get();
	}

	public Outcome outcome() {
		return outcome;
	}

	public String origin() {
		return file == null ? "built-in defaults" : file.toAbsolutePath().normalize().toString();
	}

	public void reload() {
		if (file == null) {
			current.set(CommandPermissions.DEFAULT);
			outcome = Outcome.DEFAULT_MISSING;
			return;
		}
		try {
			byte[] content = AtomicFiles.readIfPresent(file);
			if (content == null) {
				// A missing file is not a failure: the built-in levels are correct, and an unwritable config
				// directory must not stop the server. save() is the path that has to report a failed write.
				try {
					writeJson(CommandPermissions.DEFAULT);
					RogueEngine.LOGGER.info("Wrote the default command permissions file: {}", origin());
				} catch (IOException | RuntimeException failure) {
					RogueEngine.LOGGER.warn("Could not write the default command permissions file: " + origin(),
							failure);
				}
				current.set(CommandPermissions.DEFAULT);
				outcome = Outcome.DEFAULT_MISSING;
				return;
			}
			JsonElement json = JsonParser.parseString(new String(content, StandardCharsets.UTF_8));
			CommandPermissions loaded = CommandPermissions.CODEC.parse(JsonOps.INSTANCE, json)
					.getOrThrow(problems -> new IllegalStateException(
							"Invalid command permissions file " + origin() + ": " + problems));
			current.set(loaded);
			outcome = Outcome.FILE;
			RogueEngine.LOGGER.info("Command permissions: non_admin={} admin={} from {}",
					loaded.nonAdminLevel().getSerializedName(), loaded.adminLevel().getSerializedName(), origin());
		} catch (Exception exception) {
			current.set(CommandPermissions.DEFAULT);
			outcome = Outcome.DEFAULT_INVALID;
			RogueEngine.LOGGER.error("Ignoring the command permissions file " + origin()
					+ " and falling back to the built-in levels", exception);
		}
	}

	/**
	 * Writes {@code permissions} and answers what went wrong, if anything. An empty result means the file now
	 * holds these levels and the live values were re-read from it.
	 */
	public Optional<SaveError> save(CommandPermissions permissions) {
		DataResult<CommandPermissions> validated = permissions.validate();
		if (validated.isError()) {
			// Refused before anything is written: the screen cannot produce a file that would fail closed.
			return Optional.of(new SaveError("rogueengine.config.permissions.invalid",
					List.of(validated.error().map(DataResult.Error::message).orElse(""))));
		}
		try {
			writeJson(permissions);
		} catch (IOException | RuntimeException failure) {
			// current and outcome stay untouched: a write that never landed must not change what the commands
			// are gated by, and the screen has to keep showing what the disk holds.
			return Optional.of(new SaveError("rogueengine.config.permissions.failed",
					List.of(FieldText.describe(failure))));
		}
		reload();
		return Optional.empty();
	}

	/** A message key plus its arguments, so the store stays free of anything only a client could draw. */
	public record SaveError(String messageKey, List<Object> arguments) {
	}

	/**
	 * Writes every field, always. This cannot go through {@code CODEC.encodeStart}: an optional field is left
	 * out when it already holds its default, so encoding the defaults would produce an empty object and the
	 * operator would watch the levels they just saved disappear.
	 */
	private void writeJson(CommandPermissions permissions) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("schema_version", permissions.schemaVersion());
		json.addProperty("non_admin_command_level", permissions.nonAdminLevel().getSerializedName());
		json.addProperty("admin_command_level", permissions.adminLevel().getSerializedName());
		String text = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(json);
		AtomicFiles.writeAtomic(file, (text + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
	}
}
