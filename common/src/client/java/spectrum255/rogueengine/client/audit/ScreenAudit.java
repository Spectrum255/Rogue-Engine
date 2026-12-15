package spectrum255.rogueengine.client.audit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractContainerWidget;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.PlainTextButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.client.DraftState;
import spectrum255.rogueengine.client.RogueEngineConfigScreen;
import spectrum255.rogueengine.client.screen.MapPreviewScreen;
import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.DatapackAuthoringService;
import spectrum255.rogueengine.tool.config.LayoutAudit;

/**
 * The five things only a real client can answer, written as {@code AUDIT <kind> <detail>} lines for
 * {@code verification/screen-audit.ps1} to assert. Nothing here is a unit test: font metrics, the scroll
 * container's own children and what survives {@code Screen.resize()} are all invisible to one.
 *
 * <p>An {@code entry} function adds a sixth check that only the loader can answer - whether the configuration
 * screen the loader's own mod list entry builds actually returns to the screen it was opened from - which is
 * why the two modules can share everything above and still be tested separately.</p>
 *
 * <p>The client this runs in never enters a world, so {@code hasSingleplayerServer()} is false and the
 * permissions paragraph is in its read only shape - which is exactly the branch a real client can reach
 * without a server. The writable branch is covered by {@code PermissionsModelTest} instead.</p>
 */
public final class ScreenAudit {
	private static final String EXPANDED = "▾ ";
	private static final String FOLDED = "▸ ";
	private static final String SENTINEL = "audit-sentinel";

	private final Minecraft minecraft;
	private final Path report;
	private final UnaryOperator<Screen> entry;
	private final List<String> lines = new ArrayList<>();

	public ScreenAudit(Minecraft minecraft, Path report, UnaryOperator<Screen> entry) {
		this.minecraft = minecraft;
		this.report = report;
		this.entry = entry;
	}

	public void run() {
		try {
			if (this.entry != null) {
				step("ENTRY", this::entryProbe);
			}
			DraftState state = new DraftState(new DatapackAuthoringService(DatapackAuthoringService.configRoot()),
					ConfigDraft.defaultDraft());
			RogueEngineConfigScreen screen = new RogueEngineConfigScreen(null, state);
			this.minecraft.setScreenAndShow(screen);
			step("LAYOUT", () -> layout("config", screen, screen.contentHeight()));
			step("TEXT_FITS", () -> textFits(screen));
			step("PERMISSIONS_READONLY", () -> permissionsReadOnly(screen));
			step("RESIZE_KEEPS_INPUT", () -> resizeKeepsInput(screen));
			step("LAYOUT", () -> tinyWindow(screen));
			step("FOLD", () -> fold(screen, state));
			MapPreviewScreen preview = new MapPreviewScreen(screen, state);
			this.minecraft.setScreenAndShow(preview);
			step("LAYOUT", () -> layout("preview", preview, preview.contentHeight()));
		} catch (RuntimeException failure) {
			line("AUDIT FATAL " + failure);
		}
		write();
	}

	// ---- the five audits ----

	/**
	 * Open the configuration screen through the loader's own entry point and close it again. Every other check
	 * here builds its screen directly, so this is the only one that runs the code a player actually clicks.
	 */
	private void entryProbe() {
		Screen from = new Screen(Component.literal("audit-entry")) {};
		this.minecraft.setScreenAndShow(from);
		Screen opened = this.entry.apply(this.minecraft.gui.screen());
		if (opened == null) {
			line("AUDIT ENTRY PROBLEM the entry point returned no screen");
			return;
		}
		this.minecraft.setScreenAndShow(opened);
		opened.onClose();
		if (this.minecraft.gui.screen() != from) {
			line("AUDIT ENTRY PROBLEM " + opened.getClass().getSimpleName() + " closed onto "
					+ (this.minecraft.gui.screen() == null ? "nothing"
							: this.minecraft.gui.screen().getClass().getSimpleName())
					+ " instead of back to the screen it was opened from");
			return;
		}
		line("AUDIT ENTRY OK " + opened.getClass().getSimpleName());
	}

	private void layout(String label, Screen screen, int contentHeight) {
		List<LayoutAudit.Box> boxes = boxes(screen);
		List<LayoutAudit.Problem> problems =
				new ArrayList<>(LayoutAudit.audit(boxes, screen.width, screen.height, contentHeight));
		AbstractContainerWidget container = containerOf(screen);
		if (container != null) {
			// The viewport is left out of the box list on purpose - every row inside it would be reported as
			// overlapping it - so its own bounds are checked on their own.
			problems.addAll(LayoutAudit.outOfBounds(List.of(boxOf(container)), screen.width, screen.height));
			// Rows below the fold are clipped by the viewport, so they cannot be judged against the screen, but a
			// row wider than the viewport is a layout bug wherever it sits. The height bound is lifted so only
			// the horizontal side is judged.
			problems.addAll(LayoutAudit.outOfBounds(contentBoxes(container),
					container.getX() + container.getWidth(), Integer.MAX_VALUE));
		}
		if (problems.isEmpty()) {
			line("AUDIT LAYOUT OK " + label + " boxes=" + boxes.size() + " screen=" + screen.width + "x"
					+ screen.height + " content=" + contentHeight);
			return;
		}
		for (LayoutAudit.Problem problem : problems) {
			line("AUDIT LAYOUT " + problem.messageKey() + " " + problem.arguments());
		}
	}

