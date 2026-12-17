package com.voiceflowkeyboard.ime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The cloud recorder's sessions: a press captures before it is a tap, a called-off press
 * leaves nothing, Stop keeps listening for a moment, and no late answer from one session
 * touches the next.
 */
public class CloudRecorderTest {
    private final FakeMicrophone phone = new FakeMicrophone();
    private final List<String> heard = new ArrayList<>();
    private CloudRecorder.Timings timings;
    private File audio;
    private final CloudRecorder recorder = new CloudRecorder(phone, phone, new CloudRecorder.Listener() {
        @Override public void onStarted() {
            heard.add("started");
        }

        @Override public void onRecording(CloudRecorder.Timings t) {
            heard.add("recording");
            timings = t;
        }

        @Override public void onFailed(Exception error, boolean committed) {
            heard.add(committed ? "failed" : "failed-press");
        }

        @Override public void onFinished(File file) {
            heard.add(file == null ? "nothing" : "finished");
            audio = file;
        }
    });

    private void assertHeard(String... expected) {
        assertEquals(Arrays.asList(expected), heard);
    }

    private void assertNothingLeft() {
        assertFalse("the microphone is released", phone.open());
        for (File file : phone.files) {
            assertFalse("no file is left", file.exists());
        }
    }

    private void startRecording() {
        assertTrue(recorder.begin(true, phone.now));
        phone.settle();
        assertTrue(recorder.commit(phone.now));
    }

    // ------------------------------------------------------------------- start

    @Test public void thePressCapturesAndTheTapKeepsIt() {
        long pressed = phone.now;
        phone.startTakes = 60;
        assertTrue(recorder.begin(true, pressed));
        assertEquals("begin never opens the microphone itself", 0, phone.opened);
        phone.settle();
        assertTrue(phone.open());
        assertHeard("started");
        assertTrue(recorder.provisional());
        assertTrue(recorder.commit(pressed + 90));
        assertHeard("started", "recording");
        assertFalse(recorder.provisional());
        assertTrue(timings.touched);
        assertEquals(60, timings.delayMs);
        assertFalse("running before the finger left", timings.afterRelease);
        assertTrue(timings.first);
    }

    @Test public void aTapFasterThanTheMicrophoneIsRecordingOnlyOnceItRuns() {
        long pressed = phone.now;
        phone.startTakes = 250;
        recorder.begin(true, pressed);
        assertTrue(recorder.commit(pressed + 80));
        assertHeard();
        phone.settle();
        assertHeard("started", "recording");
        assertEquals(250, timings.delayMs);
        assertTrue(timings.afterRelease);
    }

    @Test public void onlyTheFirstRecordingIsTheFirst() {
        startRecording();
        assertTrue(timings.first);
        recorder.cancel();
        startRecording();
        assertFalse(timings.first);
    }

    @Test public void aSecondBeginOrCommitDoesNothing() {
        assertTrue(recorder.begin(true, phone.now));
        assertFalse(recorder.begin(false, phone.now));
        phone.settle();
        assertTrue(recorder.commit(phone.now));
        assertFalse(recorder.commit(phone.now));
        assertFalse(recorder.begin(false, phone.now));
        phone.settle();
        assertEquals(1, phone.opened);
        assertHeard("started", "recording");
    }

    @Test public void commitWithoutACaptureIsRefused() {
        assertFalse(recorder.commit(phone.now));
        assertFalse(recorder.finishWithTail());
        assertFalse(recorder.active());
    }

    // ------------------------------------------------------------------ cancel

    @Test public void aPressCalledOffBeforeTheWorkerRanNeverOpensTheMicrophone() {
        recorder.begin(true, phone.now);
        recorder.cancel();
        phone.settle();
        assertEquals(0, phone.opened);
        assertHeard();
        assertNothingLeft();
    }

    @Test public void aPressCalledOffWhileCapturingLeavesNothing() {
        recorder.begin(true, phone.now);
        phone.settle();
        assertTrue(phone.open());
        recorder.cancel();
        assertFalse(recorder.active());
        phone.settle();
        assertNothingLeft();
        assertHeard("started");
    }

    @Test public void aLateStartAnswerDoesNotReviveACancelledSession() {
        recorder.begin(true, phone.now);
        phone.runWorker(); // running, but the main thread has not heard yet
        recorder.cancel();
        phone.settle();
        assertHeard();
        assertNothingLeft();
    }

    @Test public void aCancelledSessionsLateAnswersNeverReachTheNextOne() {
        startRecording();
        recorder.finishWithTail();
        phone.runWorker();
        phone.pass(CloudRecorder.TAIL_MS);
        phone.runWorker(); // finished; its answer is still on the way
        recorder.cancel();
        heard.clear();
        assertTrue(recorder.begin(true, phone.now));
        assertTrue(recorder.commit(phone.now));
        phone.settle();
        assertHeard("started", "recording");
        assertTrue("the new one is untouched", recorder.active());
        assertTrue(phone.open());
        assertFalse("the cancelled sound is gone", phone.files.get(0).exists());
        assertEquals("never two microphones", 1, phone.mostOpen);
        // Its old tail, long due, changes nothing either.
        phone.pass(5_000);
        phone.settle();
        assertTrue(phone.open());
        assertHeard("started", "recording");
    }

