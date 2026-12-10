package com.vyzorix.screens.helper;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import org.json.JSONObject;

import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The shell-side virtual screen server.
 *
 * Runs as uid 2000 via `app_process`, which is the only way an unprivileged app
 * gets `CAPTURE_VIDEO_OUTPUT`, `INTERNAL_SYSTEM_WINDOW` and `INJECT_EVENTS` at
 * once. It creates a public virtual display, renders it into a MediaCodec input
 * surface, and streams the H.264 buffers to the app over loopback.
 *
 * Protocol: the client writes newline-delimited JSON commands; the server writes
 * length-prefixed binary frames:
 *
 *     [4B length][1B type][payload]
 *
 * type 1 = JSON, type 2 = video `[1B idLen][id][h264]`,
 * type 3 = config `[1B idLen][id][2B csd0Len][csd0][2B csd1Len][csd1]`.
 *
 * One file, no dependencies beyond the platform: the dex is pushed by the app and
 * run with `app_process`, so a build system of its own would be a second toolchain
 * to keep in step.
 */
public final class Main {
    private static final int TYPE_JSON = 1;
    private static final int TYPE_VIDEO = 2;
    private static final int TYPE_CONFIG = 3;

    private final Map<String, Screen> screens = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private OutputStream out;

    private Main(SecretKeySpec key) {
        this.key = key;
    }

    public static void main(String[] args) {
        int port = 0;
        String keyFile = "";
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
            else if ("--key-file".equals(args[i]) && i + 1 < args.length) keyFile = args[++i];
        }
        if (port <= 0) {
            System.err.println("vyzorix-screens: --port is required");
            System.exit(2);
        }