	/** A window too small to show the tree has to say so, which is the one finding the audit expects there. */
	private void tinyWindow(Screen screen) {
		int width = this.minecraft.getWindow().getGuiScaledWidth();
		int height = this.minecraft.getWindow().getGuiScaledHeight();
		screen.resize(width, 96);
		List<LayoutAudit.Problem> problems =
				LayoutAudit.audit(boxes(screen), screen.width, screen.height, contentHeightOf(screen));
		screen.resize(width, height);
		boolean saidSo = problems.size() == 1
				&& "rogueengine.config.too_small".equals(problems.get(0).messageKey());
		if (saidSo) {
			line("AUDIT LAYOUT OK tiny too_small");
		} else {
			line("AUDIT LAYOUT tiny expected too_small, got " + problems);
		}
	}

	private void textFits(Screen screen) {
		Font font = this.minecraft.font;
		int contentWidth = contentWidthOf(screen);
		List<String> problems = new ArrayList<>();
		int measured = 0;
		for (AbstractWidget widget : widgetsOf(screen.children())) {
			if (widget instanceof AbstractContainerWidget || widget instanceof MultiLineTextWidget
					|| widget instanceof EditBox) {
				// A viewport clips, a label wraps, and an input box measures its own value rather than a label.
				continue;
			}
			int limit = widget instanceof StringWidget ? contentWidth : widget.getWidth();
			int width = font.width(widget.getMessage());
			measured++;
			if (width > limit) {
				problems.add(id(widget) + " measures " + width + " > " + limit);
			}
		}
		// A key that does not resolve measures as its own name, which turns every button into a false finding,
		// so the report carries one resolved sample to tell a real overflow from a missing language file.
		String sample = Component.translatable("rogueengine.config.save").getString();
		if (problems.isEmpty()) {
			line("AUDIT TEXT_FITS OK measured=" + measured + " sample=" + sample);
			return;
		}
		line("AUDIT TEXT_FITS sample=" + sample);
		problems.forEach(problem -> line("AUDIT TEXT_FITS " + problem));
	}

	private void permissionsReadOnly(RogueEngineConfigScreen screen) {
		List<AbstractWidget> controls = screen.permissionsWidgets().stream()
				.filter(widget -> widget instanceof CycleButton || widget instanceof Button)
				.toList();
		if (controls.isEmpty()) {
			line("AUDIT PERMISSIONS_READONLY OK controls=0");
			return;
		}
		line("AUDIT PERMISSIONS_READONLY " + controls.size() + " controls on a page that may not write");
	}

	/**
	 * The regression lock for spec §3.3: {@code Screen.resize()} reaches {@code repositionElements()}, so a
	 * window drag must not rebuild a single widget. A unit test cannot see this, because the whole point is
	 * what a real screen object does with its real widgets.
	 */
	private void resizeKeepsInput(Screen screen) {
		EditBox box = null;
		for (AbstractWidget widget : widgetsOf(screen.children())) {
			if (widget instanceof EditBox candidate) {
				box = candidate;
				break;
			}
		}
		if (box == null) {
			line("AUDIT RESIZE_KEEPS_INPUT no EditBox to seed");
			return;
		}
		box.setValue(SENTINEL);
		int before = widgetsOf(screen.children()).size();
		screen.resize(screen.width - 40, screen.height - 20);
		screen.resize(screen.width + 40, screen.height + 20);
		screen.resize(this.minecraft.getWindow().getGuiScaledWidth(),
				this.minecraft.getWindow().getGuiScaledHeight());
		int after = widgetsOf(screen.children()).size();
		if (SENTINEL.equals(box.getValue()) && before == after) {
			line("AUDIT RESIZE_KEEPS_INPUT OK widgets=" + after);
			return;
		}
		line("AUDIT RESIZE_KEEPS_INPUT value=" + box.getValue() + " widgets=" + before + "->" + after);
	}

