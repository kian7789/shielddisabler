package com.example.shieldbreaker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

public class ShieldBreakerClient implements ClientModInitializer {
	private static final float RANGE = 2.5f;          // start range (blocks), target must be under crosshair
	private static final float COMMIT_RANGE = 3.0f;   // once started, keep hitting while target is within this
	private static final int HITS = 4;                // total clicks in the burst
	private static final int HITS_PER_TICK = 2;       // clicks sent each tick: 4 clicks / 2 per tick = 2 ticks = ~100 ms
	private static final int TICKS_BETWEEN_GROUPS = 1; // ticks between each group of clicks (20 ticks = 1 second)
	private static final int SWAP_DELAY_TICKS = 0;    // 0 = hit on the same tick as the axe swap
	private static final int RETURN_DELAY_TICKS = 0;  // 0 = swap back on the same tick as the last hit

	private static final int COOLDOWN_TICKS = 20;          // after any combo, wait this long before the next one (20 = 1 s)
	private static final int SAME_TARGET_LOCK_TICKS = 60;  // same player can't be hit again until their shield goes down, or this long passes (60 = 3 s)

	private enum State { IDLE, HITTING, RETURNING }

	private State state = State.IDLE;
	private int returnSlot = -1;
	private int hitsDone = 0;
	private int timer = 0;
	private Player lockedTarget = null;
	private int cooldown = 0;
	private java.util.UUID lastTarget = null;
	private int lastTargetLock = 0;
	private static boolean pendingOpen = false;

