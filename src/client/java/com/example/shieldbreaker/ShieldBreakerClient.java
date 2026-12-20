package com.example.shieldbreaker;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

public class ShieldBreakerClient implements ClientModInitializer {
	private static final float RANGE = 2.5f;          // blocks
	private static final int HITS = 2;                // double tap
	private static final int TICKS_BETWEEN_HITS = 2;  // 20 ticks = 1 second
	private static final int SWAP_DELAY_TICKS = 1;    // wait after swapping so the server sees the axe
	private static final int RETURN_DELAY_TICKS = 1;  // wait after last hit before going back

	private enum State { IDLE, SWAPPING, HITTING, RETURNING }

	private State state = State.IDLE;
	private int returnSlot = -1;
	private int hitsDone = 0;
	private int timer = 0;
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

		Player target = getTargetedPlayer(mc);
		if (target != null && (Config.isTrusted(target.getName().getString())
				|| player.distanceTo(target) > RANGE)) {
			target = null;
		}

		switch (state) {
			case IDLE -> {
				if (target == null || !target.isBlocking()) return;

				int current = player.getInventory().getSelectedSlot();
				int axeSlot = isAxe(player.getInventory().getItem(current))
						? current : findAxeInHotbar(player);
				if (axeSlot == -1) return;

				returnSlot = (axeSlot == current) ? -1 : current;
				if (axeSlot != current) player.getInventory().setSelectedSlot(axeSlot);
				hitsDone = 0;
				timer = SWAP_DELAY_TICKS;
				state = State.SWAPPING;
			}

			case SWAPPING -> {
				if (--timer > 0) return;
				state = State.HITTING;
				timer = 0;
			}

			case HITTING -> {
				// Target must stay in range and under the crosshair, but doesn't
				// need to keep blocking: the first hit disables the shield.
				if (target == null) {
					restore(player);
					return;
				}
				if (timer > 0) {
					timer--;
					return;
				}
				mc.gameMode.attack(player, target);
				player.swing(InteractionHand.MAIN_HAND);
				hitsDone++;
				if (hitsDone >= HITS) {
					timer = RETURN_DELAY_TICKS;
					state = State.RETURNING;
				} else {
					timer = TICKS_BETWEEN_HITS - 1;
				}
			}

			case RETURNING -> {
				if (--timer > 0) return;
				restore(player);
			}
		}
	}

	private void restore(LocalPlayer player) {
		if (returnSlot >= 0) player.getInventory().setSelectedSlot(returnSlot);
		reset();
	}

	private void reset() {
		returnSlot = -1;
		hitsDone = 0;
		timer = 0;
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
}
