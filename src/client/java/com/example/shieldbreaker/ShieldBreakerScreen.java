package com.example.shieldbreaker;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

public class ShieldBreakerScreen extends Screen {
	private static final int MAX_SHOWN = 8;
	private EditBox nameBox;

	public ShieldBreakerScreen() {
		super(Component.literal("Shield Breaker"));
	}

	private Component toggleLabel() {
		return Component.literal("Mod: " + (Config.enabled ? "ON" : "OFF"));
	}

	@Override
	protected void init() {
		int cx = this.width / 2;

		this.addRenderableWidget(Button.builder(toggleLabel(), b -> {
			Config.enabled = !Config.enabled;
			Config.save();
			b.setMessage(toggleLabel());
		}).bounds(cx - 100, 30, 200, 20).build());

		nameBox = new EditBox(this.font, cx - 100, 70, 150, 20, Component.literal("Player name"));
		nameBox.setMaxLength(16);
		nameBox.setHint(Component.literal("Player name"));
		this.addRenderableWidget(nameBox);

		this.addRenderableWidget(Button.builder(Component.literal("Add"), b -> {
			Config.addTrusted(nameBox.getValue());
			this.rebuildWidgets();
		}).bounds(cx + 55, 70, 45, 20).build());

		List<String> names = new ArrayList<>(Config.trusted);
		for (int i = 0; i < names.size() && i < MAX_SHOWN; i++) {
			final String name = names.get(i);
			this.addRenderableWidget(Button.builder(Component.literal("Remove  " + name), b -> {
				Config.removeTrusted(name);
				this.rebuildWidgets();
			}).bounds(cx - 100, 110 + i * 22, 200, 20).build());
		}

		this.addRenderableWidget(Button.builder(Component.literal("Done"), b -> this.onClose())
				.bounds(cx - 50, this.height - 30, 100, 20).build());
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick);
		int cx = this.width / 2;
		g.drawCenteredString(this.font, this.title, cx, 12, 0xFFFFFFFF);
		g.drawString(this.font, "Trusted players (never targeted):", cx - 100, 58, 0xFFAAAAAA);
		if (Config.trusted.size() > MAX_SHOWN) {
			g.drawCenteredString(this.font, "+" + (Config.trusted.size() - MAX_SHOWN) + " more hidden",
					cx, 110 + MAX_SHOWN * 22, 0xFFAAAAAA);
		}
	}
}
