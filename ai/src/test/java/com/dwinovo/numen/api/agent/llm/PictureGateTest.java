package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.llm.PictureGate.Admission;
import com.dwinovo.numen.api.agent.provider.Picture;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 收图的门:线内的原样放行,超边的缩边,超字节的降质量、再缩,PNG 与 JPEG 取小,像素与编好的图走同一套编法,读不成图的不收。 */
class PictureGateTest {

    /** 一张全是噪点的图:哪种编码都压不小,用来把字节数顶上去。 */
    private static BufferedImage noise(int width, int height, int type) {
        BufferedImage image = new BufferedImage(width, height, type);
        Random random = new Random(7);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, random.nextInt());
            }
        }
        return image;
    }

    private static Picture picture(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, bytes));
        return new Picture("image/" + format, bytes.toByteArray());
    }

    private static BufferedImage decoded(Picture picture) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(picture.data()));
    }

    private static Admission.Admitted admitted(Admission admission) {
        return assertInstanceOf(Admission.Admitted.class, admission, String.valueOf(admission));
    }

    /** 几块纯色:PNG 压得极小,JPEG 比不过。 */
    private static BufferedImage flat(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, width, height);
        graphics.setColor(Color.BLUE);
        graphics.fillRect(width / 2, 0, width - width / 2, height / 2);
        graphics.dispose();
        return image;
    }

    @Test
    void compactChatShrinksLargeScreenshotsWithoutChangingTheNormalLimit() throws IOException {
        Picture src = picture(flat(1600, 900), "png");
        assertEquals(1600, decoded(admitted(PictureGate.admit(src)).picture()).getWidth());
        Picture small = admitted(PictureGate.admitCompact(src)).picture();
        assertEquals(1280, decoded(small).getWidth());
        assertEquals(720, decoded(small).getHeight());
        assertTrue(small.data().length <= 256 * 1024);
        assertInstanceOf(Admission.Refused.class, PictureGate.admitCompact(new Picture("image/png", pngHeader(9000, 9000))));
    }

    @Test
    void aPictureWithinBothLimitsGoesThroughUntouched() throws IOException {
        Picture picture = picture(noise(PictureGate.MAX_EDGE, 40, BufferedImage.TYPE_INT_RGB), "jpeg");

        Admission.Admitted admitted = admitted(PictureGate.admit(picture));

        assertSame(picture, admitted.picture(), "the very same bytes, not a re-encoding");
        assertEquals("", admitted.note());
    }

    @Test
    void aFormatTheProtocolsDoNotCarryIsEncodedEvenWithinTheLines() throws IOException {
        for (String format : new String[] {"bmp", "tiff"}) {
            Picture picture = picture(noise(30, 20, BufferedImage.TYPE_INT_RGB), format);

            Admission.Admitted admitted = admitted(PictureGate.admit(picture));

            assertTrue(admitted.picture().mediaType().equals("image/png") || admitted.picture().mediaType().equals("image/jpeg"), format);
            BufferedImage sent = decoded(admitted.picture());
            assertEquals(30, sent.getWidth(), format);
            assertEquals("", admitted.note(), format);
        }
    }

    @Test
    void theMediaTypeComesFromTheBytesNotFromTheLabel() throws IOException {
        Picture png = picture(noise(30, 20, BufferedImage.TYPE_INT_RGB), "png");

        Picture mislabelled = new Picture("image/jpeg", png.data());

        Admission.Admitted admitted = admitted(PictureGate.admit(mislabelled));

        assertEquals("image/png", admitted.picture().mediaType());
        assertSame(mislabelled.data(), admitted.picture().data(), "the very same bytes");
    }

    @Test
    void aPictureOverTheEdgeIsScaledDownKeepingItsShapeAndSaysSo() throws IOException {
        Picture picture = picture(noise(600, 30, BufferedImage.TYPE_INT_RGB), "jpeg");

        Admission.Admitted admitted = admitted(PictureGate.admit(picture, 400, PictureGate.MAX_BYTES));

        BufferedImage sent = decoded(admitted.picture());
        assertEquals(400, sent.getWidth());
        assertEquals(20, sent.getHeight());
        assertEquals("[Picture: original 600x30, shown at 400x20.]", admitted.note());
    }

    @Test
    void aTallPictureIsHeldToTheEdgeOnItsHeight() throws IOException {
        Picture picture = picture(noise(30, 600, BufferedImage.TYPE_INT_RGB), "png");

        BufferedImage sent = decoded(admitted(PictureGate.admit(picture, 400, PictureGate.MAX_BYTES)).picture());

        assertEquals(20, sent.getWidth());
        assertEquals(400, sent.getHeight());
    }

    @Test
    void aPictureOverTheBytesAloneDropsQualityKeepsItsSizeAndSaysNothing() throws IOException {
        Picture png = picture(noise(200, 200, BufferedImage.TYPE_INT_RGB), "png");

        // 噪点的 PNG 约 120 KB;线放在它之下,JPEG 比它小。
        Admission.Admitted admitted = admitted(PictureGate.admit(png, PictureGate.MAX_EDGE, png.data().length - 1));

        assertEquals("image/jpeg", admitted.picture().mediaType());
        assertTrue(admitted.picture().data().length < png.data().length);
        BufferedImage sent = decoded(admitted.picture());
        assertEquals(200, sent.getWidth());
        assertEquals(200, sent.getHeight());
        assertEquals("", admitted.note(), "the size did not change, so there is nothing to tell her");
    }

    @Test
    void whenNoQualityFitsThePictureShrinksUntilItDoes() throws IOException {
        Picture png = picture(noise(400, 200, BufferedImage.TYPE_INT_RGB), "png");
        int limit = 6_000;

        Admission.Admitted admitted = admitted(PictureGate.admit(png, PictureGate.MAX_EDGE, limit));

        assertTrue(admitted.picture().data().length <= limit, admitted.picture().data().length + " bytes");
        BufferedImage sent = decoded(admitted.picture());
        assertTrue(sent.getWidth() < 400, "narrower than it was: " + sent.getWidth());
        assertEquals(2.0, sent.getWidth() / (double) sent.getHeight(), 0.05, "still twice as wide as tall");
        assertEquals("[Picture: original 400x200, shown at " + sent.getWidth() + "x" + sent.getHeight() + ".]", admitted.note());
    }

    @Test
    void pixelsAreEncodedByTheSameRuleAndTheSmallerOfPngAndJpegWins() throws IOException {
        Admission.Admitted flat = admitted(PictureGate.encode(flat(300, 200), 250, PictureGate.MAX_BYTES));
        Admission.Admitted noisy = admitted(PictureGate.encode(noise(200, 200, BufferedImage.TYPE_INT_RGB), 250, 60_000));

        assertEquals("image/png", flat.picture().mediaType());
        assertEquals(250, decoded(flat.picture()).getWidth());
        assertEquals("[Picture: original 300x200, shown at 250x167.]", flat.note());
        assertEquals("image/jpeg", noisy.picture().mediaType());
        assertEquals("", noisy.note(), "pixels inside the lines keep their size");
    }

    @Test
    void aPictureWithTransparencyStillComesOutReadable() throws IOException {
        Picture picture = picture(noise(300, 50, BufferedImage.TYPE_INT_ARGB), "png");

        BufferedImage sent = decoded(admitted(PictureGate.admit(picture, 250, PictureGate.MAX_BYTES)).picture());

        assertEquals(250, sent.getWidth());
    }

    @Test
    void bytesThatAreNotAnImageAreRefusedWithTheReason() {
        Admission admission = PictureGate.admit(new Picture("image/jpeg", new byte[] {9, 8, 7, (byte) 200}));

        Admission.Refused refused = assertInstanceOf(Admission.Refused.class, admission);
        assertEquals("the picture is not in an image format that can be read", refused.why());
    }

    @Test
    void aPictureThatCannotGetUnderTheLimitIsRefused() throws IOException {
        Picture png = picture(noise(40, 40, BufferedImage.TYPE_INT_RGB), "png");

        Admission admission = PictureGate.admit(png, PictureGate.MAX_EDGE, 10);

        Admission.Refused refused = assertInstanceOf(Admission.Refused.class, admission);
        assertEquals("the picture could not be made small enough to send", refused.why());
    }

    @Test
    void aPictureOverThePixelCapIsRefusedBeforeDecoding() throws IOException {
        Picture png = picture(noise(20, 20, BufferedImage.TYPE_INT_RGB), "png");

        Admission admission = PictureGate.admit(png, 10, PictureGate.MAX_BYTES, 100L);

        Admission.Refused refused = assertInstanceOf(Admission.Refused.class, admission);
        assertTrue(refused.why().contains("20x20"), refused.why());
    }

    @Test
    void aHugePngHeaderIsRefusedWithoutDecodingPixels() throws IOException {
        byte[] headerOnly = pngHeader(20_000, 20_000);

        Admission admission = PictureGate.admit(new Picture("image/png", headerOnly));

        Admission.Refused refused = assertInstanceOf(Admission.Refused.class, admission);
        assertTrue(refused.why().contains("20000x20000"), refused.why());
    }

    private static byte[] pngHeader(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] ihdrData = new byte[13];
        java.nio.ByteBuffer.wrap(ihdrData).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        writeChunk(out, new byte[] {'I', 'H', 'D', 'R'}, ihdrData);
        writeChunk(out, new byte[] {'I', 'E', 'N', 'D'}, new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, byte[] type, byte[] data) throws IOException {
        out.write(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
        out.write(type);
        out.write(data);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(type);
        crc.update(data);
        out.write(java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
