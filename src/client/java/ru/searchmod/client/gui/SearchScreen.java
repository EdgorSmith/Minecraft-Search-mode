package ru.searchmod.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.config.SearchConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Draggable settings GUI for SearchMod. Designed for both desktop and touch / mobile
 * launchers like Mojolauncher — taps and drags work in the list area without a scroll
 * wheel.
 *
 * <p>Layout (approximate):
 * <pre>
 *  +-- title bar (drag) --------------------- X +
 *  | [BLOCKS] [ENTITIES] [SETTINGS]             |
 *  | [search ................................] |
 *  | [✓] minecraft:diamond_ore      [color] >> |
 *  | [ ] minecraft:emerald_ore      [color] >> |
 *  | ...                                        |
 *  +--------------------------------------------+
 * </pre>
 */
public class SearchScreen extends Screen {
	private static final int W = 280;
	private static final int H = 320;
	private static final int TITLE_H = 22;
	private static final int TAB_H = 22;
	private static final int ROW_H = 22;
	private static final int BG = 0xCC0F0F14;
	private static final int TITLE_BG = 0xFF1E5BCB;
	private static final int TITLE_BG_DIS = 0xFF555570;
	private static final int TAB_BG = 0xFF202028;
	private static final int TAB_BG_ACTIVE = 0xFF3060A0;
	private static final int LINE = 0xFF40404A;
	private static final int TEXT_PRIMARY = 0xFFFFFFFF;
	private static final int TEXT_SECONDARY = 0xFFBFBFC8;
	private static final int CHECK_ON_FRAME = 0xFF44CC44;
	private static final int CHECK_OFF_FRAME = 0xFF606070;
	private static final int CHECK_ON_FILL = 0xFF77FF77;
	private static final int CHECK_OFF_FILL = 0xFF1A1A22;

	/** Color palette cycled when the user taps a row's color swatch. */
	private static final int[] PALETTE = {
			0xFF80FF80, // light green (default)
			0xFFFFFFFF, // white
			0xFFFFFF55, // yellow
			0xFFFF5555, // red
			0xFFFF55FF, // magenta
			0xFF55FFFF, // cyan
			0xFFFFAA33, // orange
			0xFF8855FF  // purple
	};

	private enum Tab { BLOCKS, ENTITIES, SETTINGS }

	private int panelX;
	private int panelY;
	private Tab tab = Tab.BLOCKS;

	private boolean dragging = false;
	private int dragOffX;
	private int dragOffY;

	private EditBox searchBox;
	private LimitSlider limitSlider;
	private RadiusSlider radiusSlider;

	private final List<Item> allBlocks = new ArrayList<>();
	private final List<Item> allEntities = new ArrayList<>();
	private final List<Item> filtered = new ArrayList<>();
	private int listScroll = 0;

	// Touch / drag-to-scroll state for the list area.
	private boolean listDragging = false;
	private double listDragStartY = 0;
	private int listDragStartScroll = 0;
	private double listDragMaxAbsDy = 0;
	private int listTapIdx = -1;
	private boolean listTapOnSwatch = false;

	private record Item(String id, String displayName) {}

	public SearchScreen() {
		super(Component.literal("Search Mod"));
	}

	@Override
	protected void init() {
		SearchConfig cfg = ConfigManager.get();
		panelX = clampX(cfg.guiX);
		panelY = clampY(cfg.guiY);

		if (allBlocks.isEmpty()) {
			for (ResourceLocation rl : BuiltInRegistries.BLOCK.keySet()) {
				Block b = BuiltInRegistries.BLOCK.getValue(rl);
				if (b == null || b == net.minecraft.world.level.block.Blocks.AIR) continue;
				allBlocks.add(new Item(rl.toString(), b.getName().getString()));
			}
			allBlocks.sort(Comparator.comparing(Item::id));
		}
		if (allEntities.isEmpty()) {
			for (ResourceLocation rl : BuiltInRegistries.ENTITY_TYPE.keySet()) {
				EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(rl);
				if (t == null) continue;
				allEntities.add(new Item(rl.toString(), t.getDescription().getString()));
			}
			allEntities.sort(Comparator.comparing(Item::id));
		}

		searchBox = new EditBox(this.font,
				panelX + 6, panelY + TITLE_H + TAB_H + 4,
				W - 12, 18,
				Component.literal("search"));
		searchBox.setMaxLength(64);
		searchBox.setHint(Component.literal("type to filter..."));
		searchBox.setResponder(s -> refreshFilter());
		addRenderableWidget(searchBox);

		limitSlider = new LimitSlider(
				panelX + 12, settingsLimitSliderY(),
				W - 24, 18, cfg.limit);
		addRenderableWidget(limitSlider);

		radiusSlider = new RadiusSlider(
				panelX + 12, settingsRadiusSliderY(),
				W - 24, 18, cfg.scanRadius);
		addRenderableWidget(radiusSlider);

		refreshFilter();
		updateWidgetVisibility();
	}

