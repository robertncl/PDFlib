// Writes rgb.jpg and gray.jpg with Java's built-in ImageIO, since Python's
// standard library cannot encode JPEG. Run from this directory with:
//   java make_jpegs.java
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

public class make_jpegs {
    public static void main(String[] args) throws Exception {
        BufferedImage rgb = new BufferedImage(16, 8, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 16; x++) {
                rgb.setRGB(x, y, x < 8 ? 0xFF0000 : 0x0000FF); // left half red, right half blue
            }
        }
        ImageIO.write(rgb, "jpg", new File("rgb.jpg"));
        BufferedImage gray = new BufferedImage(8, 8, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                gray.getRaster().setSample(x, y, 0, 128);
            }
        }
        ImageIO.write(gray, "jpg", new File("gray.jpg"));
    }
}
