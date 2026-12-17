package com.voiceflowkeyboard.ime;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * A microphone, a worker, a main thread and a clock that a test moves by hand, for
 * {@link CloudRecorder}. Nothing runs until the test says so.
 */
final class FakeMicrophone implements CloudRecorder.Source, CloudRecorder.Scheduler {
    private static final class Later {
        final long at;
        final Runnable task;

        Later(long at, Runnable task) {
            this.at = at;
            this.task = task;
        }
    }

    /** Where files are made; null for the system's. */
    File directory;
    long now = 1_000;
    /** How long starting takes, on the clock. */
    long startTakes;
    Exception startFails;
    boolean stopFails;
    /** Stopping at the very moment capture began fails, as on a phone. */
    boolean emptyStopFails;
    /** Run as each step begins, for what the user does meanwhile. */
    Runnable whileCreating = () -> { };
    Runnable whileOpening = () -> { };
    Runnable whilePreparing = () -> { };
    float loudness;
    int bytes = 1_000;

    final List<File> files = new ArrayList<>();
    int opened;
    /** How often a microphone was really turned on. */
    int started;
    int released;
    /** The most microphones that were ever open at once. */
    int mostOpen;
    boolean ended;

    private final ArrayDeque<Runnable> workerTasks = new ArrayDeque<>();
    private final ArrayDeque<Runnable> mainTasks = new ArrayDeque<>();
    private final List<Later> later = new ArrayList<>();

    boolean open() {
        return opened > released;
    }

    /** Everything the worker can do now. */
    void runWorker() {
        while (!workerTasks.isEmpty()) {
            workerTasks.poll().run();
        }
    }

    void runMain() {
        while (!mainTasks.isEmpty()) {
            mainTasks.poll().run();
        }
    }

    /** Worker and main thread until neither has anything left at this moment. */
    void settle() {
        while (!workerTasks.isEmpty() || !mainTasks.isEmpty()) {
            runWorker();
            runMain();
        }
    }

    /** Moves the clock, and queues on the worker what falls due. */
    void pass(long ms) {
        now += ms;
        for (Later task : new ArrayList<>(later)) {
            if (task.at <= now) {
                later.remove(task);
                workerTasks.add(task.task);
            }
        }
    }

    @Override public File createFile() throws IOException {
        File file = File.createTempFile("fake-dictation-", ".m4a", directory);
        file.deleteOnExit();
        files.add(file);
        whileCreating.run();
        return file;
    }

    @Override public CloudRecorder.Microphone openMicrophone() {
        opened++;
        mostOpen = Math.max(mostOpen, opened - released);
        whileOpening.run();
        return new CloudRecorder.Microphone() {
            private File target;
            private long startedAt;

            @Override public void prepare(File file) {
                target = file;
                whilePreparing.run();
            }

            @Override public void start() throws Exception {
                now += startTakes;
                if (startFails != null) throw startFails;
                started++;
                startedAt = now;
            }

            @Override public void stop() throws Exception {
                if (stopFails || emptyStopFails && now == startedAt) throw new RuntimeException("stop failed: -1007");
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(new byte[bytes]);
                }
            }

            @Override public float level() {
                return loudness;
            }

            @Override public void release() {
                released++;
            }
        };
    }

    @Override public void worker(Runnable task) {
        if (!ended) workerTasks.add(task);
    }

    @Override public void workerLater(Runnable task, long delayMs) {
        if (!ended) later.add(new Later(now + delayMs, task));
    }

    @Override public void main(Runnable task) {
        mainTasks.add(task);
    }

    @Override public long now() {
        return now;
    }

    @Override public void shutdown() {
        ended = true;
    }
}
