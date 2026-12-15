package spectrum255.rogueengine.tool.config;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

/**
 * The only place typed text becomes a typed value. Keeping it free of client classes means every
 * parsing rule below is covered by a plain unit test instead of a manual click through the screen.
 */
public final class FieldText {
	private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_.\\-/]+");

	public sealed interface Result permits Accepted, Rejected {}

	public record Accepted(String text) implements Result {}

	/** Rejected carries a translation key rather than an English sentence, so a Chinese user never sees raw parser output. */
	public record Rejected(String messageKey, List<Object> arguments) implements Result {
		public Rejected(String messageKey, Object... arguments) {
			this(messageKey, List.of(arguments));
		}
	}

	private FieldText() {
	}

	public static String format(Object value) {
		if (value == null) {
			return "";
		}
		if (value instanceof Double doubleValue) {
			return Double.isFinite(doubleValue) ? Double.toString(doubleValue) : "";
		}
		if (value instanceof Float floatValue) {
			return Float.isFinite(floatValue) ? Float.toString(floatValue) : "";
		}
		return value.toString();
	}

	public static Result parse(ValueType type, NumberBounds bounds, List<String> choices, String raw) {
		String text = raw == null ? "" : raw.trim();
		if (text.isEmpty() && type != ValueType.STRING && type != ValueType.RAW_JSON) {
			return new Rejected("rogueengine.config.error.empty");
		}
		return switch (type) {
			case INT, LONG, FLOAT, DOUBLE -> number(type, bounds, text);
			case BOOL -> bool(text);
			case ENUM -> {
				if (choices.contains(text)) {
					yield new Accepted(text);
				}
				yield new Rejected("rogueengine.config.error.choice", String.join(", ", choices));
			}
			case IDENTIFIER -> IDENTIFIER.matcher(text).matches()
					? new Accepted(text)
					: new Rejected("rogueengine.config.error.identifier", text);
			case STRING -> new Accepted(text);
			case RAW_JSON -> json(text);
		};
	}

	private static Result json(String text) {
		if (text.isEmpty()) {
			return new Accepted("");
		}
		// BlockState.CODEC also decodes a bare block id, so the shorthand has to survive here or the
		// island block fields could only ever be written as JSON objects.
		if (IDENTIFIER.matcher(text).matches()) {
			return new Accepted(text);
		}
		try {
			JsonParser.parseString(text);
			return new Accepted(text);
		} catch (JsonSyntaxException exception) {
			return new Rejected("rogueengine.config.error.json", text);
		}
	}

	private static Result bool(String text) {
		if (text.equalsIgnoreCase("true")) {
			return new Accepted(Boolean.TRUE.toString());
		}
		if (text.equalsIgnoreCase("false")) {
			return new Accepted(Boolean.FALSE.toString());
		}
		return new Rejected("rogueengine.config.error.boolean", text);
	}

	private static Result number(ValueType type, NumberBounds bounds, String text) {
		double value;
		try {
			value = switch (type) {
				case INT -> Integer.parseInt(text);
				case LONG -> Long.parseLong(text);
				case FLOAT -> Float.parseFloat(text);
				default -> Double.parseDouble(text);
			};
		} catch (NumberFormatException exception) {
			return new Rejected("rogueengine.config.error.number", text);
		}
		if (!Double.isFinite(value)) {
			return new Rejected("rogueengine.config.error.finite", text);
		}
		if (type == ValueType.INT && value != Math.rint(value)) {
			return new Rejected("rogueengine.config.error.whole", text);
		}
		if (type == ValueType.LONG && value != Math.rint(value)) {
			return new Rejected("rogueengine.config.error.whole", text);
		}
		if (!bounds.contains(value)) {
			// An infinite ceiling would read "between 0 and 9.2e18" in a tooltip, so it gets its own message.
			return bounds.maxIsUnbounded()
					? new Rejected("rogueengine.config.error.min", bounds.minArgument())
					: new Rejected("rogueengine.config.error.range", bounds.minArgument(), bounds.maxArgument());
		}
		return new Accepted(text);
	}

	/**
	 * Write-side parse for the numeric leaves whose value a record stores as a double. The bounds are the
	 * schema's own, so a value the tree would have rejected cannot reach the draft.
	 */
	public static double requireDouble(String text, NumberBounds bounds) {
		Result result = parse(ValueType.DOUBLE, bounds, List.of(), text);
		if (result instanceof Accepted accepted) {
			return Double.parseDouble(accepted.text());
		}
		throw new IllegalArgumentException("unparsable number: " + text);
	}

	public static int requireInt(String text, NumberBounds bounds) {
		Result result = parse(ValueType.INT, bounds, List.of(), text);
		if (result instanceof Accepted accepted) {
			return Integer.parseInt(accepted.text());
		}
		throw new IllegalArgumentException("unparsable integer: " + text);
	}

	public static long requireLong(String text, NumberBounds bounds) {
		Result result = parse(ValueType.LONG, bounds, List.of(), text);
		if (result instanceof Accepted accepted) {
			return Long.parseLong(accepted.text());
		}
		throw new IllegalArgumentException("unparsable long: " + text);
	}

	/**
	 * The words worth keeping from a throwable the model raised. Codecs and identifier parsers report in
	 * English, so callers put this inside a translatable sentence instead of showing the sentence alone.
	 */
	public static String describe(Throwable failure) {
		String message = failure.getLocalizedMessage();
		return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
	}
}
