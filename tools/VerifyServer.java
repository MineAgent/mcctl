// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 MineAgent

import com.example.httpd.HttpdProvider;
import com.example.mcctl.Action;
import com.example.mcctl.CommandException;
import com.example.mcctl.CommandParser;
import com.example.mcctl.CommandRunner;
import com.example.mcctl.ControlEndpoint;
import com.example.mcctl.InputExecutor;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Standalone harness used to verify the transport + parser layer without launching Minecraft.
 *
 * Compile the Minecraft-free classes together with this file (and MGHttpdProvider's API jar) and
 * run it; it exercises the parser, then mounts mcctl's endpoints at {@code /ctl} on the real
 * 127.0.0.1:3420 server with a fake executor that logs the input it would deliver to the game.
 */
public final class VerifyServer {

	static final class FakeExecutor implements InputExecutor {
		final List<String> calls = new ArrayList<>();
		volatile String blockMatch;
		volatile CountDownLatch blockEntered;
		volatile CountDownLatch blockRelease;

		void blockOn(String call) {
			blockMatch = call;
			blockEntered = new CountDownLatch(1);
			blockRelease = new CountDownLatch(1);
		}

		void release() {
			CountDownLatch release = blockRelease;
			if (release != null) {
				release.countDown();
			}
		}

		boolean awaitBlockEntered() throws InterruptedException {
			CountDownLatch entered = blockEntered;
			return entered != null && entered.await(2, TimeUnit.SECONDS);
		}

		private void add(String s) {
			synchronized (calls) {
				calls.add(s);
			}
			System.out.println("[fake] " + s);
			if (s.equals(blockMatch)) {
				CountDownLatch entered = blockEntered;
				CountDownLatch release = blockRelease;
				if (entered != null) {
					entered.countDown();
				}
				if (release != null) {
					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
			}
		}

		@Override public void keyDown(String k) { add("keyDown " + k); }
		@Override public void keyUp(String k) { add("keyUp " + k); }
		@Override public void mouseButtonDown(String b) { add("mouseDown " + b); }
		@Override public void mouseButtonUp(String b) { add("mouseUp " + b); }
		@Override public void mouseMove(int dx, int dy) { add("mouseMove " + dx + " " + dy); }
		@Override public void mouseGoto(int x, int y) { add("mouseGoto " + x + " " + y); }
		@Override public void mouseScroll(double a) { add("mouseScroll " + a); }
		@Override public void releaseAll() { add("releaseAll"); }
		@Override public void sendChat(String m) { add("chat " + m); }
		@Override public String typeText(String text) { add("typeText " + text); return null; }
		@Override public String typeEnter() { add("typeEnter"); return null; }

		@Override
		public String mousePosition() {
			add("mousePosition");
			return "光标：325.0 123.0\n"
					+ "缩放：162.5 61.5\n"
					+ "窗口：854x480\n"
					+ "GUI：427x240\n"
					+ "界面：CraftingScreen\n";
		}

		@Override
		public byte[] captureScreenshot() throws Exception {
			// Stand-in for the real framebuffer capture: emit a small valid PNG.
			java.awt.image.BufferedImage image =
					new java.awt.image.BufferedImage(320, 180, java.awt.image.BufferedImage.TYPE_INT_RGB);
			java.awt.Graphics2D g = image.createGraphics();
			g.setColor(new java.awt.Color(0x20, 0x20, 0x30));
			g.fillRect(0, 0, 320, 180);
			g.setColor(java.awt.Color.GREEN);
			g.drawString("mcctl fake screenshot", 20, 90);
			g.dispose();
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			javax.imageio.ImageIO.write(image, "png", out);
			byte[] png = out.toByteArray();
			add("screenshot " + png.length + " bytes");
			return png;
		}

		@Override public boolean isReady() { return true; }
		@Override public boolean inWorld() { return true; }
		@Override public String unavailableReason() { return "n/a"; }
	}

	private static int failures = 0;

	public static void main(String[] args) throws Exception {
		parserTests();

		FakeExecutor fake = new FakeExecutor();
		CommandRunner runner = new CommandRunner(fake);
		HttpdProvider.register(ControlEndpoint.PREFIX, ControlEndpoint.NAME, ControlEndpoint.ENDPOINTS,
				new ControlEndpoint(runner, fake));
		httpTests(fake);
		System.out.println("READY - http://127.0.0.1:3420/ctl");
		Thread.sleep(Long.MAX_VALUE);
	}

	/** Exercises chat and keys end to end through the real HTTP handler. */
	private static void httpTests(FakeExecutor fake) throws Exception {
		fake.calls.clear();
		Response chat = post("chat hello");
		check("chat: 200", chat.status == 200, "status=" + chat.status + " body=" + chat.body.strip());
		check("chat: reached sendChat", awaitCall(fake, "chat hello"), "calls=" + fake.calls);

		fake.calls.clear();
		Response keys = post("W 100");
		check("keys: 200", keys.status == 200, "status=" + keys.status + " body=" + keys.body.strip());
		check("keys: reached keyDown", awaitCall(fake, "keyDown W"), "calls=" + fake.calls);
		check("keys: reached keyUp", awaitCall(fake, "keyUp W"), "calls=" + fake.calls);

		// Clear: a running non-delay request survives; queued requests are dropped.
		fake.calls.clear();
		fake.blockOn("chat hold");
		check("clear: hold submitted", post("chat hold").status == 200, "");
		check("clear: hold started", fake.awaitBlockEntered(), "calls=" + fake.calls);
		check("clear: queued 1", post("chat queued1").status == 200, "");
		check("clear: queued 2", post("chat queued2").status == 200, "");
		Response cleared = delete("/queue");
		check("clear: 200", cleared.status == 200, "status=" + cleared.status + " body=" + cleared.body.strip());
		check("clear: cleared queued only", cleared.body.contains("\"cleared\":2")
				&& cleared.body.contains("\"queued\":1"), cleared.body.strip());
		fake.release();
		check("clear: running hold finished", awaitCall(fake, "chat hold"), "calls=" + fake.calls);
		Thread.sleep(150);
		check("clear: queued requests never ran",
				!hasCall(fake, "chat queued1") && !hasCall(fake, "chat queued2"), "calls=" + fake.calls);
		Response afterClear = post("chat after-clear");
		check("clear: new request accepted", afterClear.status == 200
				&& awaitCall(fake, "chat after-clear"), "calls=" + fake.calls);

		fake.calls.clear();
		Response emptyClear = delete("/queue");
		check("clear: empty queue", emptyClear.status == 200 && emptyClear.body.contains("\"cleared\":0")
				&& emptyClear.body.contains("\"queued\":0"), emptyClear.body.strip());

		// Clear: the currently running delay is cancelled together with queued requests.
		fake.calls.clear();
		check("delay-clear: submitted", post("chat ready\ndelay 1000 chat delayed").status == 200, "");
		check("delay-clear: first action ran", awaitCall(fake, "chat ready"), "calls=" + fake.calls);
		Thread.sleep(100);
		check("delay-clear: queued submitted", post("chat queued-delay").status == 200, "");
		Response delayCleared = delete("/queue");
		check("delay-clear: 200", delayCleared.status == 200, "status=" + delayCleared.status);
		check("delay-clear: counts running delay + queued",
				delayCleared.body.contains("\"cleared\":2")
						&& delayCleared.body.contains("\"queued\":0"), delayCleared.body.strip());
		Thread.sleep(1200);
		check("delay-clear: delayed action skipped", !hasCall(fake, "chat delayed"), "calls=" + fake.calls);
		check("delay-clear: queued action skipped", !hasCall(fake, "chat queued-delay"), "calls=" + fake.calls);

		// Clear: a synchronous typing request cancelled during its delay returns 409.
		fake.calls.clear();
		CompletableFuture<Response> typing = CompletableFuture.supplyAsync(() -> {
			try {
				return post("chat typed-ready\ndelay 1000 type hi");
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		check("type-clear: reached delay", awaitCall(fake, "chat typed-ready"), "calls=" + fake.calls);
		Thread.sleep(100);
		Response typeCleared = delete("/queue");
		check("type-clear: 200", typeCleared.status == 200 && typeCleared.body.contains("\"cleared\":1"),
				typeCleared.body.strip());
		Response typeResponse = typing.get(2, TimeUnit.SECONDS);
		check("type-clear: POST returns 409", typeResponse.status == 409,
				"status=" + typeResponse.status + " body=" + typeResponse.body.strip());
		check("type-clear: type skipped", !hasCall(fake, "typeText hi"), "calls=" + fake.calls);

		// Only DELETE is accepted on the queue path.
		Response wrongGet = request("GET", "/queue", null);
		check("queue: GET is 405", wrongGet.status == 405, "status=" + wrongGet.status);
		fake.calls.clear();
		Response wrongPost = request("POST", "/queue", "W 100");
		check("queue: POST is 405", wrongPost.status == 405, "status=" + wrongPost.status);
		Thread.sleep(100);
		check("queue: POST body not parsed", !hasCall(fake, "keyDown W"), "calls=" + fake.calls);

		System.out.println(failures == 0 ? "HTTP TESTS: all passed" : "HTTP TESTS: " + failures + " FAILED");
		if (failures > 0) {
			System.exit(1);
		}
	}

	private record Response(int status, String body) {
	}

	private static Response post(String body) throws Exception {
		return request("POST", "/", body);
	}

	private static Response delete(String path) throws Exception {
		return request("DELETE", path, null);
	}

	private static Response request(String method, String path, String body) throws Exception {
		HttpURLConnection connection =
				(HttpURLConnection) new URL("http://127.0.0.1:3420/ctl" + path).openConnection();
		connection.setRequestMethod(method);
		if (body != null) {
			connection.setDoOutput(true);
			try (OutputStream out = connection.getOutputStream()) {
				out.write(body.getBytes(StandardCharsets.UTF_8));
			}
		}
		int status = connection.getResponseCode();
		InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
		String text = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		return new Response(status, text);
	}

	private static boolean hasCall(FakeExecutor fake, String call) {
		synchronized (fake.calls) {
			return fake.calls.contains(call);
		}
	}

	/** The command queue is asynchronous, so give the worker a moment to deliver the call. */
	private static boolean awaitCall(FakeExecutor fake, String call) throws InterruptedException {
		for (int i = 0; i < 50; i++) {
			if (hasCall(fake, call)) {
				return true;
			}
			Thread.sleep(20);
		}
		return false;
	}

	private static void check(String what, boolean ok, String detail) {
		if (ok) {
			System.out.println("ok   " + what);
		} else {
			failures++;
			System.out.println("FAIL " + what + " -> " + detail);
		}
	}

	private static void parserTests() {
		expect("W 100", "W 100");
		expect("W+Ctrl 100", "W+LCTRL 100");
		expect("w+ctrl 100", "W+LCTRL 100");
		expect("mouse left", "mouse left 50");
		expect("mouse left 500", "mouse left 500");
		expect("mouse mid", "mouse mid 50");
		expect("mouse right 10", "mouse right 10");
		expect("mouse move +30 -80", "mouse move +30 -80");
		expect("mouse move -5 5", "mouse move -5 +5");
		expect("mouse goto 325 123", "mouse goto 325 123");
		expect("mouse goto 0 0", "mouse goto 0 0");
		expect("mouse scroll 3", "mouse scroll 3");
		expect("delay 80 W 50", "delay 80 W 50");
		expect("delay 10 delay 20 A 5", "delay 30 A 5");
		expect("1 50", "1 50");
		expect("esc", "ESC 50");
		expect("F3", "F3 50");
		expect("shift+e 20", "LSHIFT+E 20");
		expect("release", "release");
		expect("Q 100\n mouse left ; mouse move +1 -1", "Q 100", "mouse left 50", "mouse move +1 -1");
		expect("// comment\nD 200", "D 200");
		expect("chat hello world", "chat hello world");

		reject("");
		reject("XYZ");
		reject("mouse banana");
		reject("mouse move 5");
		reject("mouse goto 5");
		reject("mouse goto a b");
		reject("delay 80");
		reject("W 100 abc");
		reject("W -5");

		System.out.println(failures == 0 ? "PARSER TESTS: all passed" : "PARSER TESTS: " + failures + " FAILED");
		if (failures > 0) {
			System.exit(1);
		}
	}

	private static void expect(String body, String... expected) {
		try {
			List<Action> actions = CommandParser.parse(body);
			List<String> actual = new ArrayList<>();
			for (Action a : actions) {
				actual.add(a.describe());
			}
			if (!actual.equals(List.of(expected))) {
				failures++;
				System.out.println("FAIL " + quote(body) + " -> " + actual + " (expected " + List.of(expected) + ")");
			} else {
				System.out.println("ok   " + quote(body) + " -> " + actual);
			}
		} catch (CommandException e) {
			failures++;
			System.out.println("FAIL " + quote(body) + " -> unexpected error: " + e.getMessage());
		}
	}

	private static void reject(String body) {
		try {
			CommandParser.parse(body);
			failures++;
			System.out.println("FAIL " + quote(body) + " -> expected an error");
		} catch (CommandException e) {
			System.out.println("ok   " + quote(body) + " -> rejected: " + e.getMessage());
		}
	}

	private static String quote(String s) {
		return "\"" + s.replace("\n", "\\n") + "\"";
	}
}
