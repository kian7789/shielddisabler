package com.example.shieldbreaker;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

public class ShieldBreakerClient implements ClientModInitializer {
	private static final int HITS_PER_BURST = 2;       // clicks inside one tick
	private static final int TICKS_BETWEEN_BURSTS = 1; // 1 = next tick
	private static final float COMMIT_EXTRA_RANGE = 0.5f; // follow-up burst allows the target this much farther away

	private enum State { IDLE, GAP }

	private State state = State.IDLE;
	private int axeSlot = -1;
	private int backSlot = -1;
	private int remainingClicks = 0;
	private int timer = 0;
	private Player lockedTarget = null;
	private int cooldown = 0;
	private UUID lastTarget = null;
	private int lastTargetLock = 0;

	private static boolean pendingOpen = false;
	private static String lastAimed = "";
	private static KeyMapping toggleKey;

	@Override
	public void onInitializeClient() {
		Config.load();

		KeyMapping.Category category = KeyMapping.Category.register(
				Identifier.fromNamespaceAndPath("shieldbreaker", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.shieldbreaker.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, category));

		// /sb            opens the settings screen
		// /sb toggle     turns the mod on / off
		// /sb trust      trusts the last player you aimed at
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
				dispatcher.register(ClientCommandManager.literal("sb")
						.executes(ctx -> {
							pendingOpen = true;
							return 1;
						})
						.then(ClientCommandManager.literal("toggle").executes(ctx -> {
							Config.enabled = !Config.enabled;
							Config.save();
							ctx.getSource().sendFeedback(Component.literal(
									"Shield Breaker: " + (Config.enabled ? "ON" : "OFF")));
							return 1;
						}))
						.then(ClientCommandManager.literal("trust").executes(ctx -> {
							if (lastAimed.isEmpty()) {
								ctx.getSource().sendFeedback(Component.literal("Aim at a player first."));
							} else {
								Config.addTrusted(lastAimed);
								ctx.getSource().sendFeedback(Component.literal("Trusted: " + lastAimed));
							}
							return 1;
						}))));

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

		while (toggleKey.consumeClick()) {
			Config.enabled = !Config.enabled;
			Config.save();
			player.displayClientMessage(Component.literal(
					"Shield Breaker: " + (Config.enabled ? "ON" : "OFF")), true);
		}

		if (mc.screen != null) {
			if (state != State.IDLE) reset();
			return;
		}

		Player aimed = getTargetedPlayer(mc);
		if (aimed != null) lastAimed = aimed.getName().getString();

		if (!Config.enabled) {
			if (state != State.IDLE) reset();
			return;
		}

		if (cooldown > 0) cooldown--;
		if (lastTargetLock > 0) lastTargetLock--;

