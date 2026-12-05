package com.kandao.multistreamer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Muxer liviano de H.264 Annex-B a Fragmented MP4 (fMP4 / ISO-BMFF) para reproducir
 * directamente en navegadores mediante <video> + MediaSource (MSE) o streaming HTTP.
 */
public class Fmp4Muxer {

    public static final int TIMESCALE = 90000;

    public static class SpsPps {
        public final byte[] sps;
        public final byte[] pps;
        public final String codecString; // ej. avc1.42e028

        public SpsPps(byte[] sps, byte[] pps) {
            this.sps = sps;
            this.pps = pps;
            if (sps != null && sps.length >= 4) {
                this.codecString = String.format("avc1.%02x%02x%02x",
                        sps[1] & 0xFF, sps[2] & 0xFF, sps[3] & 0xFF);
            } else {
                this.codecString = "avc1.42e01f";
            }
        }
    }

    /**
     * Extrae todos los NALUs de un buffer Annex-B (separadores 00 00 01 o 00 00 00 01).
     */
    public static List<byte[]> splitAnnexBNalus(byte[] data) {
        List<byte[]> nalus = new ArrayList<>();
        if (data == null || data.length < 4) return nalus;

        int i = 0;
        int naluStart = -1;
        while (i < data.length) {
            int scLen = startCodeLen(data, i);
            if (scLen > 0) {
                if (naluStart >= 0 && i > naluStart) {
                    nalus.add(Arrays.copyOfRange(data, naluStart, i));
                }
                i += scLen;
                naluStart = i;
            } else {
                i++;
            }
        }
        if (naluStart >= 0 && naluStart < data.length) {
            nalus.add(Arrays.copyOfRange(data, naluStart, data.length));
        }
        return nalus;
    }

    private static int startCodeLen(byte[] data, int pos) {
        if (pos + 3 < data.length && data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 0 && data[pos + 3] == 1) {
            return 4;
        }
        if (pos + 2 < data.length && data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 1) {
            return 3;
        }
        return 0;
    }

    public static SpsPps extractSpsPps(byte[] configData) {
        byte[] sps = null;
        byte[] pps = null;
        for (byte[] nalu : splitAnnexBNalus(configData)) {
            if (nalu.length == 0) continue;
            int type = nalu[0] & 0x1F;
            if (type == 7 && sps == null) sps = nalu;
            else if (type == 8 && pps == null) pps = nalu;
        }
        if (sps == null || pps == null) return null;
        return new SpsPps(sps, pps);
    }