	/** Fold, unfold, and prove the preference survives a second screen built from the same session. */
	private void fold(RogueEngineConfigScreen screen, DraftState state) {
		List<LayoutAudit.Box> openBoxes = boxes(screen);
		int openCount = widgetsOf(screen.children()).size();
		PlainTextButton header = firstHeader(screen, EXPANDED);
		if (header == null) {
			line("AUDIT FOLD no expanded header to press");
			return;
		}
		header.onPress(null);
		int foldedCount = widgetsOf(screen.children()).size();
		PlainTextButton closed = firstHeader(screen, FOLDED);
		if (closed == null) {
			line("AUDIT FOLD the header did not fold");
			return;
		}
		closed.onPress(null);
		boolean restored = boxes(screen).equals(openBoxes);
		// Leave it folded, because the preference living in DraftState rather than in a widget is only provable
		// by building a second screen from the same session and finding the fold still there.
		PlainTextButton again = firstHeader(screen, EXPANDED);
		if (again == null) {
			line("AUDIT FOLD the header did not unfold");
			return;
		}
		again.onPress(null);
		int foldedAgain = widgetsOf(screen.children()).size();
		RogueEngineConfigScreen second = new RogueEngineConfigScreen(null, state);
		this.minecraft.setScreenAndShow(second);
		int secondCount = widgetsOf(second.children()).size();

		boolean shrunk = foldedCount < openCount;
		boolean kept = secondCount == foldedAgain && !state.collapsedPaths().isEmpty();
		if (shrunk && restored && kept) {
			line("AUDIT FOLD OK open=" + openCount + " folded=" + foldedCount);
			return;
		}
		line("AUDIT FOLD shrunk=" + shrunk + " restored=" + restored + " kept=" + kept + " counts="
				+ openCount + "/" + foldedCount + "/" + foldedAgain + "/" + secondCount);
	}

	// ---- plumbing ----

	private void step(String kind, Runnable action) {
		try {
			action.run();
		} catch (RuntimeException failure) {
			line("AUDIT " + kind + " ERROR " + failure);
		}
	}

	private void line(String text) {
		this.lines.add(text);
	}

	private void write() {
		try {
			Files.write(this.report, this.lines, StandardCharsets.UTF_8);
		} catch (IOException failure) {
			RogueEngine.LOGGER.error("Could not write the screen audit report to " + this.report, failure);
		}
	}

	private static List<LayoutAudit.Box> boxes(Screen screen) {
		AbstractContainerWidget container = containerOf(screen);
		Set<AbstractWidget> inside = container == null
				? Set.of()
				: new HashSet<>(widgetsOf(container.children()));
		List<LayoutAudit.Box> out = new ArrayList<>();
		for (AbstractWidget widget : widgetsOf(screen.children())) {
			if (widget instanceof AbstractContainerWidget) {
				continue;
			}
			if (widget.getMessage().getString().isBlank()) {
				// A line with nothing to say draws nothing, and LayoutAudit reads a zero sized box as a widget
				// that was never laid out. The status row is empty until something happens, which is not a bug.
				continue;
			}
			LayoutAudit.Box box = boxOf(widget);
			if (inside.contains(widget)) {
				// Rows below the fold are reachable by scrolling and the viewport clips them, so only the part
				// that can actually be seen is judged.
				int top = Math.max(box.y(), container.getY());
				int bottom = Math.min(box.bottom(), container.getY() + container.getHeight());
				if (bottom <= top) {
					continue;
				}
				box = new LayoutAudit.Box(box.id(), box.x(), top, box.width(), bottom - top);
			}
			out.add(box);
		}
		return List.copyOf(out);
	}

	private static LayoutAudit.Box boxOf(AbstractWidget widget) {
		return new LayoutAudit.Box(id(widget), widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight());
	}

	/** Every row inside the viewport, folded or below the fold, with no vertical clipping applied. */
	private static List<LayoutAudit.Box> contentBoxes(AbstractContainerWidget container) {
		List<LayoutAudit.Box> out = new ArrayList<>();
		for (AbstractWidget widget : widgetsOf(container.children())) {
			if (widget.getMessage().getString().isBlank()) {
				continue;
			}
			out.add(boxOf(widget));
		}
		return out;
	}

	private static String id(AbstractWidget widget) {
		return widget.getClass().getSimpleName() + ":" + widget.getMessage().getString();
	}

	private static AbstractContainerWidget containerOf(Screen screen) {
		for (GuiEventListener listener : screen.children()) {
			if (listener instanceof AbstractContainerWidget container) {
				return container;
			}
		}
		return null;
	}

	private static PlainTextButton firstHeader(Screen screen, String glyph) {
		for (AbstractWidget widget : widgetsOf(screen.children())) {
			if (widget instanceof PlainTextButton button && button.getMessage().getString().startsWith(glyph)) {
				return button;
			}
		}
		return null;
	}

	private static List<AbstractWidget> widgetsOf(List<? extends GuiEventListener> listeners) {
		List<AbstractWidget> out = new ArrayList<>();
		for (GuiEventListener listener : listeners) {
			if (listener instanceof AbstractWidget widget) {
				out.add(widget);
			}
			if (listener instanceof ContainerEventHandler handler) {
				out.addAll(widgetsOf(handler.children()));
			}
		}
		return out;
	}

	private static int contentHeightOf(Screen screen) {
		return screen instanceof RogueEngineConfigScreen config ? config.contentHeight()
				: screen instanceof MapPreviewScreen preview ? preview.contentHeight() : 0;
	}

	private static int contentWidthOf(Screen screen) {
		return screen instanceof RogueEngineConfigScreen config ? config.contentWidth() : screen.width;
	}
}
