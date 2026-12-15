package spectrum255.rogueengine.runtime;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

/**
 * The developer switch for the background loading chain: whether the deferred work behind a teleport, a box
 * creation, a scene reset, a budgeted placement and a prebuilt compile narrates itself into the log.
 *
 * <p>It lives in the server local {@code config/rogueengine/diagnostics.json} rather than in a data pack for the
 * same reason the command levels do: a downloaded world must not decide how much of this server's internals end
 * up in its log. It defaults to off, because the traces it enables are per-chunk and per-tick.</p>
 */
public record DiagnosticsSettings(int schemaVersion, boolean backgroundLogging, List<Channel> channels) {
	public static final int SCHEMA_VERSION = 1;

	/** Written as the channel list whenever every channel is on, so a file stays short after a full switch. */
	public static final String ALL_CHANNELS = "*";

	/** A channel with no traces left to write is a mistake, not a setting, so the enum is the only source. */
	public enum Channel {
		/** {@code ChunkPreparationService}: the chunk wait that has to finish before a box teleport happens. */
		PREPARATION,
		/** {@code PlayerTransferService} and {@code evacuate}: where a player is being moved to and why not. */
		TRANSFER,
		/** Box creation, including the staged prebuilt copy that runs before the dimension exists. */
		CREATION,
		/** Scene reset, whose placement runs across ticks after the box was cleared. */
		RESET,
		/** The budgeted placement queues: what is queued, what ran, what the budget cut off. */
		PLACEMENT,
		/** The prebuilt compile that runs on its own daemon thread. */
		PREBUILT;

		public String key() {
			return name().toLowerCase(Locale.ROOT);
		}

		public static Optional<Channel> byKey(String key) {
			for (Channel channel : values()) {
				if (channel.key().equals(key)) {
					return Optional.of(channel);
				}
			}
			return Optional.empty();
		}
	}

	public static final DiagnosticsSettings DEFAULT = new DiagnosticsSettings(SCHEMA_VERSION, false,
			EnumSet.allOf(Channel.class).stream().toList());

	/**
	 * Names are the enum's lower case keys, and {@code "*"} means all of them. An unknown name is rejected
	 * rather than ignored: a typo in a developer switch that silently traces nothing is worse than a refused
	 * file, because the operator is waiting for log lines that will never arrive.
	 */
	private static final Codec<List<Channel>> CHANNELS_CODEC = Codec.STRING.listOf().comapFlatMap(names -> {
		if (names.isEmpty()) {
			return DataResult.success(List.of());
		}
		if (names.size() == 1 && ALL_CHANNELS.equals(names.get(0))) {
			return DataResult.success(EnumSet.allOf(Channel.class).stream().toList());
		}
		List<Channel> parsed = new ArrayList<>(names.size());
		for (String name : names) {
			Channel channel = Channel.byKey(name).orElse(null);
			if (channel == null) {
				return DataResult.error(() -> "Unknown diagnostics channel: " + name);
			}
			if (!parsed.contains(channel)) {
				parsed.add(channel);
			}
		}
		return DataResult.success(List.copyOf(parsed));
	}, channels -> channels.size() == Channel.values().length ? List.of(ALL_CHANNELS)
			: channels.stream().map(Channel::key).toList());

	public static final Codec<DiagnosticsSettings> CODEC = RecordCodecBuilder.<DiagnosticsSettings>create(
			instance -> instance.group(
					Codec.intRange(SCHEMA_VERSION, SCHEMA_VERSION)
							.optionalFieldOf("schema_version", SCHEMA_VERSION)
							.forGetter(DiagnosticsSettings::schemaVersion),
					Codec.BOOL.optionalFieldOf("background_logging", false)
							.forGetter(DiagnosticsSettings::backgroundLogging),
					CHANNELS_CODEC.xmap(List::copyOf, List::copyOf)
							.optionalFieldOf("channels", DEFAULT.channels())
							.forGetter(DiagnosticsSettings::channels))
					.apply(instance, DiagnosticsSettings::new))
			.validate(DiagnosticsSettings::validate);

	public DataResult<DiagnosticsSettings> validate() {
		if (schemaVersion != SCHEMA_VERSION) {
			return DataResult.error(() -> "Unsupported diagnostics schema_version: " + schemaVersion);
		}
		if (backgroundLogging && channels.isEmpty()) {
			return DataResult.error(() -> "channels must name at least one channel once background_logging is on");
		}
		return DataResult.success(this);
	}

	/** The gate every trace call goes through, so one switch decides whether a channel speaks at all. */
	public boolean enabled(Channel channel) {
		return backgroundLogging && channels.contains(channel);
	}
}