    /**
     * Genera el segmento de inicialización fMP4 (ftyp + moov).
     */
    public static byte[] buildInitSegment(SpsPps spsPps, int width, int height) throws IOException {
        byte[] ftyp = box("ftyp", out -> {
            out.writeBytes("isom");
            out.writeInt(0x200);
            out.writeBytes("isom");
            out.writeBytes("iso6");
            out.writeBytes("mp41");
            out.writeBytes("avc1");
        });

        byte[] mvhd = fullBox("mvhd", 0, 0, out -> {
            out.writeInt(0); // creation_time
            out.writeInt(0); // modification_time
            out.writeInt(TIMESCALE);
            out.writeInt(0); // duration (0 = live/unknown)
            out.writeInt(0x00010000); // rate 1.0
            out.writeShort(0x0100);   // volume 1.0
            out.writeShort(0);
            out.writeLong(0);
            writeUnityMatrix(out);
            for (int i = 0; i < 6; i++) out.writeInt(0);
            out.writeInt(2); // next_track_ID
        });

        byte[] tkhd = fullBox("tkhd", 0, 0x000003, out -> {
            out.writeInt(0);
            out.writeInt(0);
            out.writeInt(1); // track_ID
            out.writeInt(0);
            out.writeInt(0); // duration
            out.writeLong(0);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(0);
            writeUnityMatrix(out);
            out.writeInt(width << 16);
            out.writeInt(height << 16);
        });

        byte[] mdhd = fullBox("mdhd", 0, 0, out -> {
            out.writeInt(0);
            out.writeInt(0);
            out.writeInt(TIMESCALE);
            out.writeInt(0);
            out.writeShort(0x55C4); // und
            out.writeShort(0);
        });

        byte[] hdlr = fullBox("hdlr", 0, 0, out -> {
            out.writeInt(0);
            out.writeBytes("vide");
            out.writeInt(0);
            out.writeInt(0);
            out.writeInt(0);
            out.write("VideoHandler\0".getBytes(StandardCharsets.UTF_8));
        });

        byte[] vmhd = fullBox("vmhd", 0, 1, out -> {
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(0);
        });

        byte[] urlBox = fullBox("url ", 0, 1, out -> {});
        byte[] dref = fullBox("dref", 0, 0, out -> {
            out.writeInt(1);
            out.write(urlBox);
        });
        byte[] dinf = box("dinf", out -> out.write(dref));

        byte[] avcC = box("avcC", out -> {
            out.writeByte(1); // configurationVersion
            out.writeByte(spsPps.sps.length > 1 ? spsPps.sps[1] : 0x42);
            out.writeByte(spsPps.sps.length > 2 ? spsPps.sps[2] : (byte) 0xE0);
            out.writeByte(spsPps.sps.length > 3 ? spsPps.sps[3] : 0x1F);
            out.writeByte(0xFF); // 4-byte NALU length size
            out.writeByte(0xE1); // 1 SPS
            out.writeShort(spsPps.sps.length);
            out.write(spsPps.sps);
            out.writeByte(1); // 1 PPS
            out.writeShort(spsPps.pps.length);
            out.write(spsPps.pps);
        });

        byte[] avc1 = box("avc1", out -> {
            out.write(new byte[6]);
            out.writeShort(1); // data_reference_index
            out.write(new byte[16]);
            out.writeShort(width);
            out.writeShort(height);
            out.writeInt(0x00480000); // horizresolution 72 dpi
            out.writeInt(0x00480000); // vertresolution 72 dpi
            out.writeInt(0);
            out.writeShort(1); // frame_count
            out.write(new byte[32]); // compressorname
            out.writeShort(0x0018); // depth
            out.writeShort(0xFFFF); // pre_defined
            out.write(avcC);
        });

        byte[] stsd = fullBox("stsd", 0, 0, out -> {
            out.writeInt(1);
            out.write(avc1);
        });
        byte[] stts = fullBox("stts", 0, 0, out -> out.writeInt(0));
        byte[] stsc = fullBox("stsc", 0, 0, out -> out.writeInt(0));
        byte[] stsz = fullBox("stsz", 0, 0, out -> {
            out.writeInt(0);
            out.writeInt(0);
        });
        byte[] stco = fullBox("stco", 0, 0, out -> out.writeInt(0));

        byte[] stbl = box("stbl", out -> {
            out.write(stsd);
            out.write(stts);
            out.write(stsc);
            out.write(stsz);
            out.write(stco);
        });

        byte[] minf = box("minf", out -> {
            out.write(vmhd);
            out.write(dinf);
            out.write(stbl);
        });

        byte[] mdia = box("mdia", out -> {
            out.write(mdhd);
            out.write(hdlr);
            out.write(minf);
        });

        byte[] trak = box("trak", out -> {
            out.write(tkhd);
            out.write(mdia);
        });

        byte[] trex = fullBox("trex", 0, 0, out -> {
            out.writeInt(1); // track_ID
            out.writeInt(1); // default_sample_description_index
            out.writeInt(TIMESCALE / 25); // default_sample_duration
            out.writeInt(0); // default_sample_size
            out.writeInt(0); // default_sample_flags
        });
        byte[] mvex = box("mvex", out -> out.write(trex));

        byte[] moov = box("moov", out -> {
            out.write(mvhd);
            out.write(trak);
            out.write(mvex);
        });

        ByteArrayOutputStream result = new ByteArrayOutputStream(ftyp.length + moov.length);
        result.write(ftyp);
        result.write(moov);
        return result.toByteArray();
    }

