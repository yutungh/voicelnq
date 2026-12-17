package com.voiceflowkeyboard.ime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Dictate through the real service, with real touches on an attached keyboard and a
 * microphone the test moves by hand: capture starts on the touch, the tap keeps it, and
 * everything a dictation protects today still holds while the microphone opens and closes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w411dp-h891dp") // wide enough for the buttons' words
public class DictatePressServiceTest {
    private static final int PLAIN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    private static final int PASSWORD = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

    private static FakeMicrophone phone;

    private ServiceController<TestService> controller;
    private ActivityController<Activity> window;
    private TestService service;
    private int nextFieldId = 1;
    private boolean destroyed;

    public static class TestService extends VoiceFlowKeyboardService {
        BaseInputConnection connection;
        EditorInfo editor;
        /** For each haptic, whether the microphone was open. */
        final List<String> haptics = new ArrayList<>();

        @Override public InputConnection getCurrentInputConnection() { return connection; }
        @Override public EditorInfo getCurrentInputEditorInfo() { return editor; }
        @Override CloudRecorder createCloudRecorder(CloudRecorder.Listener listener) {
            return new CloudRecorder(phone, phone, listener);
        }
        @Override void haptic(View view) {
            haptics.add(phone.open() ? "open" : "closed");
        }
    }

    @Before public void setUp() {
        phone = new FakeMicrophone();
        phone.now = SystemClock.uptimeMillis();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        online();
        controller = Robolectric.buildService(TestService.class).create();
        service = controller.get();
        startField(PLAIN, 0);
        window = Robolectric.buildActivity(Activity.class).setup();
        // Attached, so a touch makes its own click, as on a phone.
        window.get().setContentView(service.onCreateInputView());
        startField(PLAIN, 0);
    }

    @After public void tearDown() {
        if (!destroyed) {
            controller.destroy();
        }
        phone.settle();
        assertFalse("the microphone is never left open", phone.open());
        assertTrue("never two at once", phone.mostOpen <= 1);
        window.pause().stop().destroy();
    }

    // ------------------------------------------------------------------ helpers

    private static void online() {
        ConnectivityManager connectivity = (ConnectivityManager)
                RuntimeEnvironment.getApplication().getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        shadowOf(connectivity).setNetworkCapabilities(connectivity.getActiveNetwork(), capabilities);
    }

    private static void offline() {
        ConnectivityManager connectivity = (ConnectivityManager)
                RuntimeEnvironment.getApplication().getSystemService(Context.CONNECTIVITY_SERVICE);
        shadowOf(connectivity).setNetworkCapabilities(connectivity.getActiveNetwork(),
                ShadowNetworkCapabilities.newInstance());
    }

