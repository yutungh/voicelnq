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
 * The cloud recorder's sessions: a cancelled one leaves nothing, Stop keeps listening for a moment, and no late answer from one session
 * touches the next.
 */
public class CloudRecorderTest {
    private final FakeMicrophone phone = new FakeMicrophone();
    private final List<String> heard = new ArrayList<>();
    private CloudRecorder.Timings timings;
    private File audio;
    private final CloudRecorder recorder = new CloudRecorder(phone, phone, new CloudRecorder.Listener() {
        @Override public void onRecording(CloudRecorder.Timings t) {
            heard.add("recording");
            timings = t;
        }

        @Override public void onFailed(Exception error) {
            heard.add("failed");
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
    }

    // ------------------------------------------------------------------- start

    @Test public void itStartsOnTheWorkerAndSaysHowLongThatTook() {
        long pressed = phone.now;
        phone.startTakes = 60;
        assertFalse(recorder.active());
        assertTrue(recorder.begin(true, pressed));
        assertEquals("begin never opens the microphone itself", 0, phone.opened);
        assertFalse("one at a time", recorder.begin(false, pressed));
        phone.settle();
        assertTrue(phone.open());
        assertEquals(1, phone.opened);
        assertHeard("recording");
        assertTrue(timings.touched);
        assertEquals(60, timings.delayMs);
        assertFalse("the finger is still there", timings.afterRelease);
        assertTrue(timings.first);
        recorder.cancel();
        // A finger that leaves before the microphone is on.
        pressed = phone.now;
        phone.startTakes = 250;
        recorder.begin(true, pressed);
        assertFalse("its start will say so", recorder.fingerLeft(pressed + 80));
        phone.settle();
        assertEquals(250, timings.delayMs);
        assertTrue(timings.afterRelease);
        recorder.cancel();
        assertFalse("nothing to count", recorder.fingerLeft(pressed + 80));
    }

    /** The main thread was busy: the recording is reported first, and only then that the finger had left. */
    @Test public void aFingerThatLeftBeforeTheStartIsLateHoweverLateThatIsHeard() {
        long pressed = phone.now;
        phone.startTakes = 250;
        recorder.begin(true, pressed);
        phone.settle();
        assertFalse("not known yet", timings.afterRelease);
        assertTrue(recorder.fingerLeft(pressed + 80));
        recorder.cancel();
        pressed = phone.now;
        recorder.begin(true, pressed);
        phone.settle();
        assertFalse("it left after the start", recorder.fingerLeft(pressed + 300));
    }

    @Test public void onlyTheFirstRecordingIsTheFirst() {
        startRecording();
        assertTrue(timings.first);
        recorder.cancel();
        startRecording();
        assertFalse(timings.first);
    }

    // ------------------------------------------------------------------ cancel

    @Test public void aRecordingCancelledBeforeTheWorkerRanNeverOpensTheMicrophone() {
        recorder.begin(true, phone.now);
        recorder.cancel();
        phone.settle();
        assertEquals(0, phone.opened);
        assertHeard();
        assertNothingLeft();
    }

    @Test public void aRecordingCancelledWhileOpeningNeverTurnsTheMicrophoneOn() {
        Runnable nothing = () -> { };
        for (int step = 0; step < 3; step++) {
            phone.whileCreating = step == 0 ? recorder::cancel : nothing;
            phone.whileOpening = step == 1 ? recorder::cancel : nothing;
            phone.whilePreparing = step == 2 ? recorder::cancel : nothing;
            recorder.begin(true, phone.now);
            phone.settle();
            assertEquals("step " + step, 0, phone.started);
            assertNothingLeft();
        }
        assertHeard();
    }

    @Test public void aRecordingCancelledWhileCapturingLeavesNothing() {
        recorder.begin(true, phone.now);
        phone.settle();
        assertTrue(phone.open());
        recorder.cancel();
        assertFalse(recorder.active());
        phone.settle();
        assertNothingLeft();
        assertHeard("recording");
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
        phone.settle();
        assertHeard("recording");
        assertTrue("the new one is untouched", recorder.active());
        assertTrue(phone.open());
        assertFalse("the cancelled sound is gone", phone.files.get(0).exists());
        assertEquals("never two microphones", 1, phone.mostOpen);
        // Its old tail, long due, changes nothing either.
        phone.pass(5_000);
        phone.settle();
        assertTrue(phone.open());
        assertHeard("recording");
    }

    @Test public void anotherRecorderWaitsForACancelledSessionToLetGo() {
        assertTrue(recorder.released());
        startRecording();
        recorder.cancel();
        assertFalse(recorder.active());
        assertFalse("the worker has not closed it yet", recorder.released());
        phone.settle();
        assertTrue(recorder.released());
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
        assertHeard("failed");
        assertNothingLeft();
        assertFalse(recorder.active());
        assertTrue(recorder.released());
        phone.startFails = null;
        startRecording();
        assertHeard("failed", "recording");
    }

    @Test public void stopThrowingOnAVeryShortCaptureLeavesItReady() {
        phone.stopFails = true;
        startRecording();
        assertTrue(recorder.finishWithTail());
        phone.settle();
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertHeard("recording", "nothing");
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
        assertHeard("recording", "finished");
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
        assertHeard("recording");
        assertEquals(1, phone.released);
    }

    @Test public void theTailIsCountedFromStopWhateverTheWorkerIsDoing() {
        startRecording();
        recorder.finishWithTail();
        phone.pass(CloudRecorder.TAIL_MS); // the worker was busy all along
        phone.settle();
        assertFalse(phone.open());
        assertHeard("recording", "finished");
        assertTrue(audio.delete());
    }

    @Test public void stopBeforeTheMicrophoneIsOnNeverTurnsItOn() {
        recorder.begin(true, phone.now);
        recorder.finishWithTail();
        phone.settle();
        assertEquals(0, phone.started);
        assertHeard("nothing");
        assertNothingLeft();

        // Also when it was being prepared.
        heard.clear();
        phone.whilePreparing = recorder::finishWithTail;
        recorder.begin(true, phone.now);
        phone.settle();
        assertEquals(0, phone.started);
        assertHeard("nothing");
        assertNothingLeft();
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertHeard("nothing");
    }

    @Test public void stopOrCancelWhileTheMicrophoneIsBeingTurnedOnDiscardsWhatItHeard() {
        for (Runnable end : new Runnable[] {recorder::finishWithTail, recorder::cancel}) {
            heard.clear();
            int started = phone.started;
            phone.whileStarting = end;
            recorder.begin(true, phone.now);
            phone.settle();
            assertEquals(started + 1, phone.started);
            assertNothingLeft();
            assertTrue(recorder.released());
            assertFalse(heard.contains("recording"));
            assertFalse(heard.contains("finished"));
        }
    }

    @Test public void stopJustAfterTheMicrophoneCameOnKeepsTheTail() {
        recorder.begin(true, phone.now);
        phone.runWorker(); // on, but the main thread has not heard yet
        recorder.finishWithTail();
        phone.settle();
        assertTrue(phone.open());
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertHeard("recording", "finished");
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
        assertHeard("recording", "finished");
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
        assertHeard("recording");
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

    @Test public void anOldRecordingNeverFeedsTheNextOnesLevel() {
        phone.loudness = 0.9f;
        startRecording();
        recorder.level(); // asked, not yet read
        recorder.cancel();
        recorder.begin(true, phone.now);
        phone.settle(); // the old read, then the new microphone
        phone.loudness = 0.2f;
        assertEquals(0f, recorder.level(), 0f);
        phone.settle();
        assertEquals(0.2f, recorder.level(), 0f);
    }

}
