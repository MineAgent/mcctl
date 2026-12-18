// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 MineAgent

package com.example.mcctl;

import net.minecraft.client.input.KeyEvent;

/**
 * Builds the synthetic input events mcctl feeds to screens, across Minecraft 26.2 and 26.3.
 *
 * <p>Both versions declare the same {@code KeyEvent(int, int, int)} constructor, but the two
 * leading components mean different things:</p>
 *
 * <ul>
 *   <li>26.2: {@code (key, scancode, modifiers)}, where screens compare {@code key()} against
 *       GLFW key codes (arrows, ESC, TAB, ...).</li>
 *   <li>26.3: {@code (scancode, keycode, modifiers)}, where {@code key()} is the SDL scancode
 *       used by {@code KeyMapping} and {@code keycode()} (exposed as {@code shortcutKey()}) is
 *       the layout-level key code that {@code Screen}/{@code EditBox} compare editing keys
 *       against.</li>
 * </ul>
 *
 * <p>The running version is detected by the presence of {@code KeyEvent#shortcutKey()}; the
 * 26.3-only key code itself comes from {@link GameKeys#keycode(String)} and needs no compile
 * dependency on SDL.</p>
 */
final class InputCompat {
	private static final boolean HAS_SHORTCUT_KEY;

	static {
		boolean hasShortcutKey = false;
		try {
			KeyEvent.class.getMethod("shortcutKey");
			hasShortcutKey = true;
		} catch (NoSuchMethodException ignored) {
			// 26.2: the event has no layout-level shortcut key component.
		}
		HAS_SHORTCUT_KEY = hasShortcutKey;
	}

	private InputCompat() {
	}

	/** Builds a synthetic key event with the layout that the running Minecraft version expects. */
	static KeyEvent keyEvent(String canonicalKey) {
		int primary = GameKeys.code(canonicalKey);
		return HAS_SHORTCUT_KEY
				? new KeyEvent(primary, GameKeys.keycode(canonicalKey), 0)
				: new KeyEvent(primary, 0, 0);
	}
}
