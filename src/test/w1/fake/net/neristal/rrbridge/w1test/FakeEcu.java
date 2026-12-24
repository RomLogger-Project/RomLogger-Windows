package net.neristal.rrbridge.w1test;

import com.romraider.io.connection.ConnectionManager;
import com.romraider.logger.ecu.comms.manager.PollingState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SSM/ISO9141 の合成ECU。初期化とアドレス読取りだけに応える（書込み・リセットには応えない）。
 * 高速ポーリング（STATE_1）では実物と同じく「最後に要求されたアドレス」を送り続けるので、
 * 項目変更直後の RomRaider の取り違えも再現する。
 */
public final class FakeEcu implements ConnectionManager {
    static volatile String mode = "normal"; // normal | silent
    static volatile long delayMs = 40;
    /** 残り何回、壊れた応答を返すか */
    static final java.util.concurrent.atomic.AtomicInteger BAD = new java.util.concurrent.atomic.AtomicInteger();
    private static final org.apache.log4j.Logger LOGGER = org.apache.log4j.Logger.getLogger(FakeEcu.class);
    static volatile String ecuId = "2F04785006";
    /** アドレス → 生の値（0〜255）。無いアドレスは下位バイト */
    static final Map<Integer, Integer> MEMORY = new ConcurrentHashMap<Integer, Integer>();

    private int[] streaming = new int[0];
    private byte[] last = new byte[0];

    public void open(byte[] start, byte[] stop) {}

    public byte[] send(byte[] request) {
        turn(20);
        if ((request[4] & 0xff) != 0xBF) throw new IllegalStateException("fake ECU: only init and address reads are supported");
        // 80 F0 10 len FF | 3バイト | ECU ID 5バイト | 対応表48バイト | cs
        byte[] data = new byte[1 + 3 + 5 + 48];
        data[0] = (byte) 0xFF;
        data[1] = (byte) 0xA2; data[2] = 0x10; data[3] = 0x11;
        for (int i = 0; i < 5; i++) data[4 + i] = (byte) Integer.parseInt(ecuId.substring(i * 2, i * 2 + 2), 16);
        for (int i = 9; i < data.length; i++) data[i] = (byte) 0xFF;
        return concat(request, frame(data));
    }

    public void send(byte[] request, byte[] response, PollingState pollState) {
        turn(delayMs);
        boolean single = pollState.getCurrentState() == PollingState.State.STATE_0;
        if (single) {
            if ((request[4] & 0xff) != 0xA8) throw new IllegalStateException("fake ECU: address reads only");
            streaming = new int[(request.length - 7) / 3];
            for (int i = 0; i < streaming.length; i++)
                streaming[i] = (request[6 + i * 3] & 0xff) << 16 | (request[7 + i * 3] & 0xff) << 8 | request[8 + i * 3] & 0xff;
        }
        byte[] data = new byte[1 + streaming.length];
        data[0] = (byte) 0xE8;
        for (int i = 0; i < streaming.length; i++) {
            Integer v = MEMORY.get(streaming[i]);
            data[1 + i] = (byte) (v == null ? streaming[i] & 0xff : v);
        }
        byte[] answer = single ? concat(request, frame(data)) : frame(data);
        if (!single && (answer.length != response.length || BAD.get() > 0)) {
            // 長さやチェックサムが合わないとき RomRaider の接続層はログだけ残し、前回の応答を写して要求し直しを指示する
            if (answer.length == response.length) BAD.decrementAndGet();
            LOGGER.error("J2534/ISO9141 Bad Data response: 00");
            answer = last;
            pollState.setNewQuery(true);
        } else if (!single) last = answer;
        System.arraycopy(answer, 0, response, 0, Math.min(answer.length, response.length));
        if (single) last = frame(data);
    }

    public void clearLine() {}
    public void close() {}

    private static void turn(long ms) {
        try { Thread.sleep(mode.equals("silent") ? 200 : ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (mode.equals("silent")) throw new IllegalStateException("readMsg error: timeout expired waiting for 1 more message(s)");
    }

    private static byte[] frame(byte[] data) {
        byte[] f = new byte[data.length + 5];
        f[0] = (byte) 0x80; f[1] = (byte) 0xF0; f[2] = 0x10; f[3] = (byte) data.length;
        System.arraycopy(data, 0, f, 4, data.length);
        int sum = 0;
        for (byte b : f) sum += b & 0xff;
        f[f.length - 1] = (byte) sum;
        return f;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] c = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }
}
