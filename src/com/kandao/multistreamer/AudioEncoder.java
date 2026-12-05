package com.kandao.multistreamer;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Captura audio del micrófono de la Kandao con AudioRecord y lo codifica en AAC-LC
 * (MediaCodec hardware/software) para inyectarlo como trackID=1 en RtspServer (RFC 3640).
 */
public class AudioEncoder {

    public interface Callback {
        void onAacFrame(byte[] aacAu, long presentationTimeUs);
        void log(String msg);
    }

    private final int mSampleRate;
    private final int mChannels;
    private final int mBitrateBps;
    private final Callback mCallback;

    private volatile boolean mRunning = false;
    private volatile byte[] mAudioSpecificConfig;
    private AudioRecord mAudioRecord;
    private MediaCodec mCodec;
    private Thread mCaptureThread;
    private Thread mDrainThread;

    public AudioEncoder(int sampleRate, int channels, int bitrateKbps, Callback callback) {
        this.mSampleRate = sampleRate;
        this.mChannels = Math.max(1, Math.min(2, channels));
        this.mBitrateBps = Math.max(32, Math.min(256, bitrateKbps)) * 1000;
        this.mCallback = callback;
        this.mAudioSpecificConfig = buildAudioSpecificConfig(this.mSampleRate, this.mChannels);
    }

    public int getSampleRate() {
        return mSampleRate;
    }

    public int getChannels() {
        return mChannels;
    }

    public String getConfigHex() {
        byte[] cfg = mAudioSpecificConfig;
        if (cfg == null || cfg.length == 0) {
            cfg = buildAudioSpecificConfig(mSampleRate, mChannels);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : cfg) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    public boolean start() {
        if (mRunning) return true;
        int channelConfig = (mChannels == 2)
                ? AudioFormat.CHANNEL_IN_STEREO
                : AudioFormat.CHANNEL_IN_MONO;
        int minBuf = AudioRecord.getMinBufferSize(mSampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            mCallback.log("[-] AudioRecord minBufferSize inválido para " + mSampleRate + "Hz");
            return false;
        }
        // Buffer compacto para baja latencia (~40-60 ms)
        int pcmFrameBytes = 1024 * mChannels * 2;
        int bufSize = Math.max(minBuf, pcmFrameBytes * 2);

        try {
            mAudioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    mSampleRate,
                    channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize);
            if (mAudioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                mAudioRecord.release();
                mAudioRecord = new AudioRecord(
                        MediaRecorder.AudioSource.DEFAULT,
                        mSampleRate,
                        channelConfig,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize);
            }
            if (mAudioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                mCallback.log("[-] No se pudo inicializar AudioRecord (" + mSampleRate + "Hz, ch=" + mChannels + ")");
                stop();
                return false;
            }

            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, mSampleRate, mChannels);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, mBitrateBps);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(16384, pcmFrameBytes * 2));

            mCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            mCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            mCodec.start();

            mAudioRecord.startRecording();
            mRunning = true;

            mCaptureThread = new Thread(() -> captureLoop(pcmFrameBytes), "KandaoAudioCap");
            mDrainThread = new Thread(this::drainLoop, "KandaoAudioEnc");
            mCaptureThread.start();
            mDrainThread.start();

            mCallback.log("[+] Audio AAC activo (" + mSampleRate + "Hz, " + mChannels + "ch, "
                    + (mBitrateBps / 1000) + "kbps, cfg=" + getConfigHex() + ")");
            return true;
        } catch (Throwable t) {
            mCallback.log("[-] Error iniciando AudioEncoder: " + t.getMessage());
            stop();
            return false;
        }
    }

    public void stop() {
        mRunning = false;
        if (mAudioRecord != null) {
            try { mAudioRecord.stop(); } catch (Exception ignored) {}
            try { mAudioRecord.release(); } catch (Exception ignored) {}
            mAudioRecord = null;
        }
        if (mCodec != null) {
            try { mCodec.stop(); } catch (Exception ignored) {}
            try { mCodec.release(); } catch (Exception ignored) {}
            mCodec = null;
        }
        mCaptureThread = null;
        mDrainThread = null;
    }

    private void captureLoop(int chunkBytes) {
        byte[] pcm = new byte[chunkBytes];
        while (mRunning && mAudioRecord != null && mCodec != null) {
            try {
                int read = mAudioRecord.read(pcm, 0, pcm.length);
                if (read <= 0) continue;
                long ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                int inIdx = mCodec.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = mCodec.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        int toCopy = Math.min(read, inBuf.remaining());
                        inBuf.put(pcm, 0, toCopy);
                        mCodec.queueInputBuffer(inIdx, 0, toCopy, ptsUs, 0);
                    }
                }
            } catch (Throwable t) {
                if (mRunning) {
                    mCallback.log("[-] Error capturando audio: " + t.getMessage());
                }
                break;
            }
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (mRunning && mCodec != null) {
            try {
                int outIdx = mCodec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    ByteBuffer outBuf = mCodec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        outBuf.get(data);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            mAudioSpecificConfig = data;
                        } else {
                            mCallback.onAacFrame(data, info.presentationTimeUs);
                        }
                    }
                    mCodec.releaseOutputBuffer(outIdx, false);
                }
            } catch (Throwable t) {
                if (mRunning) {
                    mCallback.log("[-] Error drenando AudioEncoder: " + t.getMessage());
                }
                break;
            }
        }
    }

    /**
     * Construye el AudioSpecificConfig estándar de 2 bytes para AAC-LC (ISO 14496-3).
     */
    public static byte[] buildAudioSpecificConfig(int sampleRate, int channels) {
        int[] rates = new int[]{96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        int freqIdx = 3; // 48000 Hz por defecto
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == sampleRate) {
                freqIdx = i;
                break;
            }
        }
        int audioObjectType = 2; // AAC-LC
        int val = (audioObjectType << 11) | (freqIdx << 7) | ((channels & 0x0F) << 3);
        return new byte[]{(byte) ((val >> 8) & 0xFF), (byte) (val & 0xFF)};
    }
}
