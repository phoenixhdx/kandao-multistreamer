package com.kandao.multistreamer;

import android.os.SystemClock;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Cliente SNTP (RFC 4330, UDP :123) liviano en espacio de usuario.
 *
 * Mantiene una referencia monotónica (SystemClock.elapsedRealtimeNanos) sincronizada
 * contra un servidor NTP (por ejemplo un servidor NTP local del estudio o pool.ntp.org)
 * sin requerir permisos root, para:
 *  - Emitir RTCP Sender Reports (RFC 3550) con timestamp NTP de 64 bits exacto
 *  - Responder ONVIF GetSystemDateAndTime / GetNTP con la hora sincronizada
 *  - Adjuntar timestamps NTP en snapshots HTTP y eventos SSE de audio DOA
 *  - Exponer /api/clock para sincronización multi-cámara
 */
public class NtpClockSync {

    // Diferencia en segundos entre 1900-01-01 (época NTP) y 1970-01-01 (época Unix)
    public static final long NTP_UNIX_EPOCH_OFFSET_SECS = 2208988800L;

    public interface Logger {
        void log(String msg);
    }

    private final Logger mLogger;
    private volatile String mServer = "pool.ntp.org";
    private volatile int mSyncIntervalSec = 60;

    // Estado de sincronización anclado a SystemClock.elapsedRealtimeNanos()
    private volatile boolean mSynced = false;
    private volatile long mBaseNtpEpochUs = 0;      // Unix epoch en microsegundos en el instante de sync
    private volatile long mBaseElapsedNs = 0;       // elapsedRealtimeNanos() en el instante de sync
    private volatile double mLastOffsetMs = 0.0;    // ntpTime - localWallTime
    private volatile double mLastRttMs = 0.0;       // round-trip time al servidor NTP
    private volatile long mLastSyncWallMs = 0;
    private volatile String mLastError = "";

    private ScheduledExecutorService mScheduler;

    public NtpClockSync(Logger logger) {
        this.mLogger = logger;
    }

