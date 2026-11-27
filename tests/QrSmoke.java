import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

final class QrSmoke {
    public static void main(String[] args) throws Exception {
        var image = ImageIO.read(System.in);
        int width = image.getWidth();
        int height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        var encoded = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, height, pixels)));
        var decoded = new QRCodeReader().decode(encoded).getText();
        var digest = MessageDigest.getInstance("SHA-256").digest(decoded.getBytes(StandardCharsets.UTF_8));
        System.out.print(HexFormat.of().formatHex(digest));
    }
}
