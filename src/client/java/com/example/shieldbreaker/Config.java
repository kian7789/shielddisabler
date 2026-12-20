package com.example.shieldbreaker;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class Config {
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