    public synchronized void start(String server, int intervalSec) {
        stop();
        if (server != null && !server.trim().isEmpty()) {
            mServer = server.trim();
        }
        mSyncIntervalSec = Math.max(10, Math.min(3600, intervalSec));
        mScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "KandaoNtpSync");
            t.setDaemon(true);
            return t;
        });
        mScheduler.scheduleWithFixedDelay(this::syncOnceSafe, 0, mSyncIntervalSec, TimeUnit.SECONDS);
    }

    public synchronized void reconfigure(String server) {
        if (server == null || server.trim().isEmpty()) return;
        String clean = server.trim();
        if (!clean.equals(mServer)) {
            mServer = clean;
            mSynced = false;
        }
        if (mScheduler != null && !mScheduler.isShutdown()) {
            mScheduler.execute(this::syncOnceSafe);
        } else {
            start(mServer, mSyncIntervalSec);
        }
    }

    public synchronized void stop() {
        if (mScheduler != null) {
            mScheduler.shutdownNow();
            mScheduler = null;
        }
    }

    public String getServer() {
        return mServer;
    }

    public boolean isSynced() {
        return mSynced;
    }

    public double getLastOffsetMs() {
        return mLastOffsetMs;
    }

    public double getLastRttMs() {
        return mLastRttMs;
    }

    /**
     * Devuelve el tiempo Unix UTC actual en microsegundos, corregido por NTP y
     * derivado del reloj monotónico (sin saltos del reloj del sistema).
     */
    public long currentUnixTimeUs() {
        if (mSynced) {
            long deltaNs = SystemClock.elapsedRealtimeNanos() - mBaseElapsedNs;
            return mBaseNtpEpochUs + (deltaNs / 1000L);
        }
        return System.currentTimeMillis() * 1000L;
    }

    /**
     * Devuelve el tiempo Unix UTC en microsegundos correspondiente a un timestamp
     * monotónico (elapsedRealtimeNanos o MediaCodec presentationTimeUs si usa CLOCK_MONOTONIC).
     */
    public long currentUnixTimeMs() {
        return currentUnixTimeUs() / 1000L;
    }

    /**
     * Convierte un tiempo Unix UTC en microsegundos al formato NTP de 64 bits
     * (32 bits segundos desde 1900 + 32 bits fracción) usado en RTCP Sender Report (RFC 3550).
     */
    public static long unixUsToNtp64(long unixUs) {
        long unixSecs = unixUs / 1_000_000L;
        long remUs = unixUs % 1_000_000L;
        if (remUs < 0) {
            remUs += 1_000_000L;
            unixSecs -= 1;
        }
        long ntpSecs = unixSecs + NTP_UNIX_EPOCH_OFFSET_SECS;
        long ntpFrac = (remUs << 32) / 1_000_000L;
        return ((ntpSecs & 0xFFFFFFFFL) << 32) | (ntpFrac & 0xFFFFFFFFL);
    }

    public long currentNtp64() {
        return unixUsToNtp64(currentUnixTimeUs());
    }

    public JSONObject toJson(Long clientSendMs) {
        JSONObject obj = new JSONObject();
        try {
            long nowWallMs = System.currentTimeMillis();
            long nowNtpUs = currentUnixTimeUs();
            long nowNtpMs = nowNtpUs / 1000L;
            long ntp64 = unixUsToNtp64(nowNtpUs);

            obj.put("ntpServer", mServer);
            obj.put("synced", mSynced);
            obj.put("offsetMs", Math.round(mLastOffsetMs * 100.0) / 100.0);
            obj.put("rttMs", Math.round(mLastRttMs * 100.0) / 100.0);
            obj.put("localEpochMs", nowWallMs);
            obj.put("ntpEpochMs", nowNtpMs);
            obj.put("ntpEpochUs", nowNtpUs);
            obj.put("ntp64High", (ntp64 >>> 32) & 0xFFFFFFFFL);
            obj.put("ntp64Low", ntp64 & 0xFFFFFFFFL);
            obj.put("elapsedRealtimeNs", SystemClock.elapsedRealtimeNanos());
            obj.put("lastSyncWallMs", mLastSyncWallMs);
            if (!mLastError.isEmpty()) {
                obj.put("lastError", mLastError);
            }
            if (clientSendMs != null) {
                obj.put("clientSendMs", clientSendMs.longValue());
                obj.put("serverRecvNtpMs", nowNtpMs);
            }
        } catch (Exception ignored) {}
        return obj;
    }

    public boolean syncOnceSafe() {
        String host = mServer;
        int port = 123;
        int colon = host.lastIndexOf(':');
        if (colon > 0 && colon < host.length() - 1) {
            try {
                port = Integer.parseInt(host.substring(colon + 1));
                host = host.substring(0, colon);
            } catch (NumberFormatException ignored) {}
        }

        // Hacemos hasta 3 muestras rápidas y nos quedamos con la de menor RTT (menos jitter)
        double bestRttUs = Double.MAX_VALUE;
        long bestNtpEpochUs = 0;
        long bestElapsedNs = 0;
        double bestOffsetMs = 0;
        String lastErr = "";

        for (int attempt = 0; attempt < 3; attempt++) {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(2500);
                InetAddress addr = InetAddress.getByName(host);
                byte[] buf = new byte[48];
                buf[0] = 0x23; // LI=0, VN=4, Mode=3 (client)

                long t1WallUs = System.currentTimeMillis() * 1000L;
                long t1MonoNs = SystemClock.elapsedRealtimeNanos();
                writeNtpTimestamp(buf, 40, unixUsToNtp64(t1WallUs));

                DatagramPacket req = new DatagramPacket(buf, buf.length, addr, port);
                DatagramPacket resp = new DatagramPacket(new byte[48], 48);
                socket.send(req);
                socket.receive(resp);

                long t4MonoNs = SystemClock.elapsedRealtimeNanos();
                long rttUs = (t4MonoNs - t1MonoNs) / 1000L;
                long t4WallUs = t1WallUs + rttUs;

                byte[] d = resp.getData();
                long t2UnixUs = ntp64ToUnixUs(readNtpTimestamp(d, 32)); // Receive Timestamp
                long t3UnixUs = ntp64ToUnixUs(readNtpTimestamp(d, 40)); // Transmit Timestamp

                // RFC 4330:
                //   delay  = (T4 - T1) - (T3 - T2)
                //   offset = ((T2 - T1) + (T3 - T4)) / 2
                long serverProcUs = Math.max(0L, t3UnixUs - t2UnixUs);
                long netRttUs = Math.max(0L, rttUs - serverProcUs);
                long offsetUs = ((t2UnixUs - t1WallUs) + (t3UnixUs - t4WallUs)) / 2L;
                long ntpAtT4Us = t4WallUs + offsetUs;

                if (netRttUs < bestRttUs) {
                    bestRttUs = netRttUs;
                    bestNtpEpochUs = ntpAtT4Us;
                    bestElapsedNs = t4MonoNs;
                    bestOffsetMs = offsetUs / 1000.0;
                }
            } catch (Exception e) {
                lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }

        if (bestRttUs < Double.MAX_VALUE) {
            boolean wasSynced = mSynced;
            mBaseNtpEpochUs = bestNtpEpochUs;
            mBaseElapsedNs = bestElapsedNs;
            mLastOffsetMs = bestOffsetMs;
            mLastRttMs = bestRttUs / 1000.0;
            mLastSyncWallMs = System.currentTimeMillis();
            mLastError = "";
            mSynced = true;
            if (!wasSynced && mLogger != null) {
                mLogger.log(String.format(java.util.Locale.US,
                        "[+] Reloj NTP sincronizado con %s (offset=%.2f ms, rtt=%.2f ms)",
                        mServer, mLastOffsetMs, mLastRttMs));
            }
            return true;
        } else {
            mLastError = lastErr;
            if (!mSynced && mLogger != null) {
                mLogger.log("[-] NTP sync falló (" + mServer + "): " + lastErr);
            }
            return false;
        }
    }

    private static void writeNtpTimestamp(byte[] buf, int offset, long ntp64) {
        buf[offset]     = (byte) ((ntp64 >>> 56) & 0xFF);
        buf[offset + 1] = (byte) ((ntp64 >>> 48) & 0xFF);
        buf[offset + 2] = (byte) ((ntp64 >>> 40) & 0xFF);
        buf[offset + 3] = (byte) ((ntp64 >>> 32) & 0xFF);
        buf[offset + 4] = (byte) ((ntp64 >>> 24) & 0xFF);
        buf[offset + 5] = (byte) ((ntp64 >>> 16) & 0xFF);
        buf[offset + 6] = (byte) ((ntp64 >>> 8) & 0xFF);
        buf[offset + 7] = (byte) (ntp64 & 0xFF);
    }

    private static long readNtpTimestamp(byte[] buf, int offset) {
        long val = 0;
        for (int i = 0; i < 8; i++) {
            val = (val << 8) | (buf[offset + i] & 0xFFL);
        }
        return val;
    }

    private static long ntp64ToUnixUs(long ntp64) {
        long ntpSecs = (ntp64 >>> 32) & 0xFFFFFFFFL;
        long ntpFrac = ntp64 & 0xFFFFFFFFL;
        long unixSecs = ntpSecs - NTP_UNIX_EPOCH_OFFSET_SECS;
        long us = (ntpFrac * 1_000_000L) >>> 32;
        return unixSecs * 1_000_000L + us;
    }
}