	private int settingsContentTop() {
		return panelY + TITLE_H + TAB_H + 6;
	}

	private int settingsRadiusSliderY() {
		return settingsContentTop() + 24 * 4 + 4; // after 4 toggle rows
	}

	private int settingsLimitSliderY() {
		return settingsRadiusSliderY() + 24;
	}

	private int settingsUnlimitedBtnY() {
		return settingsLimitSliderY() + 22;
	}

	private int settingsHelpY() {
		return settingsUnlimitedBtnY() + 28;
	}

	private int clampX(int x) {
		return Math.max(0, Math.min(x, this.width - W));
	}

	private int clampY(int y) {
		return Math.max(0, Math.min(y, this.height - H));
	}

	private List<Item> activeSource() {
		return tab == Tab.BLOCKS ? allBlocks : allEntities;
	}

	private Set<String> activeSelection() {
		return tab == Tab.BLOCKS
				? ConfigManager.get().selectedBlocks
				: ConfigManager.get().selectedEntities;
	}

	private Map<String, Integer> activeColors() {
		return tab == Tab.BLOCKS
				? ConfigManager.get().blockColors
				: ConfigManager.get().entityColors;
	}

	private void refreshFilter() {
		String q = searchBox == null ? "" : searchBox.getValue().toLowerCase(Locale.ROOT);
		filtered.clear();
		for (Item it : activeSource()) {
			if (q.isEmpty()
					|| it.id().toLowerCase(Locale.ROOT).contains(q)
					|| it.displayName().toLowerCase(Locale.ROOT).contains(q)) {
				filtered.add(it);
			}
		}
		listScroll = 0;
	}

	private void updateWidgetVisibility() {
		boolean listTab = tab != Tab.SETTINGS;
		searchBox.visible = listTab;
		searchBox.active = listTab;
		limitSlider.visible = tab == Tab.SETTINGS;
		limitSlider.active = tab == Tab.SETTINGS;
		radiusSlider.visible = tab == Tab.SETTINGS;
		radiusSlider.active = tab == Tab.SETTINGS;
	}

	private void repositionWidgets() {
		searchBox.setX(panelX + 6);
		searchBox.setY(panelY + TITLE_H + TAB_H + 4);
		radiusSlider.setX(panelX + 12);
		radiusSlider.setY(settingsRadiusSliderY());
		limitSlider.setX(panelX + 12);
		limitSlider.setY(settingsLimitSliderY());
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick);

		g.fill(panelX, panelY, panelX + W, panelY + H, BG);
		SearchConfig cfg = ConfigManager.get();
		g.fill(panelX, panelY, panelX + W, panelY + TITLE_H, cfg.enabled ? TITLE_BG : TITLE_BG_DIS);
		String title = cfg.enabled ? "Search Mod (ON)" : "Search Mod (OFF)";
		g.drawString(this.font, title, panelX + 8, panelY + 7, TEXT_PRIMARY, false);

		// Close X — bigger touch target on mobile (18x18).
		boolean overClose = inside(mouseX, mouseY, panelX + W - 22, panelY + 2, 20, TITLE_H - 4);
		g.fill(panelX + W - 22, panelY + 2, panelX + W - 2, panelY + TITLE_H - 2,
				overClose ? 0x55FF5555 : 0x33000000);
		g.drawString(this.font, "X", panelX + W - 14, panelY + 7,
				overClose ? 0xFFFF5555 : TEXT_PRIMARY, false);