		switch (state) {
			case IDLE -> {
				if (cooldown > 0) return;
				Player target = aimed;

				// Don't re-fire on the same player until we see their shield go down
				// (or the lock times out). Stops spamming.
				if (target != null && lastTarget != null && lastTargetLock > 0
						&& target.getUUID().equals(lastTarget)) {
					if (!target.isBlocking()) {
						lastTarget = null;
						lastTargetLock = 0;
					}
					return;
				}

				if (target == null
						|| player.distanceTo(target) > Config.range()
						|| !target.isBlocking()) return;

				// Never target trusted players or (optionally) your own team.
				if (Config.isTrusted(target.getName().getString())) return;
				if (Config.trustTeam && player.isAlliedTo(target)) return;

				// A shield only blocks hits from the front, so hitting someone who is
				// facing away can't disable it. Skipping them avoids pointless spam.
				if (Config.facingOnly && !isFacingMe(player, target)) return;

				// Only active while you are holding a sword or an axe.
				int current = player.getInventory().getSelectedSlot();
				ItemStack held = player.getInventory().getItem(current);
				if (!isAxe(held) && !isSword(held)) return;

				int axe = isAxe(held) ? current : findAxeInHotbar(player);
				if (axe == -1) return;

				axeSlot = axe;
				backSlot = current;
				lockedTarget = target;
				lastTarget = target.getUUID();
				lastTargetLock = Config.lockTicks;
				remainingClicks = Config.clicks;
				doBurst(mc, player);
			}

			case GAP -> {
				Player t = lockedTarget;
				if (t == null || t.isRemoved() || !t.isAlive()
						|| player.distanceTo(t) > Config.range() + COMMIT_EXTRA_RANGE) {
					finish();
					return;
				}
				// Shield is down: stop clicking.
				if (!t.isBlocking()) {
					player.displayClientMessage(Component.literal(
							"Shield disabled: " + t.getName().getString()), true);
					finish();
					return;
				}
				if (--timer > 0) return;
				doBurst(mc, player);
			}
		}
	}

	/**
	 * One-tick swap: select the axe, click, and select the original slot again, all inside
	 * the same tick. The game sends the axe slot before the attack, so the server sees the
	 * hit with the axe, and you are back on your sword before the next tick.
	 */
	private void doBurst(Minecraft mc, LocalPlayer player) {
		Player t = lockedTarget;
		if (t == null) {
			finish();
			return;
		}

		if (player.getInventory().getSelectedSlot() != axeSlot) {
			player.getInventory().setSelectedSlot(axeSlot);
		}
		int n = Math.min(HITS_PER_BURST, remainingClicks);
		for (int i = 0; i < n; i++) {
			mc.gameMode.attack(player, t);
		}
		player.swing(InteractionHand.MAIN_HAND); // one swing animation per burst
		if (backSlot != axeSlot) {
			player.getInventory().setSelectedSlot(backSlot);
		}

		remainingClicks -= n;
		if (remainingClicks <= 0) {
			finish();
		} else {
			timer = TICKS_BETWEEN_BURSTS;
			state = State.GAP;
		}
	}

	private void finish() {
		cooldown = Config.cooldownTicks;
		reset();
	}

	private void reset() {
		axeSlot = -1;
		backSlot = -1;
		remainingClicks = 0;
		timer = 0;
		lockedTarget = null;
		state = State.IDLE;
	}

	private boolean isFacingMe(LocalPlayer player, Player target) {
		Vec3 look = target.getViewVector(1.0f);
		double dx = player.getX() - target.getX();
		double dz = player.getZ() - target.getZ();
		double len = Math.sqrt(dx * dx + dz * dz);
		double lookLen = Math.sqrt(look.x() * look.x() + look.z() * look.z());
		if (len < 1.0E-4 || lookLen < 1.0E-4) return true;
		double dot = (look.x() * dx + look.z() * dz) / (len * lookLen);
		return dot > 0.15;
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

	// ------------------------------------------------------------------ settings

	public static final class Config {
		public static boolean enabled = true;
		public static boolean facingOnly = true;
		public static boolean trustTeam = true;
		public static int rangeTenths = 25;    // 1.0 - 3.0 blocks
		public static int clicks = 4;          // 1 - 8 total clicks
		public static int cooldownTicks = 40;  // 0 - 100 (20 ticks = 1 second)
		public static int lockTicks = 100;     // 20 - 200
		public static final List<String> trusted = new ArrayList<>();

		private Config() {}

		public static float range() {
			return rangeTenths / 10f;
		}

		private static Path file() {
			return FabricLoader.getInstance().getConfigDir().resolve("shieldbreaker.txt");
		}

		private static int clamp(int v, int lo, int hi) {
			return Math.max(lo, Math.min(hi, v));
		}

		private static int parse(String s, int fallback) {
			try {
				return Integer.parseInt(s.trim());
			} catch (NumberFormatException e) {
				return fallback;
			}
		}

		public static void load() {
			trusted.clear();
			try {
				Path f = file();
				if (!Files.exists(f)) return;
				for (String line : Files.readAllLines(f)) {
					line = line.trim();
					int eq = line.indexOf('=');
					if (eq < 0) continue;
					String key = line.substring(0, eq);
					String val = line.substring(eq + 1);
					switch (key) {
						case "enabled" -> enabled = Boolean.parseBoolean(val.trim());
						case "facingOnly" -> facingOnly = Boolean.parseBoolean(val.trim());
						case "trustTeam" -> trustTeam = Boolean.parseBoolean(val.trim());
						case "rangeTenths" -> rangeTenths = clamp(parse(val, 25), 10, 30);
						case "clicks" -> clicks = clamp(parse(val, 4), 1, 8);
						case "cooldownTicks" -> cooldownTicks = clamp(parse(val, 40), 0, 100);
						case "lockTicks" -> lockTicks = clamp(parse(val, 100), 20, 200);
						case "trusted" -> {
							String n = val.trim();
							if (!n.isEmpty() && !isTrusted(n)) trusted.add(n);
						}
						default -> { }
					}
				}
			} catch (IOException ignored) {
			}
		}

		public static void save() {
			List<String> lines = new ArrayList<>();
			lines.add("enabled=" + enabled);
			lines.add("facingOnly=" + facingOnly);
			lines.add("trustTeam=" + trustTeam);
			lines.add("rangeTenths=" + rangeTenths);
			lines.add("clicks=" + clicks);
			lines.add("cooldownTicks=" + cooldownTicks);
			lines.add("lockTicks=" + lockTicks);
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

		public static void changeRange(int d) { rangeTenths = clamp(rangeTenths + d, 10, 30); save(); }
		public static void changeClicks(int d) { clicks = clamp(clicks + d, 1, 8); save(); }
		public static void changeCooldown(int d) { cooldownTicks = clamp(cooldownTicks + d, 0, 100); save(); }
		public static void changeLock(int d) { lockTicks = clamp(lockTicks + d, 20, 200); save(); }
	}

	// ------------------------------------------------------------------ settings screen

	public static class ShieldBreakerScreen extends Screen {
		private static final int MAX_SHOWN = 6;
		private EditBox nameBox;
		private String typed = "";

		public ShieldBreakerScreen() {
			super(Component.literal("Shield Breaker"));
		}

		private void rebuild() {
			if (nameBox != null) typed = nameBox.getValue();
			this.rebuildWidgets();
		}

		private void toggle(int x, int y, Supplier<String> label, Runnable action) {
			this.addRenderableWidget(Button.builder(Component.literal(label.get()), b -> {
				action.run();
				Config.save();
				b.setMessage(Component.literal(label.get()));
			}).bounds(x, y, 200, 20).build());
		}

		private void stepper(int x, int y, String text, Runnable dec, Runnable inc) {
			this.addRenderableWidget(Button.builder(Component.literal("-"), b -> {
				dec.run();
				rebuild();
			}).bounds(x, y, 20, 20).build());

			Button label = Button.builder(Component.literal(text), b -> { }).bounds(x + 22, y, 156, 20).build();
			label.active = false;
			this.addRenderableWidget(label);

			this.addRenderableWidget(Button.builder(Component.literal("+"), b -> {
				inc.run();
				rebuild();
			}).bounds(x + 180, y, 20, 20).build());
		}

		@Override
		protected void init() {
			int left = this.width / 2 - 205;
			int right = this.width / 2 + 5;

			// left column: switches and numbers
			toggle(left, 30, () -> "Mod: " + (Config.enabled ? "ON" : "OFF"),
					() -> Config.enabled = !Config.enabled);
			toggle(left, 52, () -> "Only if they face me: " + (Config.facingOnly ? "ON" : "OFF"),
					() -> Config.facingOnly = !Config.facingOnly);
			toggle(left, 74, () -> "Trust my team: " + (Config.trustTeam ? "ON" : "OFF"),
					() -> Config.trustTeam = !Config.trustTeam);

			stepper(left, 104, String.format("Range: %.1f blocks", Config.range()),
					() -> Config.changeRange(-1), () -> Config.changeRange(1));
			stepper(left, 126, "Clicks: " + Config.clicks,
					() -> Config.changeClicks(-1), () -> Config.changeClicks(1));
			stepper(left, 148, String.format("Cooldown: %.1fs", Config.cooldownTicks / 20f),
					() -> Config.changeCooldown(-10), () -> Config.changeCooldown(10));
			stepper(left, 170, String.format("Re-hit lock: %.1fs", Config.lockTicks / 20f),
					() -> Config.changeLock(-20), () -> Config.changeLock(20));

			// right column: trusted players
			nameBox = new EditBox(this.font, right, 30, 150, 20, Component.literal("Player name"));
			nameBox.setMaxLength(16);
			nameBox.setHint(Component.literal("Player name"));
			nameBox.setValue(typed);
			this.addRenderableWidget(nameBox);

			this.addRenderableWidget(Button.builder(Component.literal("Add"), b -> {
				Config.addTrusted(nameBox.getValue());
				typed = "";
				this.rebuildWidgets();
			}).bounds(right + 155, 30, 45, 20).build());

			String aimedLabel = lastAimed.isEmpty() ? "Trust player I aimed at" : "Trust: " + lastAimed;
			this.addRenderableWidget(Button.builder(Component.literal(aimedLabel), b -> {
				if (!lastAimed.isEmpty()) Config.addTrusted(lastAimed);
				rebuild();
			}).bounds(right, 52, 200, 20).build());

			List<String> names = new ArrayList<>(Config.trusted);
			for (int i = 0; i < names.size() && i < MAX_SHOWN; i++) {
				final String name = names.get(i);
				this.addRenderableWidget(Button.builder(Component.literal("Remove  " + name), b -> {
					Config.removeTrusted(name);
					rebuild();
				}).bounds(right, 92 + i * 22, 200, 20).build());
			}

			this.addRenderableWidget(Button.builder(Component.literal("Done"), b -> this.onClose())
					.bounds(this.width / 2 - 50, this.height - 28, 100, 20).build());
		}

		@Override
		public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
			super.render(g, mouseX, mouseY, partialTick);
			int cx = this.width / 2;
			int right = cx + 5;
			g.drawCenteredString(this.font, this.title, cx, 12, 0xFFFFFFFF);
			g.drawString(this.font, "Trusted players (never targeted):", right, 78, 0xFFAAAAAA);
			if (Config.trusted.size() > MAX_SHOWN) {
				g.drawString(this.font, "+" + (Config.trusted.size() - MAX_SHOWN) + " more hidden",
						right, 92 + MAX_SHOWN * 22, 0xFFAAAAAA);
			}
		}
	}
}
