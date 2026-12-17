package com.voiceflowkeyboard.ime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Every speech and text provider at once, for {@link ModelRequest}: no network, one answer
 * in the shapes of all of them, and a place to act while a request connects or is answered.
 */
final class FakeProvider implements ModelRequest.Opener {
    interface Step {
        void at(Connection connection) throws IOException;
    }

    /** Those that got as far as connecting, oldest first. */
    final List<Connection> requests = new CopyOnWriteArrayList<>();
    volatile Step whileConnecting = connection -> { };
    /** Run when the request has been sent; it may set the answer, or wait, or fail. */
    volatile Step whileAnswering = connection -> { };

    @Override
    public HttpURLConnection open(String url) throws IOException {
        return new Connection(new URL(url));
    }

    static String words(String text) {
        String value = "\"" + text + "\"";
        return "{\"text\":" + value
                + ",\"output\":[{\"type\":\"output_text\",\"text\":" + value + "}]"
                + ",\"content\":[{\"type\":\"text\",\"text\":" + value + "}]"
                + ",\"choices\":[{\"message\":{\"content\":" + value + "}}]"
                + ",\"results\":{\"channels\":[{\"alternatives\":[{\"transcript\":" + value + "}]}]}}";
    }

    final class Connection extends HttpURLConnection {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        volatile boolean disconnected;
        int status = 200;
        String answer = words("Hello there");
        private boolean answered;

        Connection(URL url) {
            super(url);
        }

        @Override public void connect() {
        }

        @Override public synchronized void disconnect() {
            disconnected = true;
            notifyAll();
        }

        @Override public boolean usingProxy() {
            return false;
        }

        @Override public OutputStream getOutputStream() throws IOException {
            requests.add(this);
            whileConnecting.at(this);
            return written;
        }

        @Override public int getResponseCode() throws IOException {
            if (!answered) {
                answered = true;
                whileAnswering.at(this);
            }
            return status;
        }

        @Override public InputStream getInputStream() {
            return new ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8));
        }

        @Override public InputStream getErrorStream() {
            return getInputStream();
        }

        /** As a provider that takes its time: only a disconnect ends it. */
        synchronized void neverAnswer() throws IOException {
            long until = System.currentTimeMillis() + 20_000;
            while (!disconnected && System.currentTimeMillis() < until) {
                try {
                    wait(100);
                } catch (InterruptedException e) {
                    throw new IOException("interrupted");
                }
            }
            throw new IOException(disconnected ? "Socket closed" : "timeout");
        }
    }
}