		// Tabs
		int tabW = W / 3;
		for (int i = 0; i < 3; i++) {
			Tab t = Tab.values()[i];
			int x0 = panelX + i * tabW;
			int x1 = (i == 2) ? panelX + W : x0 + tabW;
			int y0 = panelY + TITLE_H;
			int y1 = y0 + TAB_H;
			boolean active = (t == tab);
			boolean hover = inside(mouseX, mouseY, x0, y0, x1 - x0, TAB_H);
			int bg = active ? TAB_BG_ACTIVE : (hover ? 0xFF383848 : TAB_BG);
			g.fill(x0, y0, x1, y1, bg);
			String name = t.name();
			int tw = this.font.width(name);
			g.drawString(this.font, name, x0 + (x1 - x0 - tw) / 2, y0 + 7,
					TEXT_PRIMARY, false);
		}

		g.fill(panelX, panelY + TITLE_H + TAB_H, panelX + W, panelY + TITLE_H + TAB_H + 1, LINE);

		if (tab == Tab.SETTINGS) {
			renderSettings(g, mouseX, mouseY);
		} else {
			renderList(g, mouseX, mouseY);
		}
	}

	private void renderSettings(GuiGraphics g, int mx, int my) {
		SearchConfig cfg = ConfigManager.get();
		int cx = panelX + 12;
		int cy = settingsContentTop();
		int row = 24;

		drawToggleRow(g, cx, cy + row * 0, mx, my, "Module enabled (G)", cfg.enabled);
		drawToggleRow(g, cx, cy + row * 1, mx, my, "Tracers (lines)", cfg.tracers);
		drawToggleRow(g, cx, cy + row * 2, mx, my, "Outline boxes",  cfg.boxes);
		drawToggleRow(g, cx, cy + row * 3, mx, my, "X-Ray through walls (X)", cfg.xray);

		// Radius slider header
		int radiusLabelY = settingsRadiusSliderY() - 11;
		g.drawString(this.font, "Scan radius (chunks)", cx, radiusLabelY, TEXT_SECONDARY, false);
		// Limit slider header
		int limitLabelY = settingsLimitSliderY() - 11;
		String limitTxt = cfg.limit > 0 ? ("Limit: " + cfg.limit) : "Limit: UNLIMITED";
		g.drawString(this.font, limitTxt, cx, limitLabelY, TEXT_SECONDARY, false);

		// Unlimited button
		int ubx = panelX + 12;
		int uby = settingsUnlimitedBtnY();
		int ubw = (W - 24);
		int ubh = 20;
		boolean ubHover = inside(mx, my, ubx, uby, ubw, ubh);
		int ubBg = (cfg.limit < 0) ? 0xFF44AA44 : (ubHover ? 0xFF606078 : 0xFF404048);
		g.fill(ubx, uby, ubx + ubw, uby + ubh, ubBg);
		String s = cfg.limit < 0 ? "REMOVE LIMIT (active)" : "REMOVE LIMIT";
		int sw = this.font.width(s);
		g.drawString(this.font, s, ubx + (ubw - sw) / 2, uby + 6, TEXT_PRIMARY, false);

		int hy = settingsHelpY();
		g.drawString(this.font, "Tip: drag the title bar to move.",
				cx, hy, TEXT_SECONDARY, false);
		g.drawString(this.font, "R: open menu  G: on/off  X: x-ray",
				cx, hy + 12, TEXT_SECONDARY, false);
		g.drawString(this.font, "Tap the colored square next to a",
				cx, hy + 24, TEXT_SECONDARY, false);
		g.drawString(this.font, "block / entity to cycle its color.",
				cx, hy + 36, TEXT_SECONDARY, false);
	}

	private void drawToggleRow(GuiGraphics g, int x, int y, int mx, int my,
								String label, boolean value) {
		boolean hover = inside(mx, my, x, y, W - 24, 22);
		// Bigger checkbox (16x16) for touch.
		g.fill(x, y + 3, x + 16, y + 19, value ? CHECK_ON_FRAME : CHECK_OFF_FRAME);
		g.fill(x + 1, y + 4, x + 15, y + 18, value ? CHECK_ON_FILL : CHECK_OFF_FILL);
		g.drawString(this.font, label, x + 22, y + 7,
				hover ? 0xFFFFFFAA : TEXT_PRIMARY, false);
	}

	private void renderList(GuiGraphics g, int mx, int my) {
		int x0 = panelX + 4;
		int y0 = panelY + TITLE_H + TAB_H + 28;
		int x1 = panelX + W - 4;
		int y1 = panelY + H - 16;
		g.fill(x0, y0, x1, y1, 0xFF14141A);
		Set<String> sel = activeSelection();
		Map<String, Integer> colors = activeColors();

		int rowsVisible = Math.max(0, (y1 - y0) / ROW_H);
		int total = filtered.size();
		int maxScroll = Math.max(0, total - rowsVisible);
		if (listScroll > maxScroll) listScroll = maxScroll;
		if (listScroll < 0) listScroll = 0;

		int swatchSize = 14;
		int swatchX = x1 - swatchSize - 6;

		g.enableScissor(x0, y0, x1, y1);
		for (int i = 0; i < rowsVisible && (i + listScroll) < total; i++) {
			Item item = filtered.get(i + listScroll);
			int ry = y0 + i * ROW_H;
			boolean hover = inside(mx, my, x0, ry, x1 - x0, ROW_H);
			if (hover) g.fill(x0, ry, x1, ry + ROW_H, 0xFF242430);

			boolean on = sel.contains(item.id());
			// Bigger checkbox
			int chkX = x0 + 4;
			int chkY = ry + 3;
			g.fill(chkX, chkY, chkX + 16, chkY + 16, on ? CHECK_ON_FRAME : CHECK_OFF_FRAME);
			g.fill(chkX + 1, chkY + 1, chkX + 15, chkY + 15, on ? CHECK_ON_FILL : CHECK_OFF_FILL);

			// Color swatch
			int sy0 = ry + (ROW_H - swatchSize) / 2;
			int color = colors.getOrDefault(item.id(), SearchConfig.DEFAULT_COLOR);
			g.fill(swatchX - 1, sy0 - 1, swatchX + swatchSize + 1, sy0 + swatchSize + 1, 0xFF000000);
			g.fill(swatchX, sy0, swatchX + swatchSize, sy0 + swatchSize, color);

			String label = item.displayName().isEmpty() ? item.id() : item.displayName();
			int maxW = swatchX - 4 - (chkX + 20);
			String shown = truncate(label, maxW);
			g.drawString(this.font, shown, chkX + 22, ry + 7, TEXT_PRIMARY, false);
		}
		g.disableScissor();

		// Scrollbar (drag target too).
		if (maxScroll > 0) {
			int sbX = x1 - 3;
			int sbH = (y1 - y0);
			g.fill(sbX, y0, sbX + 3, y1, 0xFF202028);
			int thumbH = Math.max(14, sbH * rowsVisible / Math.max(1, total));
			int thumbY = y0 + (sbH - thumbH) * listScroll / Math.max(1, maxScroll);
			g.fill(sbX, thumbY, sbX + 3, thumbY + thumbH, 0xFF6080C0);
		}

		// Footer info
		int sy = y1 + 3;
		String info = "selected " + sel.size() + "  |  showing " + total
				+ (tab == Tab.BLOCKS ? " blocks" : " entities");
		g.drawString(this.font, info, panelX + 6, sy, TEXT_SECONDARY, false);
	}

	private String truncate(String s, int maxPx) {
		if (this.font.width(s) <= maxPx) return s;
		while (s.length() > 1 && this.font.width(s + "...") > maxPx) {
			s = s.substring(0, s.length() - 1);
		}
		return s + "...";
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent ev, boolean dblClick) {
		double mx = ev.x();
		double my = ev.y();

		// Close X (bigger hit box)
		if (inside((int) mx, (int) my, panelX + W - 22, panelY + 2, 20, TITLE_H - 4)) {
			this.onClose();
			return true;
		}

		// Title bar -> drag
		if (inside((int) mx, (int) my, panelX, panelY, W - 24, TITLE_H)) {
			dragging = true;
			dragOffX = (int) mx - panelX;
			dragOffY = (int) my - panelY;
			return true;
		}

		// Tab strip
		if (my >= panelY + TITLE_H && my < panelY + TITLE_H + TAB_H
				&& mx >= panelX && mx < panelX + W) {
			int tabW = W / 3;
			int idx = (int) ((mx - panelX) / tabW);
			if (idx >= 0 && idx < 3) {
				tab = Tab.values()[idx];
				refreshFilter();
				updateWidgetVisibility();
				return true;
			}
		}

		if (tab == Tab.SETTINGS) {
			SearchConfig cfg = ConfigManager.get();
			int cx = panelX + 12;
			int cy = settingsContentTop();
			int row = 24;
			if (inside((int) mx, (int) my, cx, cy + row * 0, W - 24, 22)) {
				cfg.enabled = !cfg.enabled;
				ConfigManager.save();
				return true;
			}
			if (inside((int) mx, (int) my, cx, cy + row * 1, W - 24, 22)) {
				cfg.tracers = !cfg.tracers;
				ConfigManager.save();
				return true;
			}
			if (inside((int) mx, (int) my, cx, cy + row * 2, W - 24, 22)) {
				cfg.boxes = !cfg.boxes;
				ConfigManager.save();
				return true;
			}
			if (inside((int) mx, (int) my, cx, cy + row * 3, W - 24, 22)) {
				cfg.xray = !cfg.xray;
				ConfigManager.save();
				return true;
			}
			// Unlimited button
			int ubx = panelX + 12;
			int uby = settingsUnlimitedBtnY();
			int ubw = (W - 24);
			int ubh = 20;
			if (inside((int) mx, (int) my, ubx, uby, ubw, ubh)) {
				cfg.limit = (cfg.limit < 0) ? 64 : -1;
				if (cfg.limit > 0) limitSlider.setFromValue(cfg.limit);
				ConfigManager.save();
				return true;
			}
		} else {
			// List area: begin a touch / click. Decide tap vs drag on release.
			int x0 = panelX + 4;
			int y0 = panelY + TITLE_H + TAB_H + 28;
			int x1 = panelX + W - 4;
			int y1 = panelY + H - 16;
			if (mx >= x0 && mx < x1 && my >= y0 && my < y1) {
				int rowsVisible = Math.max(0, (y1 - y0) / ROW_H);
				int row = (int) ((my - y0) / ROW_H);
				int idx = row + listScroll;
				listDragging = true;
				listDragStartY = my;
				listDragStartScroll = listScroll;
				listDragMaxAbsDy = 0;
				listTapIdx = (row >= 0 && row < rowsVisible && idx >= 0 && idx < filtered.size()) ? idx : -1;
				// Tap-zone for the color swatch: right ~22 pixels of the row.
				int swatchSize = 14;
				int swatchX = x1 - swatchSize - 6;
				listTapOnSwatch = mx >= swatchX - 4;
				return true;
			}
		}

		return super.mouseClicked(ev, dblClick);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent ev) {
		if (dragging) {
			dragging = false;
			ConfigManager.get().guiX = panelX;
			ConfigManager.get().guiY = panelY;
			ConfigManager.save();
			return true;
		}
		if (listDragging) {
			boolean wasTap = listDragMaxAbsDy < 6;
			listDragging = false;
			if (wasTap && listTapIdx >= 0 && listTapIdx < filtered.size()) {
				Item item = filtered.get(listTapIdx);
				if (listTapOnSwatch) {
					cycleColor(item.id());
				} else {
					toggleSelection(item.id());
				}
				ConfigManager.save();
			}
			return true;
		}
		return super.mouseReleased(ev);
	}

	private void toggleSelection(String id) {
		Set<String> sel = activeSelection();
		if (sel.contains(id)) sel.remove(id);
		else sel.add(id);
	}

	private void cycleColor(String id) {
		Map<String, Integer> colors = activeColors();
		int cur = colors.getOrDefault(id, SearchConfig.DEFAULT_COLOR);
		int idx = 0;
		for (int i = 0; i < PALETTE.length; i++) {
			if (PALETTE[i] == cur) { idx = i; break; }
		}
		colors.put(id, PALETTE[(idx + 1) % PALETTE.length]);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent ev, double dx, double dy) {
		if (dragging) {
			int newX = clampX((int) ev.x() - dragOffX);
			int newY = clampY((int) ev.y() - dragOffY);
			panelX = newX;
			panelY = newY;
			repositionWidgets();
			return true;
		}
		if (listDragging) {
			double total = ev.y() - listDragStartY;
			listDragMaxAbsDy = Math.max(listDragMaxAbsDy, Math.abs(total));
			int delta = (int) Math.round(total / (double) ROW_H);
			listScroll = listDragStartScroll - delta;
			return true;
		}
		return super.mouseDragged(ev, dx, dy);
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double sx, double sy) {
		if (tab != Tab.SETTINGS) {
			int x0 = panelX + 4;
			int y0 = panelY + TITLE_H + TAB_H + 28;
			int x1 = panelX + W - 4;
			int y1 = panelY + H - 16;
			if (mx >= x0 && mx < x1 && my >= y0 && my < y1) {
				listScroll -= (int) Math.signum(sy) * 3;
				return true;
			}
		}
		return super.mouseScrolled(mx, my, sx, sy);
	}

	@Override
	public boolean keyPressed(KeyEvent ev) {
		return super.keyPressed(ev);
	}

	@Override
	public void onClose() {
		ConfigManager.get().guiX = panelX;
		ConfigManager.get().guiY = panelY;
		ConfigManager.save();
		super.onClose();
	}

	private static boolean inside(int mx, int my, int x, int y, int w, int h) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}

	/** Slider 1..1000 controlling SearchConfig.limit. Disabled while limit==-1. */
	private static class LimitSlider extends AbstractSliderButton {
		LimitSlider(int x, int y, int width, int height, int currentLimit) {
			super(x, y, width, height, Component.literal("Limit"),
					currentLimit > 0 ? toSlider(currentLimit) : toSlider(64));
			updateMessage();
		}

		void setFromValue(int v) {
			this.value = toSlider(Math.max(1, Math.min(1000, v)));
			updateMessage();
		}

		private static double toSlider(int v) {
			return (Math.max(1, Math.min(1000, v)) - 1) / 999.0;
		}

		private static int fromSlider(double s) {
			return Math.max(1, Math.min(1000, (int) Math.round(1 + s * 999.0)));
		}

		@Override
		protected void updateMessage() {
			SearchConfig cfg = ConfigManager.get();
			String txt = (cfg.limit < 0) ? "Unlimited" : ("Limit: " + fromSlider(this.value));
			this.setMessage(Component.literal(txt));
		}

		@Override
		protected void applyValue() {
			SearchConfig cfg = ConfigManager.get();
			if (cfg.limit < 0) return;
			cfg.limit = fromSlider(this.value);
			ConfigManager.save();
		}
	}

	/** Slider 1..16 controlling SearchConfig.scanRadius. */
	private static class RadiusSlider extends AbstractSliderButton {
		RadiusSlider(int x, int y, int width, int height, int current) {
			super(x, y, width, height, Component.literal("Radius"), toSlider(current));
			updateMessage();
		}

		private static double toSlider(int v) {
			return (Math.max(1, Math.min(16, v)) - 1) / 15.0;
		}

		private static int fromSlider(double s) {
			return Math.max(1, Math.min(16, (int) Math.round(1 + s * 15.0)));
		}

		@Override
		protected void updateMessage() {
			this.setMessage(Component.literal("Radius: " + fromSlider(this.value) + " chunks"));
		}

		@Override
		protected void applyValue() {
			ConfigManager.get().scanRadius = fromSlider(this.value);
			ConfigManager.save();
		}
	}
}
