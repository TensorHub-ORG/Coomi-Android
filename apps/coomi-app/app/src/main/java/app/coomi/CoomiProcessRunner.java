package app.coomi;

import android.os.Build;

import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/** Collects the output of short-lived engine setup commands (API 24+ safe). */
final class CoomiProcessRunner {
    private static final int MAX_OUTPUT_CHARS = 256 * 1024;

    static final class Result {
        final String output;
        final int exitCode;

        Result(String output, int exitCode) {
            this.output = output;
            this.exitCode = exitCode;
        }
    }

    /** API 24/25 compatible equivalent of {@link Process#isAlive()}. */
    static boolean isAliveCompat(Process process) {
        if (process == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.isAlive();
        }
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException alive) {
            return true;
        }
    }

    /** API 24/25 compatible equivalent of {@link Process#waitFor(long, TimeUnit)}. */
    static boolean waitForCompat(Process process, long timeout, TimeUnit unit) throws InterruptedException {
        if (process == null) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.waitFor(timeout, unit);
        }
        long startNanos = System.nanoTime();
        long remainingNanos = unit.toNanos(Math.max(0L, timeout));
        do {
            if (!isAliveCompat(process)) return true;
            if (remainingNanos > 0L) {
                long sleepMs = Math.min(TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1L, 50L);
                Thread.sleep(sleepMs);
            }
            remainingNanos = unit.toNanos(Math.max(0L, timeout)) - (System.nanoTime() - startNanos);
        } while (remainingNanos > 0L);
        return !isAliveCompat(process);
    }

    /** API 24/25 compatible equivalent of {@link Process#destroyForcibly()}. */
    static void destroyForciblyCompat(Process process) {
        if (process == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.destroyForcibly();
        } else {
            process.destroy();
        }
    }

    static Result collect(Process process, long timeout, TimeUnit unit) throws Exception {
        StringBuilder output = new StringBuilder();
        Thread drainer = new Thread(() -> {
            try (InputStreamReader reader = new InputStreamReader(process.getInputStream())) {
                char[] buffer = new char[4096];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    synchronized (output) {
                        output.append(buffer, 0, count);
                        if (output.length() > MAX_OUTPUT_CHARS) {
                            output.delete(0, output.length() - MAX_OUTPUT_CHARS);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Destroying a timed-out process closes its output pipe.
            }
        }, "coomi-command-output");
        // A descendant can inherit stdout and outlive its parent. Never let its
        // open pipe hold the service's single startup executor indefinitely.
        drainer.setDaemon(true);
        drainer.start();
        try {
            boolean exited = waitForCompat(process, timeout, unit);
            if (!exited) destroyForciblyCompat(process);
            drainer.join(1000);
            synchronized (output) {
                return new Result(output.toString().trim(), exited ? process.exitValue() : -1);
            }
        } catch (InterruptedException error) {
            destroyForciblyCompat(process);
            Thread.currentThread().interrupt();
            throw error;
        }
    }
}
