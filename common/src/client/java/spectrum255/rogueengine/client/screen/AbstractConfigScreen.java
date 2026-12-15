package spectrum255.rogueengine.client.screen;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import spectrum255.rogueengine.client.DraftState;

/**
 * The three things every configuration screen needs - where to go back to, the draft shared between screens,
 * and one line of feedback - and nothing else. The old magic coordinate helpers live here no longer on
 * purpose: a screen that could place a field at {@code (220, 75)} in one call never had a reason to lay
 * itself out, which is how the hand positioned forms came to exist.
 */
public abstract class AbstractConfigScreen extends Screen {
	protected final Screen parent;
	protected final DraftState state;
	private Component status = Component.empty();
	private StringWidget statusRow;

	protected AbstractConfigScreen(Component title, Screen parent, DraftState state) {
		super(title);
		this.parent = parent;
		this.state = state;
	}

	/**
	 * Move the title and the status line into a layout as widgets instead of drawing them at fixed coordinates.
	 * A screen that binds keeps them in place when the window changes; the ones that do not fall back to the
	 * drawing at the bottom of this class, which is why a canvas screen can still own its whole window.
	 */
	protected void bindHeaderAndFooter(HeaderAndFooterLayout frame) {
		frame.addTitleHeader(this.title, this.font);
		this.statusRow = frame.addToFooter(new StringWidget(Component.empty(), this.font),
				settings -> settings.alignHorizontallyLeft().alignVerticallyTop());
		this.statusRow.setMessage(this.status);
	}

	protected void setStatus(String key, Object... arguments) {
		setStatusMessage(Component.translatable(key, arguments));
	}

	protected void setStatusMessage(Component message) {
		this.status = message;
		if (this.statusRow != null) {
			this.statusRow.setMessage(message);
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
		if (this.statusRow != null) {
			return;
		}
		graphics.centeredText(font, this.title, this.width / 2, 10, 0xFFFFFF);
		graphics.text(font, this.status, 10, this.height - 28, 0xFFFFFF);
	}

	@Override
	public void onClose() {
		minecraft.setScreenAndShow(parent);
	}
}
