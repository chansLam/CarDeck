package com.android.systemui.carplay;

import com.android.systemui.carplay.airplay.VideoCodec;
import com.android.systemui.carplay.media.MediaAudioBuffer;
import com.android.systemui.carplay.media.MediaCodecSupport;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-function unit tests covering CarPlay video Annex-B / IDR parsing and audio buffer planning.
 */
public class CarPlayMediaPipelinePolicyTest {

    @Test
    public void h264AvccToAnnexBReusesScratchAndDetectsIdr() {
        // Length-prefixed IDR NAL (length=4, header=0x65)
        byte[] avccIdr = new byte[] { 0x00, 0x00, 0x00, 0x04, 0x65, (byte) 0x88, (byte) 0x84, 0x21 };
        byte[] scratch = new byte[32];

        MediaCodecSupport.AnnexB annex = MediaCodecSupport.INSTANCE.toAnnexBFrame(avccIdr, avccIdr.length, scratch);
        assertEquals(8, annex.getLength());
        assertTrue("scratch buffer should be reused without allocation", annex.getBytes() == scratch);
        assertTrue("IDR frame must be recognized as random access",
                MediaCodecSupport.INSTANCE.isRandomAccess(annex.getBytes(), VideoCodec.H264, annex.getLength()));

        // Length-prefixed P-frame NAL (length=4, header=0x41)
        byte[] avccP = new byte[] { 0x00, 0x00, 0x00, 0x04, 0x41, (byte) 0x9A, 0x22, 0x11 };
        MediaCodecSupport.AnnexB annexP = MediaCodecSupport.INSTANCE.toAnnexBFrame(avccP, avccP.length, scratch);
        assertEquals(8, annexP.getLength());
        assertFalse("P-frame must not be mistaken for random access",
                MediaCodecSupport.INSTANCE.isRandomAccess(annexP.getBytes(), VideoCodec.H264, annexP.getLength()));
    }

    @Test
    public void h264AvcParameterSetsExtractSpsAndPps() {
        byte[] sps = new byte[] { 0x67, 0x42, (byte) 0xC0, 0x1E };
        byte[] pps = new byte[] { 0x68, (byte) 0xCE };
        byte[] avcC = new byte[] {
                0x01, 0x42, (byte) 0xC0, 0x1E, (byte) 0xFF, (byte) 0xE1,
                0x00, (byte) sps.length, sps[0], sps[1], sps[2], sps[3],
                0x01, 0x00, (byte) pps.length, pps[0], pps[1]
        };
        kotlin.Pair<byte[], byte[]> sets = MediaCodecSupport.INSTANCE.avcParameterSets(avcC);
        assertEquals(sps.length, sets.getFirst().length);
        assertEquals(pps.length, sets.getSecond().length);
        assertEquals(0x67, sets.getFirst()[0] & 0xff);
        assertEquals(0x68, sets.getSecond()[0] & 0xff);
    }

    @Test
    public void audioBufferPlanProvidesSufficientHeadroomAndBoundedStart() {
        MediaAudioBuffer.Plan mediaPlan = MediaAudioBuffer.INSTANCE.plan(
                true, 48000, 2, 7680, MediaAudioBuffer.DEFAULT_MILLIS);
        assertTrue("track buffer must exceed start threshold for burst headroom",
                mediaPlan.getTrackBufferBytes() > mediaPlan.getStartBytes());
        assertEquals(96000, mediaPlan.getStartBytes());
        assertEquals(134400, mediaPlan.getTrackBufferBytes());

        int boundedStart = MediaAudioBuffer.INSTANCE.startBytesFor(192000, 65536, 2048);
        assertEquals(63488, boundedStart);
    }
}
