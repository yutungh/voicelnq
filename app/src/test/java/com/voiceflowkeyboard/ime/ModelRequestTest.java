package com.voiceflowkeyboard.ime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;

/** A cancelled dictation sends nothing more, to any provider, in any of its modes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ModelRequestTest {
    private static final String OLD_MODEL = "gpt-5-retired";
    private static final String SPOKEN = "Could you send me the notes from the meeting on Tuesday, please?";
    private static final String TRANSLATED = "请把星期二会议的记录发给我，谢谢。";

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private interface Call {
        String run(SpeechCancel cancel) throws Exception;
    }

    private final FakeProvider provider = new FakeProvider();
    private ModelRequest.Opener real;
    private Context context;
    private File sound;

    @Before public void setUp() throws IOException {
        real = ModelRequest.opener;
        ModelRequest.opener = provider;
        context = RuntimeEnvironment.getApplication();
        sound = folder.newFile("sound.m4a");
        Files.write(sound.toPath(), new byte[] {1, 2, 3});
    }

    @After public void tearDown() {
        ModelRequest.opener = real;
    }

    /** Everything a dictation can ask of a model, the provider and an old model chosen by each call's name. */
    private Map<String, Call> calls() {
        Map<String, Call> calls = new LinkedHashMap<>();
        for (String name : new String[] {Prefs.PROVIDER_OPENAI, Prefs.PROVIDER_ANTHROPIC, Prefs.PROVIDER_XAI}) {
            calls.put(name + " tidy-up", cancel -> TransformClient.transformChecked(context, SPOKEN,
                    Prefs.PRESET_CASUAL, Prefs.EXPRESSION_NATURAL, TidyWords.Block.EMPTY, cancel).text);
            calls.put(name + " translation", cancel -> TransformClient.translate(context, SPOKEN, "French",
                    Prefs.PRESET_CASUAL, Prefs.EXPRESSION_NATURAL, cancel));
            calls.put(name + " creation", cancel -> TransformClient.createText(context, SPOKEN,
                    Prefs.PRESET_CASUAL, Prefs.EXPRESSION_NATURAL, cancel));
            calls.put(name + " voice edit", cancel -> TransformClient.applyInstruction(context, SPOKEN,
                    "make it shorter", cancel));
        }
        for (String name : new String[] {Prefs.PROVIDER_OPENAI, Prefs.PROVIDER_DEEPGRAM, Prefs.PROVIDER_XAI}) {
            calls.put(name + " speech", this::transcribe);
        }
        return calls;
    }

    private String transcribe(SpeechCancel cancel) throws Exception {
        return TranscriptionClient.transcribe(context, sound, DictationLanguage.AUTO,
                WordLists.forDictation(context, ""), cancel);
    }

    private void choose(String call) throws Exception {
        provider.requests.clear();
        Prefs.shared(context).edit().clear().commit();
        Prefs.saveApiKeys(context, "test-openai-key", "test-anthropic-key", "test-xai-key", "test-deepgram-key");
        String name = call.substring(0, call.indexOf(' '));
        if (call.endsWith("speech")) {
            Prefs.setTranscriptionProvider(context, name);
            Prefs.setTranscriptionModel(context, OLD_MODEL);
        } else {
            Prefs.setTransformProvider(context, name);
            Prefs.setTransformModel(context, OLD_MODEL);
        }
        // Whatever is filled in on first use is filled in now.
        provider.whileConnecting = request -> { };
        provider.whileAnswering = request -> request.answer = FakeProvider.words(SPOKEN);
        calls().get(call).run(null);
        assertEquals("an ordinary answer needs no second request", 1, provider.requests.size());
        provider.requests.clear();
    }

    /** What the provider says first; each asks for a second request when nothing was cancelled. */
    private static void refuse(FakeProvider.Connection request, String how) {
        if (how.equals("drift")) {
            request.answer = FakeProvider.words(TRANSLATED);
        } else if (how.equals("option")) {
            request.status = 400;
            request.answer = "{\"error\":{\"message\":\"Unsupported parameter: reasoning_effort\"}}";
        } else {
            request.status = 404;
            request.answer = request.getURL().getHost().contains("x.ai")
                    ? "{\"code\":\"not-found\",\"error\":\"The model " + OLD_MODEL + " does not exist\"}"
                    : "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"code\":\"model_not_found\","
                    + "\"message\":\"model: " + OLD_MODEL + "\"}}";
        }
    }

    private static void assertCancelled(String name, Call call, SpeechCancel cancel) throws Exception {
        try {
            call.run(cancel);
            fail(name + " went on");
        } catch (CancellationException expected) {
            // Nothing a caller answers with another request.
        }
    }

    private Map<String, Object> stored() {
        return new TreeMap<>(Prefs.shared(context).getAll());
    }

    @Test public void cancelledBeforeItNothingConnects() throws Exception {
        for (Map.Entry<String, Call> call : calls().entrySet()) {
            choose(call.getKey());
            SpeechCancel cancel = new SpeechCancel();
            cancel.cancel();
            assertCancelled(call.getKey(), call.getValue(), cancel);
            assertEquals(call.getKey(), 0, provider.requests.size());
        }
    }

    @Test public void cancelledWhileConnectingWritesNoBody() throws Exception {
        for (Map.Entry<String, Call> call : calls().entrySet()) {
            choose(call.getKey());
            Map<String, Object> before = stored();
            SpeechCancel cancel = new SpeechCancel();
            provider.whileConnecting = request -> {
                cancel.cancel();
                request.disconnected = false; // not connected yet, so it had nothing to act on
            };
            assertCancelled(call.getKey(), call.getValue(), cancel);
            assertEquals(call.getKey(), 1, provider.requests.size());
            assertEquals(call.getKey(), 0, provider.requests.get(0).written.size());
            assertTrue(call.getKey(), provider.requests.get(0).disconnected);
            assertEquals(call.getKey(), before, stored());
        }
    }

    @Test public void cancelledDuringTheFirstAnswerSendsNothingElseAndStoresNothing() throws Exception {
        for (String how : new String[] {"drift", "option", "model", "cut off"}) {
            for (Map.Entry<String, Call> call : calls().entrySet()) {
                String name = call.getKey() + ", " + how;
                choose(call.getKey());
                Map<String, Object> before = stored();
                SpeechCancel cancel = new SpeechCancel();
                provider.whileAnswering = request -> {
                    cancel.cancel();
                    assertTrue(name + " is disconnected at once", request.disconnected);
                    if (how.equals("cut off")) {
                        throw new IOException("unsupported: Socket closed");
                    }
                    refuse(request, how); // the answer was already here
                };
                assertCancelled(name, call.getValue(), cancel);
                assertEquals(name, 1, provider.requests.size());
                assertTrue(name, provider.requests.get(0).written.size() > 0);
                assertEquals(name, before, stored());
            }
        }
    }

    /** The same first answers with no cancel, as history, retone and spelling ask: as before, a second request. */
    @Test public void withNoCancelTheRetriesAndTheFallbackGoOn() throws Exception {
        int retries = 0;
        for (String how : new String[] {"drift", "option", "model"}) {
            for (Map.Entry<String, Call> call : calls().entrySet()) {
                String name = call.getKey() + ", " + how;
                boolean speech = name.contains("speech");
                boolean again = how.equals("drift") ? name.contains("tidy-up")
                        : how.equals("option") ? !speech && !name.startsWith(Prefs.PROVIDER_ANTHROPIC)
                        : !speech || name.startsWith(Prefs.PROVIDER_OPENAI);
                if (!again) {
                    continue;
                }
                choose(call.getKey());
                Map<String, Object> before = stored();
                provider.whileAnswering = request -> {
                    if (provider.requests.size() == 1) {
                        refuse(request, how);
                    } else {
                        request.answer = FakeProvider.words(SPOKEN);
                    }
                };
                assertEquals(name, SPOKEN, call.getValue().run(null));
                assertEquals(name, 2, provider.requests.size());
                assertFalse(name, provider.requests.get(0).disconnected);
                if (how.equals("model")) {
                    assertNotEquals(name + " is replaced", before, stored());
                } else {
                    assertEquals(name, before, stored());
                }
                retries++;
            }
        }
        assertEquals(3 + 8 + 13, retries);
    }

    @Test public void cancelledDuringTheSecondRequestKeepsTheModelToo() throws Exception {
        choose(Prefs.PROVIDER_OPENAI + " creation");
        Map<String, Object> before = stored();
        SpeechCancel cancel = new SpeechCancel();
        provider.whileAnswering = request -> {
            if (provider.requests.size() == 1) {
                refuse(request, "model");
            } else {
                cancel.cancel();
            }
        };
        try {
            calls().get(Prefs.PROVIDER_OPENAI + " creation").run(cancel);
            fail("cancelled");
        } catch (ProviderHttpException firstAnswer) {
            assertEquals(404, firstAnswer.status);
        }
        assertEquals(2, provider.requests.size());
        assertEquals(before, stored());
    }
}
