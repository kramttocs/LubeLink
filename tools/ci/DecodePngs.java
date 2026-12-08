import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * Decodes each PNG given with Java's own image reader (javax.imageio) and prints "OK <width> <height> <path>" or
 * "FAIL <path>: <reason>". Exits 1 if any picture cannot be fully decoded. Run as a single-file program:
 *
 *     java tools/ci/DecodePngs.java <picture>...
 *
 * tools/ci/check_screenshots.py runs it after its own structural checks, so every screen-tour picture is opened by a
 * maintained decoder, not only read by the checker.
 */
public class DecodePngs {
    public static void main(String[] args) {
        int failed = 0;
        for (String path : args) {
            try {
                BufferedImage image = ImageIO.read(new File(path));
                if (image == null) throw new IllegalStateException("no reader accepted it");
                // Touch every row so a decoder that reads lazily still decodes the whole image.
                int[] row = new int[image.getWidth()];
                for (int y = 0; y < image.getHeight(); y++) image.getRGB(0, y, image.getWidth(), 1, row, 0, image.getWidth());
                System.out.println("OK " + image.getWidth() + " " + image.getHeight() + " " + path);
            } catch (Exception | Error e) {
                failed++;
                System.out.println("FAIL " + path + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