    @Test public void aQuickSecondPressWaitsForTheFirstToLetGo() {
        recorder.begin(true, phone.now);
        phone.settle();
        recorder.cancel();
        recorder.begin(true, phone.now);
        phone.settle();
        assertEquals(2, phone.opened);
        assertEquals(1, phone.released);
        assertEquals(1, phone.mostOpen);
    }

    // ---------------------------------------------------------------- failures

    @Test public void aMicrophoneThatWillNotStartIsReleased() {
        phone.startFails = new IOException("busy");
        recorder.begin(true, phone.now);
        phone.settle();
        assertHeard("failed-press");
        assertNothingLeft();
        assertFalse(recorder.active());
        assertFalse(recorder.commit(phone.now));
        heard.clear();
        recorder.begin(false, phone.now);
        recorder.commit(phone.now);
        recorder.finishWithTail();
        phone.settle();
        assertHeard("failed");
        assertNothingLeft();
        phone.startFails = null;
        heard.clear();
        startRecording();
        assertHeard("started", "recording");
    }

    @Test public void stopThrowingOnAVeryShortCaptureLeavesItReady() {
        phone.stopFails = true;
        startRecording();
        assertTrue(recorder.finishWithTail());
        phone.settle();
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertHeard("started", "recording", "nothing");
        assertNull(audio);
        assertNothingLeft();
        assertFalse(recorder.active());
        assertTrue(recorder.begin(true, phone.now));
    }

    @Test public void anEmptyFileIsNothingToo() {
        phone.bytes = 0;
        startRecording();
        recorder.finishWithTail();
        phone.settle();
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertNull(audio);
        assertNothingLeft();
    }

    // -------------------------------------------------------------------- tail

    @Test public void stopKeepsListeningForTheTailThenHandsOverTheFile() {
        startRecording();
        assertTrue(recorder.finishWithTail());
        assertFalse("a second Stop is refused", recorder.finishWithTail());
        phone.settle();
        phone.pass(CloudRecorder.TAIL_MS - 1);
        phone.settle();
        assertTrue("still listening", phone.open());
        assertTrue(recorder.active());
        phone.pass(1);
        phone.settle();
        assertHeard("started", "recording", "finished");
        assertFalse("released before it is handed over", phone.open());
        assertNotNull(audio);
        assertTrue(audio.exists());
        // It is the caller's now.
        recorder.cancel();
        phone.settle();
        assertTrue(audio.exists());
        assertTrue(audio.delete());
    }

    @Test public void cancelInTheTailDiscardsIt() {
        startRecording();
        recorder.finishWithTail();
        phone.settle();
        recorder.cancel();
        phone.settle();
        assertNothingLeft();
        phone.pass(1_000);
        phone.settle();
        assertHeard("started", "recording");
        assertEquals(1, phone.released);
    }

    @Test public void stopBeforeTheMicrophoneRunsStillCapturesATail() {
        phone.startTakes = 400;
        recorder.begin(true, phone.now);
        recorder.commit(phone.now);
        recorder.finishWithTail();
        phone.settle();
        assertTrue("the tail counts from the start", phone.open());
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertHeard("started", "recording", "finished");
        assertTrue(audio.delete());
    }

    @Test public void theTailCanBeCutShortKeepingTheSound() {
        startRecording();
        recorder.endTail();
        phone.settle();
        assertTrue("only after Stop", phone.open());
        recorder.finishWithTail();
        phone.settle();
        recorder.endTail();
        phone.settle();
        assertHeard("started", "recording", "finished");
        assertFalse(phone.open());
        phone.pass(1_000);
        phone.settle();
        assertEquals(1, phone.released);
        assertTrue(audio.delete());
    }

    @Test public void aLongRecordingIsStoppedOnlyByStop() {
        startRecording();
        phone.pass(20 * 60_000L);
        phone.settle();
        assertTrue(phone.open());
        assertHeard("started", "recording");
    }

    // ------------------------------------------------------- level and shutdown

    @Test public void theLevelIsReadOnTheWorker() {
        phone.loudness = 0.5f;
        assertEquals(0f, recorder.level(), 0f);
        startRecording();
        assertEquals("asked for, not waited for", 0f, recorder.level(), 0f);
        phone.settle();
        assertEquals(0.5f, recorder.level(), 0f);
        recorder.cancel();
        phone.settle();
        startRecording();
        assertEquals("a new recording starts flat", 0f, recorder.level(), 0f);
    }

    @Test public void shutdownReleasesTheMicrophoneAndSaysNothing() {
        startRecording();
        heard.clear();
        recorder.shutdown();
        phone.settle();
        assertNothingLeft();
        assertEquals(Collections.emptyList(), heard);
        assertTrue(phone.ended);
        assertFalse(recorder.begin(true, phone.now));
        recorder.shutdown();
    }

    @Test public void anotherRecorderWaitsForTheMicrophone() throws Exception {
        recorder.begin(true, phone.now);
        phone.settle();
        assertFalse("in use", recorder.awaitReleased(0));
        recorder.cancel();
        assertFalse("not let go yet", recorder.awaitReleased(0));
        Thread worker = new Thread(() -> {
            while (phone.open()) {
                phone.runWorker();
            }
        });
        worker.start();
        worker.join();
        Thread next = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            phone.runWorker();
        });
        next.start();
        assertTrue(recorder.awaitReleased(5_000));
        next.join();
        assertNothingLeft();
    }
}
