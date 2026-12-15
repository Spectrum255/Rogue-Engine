package spectrum255.rogueengine.client.screen.tree;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.network.chat.Component;

import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.config.ConfigNode;
import spectrum255.rogueengine.tool.config.FieldText;
import spectrum255.rogueengine.tool.config.NumberBounds;

/**
 * The only place in the project that maps a {@link ConfigNode.Leaf} onto a real Minecraft widget. Keeping
 * every widget class behind {@link Editor} is what lets the renderer and the descriptor stay free of client
 * imports, and it means a new {@link ValueType} has to be answered here before the tree can draw it: the
 * switch below is exhaustive, so forgetting one is a compile error rather than a blank row.
 */
public final class LeafEditors {
	/**
	 * {@code EditBox.setValue} truncates silently once a value passes the limit, so a single line gets a cap
	 * that no identifier, number or short name can reach. RAW_JSON is not an EditBox at all any more, which is
	 * what killed the old screen's 512 character wall.
	 */
	private static final int SINGLE_LINE_LIMIT = 256;
	/**
	 * {@code MultilineTextField} is unlimited by default, but its {@code setValue} truncates to whatever
	 * limit is installed, so an unbounded advanced box is a paste bomb. 64 KiB is far above the largest
	 * template this mod can author while staying a number a widget can wrap.
	 */
	private static final int JSON_CHAR_LIMIT = 65536;
	private static final int WIDGET_HEIGHT = 20;
	/** One text line in a MultiLineEditBox is the font height; the area adds its inner padding once. */
	private static final int LINE_HEIGHT = 9;
	private static final int TEXT_AREA_PADDING = 8;
	private static final int MIN_JSON_LINES = 3;
	private static final int MAX_JSON_LINES = 12;

	/**
	 * What the renderer is allowed to know about an editor: something to lay out, something to read back at
	 * apply time, something to re-push a draft value into, and the widget itself for focus and for the audit's
	 * sentinel assertions.
	 */
	public interface Editor {
		LayoutElement element();

		String value();

		void setValue(String text);

		AbstractWidget widget();
	}

	private LeafEditors() {
	}

	public static Editor create(ConfigNode.Leaf leaf, ConfigDraft draft, Font font, int width) {
		return create(leaf, draft, font, width, () -> {
		});
	}

	/**
	 * {@code onImmediateChange} fires when a button-like control moves without any text being applied. The
	 * renderer passes its rebuild callback for a {@code Choice} discriminator only: that is the single edit
	 * which changes which leaves exist at all, and waiting for the apply pass would leave the old variant's
	 * rows on screen. Every other control is read back through {@link Editor#value()} by
	 * {@code ConfigTreeRenderer.applyAll}.
	 */
	public static Editor create(ConfigNode.Leaf leaf, ConfigDraft draft, Font font, int width,
			Runnable onImmediateChange) {
		String current = FieldText.format(leaf.read().apply(draft));
		Component narration = Component.translatable(leaf.langKey());
		return switch (leaf.type()) {
			case INT, LONG, FLOAT, DOUBLE -> number(leaf, font, width, current, narration);
			case STRING, IDENTIFIER -> singleLine(font, width, current, narration);
			case BOOL -> booleanToggle(font, width, current, narration, onImmediateChange);
			case ENUM -> enumeration(leaf, draft, width, current, narration, onImmediateChange);
			case RAW_JSON -> jsonArea(font, width, current, narration);
		};
	}

	/**
	 * Numeric leaves are ordinary text fields - typing an out-of-range value has to stay possible so the
	 * operator can read the error instead of wondering why the keystroke did nothing - but the field states
	 * what range it wants. The key choice belongs here and not in {@link NumberBounds}: the model class has
	 * no business knowing language keys.
	 */
	private static Editor number(ConfigNode.Leaf leaf, Font font, int width, String current, Component narration) {
		EditBox box = new EditBox(font, 0, 0, width, WIDGET_HEIGHT, narration);
		box.setMaxLength(SINGLE_LINE_LIMIT);
		box.setTooltip(rangeTooltip(leaf.bounds()));
		box.setValue(current);
		return new WidgetEditor(box, box::getValue, box::setValue);
	}