    private void startField(int inputType, int imeOptions) {
        EditorInfo editor = new EditorInfo();
        editor.inputType = inputType;
        editor.imeOptions = imeOptions;
        editor.packageName = "com.example.chat";
        editor.fieldId = nextFieldId++;
        service.editor = editor;
        service.connection = new VoiceBarServiceTest.ExtractingConnection(new View(service));
        service.onStartInput(editor, false);
        service.onStartInputView(editor, false);
        idle();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** The microphone's worker and the keyboard, until both are done for now. */
    private static void settle() {
        phone.settle();
        idle();
        phone.settle();
    }

    private <T> T get(String name) {
        return ReflectionHelpers.getField(service, name);
    }

    private boolean is(String name) {
        return get(name);
    }

    private void call(String name) {
        ReflectionHelpers.callInstanceMethod(service, name);
        idle();
    }

    private View dictate() {
        return get("dictateButton");
    }

    private static void touch(View view, int action, float x, float y) {
        long at = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(at, at, action, x, y, 0);
        view.dispatchTouchEvent(event);
        event.recycle();
    }

    private static void down(View view) {
        touch(view, MotionEvent.ACTION_DOWN, 5, 5);
    }

    private static void up(View view) {
        touch(view, MotionEvent.ACTION_UP, 5, 5);
        idle();
    }

    private static void tap(View view) {
        down(view);
        up(view);
    }

    private void startRecording() {
        tap(dictate());
        settle();
        assertTrue(is("recording"));
        assertFalse(is("captureStarting"));
    }

    private void stop() {
        ((View) get("stopButton")).performClick();
        idle();
    }

    private void endOfTail() {
        settle();
        phone.pass(CloudRecorder.TAIL_MS);
        settle();
    }

    private String label() {
        return ((TextView) get("listeningLabel")).getText().toString();
    }

    private static View findStarting(View view, String prefix) {
        CharSequence description = view.getContentDescription();
        if (description != null && description.toString().startsWith(prefix)) return view;
        if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                View match = findStarting(((ViewGroup) view).getChildAt(i), prefix);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void assertNothingCaptured() {
        settle();
        assertFalse(phone.open());
        assertFalse("nothing is left on the phone", phone.files.stream().anyMatch(java.io.File::exists));
        assertFalse(is("recording"));
        assertFalse("nothing is sent", is("processing"));
        assertNull(get("press"));
    }

    /** A dictation whose speech model failed (there is no key), kept for Retry. */
    private Object failedDictation() {
        startRecording();
        stop();
        endOfTail();
        long until = System.currentTimeMillis() + 10_000;
        while (is("processing") && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            idle();
        }
        Object kept = get("pendingRetry");
        assertNotNull("kept for Retry", kept);
        return kept;
    }

    private java.io.File soundOf(Object capture) {
        return ReflectionHelpers.getField(capture, "audio");
    }

    private void withKey() {
        Prefs.saveApiKeys(service, "sk-test-not-real", "", "", "");
    }

    // ------------------------------------------------------------- press and tap

    @Test public void theMicrophoneOpensOnTheTouchAndTheTapKeepsIt() {
        settle();
        assertEquals("never before a press", 0, phone.opened);
        down(dictate());
        assertEquals("the button answers at once", "Starting", ((TextView) dictate()).getText().toString());
        phone.settle();
        assertTrue("capturing before the finger leaves", phone.open());
        assertEquals("Listening", ((TextView) dictate()).getText().toString());
        assertFalse("not a dictation yet", is("recording"));
        assertEquals("no haptic yet", Collections.emptyList(), service.haptics);
        up(dictate());
        assertTrue(is("recording"));
        assertFalse(is("captureStarting"));
        assertEquals("Listening", label());
        settle();
        assertEquals("one microphone for one tap", 1, phone.opened);
        assertEquals("one haptic", Collections.singletonList("open"), service.haptics);
        assertEquals("Dictate", ((TextView) dictate()).getText().toString());
    }

    @Test public void aFastTapSaysStartingUntilTheMicrophoneRuns() {
        tap(dictate());
        assertTrue("a recording already, so nothing else can start", is("recording"));
        assertTrue(is("captureStarting"));
        assertEquals("Starting", label());
        assertEquals(Collections.emptyList(), service.haptics);
        settle();
        assertEquals("Listening", label());
        assertEquals(1, phone.opened);
        assertEquals(Collections.singletonList("open"), service.haptics);
    }

    @Test public void everyDictateControlStartsOnTheTouch() {
        call("toggleStyleSheet");
        View inSheet = findStarting(get("voiceStyleOverlay"), "Dictate with ");
        assertNotNull(inSheet);
        int opened = 0;
        for (View control : Arrays.asList(inSheet, get("micButton"), dictate())) {
            assertFalse("a click sound would be recorded", control.isSoundEffectsEnabled());
            down(control);
            phone.settle();
            assertEquals(++opened, phone.opened);
            up(control);
            settle();
            assertTrue(is("recording"));
            assertEquals(opened, phone.opened);
            assertEquals(View.GONE, ((View) get("voiceStyleOverlay")).getVisibility());
            call("cancelRecording");
            assertNothingCaptured();
        }
        assertFalse(((View) get("stopButton")).isSoundEffectsEnabled());
    }

    @Test public void aClickWithoutATouchStartsOne() {
        dictate().performClick();
        idle();
        assertTrue(is("recording"));
        settle();
        assertEquals(1, phone.opened);
        assertEquals("Listening", label());
        assertEquals(Collections.singletonList("open"), service.haptics);
    }

    @Test public void aClickThatIsNotTheFingersOwnIsNotUndoneByTheFingerLeaving() {
        View button = dictate();
        down(button);
        button.performClick();
        settle();
        assertTrue(is("recording"));
        up(button);
        settle();
        assertTrue(is("recording"));
        assertFalse("the finger leaving is not Stop", is("captureStopping"));
        assertEquals(1, phone.opened);
    }

    @Test public void draggingOffDiscardsIt() {
        down(dictate());
        phone.settle();
        touch(dictate(), MotionEvent.ACTION_MOVE, 6, 6);
        assertTrue("a small move is still a press", phone.open());
        touch(dictate(), MotionEvent.ACTION_MOVE, 5, -500);
        touch(dictate(), MotionEvent.ACTION_UP, 5, -500);
        idle();
        assertNothingCaptured();
        assertEquals("Dictate", ((TextView) dictate()).getText().toString());
        assertEquals(Collections.emptyList(), service.haptics);
    }

    @Test public void aGestureTakenAwayDiscardsItEvenBeforeTheMicrophoneOpened() {
        down(dictate());
        touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
        assertNothingCaptured();
        assertEquals(0, phone.opened);
        // And the next one is an ordinary dictation.
        startRecording();
        assertEquals(1, phone.opened);
    }

    @Test public void aReleaseThatNeverBecomesAClickDiscardsIt() {
        dictate().setOnClickListener(null);
        down(dictate());
        phone.settle();
        up(dictate());
        assertNothingCaptured();
    }

    @Test public void aQuickSecondTapDoesNotStartTwice() {
        tap(dictate());
        tap(dictate());
        settle();
        // As today: the second tap, if it reaches a button at all, is Stop. Here that is
        // before the microphone was on, so it stays off.
        assertEquals(0, phone.started);
        assertNothingCaptured();
        // And once it is on, the second one stops it: never a second recording.
        startRecording();
        tap(dictate());
        endOfTail();
        assertEquals(1, phone.started);
        assertFalse(is("recording"));
    }

    // ------------------------------------------------------------ what it protects

    @Test public void aCancelledPressKeepsAnEarlierFailedDictation() {
        Object kept = failedDictation();
        down(dictate());
        phone.settle();
        touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
        settle();
        assertSame(kept, get("pendingRetry"));
        assertTrue(soundOf(kept).exists());
        // A microphone that will not start keeps it too, a tap included.
        phone.startFails = new IOException("busy");
        tap(dictate());
        settle();
        assertFalse(is("recording"));
        assertSame(kept, get("pendingRetry"));
        assertTrue(soundOf(kept).exists());
        // A new dictation replaces it, as today.
        phone.startFails = null;
        startRecording();
        assertSame("not before there is something to replace it", kept, get("pendingRetry"));
        stop();
        endOfTail();
        assertNotSame(kept, get("pendingRetry"));
        assertFalse(soundOf(kept).exists());
    }

    @Test public void aRecordingWithoutSoundKeepsAnEarlierFailedDictation() {
        Object kept = failedDictation();
        phone.emptyStopFails = true;
        // Stopped while it says Starting, then the keyboard goes.
        tap(dictate());
        assertTrue(is("captureStarting"));
        stop();
        service.onWindowHidden();
        settle();
        assertFalse(is("recording"));
        assertSame(kept, get("pendingRetry"));
        assertTrue(soundOf(kept).exists());
        // Stopped as the microphone comes on, the same.
        tap(dictate());
        phone.runWorker();
        stop();
        service.onWindowHidden();
        settle();
        assertSame(kept, get("pendingRetry"));
        // Stopped with nothing usable.
        phone.stopFails = true;
        startRecording();
        stop();
        endOfTail();
        assertSame(kept, get("pendingRetry"));
        // Cancelled.
        startRecording();
        call("cancelRecording");
        settle();
        assertSame(kept, get("pendingRetry"));
        assertTrue(soundOf(kept).exists());
    }

    @Test public void retryWhileAFingerIsOnDictateClosesItsMicrophone() {
        failedDictation();
        down(dictate());
        phone.settle();
        assertTrue(phone.open());
        ReflectionHelpers.callInstanceMethod(service, "retryPendingCapture"); // another finger
        assertTrue(is("processing"));
        assertNull(get("press"));
        phone.settle();
        assertFalse("closed as the retry began", phone.open());
        up(dictate());
        long until = System.currentTimeMillis() + 10_000;
        while (is("processing") && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            idle();
        }
        settle();
        assertFalse("and it stays closed after the retry", phone.open());
        assertFalse(is("recording"));
        assertNotNull("the retry failed, and is kept", get("pendingRetry"));
    }

    @Test public void whateverTakesDictateAwayEndsThePress() {
        String[] taking = {"startProcessing", "disable", "history", "rebuild"};
        for (String how : taking) {
            View button = dictate();
            down(button);
            phone.settle();
            assertTrue(how, phone.open());
            switch (how) {
                case "startProcessing":
                    ReflectionHelpers.callInstanceMethod(service, "setKeyboardLocked", ClassParameter.from(boolean.class, true));
                    break;
                case "disable":
                    ReflectionHelpers.callInstanceMethod(service, "setMicVisual",
                            ClassParameter.from(boolean.class, false), ClassParameter.from(boolean.class, false));
                    break;
                case "history":
                    call("showHistoryPanel");
                    break;
                default:
                    window.get().setContentView(service.onCreateInputView());
            }
            phone.settle();
            assertFalse(how, phone.open());
            ReflectionHelpers.callInstanceMethod(service, "setKeyboardLocked", ClassParameter.from(boolean.class, false));
            ReflectionHelpers.callInstanceMethod(service, "setMicVisual",
                    ClassParameter.from(boolean.class, false), ClassParameter.from(boolean.class, true));
            up(button);
            assertNothingCaptured();
            if (is("historyMode")) {
                call("hideHistoryPanel");
            }
        }
    }

    @Test public void aPressHeldFarTooLongClosesItself() {
        down(dictate());
        phone.settle();
        phone.pass(CloudRecorder.PRESS_LIMIT_MS);
        settle();
        assertFalse(phone.open());
        assertEquals("Tap Dictate, then speak", get("barMessage"));
        up(dictate());
        assertNothingCaptured();
        startRecording();
    }

    @Test public void theOtherVoiceModesStayThemselvesWhileTheMicrophoneOpens() {
        withKey();
        service.connection.commitText("Sea you their", 1);
        String[][] modes = {
                {"toggleTranslationCapture", "translationCapture", "translation"},
                {"toggleCreationCapture", "creationCapture", "creation"},
                {"toggleInstructionCapture", "instructionCapture", "instruction"},
        };
        for (String[] mode : modes) {
            call(mode[0]);
            assertTrue(is("captureStarting"));
            assertTrue(mode[1] + " before the microphone runs", is(mode[1]));
            settle();
            assertTrue(mode[1] + " while it runs", is(mode[1]));
            // Its own control is Stop; what it was is fixed then.
            call(mode[0]);
            Object stopped = get("stoppingCapture");
            assertNotNull(stopped);
            assertTrue(mode[2], ReflectionHelpers.getField(stopped, mode[2]));
            call("cancelRecording");
            assertFalse(is(mode[1]));
            assertNothingCaptured();

            // A failed start leaves no mode behind for the next dictation.
            phone.startFails = new IOException("busy");
            call(mode[0]);
            settle();
            assertFalse(is(mode[1]));
            assertFalse(is("recording"));
            phone.startFails = null;
        }
        startRecording();
        stop();
        Object plain = get("stoppingCapture");
        for (String[] mode : modes) {
            assertFalse(ReflectionHelpers.getField(plain, mode[2]));
        }
        call("cancelRecording");
    }

    @Test public void aMicrophoneThatWillNotStartReturnsToReadyAndSaysSoOnce() {
        phone.startFails = new IOException("busy");
        down(dictate());
        phone.settle();
        assertEquals("Recording failed: busy", get("barMessage"));
        up(dictate());
        assertNothingCaptured();
        assertEquals("the click does not try again", 1, phone.opened);
        phone.startFails = null;
        startRecording();
        assertEquals("Listening", label());
    }

    @Test public void aVeryShortCaptureReturnsToReady() {
        phone.stopFails = true;
        startRecording();
        stop();
        endOfTail();
        assertNothingCaptured();
        assertEquals("No audio captured.", get("barMessage"));
        assertFalse(is("capturePanel"));
        phone.stopFails = false;
        startRecording();
    }

    @Test public void anotherFieldOrNoKeyboardEndsThePress() {
        down(dictate());
        phone.settle();
        startField(PLAIN, 0);
        assertNothingCaptured();
        up(dictate());
        assertNothingCaptured();
        assertEquals("the finger leaving starts nothing in the new field", 1, phone.opened);

        down(dictate());
        phone.settle();
        service.onFinishInput();
        assertNothingCaptured();
        startField(PLAIN, 0);
        up(dictate());
        assertNothingCaptured();

        down(dictate());
        phone.settle();
        service.onWindowHidden();
        assertNothingCaptured();
        up(dictate());
        assertNothingCaptured();
        assertEquals(3, phone.opened);

        // Even where a recording may go on out of sight: this is not one yet.
        Prefs.setCancelRecordingWhenHidden(service, false);
        down(dictate());
        phone.settle();
        service.onWindowHidden();
        assertNothingCaptured();
        up(dictate());
        assertNothingCaptured();
    }

    @Test public void aClickAlreadyOnItsWayDiesWithItsField() {
        down(dictate());
        phone.settle();
        touch(dictate(), MotionEvent.ACTION_UP, 5, 5); // its click is posted, not yet run
        startField(PLAIN, 0);
        assertNothingCaptured();
        assertEquals(1, phone.opened);
        // A click of its own still starts one, at once.
        dictate().performClick();
        idle();
        assertTrue(is("recording"));
    }

    @Test public void aPressThatCapturesNothingDiesWithItsFieldToo() {
        offline();
        down(dictate());
        startField(PLAIN, 0);
        online();
        up(dictate());
        assertNothingCaptured();
        assertEquals(0, phone.opened);
        assertEquals("", get("barMessage"));
    }

    @Test public void theTapUsesTheRouteItsPressFound() {
        offline();
        down(dictate());
        online(); // the route is not worked out again for the click
        up(dictate());
        settle();
        assertEquals(0, phone.opened);
        assertEquals("No connection. Connect once to download offline model.", get("barMessage"));
        // Unless the style is another one by then.
        offline();
        down(dictate());
        online();
        ((StyleChoice) get("choice")).pick(Prefs.PRESET_BUSINESS, Prefs.EXPRESSION_NATURAL);
        up(dictate());
        settle();
        assertTrue(is("recording"));
        assertEquals(Prefs.PRESET_BUSINESS, ((StyleChoice) get("choice")).preset);
    }

    @Test public void anotherFieldWhileTheMicrophoneOpensCancelsTheRecording() {
        tap(dictate());
        assertTrue(is("captureStarting"));
        startField(PLAIN, 0);
        assertNothingCaptured();
        assertEquals(0, phone.opened);
    }

    @Test public void aPasswordFieldNeverOpensTheMicrophone() {
        startField(PASSWORD, 0);
        tap(dictate());
        assertNothingCaptured();
        assertEquals(0, phone.opened);
    }

    @Test public void aFieldWithoutHistoryIsRememberedAsOneThroughStartAndTail() {
        Prefs.setCancelRecordingWhenHidden(service, false);
        startField(PLAIN, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        startRecording();
        assertFalse(is("recordingMayRemember"));
        stop();
        assertFalse(ReflectionHelpers.getField(get("stoppingCapture"), "remember"));
        call("cancelRecording");
        settle();

        // Moving through one during the tail forbids it too.
        startField(PLAIN, 0);
        startRecording();
        stop();
        assertTrue(ReflectionHelpers.getField(get("stoppingCapture"), "remember"));
        startField(PLAIN, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        assertFalse(is("recordingMayRemember"));
        call("cancelRecording");
    }

    @Test public void offlineNeverOpensTheCloudRecorder() {
        offline();
        tap(dictate());
        settle();
        assertEquals(0, phone.opened);
    }

    @Test public void theOfflineRecorderWaitsForACancelledPressToLetGo() {
        down(dictate());
        phone.settle();
        touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
        assertTrue("the worker has not closed it yet", phone.open());
        ReflectionHelpers.setField(service, "translationCapture", true);
        ReflectionHelpers.setField(service, "translationTargetLanguage", "French");
        long before = SystemClock.elapsedRealtime();
        startOffline();
        assertEquals("the keyboard never waits", before, SystemClock.elapsedRealtime());
        assertFalse(is("recording"));
        assertEquals("Starting", get("barMessage"));
        // As the menu's Translate does when nothing is recording yet.
        ReflectionHelpers.setField(service, "translationCapture", false);
        ReflectionHelpers.setField(service, "translationTargetLanguage", "");
        settle();
        assertFalse(phone.open());
        assertTrue(is("recording"));
        assertTrue(is("offlineRecordingSession"));
        assertTrue("still a translation", is("translationCapture"));
        assertEquals("French", get("translationTargetLanguage"));
        assertEquals("", get("barMessage"));
        call("cancelRecording");
    }

    @Test public void theOfflineRecorderStartsAtOnceWhenTheMicrophoneIsFree() {
        startOffline();
        assertTrue(is("recording"));
        assertTrue(is("offlineRecordingSession"));
        call("cancelRecording");
    }

    @Test public void anOfflineStartThatWaitedIsDroppedWhenItIsNoLongerWanted() {
        Runnable[] meanwhile = {
                () -> startField(PLAIN, 0),
                () -> service.onWindowHidden(),
                () -> ReflectionHelpers.callInstanceMethod(service, "setKeyboardLocked", ClassParameter.from(boolean.class, true)),
                () -> {
                    down(dictate());
                    touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
                },
        };
        for (Runnable other : meanwhile) {
            down(dictate());
            phone.settle();
            touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
            startOffline();
            other.run();
            assertNothingCaptured();
            assertEquals("", get("barMessage"));
            ReflectionHelpers.callInstanceMethod(service, "setKeyboardLocked", ClassParameter.from(boolean.class, false));
        }
    }

    private void startOffline() {
        ReflectionHelpers.callInstanceMethod(service, "startOfflineRecording",
                ClassParameter.from(String.class, Prefs.PROVIDER_OFFLINE_VOSK));
    }

    // ---------------------------------------------------------------- stop and tail

    @Test public void stopFixesTheChoiceAndKeepsListeningForAMoment() {
        startRecording();
        String style = ReflectionHelpers.getField(get("choice"), "preset");
        stop();
        settle();
        assertTrue("shown as listening, because it is", is("recording"));
        assertTrue(phone.open());
        assertFalse(((View) get("stopButton")).isEnabled());
        ReflectionHelpers.callInstanceMethod(service, "pickStyle",
                ClassParameter.from(String.class, Prefs.PRESET_FUN_PIRATE),
                ClassParameter.from(View.class, dictate()));
        assertEquals(style, ReflectionHelpers.getField(get("choice"), "preset"));
        assertEquals("the stop haptic waits", 1, service.haptics.size());
        // Stop again, from anywhere: nothing more.
        Object stopped = get("stoppingCapture");
        call("stopCurrentCapture");
        assertSame(stopped, get("stoppingCapture"));
        phone.pass(CloudRecorder.TAIL_MS - 1);
        settle();
        assertTrue(phone.open());
        phone.pass(1);
        settle();
        assertFalse(is("recording"));
        assertEquals("after the microphone let go", Arrays.asList("open", "closed"), service.haptics);
        assertEquals(1, phone.released);
    }

    @Test public void cancelInTheTailSendsNothing() {
        startRecording();
        stop();
        settle();
        call("cancelRecording");
        assertNothingCaptured();
        phone.pass(5_000);
        assertNothingCaptured();
        assertNull(get("stoppingCapture"));
        startRecording();
        assertTrue("Stop works again", ((View) get("stopButton")).isEnabled());
    }

    @Test public void aTapOnCancelAsTheTailEndsSendsNothing() {
        startRecording();
        stop();
        settle();
        View cancel = get("cancelRecordingButton");
        down(cancel);
        phone.pass(CloudRecorder.TAIL_MS);
        settle(); // the recording is finished before the finger leaves
        assertFalse(phone.open());
        assertFalse("nothing is sent while it is there", is("processing"));
        up(cancel);
        assertNothingCaptured();
        assertNull(get("pendingRetry"));
        assertEquals("Recording canceled.", get("barMessage"));

        // The finish posted between the release and its click.
        startRecording();
        stop();
        settle();
        down(cancel);
        touch(cancel, MotionEvent.ACTION_UP, 5, 5);
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        assertFalse(is("processing"));
        idle();
        assertNothingCaptured();
        startRecording();
    }

    @Test public void slidingOffCancelKeepsTheDictation() {
        for (int action : new int[] {MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL}) {
            startRecording();
            stop();
            settle();
            View cancel = get("cancelRecordingButton");
            down(cancel);
            phone.pass(CloudRecorder.TAIL_MS);
            settle();
            assertFalse(is("processing"));
            touch(cancel, action, 5, -500);
            assertTrue("it goes on", is("processing"));
            touch(cancel, MotionEvent.ACTION_UP, 5, -500);
            long until = System.currentTimeMillis() + 10_000;
            while (is("processing") && System.currentTimeMillis() < until) {
                SystemClock.sleep(20);
                idle();
            }
            assertNotNull("sent, and kept when that failed", get("pendingRetry"));
            call("discardPendingRetry");
        }
    }

    @Test public void hidingTheKeyboardUnderAFingerOnCancelSettlesIt() {
        // Half a tap does not count.
        startRecording();
        stop();
        settle();
        down(get("cancelRecordingButton"));
        phone.pass(CloudRecorder.TAIL_MS);
        settle();
        service.onWindowHidden();
        assertTrue(is("processing") || get("pendingRetry") != null);
        long until = System.currentTimeMillis() + 10_000;
        while (is("processing") && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            idle();
        }
        call("discardPendingRetry");
        // A whole one does, its click not yet run.
        startRecording();
        stop();
        settle();
        down(get("cancelRecordingButton"));
        phone.pass(CloudRecorder.TAIL_MS);
        phone.settle();
        touch(get("cancelRecordingButton"), MotionEvent.ACTION_UP, 5, 5);
        service.onWindowHidden();
        assertNothingCaptured();
        assertNull(get("pendingRetry"));
    }

    @Test public void stopBeforeTheMicrophoneRunsNeverTurnsItOn() {
        tap(dictate());
        stop();
        settle();
        assertNothingCaptured();
        assertEquals(0, phone.started);
        assertEquals("No audio captured.", get("barMessage"));
    }

    @Test public void theTailDoesNotWaitForTheKeyboard() {
        startRecording();
        stop(); // the bar and the panel are drawn again in here
        phone.pass(CloudRecorder.TAIL_MS);
        phone.runWorker();
        assertFalse(phone.open());
        settle();
    }

    @Test public void aBarWithoutStopNeverLeavesTheMicrophoneOn() {
        startRecording();
        ReflectionHelpers.callInstanceMethod(service, "finishProcessingState", ClassParameter.from(String.class, "Ready"));
        assertNothingCaptured();
    }

    @Test public void hidingTheKeyboardInTheTailClosesTheMicrophoneAndKeepsTheDictation() {
        startRecording();
        stop();
        settle();
        service.onWindowHidden();
        phone.settle();
        assertFalse("closed without waiting out the tail", phone.open());
        assertTrue("what was said goes on", is("processing") || get("pendingRetry") != null);
    }

    @Test public void aLongRecordingGoesOnUntilStop() {
        startRecording();
        phone.pass(15 * 60_000L);
        settle();
        assertTrue(is("recording"));
        assertTrue(phone.open());
        assertEquals(1, phone.opened);
    }

    @Test public void destroyingTheKeyboardReleasesTheMicrophone() {
        startRecording();
        destroyed = true;
        controller.destroy();
        phone.settle();
        assertFalse(phone.open());
        assertTrue(phone.ended);
        assertFalse(phone.files.get(0).exists());
    }

    // ------------------------------------------------------------------- the counts

    @Test public void pressesAreCountedAsTotals() {
        SyncStore.updateEvidence(service, SelfUpdater.installedVersionCode(service), e -> {
            Arrays.fill(e.captureDelays, 0);
            e.captureCancels = e.captureFailures = e.captureFirstStarts = e.captureAfterRelease = 0;
        });
        down(dictate());
        touch(dictate(), MotionEvent.ACTION_CANCEL, 5, 5);
        startRecording();
        call("cancelRecording");
        settle();
        startRecording();
        call("cancelRecording");
        dictate().performClick(); // no touch: no delay to count
        settle();
        call("cancelRecording");
        phone.startFails = new IOException("busy");
        tap(dictate());
        settle();
        UpdateEvidence evidence = evidence();
        long until = System.currentTimeMillis() + 10_000;
        while (evidence.captureFailures == 0 && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            evidence = evidence();
        }
        assertEquals(2, evidence.captureCount());
        assertEquals(1, evidence.captureFirstStarts);
        assertEquals(1, evidence.captureCancels);
        assertEquals(1, evidence.captureFailures);
    }

    private UpdateEvidence evidence() {
        return SyncStore.evidence(service, SelfUpdater.installedVersionCode(service), System.currentTimeMillis());
    }
}