        try {
            // The key is read from an app-private file (path in argv, key never in
            // argv), or stdin as a fallback. The file is deleted once read.
            byte[] keyBytes = null;
            if (!keyFile.isEmpty()) {
                File file = new File(keyFile);
                try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
                    String line = reader.readLine();
                    keyBytes = line == null ? null : hex(line.startsWith("key=") ? line.substring(4) : line);
                }
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
            if (keyBytes == null) {
                BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                String line = stdin.readLine();
                keyBytes = line == null ? null : hex(line.startsWith("key=") ? line.substring(4) : line);
            }
            if (keyBytes == null || keyBytes.length != 32) {
                System.err.println("vyzorix-screens: a 32-byte key is required (--key-file or stdin)");
                System.exit(2);
            }

            // ActivityThread.systemMain() constructs a Handler on the calling thread,
            // so that thread must have a Looper first. The socket server then moves to
            // a worker, and this thread runs the looper that services the display and
            // input callbacks.
            android.os.Looper.prepare();
            Main helper = new Main(new SecretKeySpec(keyBytes, "AES"));
            Context context = helper.systemContext();
            final int serverPort = port;
            Thread server = new Thread(() -> {
                try {
                    helper.serve(context, serverPort);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }, "vyzorix-screens-server");
            server.start();
            android.os.Looper.loop();
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private void serve(Context context, int port) throws Exception {
        ServerSocket server = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
        System.err.println("vyzorix-screens: listening on 127.0.0.1:" + port);

        try (Socket client = server.accept()) {
            out = new BufferedOutputStream(client.getOutputStream());
            InputStream in = new BufferedInputStream(client.getInputStream());

            JSONObject hello = readCommand(in);
            if (hello == null || !"hello".equals(hello.optString("cmd"))) {
                sendJson(new JSONObject().put("ok", false).put("error", "unauthorized"));
                return;
            }
            sendJson(new JSONObject().put("ok", true).put("event", "hello"));

            JSONObject command;
            while (running.get() && (command = readCommand(in)) != null) {
                try {
                    dispatch(context, command);
                } catch (Throwable t) {
                    t.printStackTrace();
                    sendJson(new JSONObject()
                            .put("ok", false)
                            .put("error", t.getClass().getSimpleName() + ": " + t.getMessage()));
                }
            }
        } finally {
            for (Screen screen : screens.values()) screen.release();
            server.close();
        }
    }

    /** Reads one sealed command: `[4B length][12B nonce][ciphertext+tag]`. */
    private JSONObject readCommand(InputStream in) throws Exception {
        byte[] header = readN(in, 4);
        if (header == null) return null;
        int length = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (length <= 12 || length > 4 * 1024 * 1024) return null;
        byte[] envelope = readN(in, length);
        if (envelope == null) return null;

        byte[] nonce = Arrays.copyOfRange(envelope, 0, 12);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        byte[] plaintext = cipher.doFinal(envelope, 12, envelope.length - 12);
        if (plaintext.length < 1 || plaintext[0] != TYPE_JSON) return null;

        return new JSONObject(new String(plaintext, 1, plaintext.length - 1, StandardCharsets.UTF_8));
    }

    private static byte[] readN(InputStream in, int n) throws Exception {
        byte[] buffer = new byte[n];
        int read = 0;
        while (read < n) {
            int r = in.read(buffer, read, n - read);
            if (r < 0) return null;
            read += r;
        }
        return buffer;
    }

    private static byte[] hex(String text) {
        if (text.length() % 2 != 0) return null;
        byte[] out = new byte[text.length() / 2];
        try {
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void dispatch(Context context, JSONObject command) throws Exception {
        String cmd = command.optString("cmd");
        String screenId = command.optString("screenId");

        switch (cmd) {
            case "create": {
                int width = command.optInt("width", 720);
                int height = command.optInt("height", 1280);
                int dpi = command.optInt("dpi", 320);
                Screen screen = new Screen(screenId, width, height, dpi, context, this::sendVideo, this::sendConfig);
                screens.put(screenId, screen);
                sendJson(new JSONObject()
                        .put("ok", true)
                        .put("event", "created")
                        .put("screenId", screenId)
                        .put("displayId", screen.displayId));
                break;
            }
            case "launch": {
                Screen screen = require(screenId);
                String component = command.optString("component");
                Process process = Runtime.getRuntime().exec(new String[] {
                        "am", "start-activity", "-S",
                        "--display", String.valueOf(screen.displayId),
                        "--windowingMode", "1",
                        "-n", component,
                });
                int code = process.waitFor();
                sendJson(new JSONObject()
                        .put("ok", code == 0)
                        .put("event", "launched")
                        .put("screenId", screenId)
                        .put("exit", code));
                break;
            }
            case "input": {
                Screen screen = require(screenId);
                screen.inject(context, command);
                sendJson(new JSONObject().put("ok", true).put("event", "input").put("screenId", screenId));
                break;
            }
            case "destroy": {
                Screen screen = screens.remove(screenId);
                if (screen != null) screen.release();
                sendJson(new JSONObject().put("ok", true).put("event", "destroyed").put("screenId", screenId));
                break;
            }
            case "ping":
                sendJson(new JSONObject().put("ok", true).put("event", "pong"));
                break;
            default:
                sendJson(new JSONObject().put("ok", false).put("error", "unknown command " + cmd));
        }
    }

    private Screen require(String screenId) {
        Screen screen = screens.get(screenId);
        if (screen == null) throw new IllegalStateException("no screen " + screenId);
        return screen;
    }

    /** `ActivityThread.systemMain()` is hidden; reflection is the only way in. */
    private Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
    }

    private void sendJson(JSONObject json) {
        try {
            writeFrame(TYPE_JSON, json.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void sendVideo(String screenId, byte[] h264) {
        try {
            byte[] id = screenId.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[1 + id.length + h264.length];
            payload[0] = (byte) id.length;
            System.arraycopy(id, 0, payload, 1, id.length);
            System.arraycopy(h264, 0, payload, 1 + id.length, h264.length);
            writeFrame(TYPE_VIDEO, payload);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void sendConfig(String screenId, byte[] csd0, byte[] csd1) {
        try {
            byte[] id = screenId.getBytes(StandardCharsets.UTF_8);
            byte[] a = csd0 == null ? new byte[0] : csd0;
            byte[] b = csd1 == null ? new byte[0] : csd1;
            byte[] payload = new byte[1 + id.length + 2 + a.length + 2 + b.length];
            int p = 0;
            payload[p++] = (byte) id.length;
            System.arraycopy(id, 0, payload, p, id.length);
            p += id.length;
            payload[p++] = (byte) (a.length >> 8);
            payload[p++] = (byte) a.length;
            System.arraycopy(a, 0, payload, p, a.length);
            p += a.length;
            payload[p++] = (byte) (b.length >> 8);
            payload[p++] = (byte) b.length;
            System.arraycopy(b, 0, payload, p, b.length);
            writeFrame(TYPE_CONFIG, payload);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private synchronized void writeFrame(int type, byte[] payload) throws Exception {
        if (out == null) return;

        byte[] plaintext = new byte[1 + payload.length];
        plaintext[0] = (byte) type;
        System.arraycopy(payload, 0, plaintext, 1, payload.length);

        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        byte[] sealed = cipher.doFinal(plaintext);

        int length = nonce.length + sealed.length;
        out.write(new byte[] {
                (byte) (length >> 24), (byte) (length >> 16), (byte) (length >> 8), (byte) length,
        });
        out.write(nonce);
        out.write(sealed);
        out.flush();
    }

    /** One virtual display and its encoder. */
    private static final class Screen {
        final String id;
        final int displayId;
        final int width;
        final int height;
        final MediaCodec codec;
        final VirtualDisplay display;
        final AtomicBoolean running = new AtomicBoolean(true);

        Screen(
                String id,
                int width,
                int height,
                int dpi,
                Context context,
                VideoSink video,
                ConfigSink config) throws Exception {
            this.id = id;
            this.width = width;
            this.height = height;

            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface surface = codec.createInputSurface();
            codec.start();

            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            display = createDisplay(context, "vyzorix-" + id, width, height, dpi, surface, flags);
            if (display == null) {
                codec.release();
                throw new IllegalStateException("the display manager refused the virtual display");
            }
            displayId = display.getDisplay().getDisplayId();

            Thread drain = new Thread(() -> drain(video, config), "vyzorix-screen-" + id);
            drain.setDaemon(true);
            drain.start();
        }

        /**
         * Creates the public virtual display through DisplayManagerGlobal.
         *
         * The system context's DisplayManager can carry a null global in an
         * app_process host, and DisplayManager(Context) is hidden. The global and the
         * public VirtualDisplayConfig.Builder are the two pieces that are actually
         * available, so they are used directly.
         */
        private static VirtualDisplay createDisplay(
                Context context,
                String name,
                int width,
                int height,
                int dpi,
                Surface surface,
                int flags) throws Exception {
            // DisplayManagerService checks that the context's package owns the
            // calling uid. The system context is `android` (uid 1000) while this
            // process is shell (2000), so a shell package context is required.
            Context shell = context.createPackageContext(
                    "com.android.shell", Context.CONTEXT_IGNORE_SECURITY);

            Class<?> configClass = Class.forName("android.hardware.display.VirtualDisplayConfig");
            Class<?> builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
            Object builder = builderClass
                    .getConstructor(String.class, int.class, int.class, int.class)
                    .newInstance(name, width, height, dpi);
            builderClass.getMethod("setFlags", int.class).invoke(builder, flags);
            builderClass.getMethod("setSurface", Surface.class).invoke(builder, surface);
            Object config = builderClass.getMethod("build").invoke(builder);

            Class<?> globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object global = globalClass.getMethod("getInstance").invoke(null);
            java.lang.reflect.Method create = globalClass.getMethod(
                    "createVirtualDisplay",
                    Context.class,
                    android.media.projection.MediaProjection.class,
                    configClass,
                    VirtualDisplay.Callback.class,
                    java.util.concurrent.Executor.class,
                    Context.class);

            return (VirtualDisplay) create.invoke(global, shell, null, config, null, null, shell);
        }

        private void drain(VideoSink video, ConfigSink config) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running.get()) {
                int index;
                try {
                    index = codec.dequeueOutputBuffer(info, 10_000);
                } catch (IllegalStateException stopped) {
                    return;
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat format = codec.getOutputFormat();
                    config.send(id, bytes(format.getByteBuffer("csd-0")), bytes(format.getByteBuffer("csd-1")));
                } else if (index >= 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.get(data, 0, info.size);
                        video.send(id, data);
                    }
                    codec.releaseOutputBuffer(index, false);
                }
            }
        }

        void inject(Context context, JSONObject command) throws Exception {
            Object service = context.getSystemService(Context.INPUT_SERVICE);
            if (service == null) throw new IllegalStateException("no input service");

            String action = command.optString("action", "tap");
            float x = (float) command.optDouble("x", 0.0) * (width - 1);
            float y = (float) command.optDouble("y", 0.0) * (height - 1);
            long now = SystemClock.uptimeMillis();

            if ("tap".equals(action)) {
                injectMotion(service, MotionEvent.ACTION_DOWN, x, y, now);
                injectMotion(service, MotionEvent.ACTION_UP, x, y, now + 50);
            } else if ("swipe".equals(action)) {
                float x2 = (float) command.optDouble("x2", 0.0) * (width - 1);
                float y2 = (float) command.optDouble("y2", 0.0) * (height - 1);
                int steps = 12;
                injectMotion(service, MotionEvent.ACTION_DOWN, x, y, now);
                for (int i = 1; i <= steps; i++) {
                    float t = (float) i / steps;
                    injectMotion(service, MotionEvent.ACTION_MOVE,
                            x + (x2 - x) * t, y + (y2 - y) * t, now + i * 16L);
                }
                injectMotion(service, MotionEvent.ACTION_UP, x2, y2, now + steps * 16L + 16);
            }
        }

        private void injectMotion(Object service, int action, float x, float y, long when) throws Exception {
            MotionEvent event = MotionEvent.obtain(when, when, action, x, y, 0);
            MotionEvent.class.getMethod("setDisplayId", int.class).invoke(event, displayId);
            service.getClass()
                    .getMethod("injectInputEvent", InputEvent.class, int.class)
                    .invoke(service, event, 0 /* ASYNC */);
            event.recycle();
        }

        void release() {
            running.set(false);
            try {
                display.release();
            } catch (Throwable ignored) {
            }
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }

        private static byte[] bytes(ByteBuffer buffer) {
            if (buffer == null) return new byte[0];
            byte[] out = new byte[buffer.remaining()];
            buffer.duplicate().get(out);
            return out;
        }
    }

    private interface VideoSink {
        void send(String screenId, byte[] h264);
    }

    private interface ConfigSink {
        void send(String screenId, byte[] csd0, byte[] csd1);
    }
}
