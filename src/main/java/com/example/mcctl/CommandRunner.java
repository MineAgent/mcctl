// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 MineAgent

package com.example.mcctl;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Runs parsed command plans on a single background thread.
 *
 * <p>A single worker guarantees that commands are executed in the order they were received, and
 * that a request containing several lines behaves like a tiny script (each line starts after the
 * previous one finished). Every executor call itself hops onto the render thread.</p>
 *
 * <p>Submitted requests stay in a small registry until they finish, so {@link #clearWaiting()} can
 * drop requests that have not started yet. A request that is currently sleeping in a {@code delay}
 * can be cancelled as well; requests busy with an actual input action are left alone.</p>
 */
public final class CommandRunner {
	private static final Logger LOG = LogManager.getLogger("mcctl");

	/** Outcome of one submitted plan. A cancelled plan stopped before its next action ran. */
	public record Result(String failure, boolean cancelled) {
		static Result ok() {
			return new Result(null, false);
		}

		static Result failed(String failure) {
			return new Result(failure, false);
		}

		static Result cancel() {
			return new Result(null, true);
		}
	}

	private static final class Job {
		final List<Action> plan;
		final CompletableFuture<Result> result;
		boolean started;
		boolean inDelay;
		boolean cancelled;

		Job(List<Action> plan, CompletableFuture<Result> result) {
			this.plan = plan;
			this.result = result;
		}
	}

	private final InputExecutor executor;
	private final ExecutorService worker;
	private final Object lock = new Object();
	private final Set<Job> jobs = new LinkedHashSet<>();
	private volatile boolean running = true;

	public CommandRunner(InputExecutor executor) {
		this.executor = executor;
		this.worker = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "mcctl-runner");
			t.setDaemon(true);
			return t;
		});
	}

	/** Queues a plan; returns immediately. Failures are only logged. */
	public void submit(List<Action> plan) {
		Job job = new Job(plan, null);
		synchronized (lock) {
			if (!running) {
				return;
			}
			jobs.add(job);
		}
		try {
			worker.execute(() -> execute(job));
		} catch (RuntimeException e) {
			synchronized (lock) {
				jobs.remove(job);
			}
			LOG.warn("failed to submit " + plan, e);
		}
	}

	/**
	 * Runs a plan on the same worker and waits for it to finish, so an action that has an outcome
	 * worth reporting (typing into a text box) can turn into a proper HTTP status.
	 *
	 * @return the outcome of the plan; {@code failure} is the first failure, {@code cancelled} is
	 *         true when the request was cleared from the queue or stopped during its delay
	 */
	public Result submitAndWait(List<Action> plan, long timeoutMs) {
		Job job = new Job(plan, new CompletableFuture<>());
		synchronized (lock) {
			if (!running) {
				return Result.failed("shutting down");
			}
			jobs.add(job);
		}
		try {
			worker.execute(() -> execute(job));
		} catch (RuntimeException e) {
			synchronized (lock) {
				jobs.remove(job);
			}
			return Result.failed(String.valueOf(e));
		}

		try {
			return job.result.get(Math.max(timeoutMs, 1000L), TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			return Result.failed("timed out after " + timeoutMs + " ms (the command keeps running)");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Result.failed("interrupted");
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			return Result.failed(cause == null ? String.valueOf(e) : String.valueOf(cause));
		}
	}

	private void execute(Job job) {
		synchronized (lock) {
			if (job.cancelled || !running) {
				return;
			}
			job.started = true;
		}

		Result result;
		try {
			result = run(job);
		} catch (Throwable t) {
			LOG.warn("command failed", t);
			result = Result.failed(String.valueOf(t));
		} finally {
			synchronized (lock) {
				jobs.remove(job);
			}
		}
		if (job.result != null) {
			job.result.complete(result);
		}
	}

	/** @return the result of the whole plan */
	private Result run(Job job) {
		for (Action action : job.plan) {
			if (!running) {
				return Result.failed("shutting down");
			}
			if (action.delayMs() > 0 && !awaitDelay(job, action.delayMs())) {
				synchronized (lock) {
					if (job.cancelled) {
						return Result.cancel();
					}
					return Result.failed(running ? "interrupted" : "shutting down");
				}
			}
			try {
				String failure = apply(action);
				if (failure != null) {
					LOG.warn("failed to execute " + action.describe() + ": " + failure);
					return Result.failed(failure);
				}
			} catch (RuntimeException e) {
				LOG.warn("failed to execute " + action.describe(), e);
			}
		}
		return Result.ok();
	}

	/**
	 * Waits for an action's {@code delay}. Unlike {@link #sleep(long)}, this wait sits on the job
	 * registry monitor so {@link #clearWaiting()} can wake it immediately.
	 *
	 * @return true when the delay elapsed normally, false when cancelled, interrupted or shutting down
	 */
	private boolean awaitDelay(Job job, long ms) {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
		synchronized (lock) {
			job.inDelay = true;
			try {
				while (!job.cancelled && running) {
					long remaining = deadline - System.nanoTime();
					if (remaining <= 0) {
						return true;
					}
					long millis = remaining / 1_000_000L;
					int nanos = (int) (remaining % 1_000_000L);
					lock.wait(millis, nanos);
				}
				return false;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			} finally {
				job.inDelay = false;
			}
		}
	}

	/** @return a failure message when the action reports one, otherwise {@code null} */
	private String apply(Action action) {
		switch (action.kind()) {
			case KEYS -> {
				for (String key : action.keys()) {
					executor.keyDown(key);
				}
				sleep(action.holdMs());
				for (String key : action.keys()) {
					executor.keyUp(key);
				}
			}
			case MOUSE_BUTTON -> {
				executor.mouseButtonDown(action.button());
				sleep(action.holdMs());
				executor.mouseButtonUp(action.button());
			}
			case MOUSE_MOVE -> executor.mouseMove(action.dx(), action.dy());
			case MOUSE_GOTO -> executor.mouseGoto(action.dx(), action.dy());
			case MOUSE_SCROLL -> executor.mouseScroll(action.amount());
			case CHAT -> executor.sendChat(action.message());
			case TYPE_TEXT -> {
				return executor.typeText(action.message());
			}
			case TYPE_ENTER -> {
				return executor.typeEnter();
			}
			case RELEASE_ALL -> executor.releaseAll();
		}
		return null;
	}

	/** @return false when interrupted (shutting down) */
	private boolean sleep(long ms) {
		if (ms <= 0) {
			return running;
		}
		try {
			Thread.sleep(ms);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	/**
	 * Clears requests that have not started yet. If the running request is currently in a delay,
	 * that delay (and the rest of the request) is cancelled too. A running input action is never
	 * interrupted.
	 *
	 * @return the number of cleared requests
	 */
	public int clearWaiting() {
		List<CompletableFuture<Result>> completions = new ArrayList<>();
		int cleared = 0;
		synchronized (lock) {
			Iterator<Job> iterator = jobs.iterator();
			while (iterator.hasNext()) {
				Job job = iterator.next();
				if (!job.started || job.inDelay) {
					iterator.remove();
					job.cancelled = true;
					cleared++;
					if (job.result != null) {
						completions.add(job.result);
					}
				}
			}
			if (cleared > 0) {
				lock.notifyAll();
			}
		}
		for (CompletableFuture<Result> completion : completions) {
			completion.complete(Result.cancel());
		}
		return cleared;
	}

	/** Number of requests that are queued or currently running. */
	public int pending() {
		synchronized (lock) {
			return jobs.size();
		}
	}

	public void shutdown() {
		List<CompletableFuture<Result>> completions = new ArrayList<>();
		synchronized (lock) {
			running = false;
			Iterator<Job> iterator = jobs.iterator();
			while (iterator.hasNext()) {
				Job job = iterator.next();
				if (!job.started) {
					iterator.remove();
					job.cancelled = true;
					if (job.result != null) {
						completions.add(job.result);
					}
				}
			}
			lock.notifyAll();
		}
		for (CompletableFuture<Result> completion : completions) {
			completion.complete(Result.failed("shutting down"));
		}
		worker.shutdownNow();
	}
}
