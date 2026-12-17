package com.voiceflowkeyboard.ime;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * One POST to a speech or text model that a {@link SpeechCancel} can stop: not sent at all
 * once cancelled, its body not written when the cancel came while it was connecting, and
 * disconnected when it came later. A cancelled one always ends in a
 * {@link java.util.concurrent.CancellationException}, never in an error a caller would answer
 * with another request. With no cancel it is an ordinary request.
 */
final class ModelRequest {
    interface Opener {
        HttpURLConnection open(String url) throws IOException;
    }

    interface Body {
        void writeTo(OutputStream out) throws IOException;
    }

    interface Response {
        String read(HttpURLConnection connection) throws IOException;
    }

    /** Tests put their own here. */
    static Opener opener = url -> (HttpURLConnection) new URL(url).openConnection();

    private ModelRequest() {
    }

    /** Ready for its headers; nothing is sent yet. */
    static HttpURLConnection post(String url) throws IOException {
        HttpURLConnection connection = opener.open(url);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(30000);
        connection.setReadTimeout(120000);
        return connection;
    }

    /** {@code cancel}: null when nothing can cancel it. */
    static String send(HttpURLConnection connection, SpeechCancel cancel, Body body, Response response)
            throws IOException {
        SpeechCancel token = cancel == null ? new SpeechCancel() : cancel;
        token.throwIfCancelled();
        Runnable abort = connection::disconnect;
        token.onCancel(abort);
        try {
            try (OutputStream out = connection.getOutputStream()) { // connects
                token.throwIfCancelled();
                body.writeTo(out);
            }
            token.throwIfCancelled();
            String answer = response.read(connection);
            token.throwIfCancelled();
            return answer;
        } catch (IOException e) {
            token.throwIfCancelled();
            throw e;
        } finally {
            token.removeOnCancel(abort);
            if (token.isCancelled()) {
                connection.disconnect(); // a cancel while it was connecting had nothing to disconnect yet
            }
        }
    }
}