	private static Editor singleLine(Font font, int width, String current, Component narration) {
		EditBox box = new EditBox(font, 0, 0, width, WIDGET_HEIGHT, narration);
		box.setMaxLength(SINGLE_LINE_LIMIT);
		box.setValue(current);
		return new WidgetEditor(box, box::getValue, box::setValue);
	}

	private static Editor booleanToggle(Font font, int width, String current, Component narration,
			Runnable onImmediateChange) {
		// onOffBuilder shows the vanilla translated "On"/"Off" rather than a raw true/false, and
		// displayOnlyValue drops the name prefix because the row already carries the leaf's label.
		CycleButton<Boolean> button = CycleButton.onOffBuilder(Boolean.parseBoolean(current))
				.displayOnlyValue()
				.create(0, 0, width, WIDGET_HEIGHT, narration, (source, value) -> onImmediateChange.run());
		return new WidgetEditor(button, () -> button.getValue().toString(),
				text -> button.setValue(Boolean.parseBoolean(text)));
	}

	private static Editor enumeration(ConfigNode.Leaf leaf, ConfigDraft draft, int width, String current,
			Component narration, Runnable onImmediateChange) {
		List<String> choices = new ArrayList<>(leaf.choicesFor(draft));
		// An empty list makes CycleButton.create throw, and a zero width button reads as an invisible row to
		// LayoutAudit, so a leaf whose choices have not been filled in still gets one selectable blank.
		if (choices.isEmpty()) {
			choices.add("");
		}
		// A draft value the choices no longer offer - a deleted preset - must stay visible. Dropping it would
		// show the first real choice as if it were selected, and the next apply would rewrite the field
		// without the operator ever asking. FieldText rejects it at apply time with the choices listed.
		if (!choices.contains(current)) {
			choices.add(0, current);
		}
		CycleButton<String> button = CycleButton.builder(Component::literal, current)
				.withValues(choices)
				.displayOnlyValue()
				.create(0, 0, width, WIDGET_HEIGHT, narration, (source, value) -> onImmediateChange.run());
		return new WidgetEditor(button, button::getValue, button::setValue);
	}

	/**
	 * The height follows the value being pushed in, so a block field gets a compact area and the advanced
	 * JSON editors get a tall one without the renderer having to know which leaves are special. A value typed
	 * later scrolls inside the same area; the box only resizes when the tree is rebuilt.
	 */
	private static Editor jsonArea(Font font, int width, String current, Component narration) {
		int lines = Math.min(MAX_JSON_LINES, Math.max(MIN_JSON_LINES, countLines(current)));
		MultiLineEditBox box = MultiLineEditBox.builder()
				.build(font, width, LINE_HEIGHT * lines + TEXT_AREA_PADDING, narration);
		box.setCharacterLimit(JSON_CHAR_LIMIT);
		box.setValue(current);
		return new WidgetEditor(box, box::getValue, box::setValue);
	}

	private static int countLines(String text) {
		if (text.isEmpty()) {
			return 1;
		}
		int lines = 1;
		for (int index = 0; index < text.length(); index++) {
			if (text.charAt(index) == '\n') {
				lines++;
			}
		}
		return lines;
	}

	private static Tooltip rangeTooltip(NumberBounds bounds) {
		if (bounds.unbounded()) {
			return Tooltip.create(Component.translatable("rogueengine.config.tooltip.any"));
		}
		// Checked after the unbounded case because maxIsUnbounded() is true for an unbounded range too.
		if (bounds.maxIsUnbounded()) {
			return Tooltip.create(Component.translatable("rogueengine.config.tooltip.min", bounds.minArgument()));
		}
		return Tooltip.create(Component.translatable("rogueengine.config.tooltip.range", bounds.minArgument(),
				bounds.maxArgument()));
	}

	/**
	 * One editor per widget kind, differing only in how text gets in and out: the widget is both the laid out
	 * element and the focusable thing the audit asserts on, so no adapter class per control is needed.
	 */
	private record WidgetEditor(AbstractWidget widget, Supplier<String> read, Consumer<String> write)
			implements Editor {
		@Override
		public LayoutElement element() {
			return widget;
		}

		@Override
		public String value() {
			return read.get();
		}

		@Override
		public void setValue(String text) {
			write.accept(text == null ? "" : text);
		}

		@Override
		public AbstractWidget widget() {
			return widget;
		}
	}
}
