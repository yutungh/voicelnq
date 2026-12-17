package com.voiceflowkeyboard.ime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Activity;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.InputDevice;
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
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

/**
 * Dictate through the real service, with touches sent to the laid-out keyboard as a window
 * sends them, and a microphone the test moves by hand: the recording starts on the touch,
 * sliding off cancels it, and everything a dictation protects today still holds.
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
    private View root;
    /** The fingers on the keyboard, by pointer id, in its coordinates. */
    private final Map<Integer, float[]> fingers = new TreeMap<>();
    private long touchedAt;
    private boolean destroyed;

    public static class TestService extends VoiceFlowKeyboardService {
        BaseInputConnection connection;
        EditorInfo editor;
        /** Who transcribed the last offline recording. */
        volatile String offlineProvider;
        /** For each haptic, whether the microphone was open. */
        final List<String> haptics = new ArrayList<>();

        @Override public InputConnection getCurrentInputConnection() { return connection; }
        @Override public EditorInfo getCurrentInputEditorInfo() { return editor; }
        @Override CloudRecorder createCloudRecorder(CloudRecorder.Listener listener) {
            return new CloudRecorder(phone, phone, listener);
        }
        @Override String transcribeOfflinePcm(String provider, java.io.File pcm) {
            offlineProvider = provider;
            return "Hello there";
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
        rebuild();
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

    private void rebuild() {
        root = service.onCreateInputView();
        window.get().setContentView(root);
        layOut();
    }

    /** What is on screen now is where the next finger finds it. */
    private void layOut() {
        idle();
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        root.layout(0, 0, root.getMeasuredWidth(), root.getMeasuredHeight());
    }

    private float[] centreOf(View view) {
        assertTrue("it can be touched", view.isShown() && view.getWidth() > 0);
        int[] at = new int[2];
        int[] from = new int[2];
        view.getLocationInWindow(at);
        root.getLocationInWindow(from);
        return new float[] {at[0] - from[0] + view.getWidth() / 2f, at[1] - from[1] + view.getHeight() / 2f};
    }

    /** One event of the whole gesture, {@code id} being the finger that came or went. */
    private void send(int action, int id) {
        send(action, id, 0);
    }

    private void send(int action, int id, int flags) {
        MotionEvent.PointerProperties[] ids = new MotionEvent.PointerProperties[fingers.size()];
        MotionEvent.PointerCoords[] places = new MotionEvent.PointerCoords[fingers.size()];
        int index = 0;
        int n = 0;
        for (Map.Entry<Integer, float[]> finger : fingers.entrySet()) {
            if (finger.getKey() == id) index = n;
            ids[n] = new MotionEvent.PointerProperties();
            ids[n].id = finger.getKey();
            ids[n].toolType = MotionEvent.TOOL_TYPE_FINGER;
            places[n] = new MotionEvent.PointerCoords();
            places[n].x = finger.getValue()[0];
            places[n].y = finger.getValue()[1];
            places[n++].pressure = 1;
        }
        boolean one = fingers.size() == 1;
        int masked = action == MotionEvent.ACTION_DOWN && !one ? MotionEvent.ACTION_POINTER_DOWN
                : action == MotionEvent.ACTION_UP && !one ? MotionEvent.ACTION_POINTER_UP : action;
        if (action == MotionEvent.ACTION_DOWN && one) touchedAt = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(touchedAt, SystemClock.uptimeMillis(),
                masked | index << MotionEvent.ACTION_POINTER_INDEX_SHIFT, n, ids, places,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags);
        root.dispatchTouchEvent(event);
        event.recycle();
    }

    private static MotionEvent flagged(MotionEvent event) {
        MotionEvent.PointerProperties id = new MotionEvent.PointerProperties();
        MotionEvent.PointerCoords place = new MotionEvent.PointerCoords();
        event.getPointerProperties(0, id);
        event.getPointerCoords(0, place);
        return MotionEvent.obtain(event.getDownTime(), event.getEventTime(), event.getAction(), 1,
                new MotionEvent.PointerProperties[] {id}, new MotionEvent.PointerCoords[] {place},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.FLAG_CANCELED);
    }

    private void down(int id, View view) {
        fingers.put(id, centreOf(view));
        send(MotionEvent.ACTION_DOWN, id);
    }

    private void down(View view) {
        down(0, view);
    }

    private void move(int id, float dx, float dy) {
        float[] at = fingers.get(id);
        fingers.put(id, new float[] {at[0] + dx, at[1] + dy});
        send(MotionEvent.ACTION_MOVE, id);
    }

    private void up(int id) {
        send(MotionEvent.ACTION_UP, id);
        fingers.remove(id);
        layOut();
    }

    private void up() {
        up(0);
    }

    private void takeAway() {
        send(MotionEvent.ACTION_CANCEL, 0);
        fingers.clear();
        layOut();
    }

    private void tap(View view) {
        down(view);
        up();
    }

    /** The microphone is on, or about to be, and the bar says so and offers Stop. */
    private void assertStopVisible() {
        assertTrue(is("recording"));
        assertTrue(((View) get("stopButton")).isShown());
        assertTrue(((View) get("cancelRecordingButton")).isShown());
    }

    private void startRecording() {
        tap(dictate());
        settle();
        assertTrue(is("recording"));
        assertFalse(is("captureStarting"));
        layOut();
    }

    private void stop() {
        tap(get("stopButton"));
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
        assertNull(get("speechCancel"));
        layOut();
    }

    /** A dictation whose speech model failed (there is no key), kept for Retry. */
    private Object failedDictation() {
        startRecording();
        stop();
        endOfTail();
        untilReady();
        Object kept = get("pendingRetry");
        assertNotNull("kept for Retry", kept);
        return kept;
    }

    private void untilReady() {
        long until = System.currentTimeMillis() + 10_000;
        while (is("processing") && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            idle();
        }
        assertFalse(is("processing"));
        layOut();
    }

    /** Keeps the keyboard's own worker from going on until the latch opens. */
    private CountDownLatch holdWorker() {
        CountDownLatch latch = new CountDownLatch(1);
        ((ExecutorService) get("executor")).execute(() -> {
            try {
                latch.await();
            } catch (InterruptedException ignored) {
                // The keyboard is going away.
            }
        });
        return latch;
    }

    private String style() {
        return ((StyleChoice) get("choice")).preset;
    }

    /** The bar's small microphone, as it is while suggestions show. */
    private View micInStrip() {
        call("clearBarMessage");
        call("showChipStrip");
        call("renderBar");
        layOut();
        return get("micButton");
    }

    private View dictateInSheet() {
        call("toggleStyleSheet");
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
        layOut();
        return findStarting(get("voiceStyleOverlay"), "Dictate with ");
    }

    private java.io.File soundOf(Object capture) {
        return ReflectionHelpers.getField(capture, "audio");
    }

    private void withKey() {
        Prefs.saveApiKeys(service, "sk-test-not-real", "", "", "");
    }

    // ------------------------------------------------------------------- the touch

    @Test public void theTouchStartsARecordingAndTheTapIsOnlyItsEnd() {
        settle();
        assertEquals("never before a touch", 0, phone.opened);
        down(dictate());
        assertStopVisible();
        assertEquals("Starting", label());
        assertEquals("no haptic before the microphone is on", Collections.emptyList(), service.haptics);
        settle();
        assertTrue("capturing before the finger leaves", phone.open());
        assertEquals("Listening", label());
        up();
        settle();
        assertStopVisible();
        assertFalse("no click follows", is("captureStopping"));
        assertEquals(1, phone.opened);
        assertEquals("one haptic", Collections.singletonList("open"), service.haptics);
    }

    @Test public void everyDictateControlStartsOnTheTouchAndSlidingOffCancelsIt() {
        for (int control = 0; control < 3; control++) {
            for (boolean onMove : new boolean[] {true, false}) {
                // A tap.
                View button = control == 0 ? dictate() : control == 1 ? micInStrip() : dictateInSheet();
                assertFalse("a click sound would be recorded", button.isSoundEffectsEnabled());
                int opened = phone.opened;
                down(button);
                phone.settle();
                assertEquals(opened + 1, phone.opened);
                up();
                assertStopVisible();
                assertFalse(is("captureStopping"));
                call("cancelRecording");
                assertNothingCaptured();

                // Sliding off it, seen as it moves or only as the finger lifts.
                button = control == 0 ? dictate() : control == 1 ? micInStrip() : dictateInSheet();
                down(button);
                settle();
                layOut();
                move(0, 6, 6);
                assertTrue("a small move is still a tap", is("recording"));
                if (onMove) {
                    move(0, 0, -400);
                    assertFalse(is("recording"));
                    move(0, 0, 400);
                } else {
                    fingers.put(0, new float[] {fingers.get(0)[0], -400});
                }
                up();
                assertNothingCaptured();
                assertEquals("Recording canceled.", get("barMessage"));
                call("hideChipStrip");
            }
        }
        assertFalse(((View) get("stopButton")).isSoundEffectsEnabled());
    }

    @Test public void theStyleSheetClosesUnderTheFinger() {
        ViewGroup sheet = get("voiceStyleOverlay");
        down(dictateInSheet());
        assertEquals("out of the way of Stop at once", View.GONE, sheet.getVisibility());
        assertTrue("but not taken apart during its own touch", sheet.getChildCount() > 0);
        layOut();
        assertEquals(0, sheet.getChildCount());
        assertStopVisible();
        settle();
        assertTrue("its button leaving is not the finger leaving", phone.open());
        move(0, 3, 3);
        up();
        settle();
        assertStopVisible();
        assertEquals(1, phone.opened);
    }

    @Test public void aSwipeThatStartsOnDictateNeverChangesTheStyle() {
        String style = style();
        // Along the button, far enough for a swipe.
        View button = dictate();
        float reach = button.getWidth() / 2f - 2;
        down(button);
        settle();
        move(0, -reach, 0);
        move(0, 2 * reach, 0);
        up();
        assertTrue(is("recording"));
        assertEquals(style, style());
        // A new gesture swipes as today.
        down(get("waveform"));
        move(0, -200, 0);
        up();
        assertNotEquals(style, style());
        call("cancelRecording");
        settle();
        layOut();
        // And off it.
        style = style();
        down(dictate());
        settle();
        move(0, -500, 0);
        up();
        assertNothingCaptured();
        assertEquals(style, style());
    }

    @Test public void aGestureTakenAwayCancelsItEvenBeforeTheMicrophoneIsOn() {
        down(dictate());
        takeAway();
        assertNothingCaptured();
        assertEquals(0, phone.started);
        startRecording();
        assertEquals(1, phone.started);
        // Once the finger has left, nothing on the keyboard is that gesture any more.
        down(get("waveform"));
        takeAway();
        assertTrue(is("recording"));
    }

    @Test public void aKeyboardRebuiltUnderTheFingerCancelsIt() {
        down(dictate());
        settle();
        rebuild();
        assertNothingCaptured();
        fingers.clear();
        // After the finger has left, the recording lives through it, as today.
        startRecording();
        rebuild();
        assertTrue(is("recording"));
        assertTrue(phone.open());
    }

    @Test public void aSecondFingerOnStopKeepsTheDictation() {
        down(0, dictate());
        settle();
        layOut();
        down(1, get("stopButton"));
        up(1);
        assertTrue(is("captureStopping"));
        move(0, 0, -400);
        endOfTail();
        assertFalse(phone.open());
        assertTrue("sliding off after Stop takes nothing back", is("processing") || get("pendingRetry") != null);
        up(0);
        untilReady();
        assertNotNull("sent, and kept when that failed", get("pendingRetry"));
    }

    @Test public void anotherDictateUnderASecondFingerNeitherStartsNorStops() {
        View mic = micInStrip();
        down(0, mic);
        for (View other : new View[] {dictate(), mic}) {
            assertFalse("out of reach from the first touch on", other.isShown());
            MotionEvent late = MotionEvent.obtain(touchedAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 5, 5, 0);
            other.dispatchTouchEvent(late); // one already on its way to it
            late.recycle();
            other.performClick();
        }
        settle();
        layOut();
        down(1, get("waveform"));
        up(1);
        assertStopVisible();
        up(0);
        settle();
        assertFalse(is("captureStopping"));
        assertTrue(phone.open());
        assertEquals(1, phone.opened);
    }

    @Test public void retryAndDictateNeverRunTogether() {
        Object kept = failedDictation();
        call("clearBarMessage");
        call("showIdleChips");
        call("renderBar");
        layOut();
        View retry = findStarting(get("chipStrip"), "Retry the dictation");
        // Retry touched first, Dictate while it is held: Retry's click comes second.
        down(0, retry);
        down(1, get("micButton"));
        settle();
        assertStopVisible();
        up(0);
        assertFalse(is("processing"));
        assertSame(kept, get("pendingRetry"));
        up(1);
        assertTrue(is("recording"));
        call("cancelRecording");
        settle();
        call("clearBarMessage");
        call("showIdleChips");
        layOut();
        // Retry tapped whole: Dictate is gone until it ends.
        CountDownLatch worker = holdWorker();
        tap(findStarting(get("chipStrip"), "Retry the dictation"));
        assertTrue(is("processing"));
        assertFalse(((View) get("micButton")).isShown());
        ((View) get("micButton")).performClick();
        assertFalse(is("recording"));
        worker.countDown();
        untilReady();
    }

    @Test public void anotherFieldUnderTheFingerCancelsItAndTheFingerLeavingDoesNothing() {
        for (boolean restarting : new boolean[] {false, true}) {
            int opened = phone.opened;
            down(dictate());
            settle();
            if (restarting) {
                service.onStartInput(service.editor, true);
                service.onStartInputView(service.editor, true);
            } else {
                startField(PLAIN, 0);
            }
            assertNothingCaptured();
            up();
            assertNothingCaptured();
            assertEquals("nothing starts in the new field", opened + 1, phone.opened);
        }
        down(dictate());
        settle();
        service.onWindowHidden();
        assertNothingCaptured();
        takeAway();

        // Where a recording may go on out of sight, the same finger's recording may too.
        Prefs.setCancelRecordingWhenHidden(service, false);
        startField(PLAIN, 0);
        layOut();
        down(dictate());
        settle();
        startField(PLAIN, 0);
        assertTrue(is("recording"));
        up();
        settle();
        assertTrue(phone.open());
    }

    @Test public void anAccessibilityClickStartsOneAndNeverStopsOne() {
        dictate().performClick();
        settle();
        assertStopVisible();
        assertEquals(1, phone.opened);
        assertEquals(Collections.singletonList("open"), service.haptics);
        dictate().performClick();
        settle();
        assertFalse(is("captureStopping"));
        call("cancelRecording");
        assertNothingCaptured();
        // While a finger is there.
        View button = dictate();
        down(button);
        button.performClick();
        settle();
        up();
        settle();
        assertStopVisible();
        assertFalse(is("captureStopping"));
        assertEquals(2, phone.opened);
        // And from the sheet.
        call("cancelRecording");
        assertNothingCaptured();
        dictateInSheet().performClick();
        settle();
        assertStopVisible();
    }

    @Test public void aTouchThatCannotStartOneLeavesItToTheClick() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.RECORD_AUDIO);
        down(dictate());
        assertFalse(is("recording"));
        assertNull("Settings never opens under a finger", shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
        up();
        assertEquals(SettingsActivity.class.getName(), shadowOf(RuntimeEnvironment.getApplication())
                .getNextStartedActivity().getComponent().getClassName());
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        call("clearBarMessage");
        layOut();

        offline();
        down(dictate());
        assertEquals("", get("barMessage"));
        up();
        assertEquals("No connection. Connect once to download offline model.", get("barMessage"));
        online();

        startField(PASSWORD, 0);
        layOut();
        View button = dictate().isShown() ? dictate() : get("micButton");
        if (button.isShown()) {
            down(button);
            assertFalse(is("recording"));
            up();
        }
        button.performClick();
        assertNothingCaptured();
        assertEquals(0, phone.opened);
    }

    @Test public void aQuickSecondTapNeverStartsASecondRecording() {
        tap(dictate());
        // Whatever the bar now has there.
        fingers.put(0, new float[] {root.getWidth() / 2f, 60});
        send(MotionEvent.ACTION_DOWN, 0);
        up();
        settle();
        assertTrue(phone.opened <= 1);
        endOfTail();
        assertEquals(is("recording"), phone.open());
    }

    // ------------------------------------------------------------ what it protects

    @Test public void onlyANewUsableRecordingReplacesAnEarlierFailedOne() {
        Object kept = failedDictation();
        call("hideChipStrip");
        call("renderBar");
        layOut();
        // Slid off.
        down(dictate());
        settle();
        move(0, 0, -400);
        up();
        settle();
        assertSame(kept, get("pendingRetry"));
        // A microphone that will not start.
        phone.startFails = new IOException("busy");
        dictate().performClick();
        settle();
        assertFalse(is("recording"));
        phone.startFails = null;
        // Stopped while it says Starting, then the keyboard goes.
        dictate().performClick();
        layOut();
        assertTrue(is("captureStarting"));
        stop();
        service.onWindowHidden();
        settle();
        assertFalse(is("recording"));
        assertSame(kept, get("pendingRetry"));
        // Stopped with nothing usable.
        phone.stopFails = true;
        dictate().performClick();
        settle();
        layOut();
        stop();
        endOfTail();
        assertSame(kept, get("pendingRetry"));
        assertTrue(soundOf(kept).exists());
        // A real one.
        phone.stopFails = false;
        dictate().performClick();
        settle();
        layOut();
        assertSame("not before there is something to replace it", kept, get("pendingRetry"));
        stop();
        endOfTail();
        assertNotSame(kept, get("pendingRetry"));
        assertFalse(soundOf(kept).exists());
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
        settle();
        assertEquals("Recording failed: busy", get("barMessage"));
        up();
        assertNothingCaptured();
        assertEquals("the finger leaving does not try again", 1, phone.opened);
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

    @Test public void theOfflineRecorderNeverSharesTheMicrophone() {
        startRecording();
        call("cancelRecording");
        assertTrue("the worker has not closed it yet", phone.open());
        startOffline();
        assertFalse(is("recording"));
        assertEquals("Microphone is busy. Try again.", get("barMessage"));
        settle();
        startOffline();
        assertTrue(is("offlineRecordingSession"));
        call("cancelRecording");
    }

    @Test public void anOfflineRecordingIsTranscribedByTheProviderItWasMadeFor() throws IOException {
        for (String provider : new String[] {Prefs.PROVIDER_OFFLINE_PARAKEET, Prefs.PROVIDER_OFFLINE_VOSK}) {
            java.io.File sound = java.io.File.createTempFile("offline", ".pcm");
            java.nio.file.Files.write(sound.toPath(), new byte[] {1, 2});
            ReflectionHelpers.setField(service, "recording", true);
            ReflectionHelpers.setField(service, "offlineRecordingSession", true);
            ReflectionHelpers.setField(service, "offlineRecordingProvider", provider);
            ReflectionHelpers.setField(service, "currentPcmFile", sound);
            call("stopOfflineRecordingAndTranscribe");
            untilReady();
            assertEquals(provider, service.offlineProvider);
        }
    }

    private void startOffline() {
        ReflectionHelpers.callInstanceMethod(service, "startOfflineRecordingNow",
                ClassParameter.from(String.class, "Recording offline"),
                ClassParameter.from(String.class, Prefs.PROVIDER_OFFLINE_VOSK));
    }

    @Test public void aHistoryTransformNeverTouchesARecording() {
        Prefs.addTranscriptHistory(service, "Sea you their", "See you there.", Prefs.PRESET_RAW);
        VoiceHistoryItem item = Prefs.transcriptHistory(service).get(0);
        // Refused while there is one.
        startRecording();
        transform(item);
        assertFalse(is("processing"));
        assertTrue(phone.open());
        call("cancelRecording");
        settle();
        // A second tap while the first runs is no second request.
        CountDownLatch worker = holdWorker();
        transform(item);
        assertTrue(is("processing"));
        int first = get("operation");
        transform(item);
        assertEquals(first, (int) get("operation"));
        // An answer that comes after something newer began changes nothing.
        ReflectionHelpers.callInstanceMethod(service, "finishProcessingState", ClassParameter.from(String.class, "Ready"));
        startRecording();
        worker.countDown();
        for (int i = 0; i < 25; i++) {
            SystemClock.sleep(20);
            idle();
        }
        assertStopVisible();
        assertTrue(phone.open());
    }

    private void transform(VoiceHistoryItem item) {
        ReflectionHelpers.callInstanceMethod(service, "createHistoryTransform",
                ClassParameter.from(VoiceHistoryItem.class, item),
                ClassParameter.from(String.class, Prefs.PRESET_BUSINESS),
                ClassParameter.from(int.class, Prefs.EXPRESSION_NATURAL));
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
        assertStopVisible();
        tap(get("cancelRecordingButton"));
        assertNothingCaptured();
        phone.pass(5_000);
        assertNothingCaptured();
        assertNull(get("stoppingCapture"));
        startRecording();
        assertTrue("Stop works again", ((View) get("stopButton")).isEnabled());
    }

    @Test public void cancelTouchedInTheTailAndLiftedAfterItInsertsKeepsAndCopiesNothing() {
        CountDownLatch worker = holdWorker();
        startRecording();
        stop();
        settle();
        down(get("cancelRecordingButton"));
        // The app restarts input meanwhile, and the tail ends: the finger is still there.
        service.onStartInput(service.editor, true);
        endOfTail();
        assertTrue(is("processing"));
        up();
        assertFalse(is("processing"));
        assertEquals("Canceled - nothing inserted", get("barMessage"));
        worker.countDown();
        assertNothingAnywhere();
        assertNull(get("pendingRetry"));
        startRecording();
    }

    @Test public void aCompletedCancelGoesBeforeTheEndOfTheTailAlreadyWaiting() {
        startRecording();
        stop();
        settle();
        service.haptics.clear();
        View cancel = get("cancelRecordingButton");
        down(cancel);
        phone.pass(CloudRecorder.TAIL_MS);
        phone.runWorker();
        assertFalse("the file is finished", phone.open());
        Handler main = new Handler(Looper.getMainLooper());
        main.post(phone::runMain);
        send(MotionEvent.ACTION_UP, 0);
        fingers.clear();
        assertFalse("before anything else runs", is("recording"));
        idle();
        assertNothingCaptured();
        assertEquals("Recording canceled.", get("barMessage"));
        assertEquals("one haptic", 1, service.haptics.size());
        assertFalse(cancel.isPressed());
        assertNothingAnywhere();
        assertNull("nothing was submitted, or it would be kept for Retry", get("pendingRetry"));
        startRecording();
    }

    @Test public void aCompletedCancelGoesBeforeAFinishedResultAlreadyWaiting() {
        CountDownLatch worker = holdWorker();
        startRecording();
        stop();
        endOfTail();
        layOut();
        service.haptics.clear();
        View cancel = get("workingCancelButton");
        down(cancel);
        tidiedUp(get("speechCancel"));
        send(MotionEvent.ACTION_UP, 0);
        fingers.clear();
        assertFalse("before anything else runs", is("processing"));
        idle();
        assertEquals("Canceled - nothing inserted", get("barMessage"));
        assertEquals("one haptic", 1, service.haptics.size());
        assertFalse(cancel.isPressed());
        worker.countDown();
        assertNothingAnywhere();
    }

    @Test public void onlyAFingerThatLiftsOnCancelCancels() {
        startRecording();
        View cancel = get("cancelRecordingButton");
        // Off it, and back.
        down(cancel);
        move(0, 0, -400);
        move(0, 0, 400);
        up();
        assertTrue("off and back", is("recording"));
        // Off it only as it lifts.
        down(cancel);
        fingers.put(0, new float[] {fingers.get(0)[0], -400});
        up();
        assertTrue("off as it lifts", is("recording"));
        // Taken away, as a whole and as it lifts.
        down(cancel);
        takeAway();
        assertTrue("taken away", is("recording"));
        down(0, cancel);
        down(1, get("waveform"));
        send(MotionEvent.ACTION_UP, 0, MotionEvent.FLAG_CANCELED);
        fingers.remove(0);
        up(1);
        assertTrue("taken away while another finger stays", is("recording"));
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(0, 0, action, 5, 5, 0);
            if (action == MotionEvent.ACTION_UP) {
                event = flagged(event);
            }
            cancel.dispatchTouchEvent(event);
            event.recycle();
        }
        idle();
        assertFalse(cancel.isPressed());
        assertStopVisible();
        assertTrue(phone.open());
        // An accessibility click.
        cancel.performClick();
        assertNothingCaptured();
    }

    @Test public void slidingOffCancelKeepsTheDictation() {
        startRecording();
        stop();
        settle();
        down(get("cancelRecordingButton"));
        endOfTail();
        move(0, 0, -400);
        up();
        untilReady();
        assertNotNull("sent, and kept when that failed", get("pendingRetry"));
    }

    @Test public void cancelDuringTheTidyUpInsertsKeepsAndCopiesNothing() {
        for (int when = 0; when < 3; when++) {
            CountDownLatch worker = holdWorker();
            startRecording();
            stop();
            endOfTail();
            layOut();
            SpeechCancel operation = get("speechCancel");
            View cancel = get("workingCancelButton");
            if (when == 0) {
                tap(cancel); // before the words are back
            }
            tidiedUp(operation);
            if (when == 1) {
                cancel.performClick(); // the result is on its way to the field
            }
            idle();
            assertFalse(is("processing"));
            if (when == 2) {
                assertEquals("not cancelled, it goes in", "Hello there",
                        service.connection.getTextBeforeCursor(50, 0).toString());
                worker.countDown();
                return;
            }
            assertEquals("Canceled - nothing inserted", get("barMessage"));
            worker.countDown();
            assertNothingAnywhere();
        }
    }

    @Test public void cancelStopsTheTidyUpRequestAndTheNextDictationDoesNotWaitForIt() {
        ModelRequest.Opener real = ModelRequest.opener;
        FakeProvider provider = new FakeProvider();
        ModelRequest.opener = provider;
        try {
            withKey();
            provider.whileAnswering = request -> {
                if (provider.requests.size() == 2) request.neverAnswer();
            };
            startRecording();
            stop();
            endOfTail();
            layOut();
            long until = System.currentTimeMillis() + 10_000;
            while (provider.requests.size() < 2 && System.currentTimeMillis() < until) {
                SystemClock.sleep(20);
                idle();
            }
            assertEquals("the speech, then the tidy-up", 2, provider.requests.size());
            tap(get("workingCancelButton"));
            assertTrue(provider.requests.get(1).disconnected);
            assertEquals("Canceled - nothing inserted", get("barMessage"));
            assertNothingAnywhere();
            long cancelled = System.currentTimeMillis();
            startRecording();
            stop();
            endOfTail();
            untilReady();
            assertEquals("Hello there", service.connection.getTextBeforeCursor(50, 0).toString());
            assertEquals(4, provider.requests.size());
            assertTrue("it did not wait", System.currentTimeMillis() - cancelled < 10_000);
        } finally {
            ModelRequest.opener = real;
        }
    }

    /** The end of a dictation's tidy-up, as its worker reports it. */
    private void tidiedUp(SpeechCancel operation) {
        ReflectionHelpers.callInstanceMethod(service, "processTranscribedCapture",
                ClassParameter.from(String.class, "Hello there"),
                ClassParameter.from(String.class, Prefs.PRESET_RAW),
                ClassParameter.from(int.class, Prefs.EXPRESSION_NATURAL),
                ClassParameter.from(boolean.class, false),
                ClassParameter.from(boolean.class, false),
                ClassParameter.from(String.class, ""),
                ClassParameter.from(boolean.class, false),
                ClassParameter.from(String.class, ""),
                ClassParameter.from(boolean.class, true),
                ClassParameter.from(DeliveryGuard.Target.class,
                        ReflectionHelpers.<DeliveryGuard.Target>callInstanceMethod(service, "currentDeliveryTarget")),
                ClassParameter.from(List.class, new ArrayList<PhraseReplacement>()),
                ClassParameter.from(TidyWords.Block.class, TidyWords.Block.EMPTY),
                ClassParameter.from(SpeechCancel.class, operation));
    }

    private void assertNothingAnywhere() {
        long until = System.currentTimeMillis() + 10_000;
        while (phone.files.stream().anyMatch(java.io.File::exists) && System.currentTimeMillis() < until) {
            SystemClock.sleep(20);
            idle();
        }
        assertEquals("", service.connection.getTextBeforeCursor(50, 0).toString());
        assertTrue(Prefs.transcriptHistory(service).isEmpty());
        assertFalse(((ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE)).hasPrimaryClip());
        assertFalse("the sound is gone", phone.files.stream().anyMatch(java.io.File::exists));
        layOut();
    }

    @Test public void stopWhileTheMicrophoneIsBeingTurnedOnDiscardsWhatItHeard() {
        phone.whileStarting = () -> ((View) get("stopButton")).performClick();
        down(dictate());
        phone.runWorker();
        assertEquals("it did come on", 1, phone.started);
        up();
        assertNothingCaptured();
        assertEquals("No audio captured.", get("barMessage"));
        assertNull(get("pendingRetry"));
        // On already, and only the news of it late: kept, with its tail.
        phone.whileStarting = () -> { };
        down(dictate());
        phone.runWorker();
        assertTrue(is("captureStarting"));
        up();
        stop();
        phone.runWorker();
        assertTrue(phone.open());
        endOfTail();
        untilReady();
        assertNotNull("sent, and kept when that failed", get("pendingRetry"));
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

    @Test public void aResultStillWaitingWhenTheKeyboardIsDestroyedGoesNowhere() {
        holdWorker();
        startRecording();
        stop();
        endOfTail();
        SpeechCancel operation = get("speechCancel");
        tidiedUp(operation);
        destroyed = true;
        controller.destroy();
        assertTrue(operation.isCancelled());
        assertNull(get("speechCancel"));
        idle();
        assertEquals("", service.connection.getTextBeforeCursor(50, 0).toString());
        assertTrue(Prefs.transcriptHistory(service).isEmpty());
        assertFalse(((ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE)).hasPrimaryClip());
    }

    // ------------------------------------------------------------------- the counts

    @Test public void touchesAreCountedAsTotals() {
        SyncStore.updateEvidence(service, SelfUpdater.installedVersionCode(service), e -> {
            Arrays.fill(e.captureDelays, 0);
            e.captureCancels = e.captureFailures = e.captureFirstStarts = e.captureAfterRelease = 0;
        });
        down(dictate());
        takeAway(); // before it started
        settle();
        startRecording(); // and it started after the finger had left
        call("cancelRecording");
        settle();
        layOut();
        phone.now = SystemClock.uptimeMillis();
        phone.startTakes = 120;
        down(dictate());
        settle();
        up(); // before the start by its own time, though heard after it
        call("cancelRecording");
        dictate().performClick(); // no touch: no delay to count
        settle();
        call("cancelRecording");
        settle();
        layOut();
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
        assertEquals(1, evidence.captureAfterRelease);
        assertEquals(1, evidence.captureFirstStarts);
        assertEquals(1, evidence.captureCancels);
        assertEquals(1, evidence.captureFailures);
    }

    private UpdateEvidence evidence() {
        return SyncStore.evidence(service, SelfUpdater.installedVersionCode(service), System.currentTimeMillis());
    }
}
