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
import java.util.concurrent.atomic.AtomicReference;

/**
 * The microphone for a dictation that goes to a cloud speech model, from the finger
 * touching Dictate to the finished sound file.
 *
 * <p>Opening a microphone takes long enough to lose the first words, so a dictation begins as
 * the finger touches ({@link #begin}). Sliding off {@link #cancel}s it and leaves nothing
 * behind. {@link #finishWithTail} keeps listening for {@link #TAIL_MS}, so the last syllable is
 * in the file.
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
        /** The microphone is on. Once for each session. */
        void onRecording(Timings timings);

        /** The microphone could not be started; everything is released. */
        void onFailed(Exception error);

        /** After Stop, with the microphone released. Null when nothing usable was captured. */
        void onFinished(File audio);
    }

    /** How quickly one recording started. Numbers only. */
    static final class Timings {
        /** Started by a finger on Dictate, not by a click alone (an accessibility service, a menu). */
        final boolean touched;
        /** From the touch to the microphone running. */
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

    private enum Start { OPENING, RUNNING, CALLED_OFF }

    private static final class Session {
        // Main thread.
        final boolean touched;
        final long pressedAt;
        /** When the finger left; 0 while it is there. */
        long releasedAt;
        /** When capture began; 0 until that is reported. */
        long startedAt;
        boolean stopping;
        /** Decides once between the worker turning the microphone on and Stop or Cancel: the first wins. */
        final AtomicReference<Start> start = new AtomicReference<>(Start.OPENING);
        // Set on the main thread, read by the worker.
        volatile boolean cancelled;
        // Worker.
        Microphone microphone;
        File file;
        boolean closed;
        // Written by the worker, read on the main thread.
        volatile float level;
        final AtomicBoolean levelPending = new AtomicBoolean();

        Session(boolean touched, long pressedAt) {
            this.touched = touched;
            this.pressedAt = pressedAt;
        }

        /** True when the microphone was not on yet; it stays off, or goes off again unheard. */
        boolean callOff() {
            return start.compareAndSet(Start.OPENING, Start.CALLED_OFF);
        }
    }

    private final Source source;
    private final Scheduler scheduler;
    private final Listener listener;
    /** The session in progress; null when ready. Main thread only. */
    private Session current;
    private boolean startedBefore;
    private boolean shutDown;
    /** Sessions that may still hold the microphone, the cancelled ones too. Main thread only. */
    private int unreleased;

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
     * Starts capture. False when a session is already in progress.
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
        return true;
    }

    /**
     * The finger that began it left at {@code at}: only for {@link Timings#afterRelease}. True when
     * that was before a start already reported without it, so the caller counts it now.
     */
    boolean fingerLeft(long at) {
        if (current == null) {
            return false;
        }
        current.releasedAt = at;
        return current.startedAt > at;
    }

    /** Ends the session at any point, the tail included: microphone released, file discarded. */
    void cancel() {
        Session session = current;
        if (session == null) {
            return;
        }
        current = null;
        session.cancelled = true;
        session.callOff();
        scheduler.worker(() -> close(session));
    }

    /**
     * Ends a capture {@link #TAIL_MS} from now, whatever the worker is doing meanwhile. When the
     * microphone is not on yet, the first word was said before it could hear: the session ends
     * with nothing, even if the microphone comes on a moment later. False when there is none, or
     * it is already ending.
     */
    boolean finishWithTail() {
        Session session = current;
        if (session == null || session.stopping) {
            return false;
        }
        session.stopping = true;
        if (session.callOff()) {
            scheduler.worker(() -> close(session));
        } else {
            scheduler.workerLater(() -> close(session), TAIL_MS);
        }
        return true;
    }

    /** Cuts the tail short and keeps what was captured: the keyboard is going away. */
    void endTail() {
        Session session = current;
        if (session != null && session.stopping) {
            scheduler.worker(() -> close(session));
        }
    }

    /** A session is in progress. */
    boolean active() {
        return current != null;
    }

    /** No session, not even a cancelled one, still holds the microphone: another recorder can open it. */
    boolean released() {
        return unreleased == 0;
    }

    /** The latest loudness, 0 to 1. Asks the worker for the next one. */
    float level() {
        Session session = current;
        if (session == null) {
            return 0f;
        }
        if (session.start.get() == Start.RUNNING && session.levelPending.compareAndSet(false, true)) {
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

    /** Cancels and ends the worker. No listener call follows. */
    void shutdown() {
        cancel();
        if (!shutDown) {
            shutDown = true;
            scheduler.shutdown();
        }
    }

    // ------------------------------------------------------------------ worker

    private void open(Session session) {
        try {
            if (prepared(session)) {
                session.microphone.start();
            }
        } catch (Exception error) {
            session.closed = true;
            releaseMicrophone(session);
            discard(session.file);
            scheduler.main(() -> failed(session, error));
            return;
        }
        if (session.start.compareAndSet(Start.OPENING, Start.RUNNING)) {
            long startedAt = scheduler.now();
            scheduler.main(() -> started(session, startedAt));
        } else {
            close(session);
        }
    }

    /** Each step can be slow, so each asks again whether the session is still wanted. */
    private boolean prepared(Session session) throws Exception {
        if (calledOff(session)) {
            return false;
        }
        session.file = source.createFile();
        if (calledOff(session)) {
            return false;
        }
        session.microphone = source.openMicrophone();
        if (calledOff(session)) {
            return false;
        }
        session.microphone.prepare(session.file);
        return !calledOff(session);
    }

    private static boolean calledOff(Session session) {
        return session.start.get() == Start.CALLED_OFF;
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
        if (session.start.get() == Start.RUNNING) {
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
        session.startedAt = startedAt;
        boolean first = !startedBefore;
        startedBefore = true;
        listener.onRecording(new Timings(session.touched,
                Math.max(0, startedAt - session.pressedAt),
                session.releasedAt > 0 && startedAt > session.releasedAt,
                first,
                startedAt));
    }

    private void failed(Session session, Exception error) {
        unreleased--;
        if (session == current) {
            current = null;
            listener.onFailed(error);
        }
    }

    private void finished(Session session, File audio) {
        unreleased--;
        // Otherwise it was cancelled meanwhile, and that close discards the file.
        if (session == current) {
            current = null;
            listener.onFinished(audio);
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
            // The thread exists before the first touch; the microphone does not.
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
