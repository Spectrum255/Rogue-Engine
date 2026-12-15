package spectrum255.rogueengine.runtime;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.platform.ConfigLayout;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;

/**
 * Reads the developer switch from the server local {@code config/rogueengine/diagnostics.json} and hands the
 * background loading chain a single gate to write through.
 *
 * <p>Everything about the file is fail closed, exactly like the command permissions beside it: a missing or
 * damaged file leaves logging off instead of failing startup or spamming the log. Nothing is ever written here
 * - a switch an operator turns on by hand has no business being recreated on every boot.</p>
 */
public final class Diagnostics {
	public static final String FILE_NAME = "diagnostics.json";

	public enum Outcome { FILE, DEFAULT_MISSING, DEFAULT_INVALID }

	private static volatile Diagnostics instance = new Diagnostics(null);

	private final Path file;
	private final AtomicReference<DiagnosticsSettings> current = new AtomicReference<>(DiagnosticsSettings.DEFAULT);
	private volatile Outcome outcome = Outcome.DEFAULT_MISSING;

	private Diagnostics(Path file) {
		this.file = file;
	}

	/** Answers the built-in defaults when the server never started, so a trace call can never be a hazard. */
	public static Diagnostics instance() {
		return instance;
	}

	public static Path defaultFile() {
		return ConfigLayout.root().resolve(FILE_NAME);
	}

	public static synchronized Diagnostics create(Path file) {
		Diagnostics diagnostics = new Diagnostics(file);
		diagnostics.reload();
		instance = diagnostics;
		return diagnostics;
	}

	/** Test seam: null restores the built-in defaults. */
	public static synchronized void use(Diagnostics diagnostics) {
		instance = diagnostics == null ? new Diagnostics(null) : diagnostics;
	}

	public static boolean enabled(Channel channel) {
		return instance.current.get().enabled(channel);
	}

	/** One call site, one gate: the prefix names the channel so a filtered log still reads on its own. */
	public static void trace(Channel channel, String message, Object... arguments) {
		if (!enabled(channel)) {
			return;
		}
		RogueEngine.LOGGER.info("[" + channel.key() + "] " + message, arguments);
	}

	/** The elapsed time every background step reports, in the milliseconds the budgets are spoken in. */
	public static long millisSince(long startedAtNanos) {
		return (System.nanoTime() - startedAtNanos) / 1_000_000L;
	}

	public Path file() {
		return file;
	}

	public DiagnosticsSettings current() {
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
			current.set(DiagnosticsSettings.DEFAULT);
			outcome = Outcome.DEFAULT_MISSING;
			return;
		}
		try {
			byte[] content = AtomicFiles.readIfPresent(file);
			if (content == null) {
				current.set(DiagnosticsSettings.DEFAULT);
				outcome = Outcome.DEFAULT_MISSING;
				// Stated even when it is off: this is the line that tells an operator the file belongs here.
				RogueEngine.LOGGER.info("Background diagnostics: off. Enable it in {}", origin());
				return;
			}
			JsonElement json = JsonParser.parseString(new String(content, StandardCharsets.UTF_8));
			DiagnosticsSettings loaded = DiagnosticsSettings.CODEC.parse(JsonOps.INSTANCE, json)
					.getOrThrow(problems -> new IllegalStateException(
							"Invalid diagnostics file " + origin() + ": " + problems));
			current.set(loaded);
			outcome = Outcome.FILE;
			RogueEngine.LOGGER.info("Background diagnostics: {} from {}", describe(loaded), origin());
		} catch (Exception exception) {
			current.set(DiagnosticsSettings.DEFAULT);
			outcome = Outcome.DEFAULT_INVALID;
			RogueEngine.LOGGER.error("Ignoring the diagnostics file " + origin()
					+ " and leaving background logging off", exception);
		}
	}

	private static String describe(DiagnosticsSettings settings) {
		if (!settings.backgroundLogging()) {
			return "off";
		}
		return "on (" + settings.channels().stream().map(channel -> channel.key())
				.collect(Collectors.joining(",")) + ")";
	}

	/** The line {@code admin diagnostics reload} reports, so a live flip can be confirmed without a restart. */
	public String report() {
		DiagnosticsSettings settings = current.get();
		return "Background diagnostics: " + (settings.backgroundLogging() ? "on" : "off") + " channels="
				+ settings.channels().stream().map(channel -> channel.key()).collect(Collectors.joining(","))
				+ " from " + origin() + " (" + outcome.name().toLowerCase(Locale.ROOT) + ")";
	}
}
