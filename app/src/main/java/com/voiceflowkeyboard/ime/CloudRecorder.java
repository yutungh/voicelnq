package com.voiceflowkeyboard.ime;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The microphone for a dictation that goes to a cloud speech model, from the finger
 * touching Dictate to the finished sound file.
 *
 * <p>Opening a microphone takes long enough to lose the first words, so capture begins
 * on the press ({@link #begin}) and is provisional until the tap is complete
 * ({@link #commit}); a press that is dragged off or taken away is {@link #cancel}led and
 * leaves nothing behind. {@link #finishWithTail} keeps listening for {@link #TAIL_MS}, so
 * the last syllable is in the file. A press that nothing ends closes itself after
 * {@link #PRESS_LIMIT_MS}.
 *
 * <p>Threads: every public method is called on the main thread and returns at once, and the
 * {@link Listener} is called there. The microphone and its file are touched only on one
 * serial worker, so a new session opens only after the one before it has let go. Each
 * session has its own object: a late answer from an older one is ignored.
 *
 * <p>What may be recorded, where it goes and what the bar shows stay with the keyboard
 * service. The interface names no Android recorder type, so the inside can be replaced.
 */
final class CloudRecorder {
    /** How long capture goes on after Stop, counted from when Stop is accepted. */
    static final long TAIL_MS = 200;

    /**
     * The longest a press may capture without becoming a tap. Every way a press ends calls
     * it off already; this is only so that none that was missed can leave the microphone on.
     * A long press is about half a second.
     */
    static final long PRESS_LIMIT_MS = 10_000;

    /** One opened microphone, used on the worker only. */
    interface Microphone {
        /** Everything before capture, which can be slow. The microphone is not on yet. */
        void prepare(File target) throws Exception;

        /** Turns the microphone on; capture is running when this returns. */
        void start() throws Exception;

        /** Finishes the file; throws when too little was captured to make one. */
        void stop() throws Exception;

        /** The loudest sample since the last call, 0 to 1. */
        float level();

        void release();
    }

    /** Makes what one session needs, on the worker. */
    interface Source {
        File createFile() throws IOException;

        Microphone openMicrophone() throws Exception;
    }

    /** The worker, the main thread and the clock ({@link SystemClock#uptimeMillis}, as touch events use). */
    interface Scheduler {
        void worker(Runnable task);

        void workerLater(Runnable task, long delayMs);

        void main(Runnable task);

        long now();

        /** Runs what is already queued, then ends the worker. */
        void shutdown();
    }

    /** Called on the main thread, and only about the session that is still current. */
    interface Listener {
        /** Capture is running; the press may not be complete yet. */
        void onStarted();

        /** Capture is running and the tap is complete. Once for each session. */
        void onRecording(Timings timings);

        /** The microphone could not be started; everything is released. */
        void onFailed(Exception error, boolean committed);

        /** After Stop, with the microphone released. Null when nothing usable was captured. */
        void onFinished(File audio);

        /** A press was held for {@link #PRESS_LIMIT_MS}: it is called off and nothing is kept. */
        void onExpired();
    }

    /** How quickly one recording started. Numbers only. */
    static final class Timings {
        /** Started by a finger on Dictate, not by a click alone (an accessibility service, a menu). */
        final boolean touched;
        /** From the press to the microphone running. */
        final long delayMs;
        /** The microphone was running only after the finger had left. */
        final boolean afterRelease;
        /** The first recording since the keyboard service started. */
        final boolean first;
        /** When capture began, on the scheduler's clock. */
        final long startedAt;

        Timings(boolean touched, long delayMs, boolean afterRelease, boolean first, long startedAt) {
            this.touched = touched;
            this.delayMs = delayMs;
            this.afterRelease = afterRelease;
            this.first = first;
            this.startedAt = startedAt;
        }
    }

    private static final class Session {
        // Main thread.
        final boolean touched;
        final long pressedAt;
        long startedAt;
        long releasedAt;
        boolean started;
        boolean committed;
        // Set on the main thread, read by the worker.
        volatile boolean stopping;
        volatile boolean cancelled;
        // Worker.
        Microphone microphone;
        File file;
        boolean running;
        boolean closed;
        // Written by the worker, read on the main thread.
        volatile float level;
        final AtomicBoolean levelPending = new AtomicBoolean();

        Session(boolean touched, long pressedAt) {
            this.touched = touched;
            this.pressedAt = pressedAt;
        }
    }

    private final Source source;
    private final Scheduler scheduler;
    private final Listener listener;
    /** The session in progress; null when ready. Main thread only. */
    private Session current;
    private boolean startedBefore;
    private boolean shutDown;
    /** Sessions that may still hold the microphone, and what waits for the last of them. Main thread only. */
    private int unreleased;
    private Runnable whenReleased;

    CloudRecorder(Source source, Scheduler scheduler, Listener listener) {
        this.source = source;
        this.scheduler = scheduler;
        this.listener = listener;
    }

    /** The phone's own microphone, writing the M4A the speech providers take. */
    static CloudRecorder onThisPhone(Context context, Listener listener) {
        return new CloudRecorder(new PhoneSource(context), new PhoneScheduler(), listener);
    }

    /**
     * Starts capture, not yet kept. False when a session is already in progress.
     *
     * @param touched   a finger is on Dictate; false for a click alone
     * @param pressedAt when it touched (the event's own time)
     */
    boolean begin(boolean touched, long pressedAt) {
        if (current != null || shutDown) {
            return false;
        }
        Session session = new Session(touched, pressedAt);
        current = session;
        unreleased++;
        scheduler.worker(() -> open(session));
        scheduler.workerLater(() -> scheduler.main(() -> expire(session)), PRESS_LIMIT_MS);
        return true;
    }

    /** Keeps the capture: the tap is complete, the finger having left at {@code releasedAt}. */
    boolean commit(long releasedAt) {
        Session session = current;
        if (session == null || session.committed) {
            return false;
        }
        session.committed = true;
        session.releasedAt = releasedAt;
        if (session.started) {
            reportRecording(session);
        }
        return true;
    }

    /** Ends the session at any point, the tail included: microphone released, file discarded. */
    void cancel() {
        Session session = current;
        if (session == null) {
            return;
        }
        current = null;
        session.cancelled = true;
        scheduler.worker(() -> close(session));
    }

    /**
     * Ends a kept capture {@link #TAIL_MS} from now, whatever the worker is doing meanwhile.
     * A microphone that is not on yet is never turned on: the first word was said before it
     * could hear, so the session ends at once with nothing. One that comes on just as Stop is
     * accepted gets what is left of the tail. False when there is none, or it is already ending.
     */
    boolean finishWithTail() {
        Session session = current;
        if (session == null || !session.committed || session.stopping) {
            return false;
        }
        session.stopping = true;
        scheduler.workerLater(() -> close(session), TAIL_MS);
        return true;
    }

    /** Cuts the tail short and keeps what was captured: the keyboard is going away. */
    void endTail() {
        Session session = current;
        if (session != null && session.stopping) {
            scheduler.worker(() -> close(session));
        }
    }

    /** A session is in progress, kept or not. */
    boolean active() {
        return current != null;
    }

    /** A press is capturing that has not become a tap. */
    boolean provisional() {
        return current != null && !current.committed;
    }

    /** The latest loudness, 0 to 1. Asks the worker for the next one. */
    float level() {
        Session session = current;
        if (session == null) {
            return 0f;
        }
        if (session.started && session.levelPending.compareAndSet(false, true)) {
            scheduler.worker(() -> {
                session.levelPending.set(false);
                if (!session.closed && session.microphone != null) {
                    try {
                        session.level = session.microphone.level();
                    } catch (RuntimeException ignored) {
                        // Only the waveform: keep the last level.
                    }
                }
            });
        }
        return session.level;
    }

    /**
     * Runs {@code task} once no session holds the microphone, so another recorder can open it:
     * now when none does, else on the main thread when the last one has let go. Only the latest
     * task waits.
     */
    void whenReleased(Runnable task) {
        if (unreleased == 0) {
            task.run();
        } else {
            whenReleased = task;
        }
    }

    /** Cancels and ends the worker. No listener call follows. */
    void shutdown() {
        cancel();
        whenReleased = null;
        if (!shutDown) {
            shutDown = true;
            scheduler.shutdown();
        }
    }

    // ------------------------------------------------------------------ worker

    private void open(Session session) {
        try {
            if (!prepared(session)) {
                // Called off, or stopped, before the microphone was on: it stays off.
                close(session);
                return;
            }
            session.microphone.start();
            session.running = true;
        } catch (Exception error) {
            session.closed = true;
            releaseMicrophone(session);
            discard(session.file);
            scheduler.main(() -> failed(session, error));
            return;
        }
        long startedAt = scheduler.now();
        scheduler.main(() -> started(session, startedAt));
    }

    /** Each step can be slow, so each asks again whether the session is still wanted. */
    private boolean prepared(Session session) throws Exception {
        if (unwanted(session)) {
            return false;
        }
        session.file = source.createFile();
        if (unwanted(session)) {
            return false;
        }
        session.microphone = source.openMicrophone();
        if (unwanted(session)) {
            return false;
        }
        session.microphone.prepare(session.file);
        return !unwanted(session);
    }

    private static boolean unwanted(Session session) {
        return session.cancelled || session.stopping;
    }

    /** Releases the microphone once, whoever asks first, and keeps the file only for a finished session. */
    private void close(Session session) {
        if (session.closed) {
            if (session.cancelled) {
                // Cancelled after the file was finished but before it was handed over.
                discard(session.file);
            }
            return;
        }
        session.closed = true;
        boolean usable = false;
        if (session.running) {
            try {
                session.microphone.stop();
                usable = true;
            } catch (Exception ignored) {
                // Too short to make a file: discarded below.
            }
        }
        releaseMicrophone(session);
        boolean keep = usable && !session.cancelled && session.file.length() > 0;
        if (!keep) {
            discard(session.file);
        }
        File audio = keep ? session.file : null;
        scheduler.main(() -> finished(session, audio));
    }

    private static void releaseMicrophone(Session session) {
        Microphone microphone = session.microphone;
        session.microphone = null;
        if (microphone != null) {
            try {
                microphone.release();
            } catch (RuntimeException ignored) {
                // Nothing more can be done with it.
            }
        }
    }

    private static void discard(File file) {
        if (file != null && file.exists() && !file.delete()) {
            file.deleteOnExit();
        }
    }

    // ------------------------------------------------------------- main thread

    private void started(Session session, long startedAt) {
        if (session != current) {
            return;
        }
        session.started = true;
        session.startedAt = startedAt;
        listener.onStarted();
        if (session == current && session.committed) {
            reportRecording(session);
        }
    }

    private void reportRecording(Session session) {
        boolean first = !startedBefore;
        startedBefore = true;
        listener.onRecording(new Timings(session.touched,
                Math.max(0, session.startedAt - session.pressedAt),
                session.startedAt > session.releasedAt,
                first,
                session.startedAt));
    }

    private void failed(Session session, Exception error) {
        unreleased--;
        if (session == current) {
            current = null;
            listener.onFailed(error, session.committed);
        }
        runWhenReleased();
    }

    private void finished(Session session, File audio) {
        unreleased--;
        // Otherwise it was cancelled meanwhile, and that close discards the file.
        if (session == current) {
            current = null;
            listener.onFinished(audio);
        }
        runWhenReleased();
    }

    private void runWhenReleased() {
        Runnable task = whenReleased;
        if (unreleased == 0 && task != null) {
            whenReleased = null;
            task.run();
        }
    }

    private void expire(Session session) {
        if (session == current && !session.committed) {
            cancel();
            listener.onExpired();
        }
    }

    // --------------------------------------------------------------- the phone

    private static final class PhoneSource implements Source {
        private final Context context;

        PhoneSource(Context context) {
            this.context = context;
        }

        @Override
        public File createFile() throws IOException {
            return File.createTempFile("voiceflow-keyboard-", ".m4a", context.getCacheDir());
        }

        @Override
        public Microphone openMicrophone() {
            return new M4aMicrophone(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? new MediaRecorder(context) : new MediaRecorder());
        }
    }

    private static final class M4aMicrophone implements Microphone {
        private final MediaRecorder recorder;

        M4aMicrophone(MediaRecorder recorder) {
            this.recorder = recorder;
        }

        @Override
        public void prepare(File target) throws IOException {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(128000);
            recorder.setAudioSamplingRate(44100);
            recorder.setOutputFile(target.getAbsolutePath());
            recorder.prepare();
        }

        @Override
        public void start() {
            recorder.start();
        }

        @Override
        public void stop() {
            recorder.stop();
        }

        @Override
        public float level() {
            return recorder.getMaxAmplitude() / 32767f;
        }

        @Override
        public void release() {
            recorder.release();
        }
    }

    private static final class PhoneScheduler implements Scheduler {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
                task -> new Thread(task, "VoiceFlowCloudRecorder"),
                // Only after shutdown, when every session is already cancelled and closing.
                new ThreadPoolExecutor.DiscardPolicy());

        PhoneScheduler() {
            // The thread exists before the first press; the microphone does not.
            worker.prestartCoreThread();
        }

        @Override
        public void worker(Runnable task) {
            worker.execute(task);
        }

        @Override
        public void workerLater(Runnable task, long delayMs) {
            worker.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void main(Runnable task) {
            main.post(task);
        }

        @Override
        public long now() {
            return SystemClock.uptimeMillis();
        }

        @Override
        public void shutdown() {
            worker.shutdown();
        }
    }
}