	@Override
	public void onInitializeClient() {
		Config.load();

		// Type /sb in chat to open the settings screen.
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
				dispatcher.register(ClientCommandManager.literal("sb").executes(ctx -> {
					pendingOpen = true;
					return 1;
				})));

		ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
	}

	private void onTick(Minecraft mc) {
		// Open the screen one tick after the command so the chat screen doesn't close it.
		if (pendingOpen) {
			pendingOpen = false;
			mc.setScreen(new ShieldBreakerScreen());
			return;
		}

		LocalPlayer player = mc.player;
		if (player == null || mc.gameMode == null) {
			reset();
			return;
		}
		if (mc.screen != null || !Config.enabled) {
			if (state != State.IDLE) restore(player);
			return;
		}

		if (cooldown > 0) cooldown--;
		if (lastTargetLock > 0) lastTargetLock--;

		switch (state) {
			case IDLE -> {
				if (cooldown > 0) return;
				Player target = getTargetedPlayer(mc);

				// Don't re-fire on the same player until we see their shield go down
				// (or the lock times out). Stops spamming when the screen lags behind.
				if (target != null && lastTarget != null && lastTargetLock > 0
						&& target.getUUID().equals(lastTarget)) {
					if (!target.isBlocking()) {
						lastTarget = null;
						lastTargetLock = 0;
					}
					return;
				}

				if (target == null
						|| Config.isTrusted(target.getName().getString())
						|| player.distanceTo(target) > RANGE
						|| !target.isBlocking()) return;

				// Only active while you are holding a sword or an axe.
				int current = player.getInventory().getSelectedSlot();
				ItemStack held = player.getInventory().getItem(current);
				if (!isAxe(held) && !isSword(held)) return;

				int axeSlot = isAxe(held) ? current : findAxeInHotbar(player);
				if (axeSlot == -1) return;

				returnSlot = (axeSlot == current) ? -1 : current;
				if (axeSlot != current) player.getInventory().setSelectedSlot(axeSlot);
				lockedTarget = target;
				lastTarget = target.getUUID();
				lastTargetLock = SAME_TARGET_LOCK_TICKS;
				hitsDone = 0;
				timer = SWAP_DELAY_TICKS;
				state = State.HITTING;
				hittingTick(mc, player); // first hit goes out on the same tick as the swap
			}

			case HITTING -> hittingTick(mc, player);

			case RETURNING -> {
				if (--timer > 0) return;
				restore(player);
			}
		}
	}

	private void hittingTick(Minecraft mc, LocalPlayer player) {
		// Once the combo starts, it keeps going even if the target moves off the
		// crosshair, as long as they stay in reach. This stops misses mid-combo.
		Player t = lockedTarget;
		if (t == null || t.isRemoved() || !t.isAlive() || player.distanceTo(t) > COMMIT_RANGE) {
			restore(player);
			return;
		}
		// Shield is down (disabled or lowered): stop clicking and swap back right away.
		if (hitsDone > 0 && !t.isBlocking()) {
			restore(player);
			return;
		}
		if (timer > 0) {
			timer--;
			return;
		}

		for (int i = 0; i < HITS_PER_TICK && hitsDone < HITS; i++) {
			mc.gameMode.attack(player, t);
			player.swing(InteractionHand.MAIN_HAND);
			hitsDone++;
		}

		if (hitsDone >= HITS) {
			if (RETURN_DELAY_TICKS <= 0) {
				restore(player);
			} else {
				timer = RETURN_DELAY_TICKS;
				state = State.RETURNING;
			}
		} else {
			timer = TICKS_BETWEEN_GROUPS - 1;
		}
	}

	private void restore(LocalPlayer player) {
		if (hitsDone > 0) cooldown = COOLDOWN_TICKS;
		if (returnSlot >= 0) player.getInventory().setSelectedSlot(returnSlot);
		reset();
	}

	private void reset() {
		returnSlot = -1;
		hitsDone = 0;
		timer = 0;
		lockedTarget = null;
		state = State.IDLE;
	}

	private Player getTargetedPlayer(Minecraft mc) {
		HitResult hit = mc.hitResult;
		if (hit instanceof EntityHitResult ehr && ehr.getEntity() instanceof Player p && p != mc.player) {
			return p;
		}
		return null;
	}

	private int findAxeInHotbar(LocalPlayer player) {
		for (int i = 0; i < 9; i++) {
			if (isAxe(player.getInventory().getItem(i))) return i;
		}
		return -1;
	}

	private boolean isAxe(ItemStack stack) {
		return stack.is(ItemTags.AXES);
	}

	private boolean isSword(ItemStack stack) {
		return stack.is(ItemTags.SWORDS);
	}

	public static final class Config {
		public static boolean enabled = true;
		public static final List<String> trusted = new ArrayList<>();

		private Config() {}

		private static Path file() {
			return FabricLoader.getInstance().getConfigDir().resolve("shieldbreaker.txt");
		}

		public static void load() {
			trusted.clear();
			try {
				Path f = file();
				if (!Files.exists(f)) return;
				for (String line : Files.readAllLines(f)) {
					line = line.trim();
					if (line.startsWith("enabled=")) {
						enabled = Boolean.parseBoolean(line.substring(8));
					} else if (line.startsWith("trusted=")) {
						String n = line.substring(8).trim();
						if (!n.isEmpty() && !isTrusted(n)) trusted.add(n);
					}
				}
			} catch (IOException ignored) {
			}
		}

		public static void save() {
			List<String> lines = new ArrayList<>();
			lines.add("enabled=" + enabled);
			for (String n : trusted) lines.add("trusted=" + n);
			try {
				Files.write(file(), lines);
			} catch (IOException ignored) {
			}
		}

		public static boolean isTrusted(String name) {
			for (String n : trusted) if (n.equalsIgnoreCase(name)) return true;
			return false;
		}

		public static void addTrusted(String name) {
			name = name.trim();
			if (name.isEmpty() || isTrusted(name)) return;
			trusted.add(name);
			save();
		}

		public static void removeTrusted(String name) {
			trusted.removeIf(n -> n.equalsIgnoreCase(name));
			save();
		}
	}

	public static class ShieldBreakerScreen extends Screen {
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
}

