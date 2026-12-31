package vn.rr.replay;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/** Máy chủ luồng MPEG-TS qua HTTP (hoặc TCP thô): ffmpeg -i http://IP:PORT/live.ts */
final class StreamHub implements Sink {
    private final ServerSocket ss;
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final TsMux mux;
    private final int queueMax;
    private volatile boolean closed;
    private byte[] csd = new byte[0];
    private int rate = 48000, ch = 2;
    private boolean audioReady;

    StreamHub(int port, boolean hevc, boolean audio) throws IOException {
        this(port, hevc, audio, 400);
    }

    StreamHub(int port, boolean hevc, boolean audio, int queueMax) throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        mux = new TsMux(hevc, audio);
        this.queueMax = Math.max(20, queueMax);
    }

    void setHasAudio(boolean v) { mux.setHasAudio(v); }

    int count() { return clients.size(); }

    void listen() {
        new Thread(() -> {
            while (!ss.isClosed()) {
                try { new Client(ss.accept()).start(); } catch (IOException e) { break; }
            }
        }, "accept").start();
    }

    void close() {
        closed = true;
        try { ss.close(); } catch (IOException ignored) { }
        for (Client c : clients) c.close();
    }

    @Override public synchronized void setFormat(MediaFormat f) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (String k : new String[]{"csd-0", "csd-1"}) {
            ByteBuffer b = f.getByteBuffer(k);
            if (b == null) continue;
            byte[] d = new byte[b.remaining()];
            b.duplicate().get(d);
            o.write(d, 0, d.length);
        }
        csd = o.toByteArray();
    }

    @Override public synchronized void setAudioFormat(MediaFormat f) {
        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        audioReady = true;
    }

    @Override public synchronized void onFrame(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (clients.isEmpty() || i.size <= 0 || (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        int pre = key ? csd.length : 0;
        byte[] es = new byte[pre + i.size];
        System.arraycopy(csd, 0, es, 0, pre);
        b.position(i.offset);
        b.limit(i.offset + i.size);
        b.get(es, pre, i.size);
        send(mux.video(es, i.presentationTimeUs, key), key);
    }

    @Override public synchronized void onAudio(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (!audioReady || clients.isEmpty() || i.size <= 0 || (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
        byte[] d = new byte[i.size];
        b.position(i.offset);
        b.limit(i.offset + i.size);
        b.get(d);
        send(mux.audio(d, rate, ch, i.presentationTimeUs), false);
    }

    private void send(byte[] chunk, boolean key) { for (Client c : clients) c.offer(chunk, key); }

    private final class Client extends Thread {
        private final Socket s;
        private final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>(queueMax);
        private volatile boolean started;

        Client(Socket s) { super("client"); this.s = s; }

        // Máy khách chỉ bắt đầu nhận từ khung hình chính; tụt hàng đợi thì chờ khung chính kế tiếp.
        void offer(byte[] chunk, boolean key) {
            if (!started) { if (!key) return; started = true; }
            if (!q.offer(chunk)) { q.clear(); started = false; }
        }

        void close() {
            interrupt();
            try { s.close(); } catch (IOException ignored) { }
        }

        @Override public void run() {
            try {
                s.setTcpNoDelay(true);
                s.setSoTimeout(1500);
                boolean http = false;
                try {
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[2048];
                    int n = in.read(buf);
                    if (n < 0) return;
                    http = n > 0 && new String(buf, 0, n, "ISO-8859-1").startsWith("GET");
                } catch (SocketTimeoutException ignored) { } // kết nối TCP thô, không có yêu cầu HTTP
                s.setSoTimeout(0);
                OutputStream out = s.getOutputStream();
                if (http) out.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: video/mp2t\r\n"
                        + "Cache-Control: no-cache, no-store, must-revalidate\r\n"
                        + "Pragma: no-cache\r\n"
                        + "X-Accel-Buffering: no\r\n"
                        + "Connection: close\r\n\r\n").getBytes("ISO-8859-1"));
                if (closed) return;
                clients.add(this);
                if (closed) return;
                while (!isInterrupted()) out.write(q.take());
            } catch (Exception ignored) {
            } finally {
                clients.remove(this);
                close();
            }
        }
    }
}