    /**
     * Genera un fragmento de media (moof + mdat) para un frame H.264 Annex-B.
     */
    public static byte[] buildMediaSegment(int seqNum, long baseDecodeTime, int duration,
                                           byte[] annexBFrame, boolean isKeyFrame) throws IOException {
        // Convertir Annex-B a AVCC (4-byte length prefix), omitiendo SPS/PPS repetidos
        ByteArrayOutputStream avcc = new ByteArrayOutputStream(annexBFrame.length + 16);
        DataOutputStream avccOut = new DataOutputStream(avcc);
        for (byte[] nalu : splitAnnexBNalus(annexBFrame)) {
            if (nalu.length == 0) continue;
            int type = nalu[0] & 0x1F;
            if (type == 7 || type == 8) continue; // SPS/PPS ya están en avcC
            avccOut.writeInt(nalu.length);
            avccOut.write(nalu);
        }
        byte[] sampleBytes = avcc.toByteArray();
        if (sampleBytes.length == 0) return null;

        byte[] mfhd = fullBox("mfhd", 0, 0, out -> out.writeInt(seqNum));

        // tfhd: default-base-is-moof (0x020000) | default-sample-duration-present (0x000008)
        byte[] tfhd = fullBox("tfhd", 0, 0x020008, out -> {
            out.writeInt(1); // track_ID
            out.writeInt(duration);
        });

        // tfdt version 1 (64-bit baseMediaDecodeTime)
        byte[] tfdt = fullBox("tfdt", 1, 0, out -> out.writeLong(baseDecodeTime));

        // trun flags: data-offset-present (0x000001) | sample-size-present (0x000200) | sample-flags-present (0x000400)
        // Tamaño de trun = 12 (fullbox) + 4 (sample_count) + 4 (data_offset) + 4 (size) + 4 (flags) = 28 bytes
        // Tamaño de traf = 8 + tfhd.length + tfdt.length + 28
        // Tamaño de moof = 8 + mfhd.length + trafLen
        // data_offset = moofLen + 8 (cabecera de mdat)
        int trunLen = 28;
        int trafLen = 8 + tfhd.length + tfdt.length + trunLen;
        int moofLen = 8 + mfhd.length + trafLen;
        int dataOffset = moofLen + 8;

        int sampleFlags = isKeyFrame ? 0x02000000 : 0x01010000;
        byte[] trun = fullBox("trun", 0, 0x000601, out -> {
            out.writeInt(1); // sample_count
            out.writeInt(dataOffset);
            out.writeInt(sampleBytes.length);
            out.writeInt(sampleFlags);
        });

        byte[] traf = box("traf", out -> {
            out.write(tfhd);
            out.write(tfdt);
            out.write(trun);
        });

        byte[] moof = box("moof", out -> {
            out.write(mfhd);
            out.write(traf);
        });

        byte[] mdat = box("mdat", out -> out.write(sampleBytes));

        ByteArrayOutputStream result = new ByteArrayOutputStream(moof.length + mdat.length);
        result.write(moof);
        result.write(mdat);
        return result.toByteArray();
    }

    private interface BoxWriter {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] box(String type, BoxWriter writer) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream bodyOut = new DataOutputStream(body);
        writer.write(bodyOut);
        bodyOut.flush();
        byte[] content = body.toByteArray();

        ByteArrayOutputStream full = new ByteArrayOutputStream(8 + content.length);
        DataOutputStream fullOut = new DataOutputStream(full);
        fullOut.writeInt(8 + content.length);
        fullOut.writeBytes(type);
        fullOut.write(content);
        fullOut.flush();
        return full.toByteArray();
    }

    private static byte[] fullBox(String type, int version, int flags, BoxWriter writer) throws IOException {
        return box(type, out -> {
            out.writeInt(((version & 0xFF) << 24) | (flags & 0x00FFFFFF));
            writer.write(out);
        });
    }

    private static void writeUnityMatrix(DataOutputStream out) throws IOException {
        out.writeInt(0x00010000);
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(0x00010000);
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(0);
        out.writeInt(0x40000000);
    }
}
