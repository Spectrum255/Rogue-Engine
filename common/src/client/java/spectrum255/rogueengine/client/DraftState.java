package spectrum255.rogueengine.client;

import java.util.LinkedHashSet;
import java.util.Set;

import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.DatapackAuthoringService;
import spectrum255.rogueengine.tool.config.ConfigPath;

public final class DraftState {
	private final DatapackAuthoringService service;
	private volatile ConfigDraft draft;
	// Screen state lives beside the draft rather than inside the widgets, so rebuilding the tree on resize
	// or after a collapse does not lose where the operator was. Mutated on the render thread only.
	private final Set<ConfigPath> collapsedPaths = new LinkedHashSet<>();
	/**
	 * Scroll offset of the tree, and it is restored after every rebuild. {@code ScrollableLayout} itself only
	 * exposes a getter, but the {@code AbstractContainerWidget} it registers on the screen has a public setter
	 * (Task 11 probe: {@code container_setter_reachable}). Overflowing the offset is harmless because the
	 * container clamps to {@code maxScrollAmount()} - which is exactly what a collapsed subtree needs.
	 */
	private int scrollTop;

	public DraftState(DatapackAuthoringService service, ConfigDraft draft) {
		this.service = service;
		this.draft = draft;
	}

	public DatapackAuthoringService service() {
		return service;
	}

	public ConfigDraft draft() {
		return draft;
	}

	public void draft(ConfigDraft draft) {
		this.draft = draft;
	}

	public Set<ConfigPath> collapsedPaths() {
		return collapsedPaths;
	}

	public int scrollTop() {
		return scrollTop;
	}

	public void scrollTop(int scrollTop) {
		this.scrollTop = scrollTop;
	}
}
