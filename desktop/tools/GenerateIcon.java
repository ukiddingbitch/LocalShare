import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Code-native rendering of the exact Android vector; no bitmap tracing or AI. */
public final class GenerateIcon {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final int[] SIZES = {16, 24, 32, 48, 64, 128, 256, 512};
    private record VectorPath(Path2D.Double path, Color fill, Color stroke, float width) {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Supply Android vector XML and output directory");
        System.setProperty("java.awt.headless", "true");
        Path source = Path.of(args[0]); Path output = Path.of(args[1]);
        Files.createDirectories(output);
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var document = factory.newDocumentBuilder().parse(source.toFile());
        Element root = document.getDocumentElement();
        double width = Double.parseDouble(root.getAttributeNS(ANDROID, "viewportWidth"));
        double height = Double.parseDouble(root.getAttributeNS(ANDROID, "viewportHeight"));
        if (width != 48 || height != 48) throw new IllegalArgumentException("Expected canonical 48x48 viewport");
        List<VectorPath> paths = new ArrayList<>();
        var nodes = root.getElementsByTagName("path");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element node = (Element) nodes.item(i);
            String stroke = node.getAttributeNS(ANDROID, "strokeColor");
            if (!stroke.isEmpty() && (!node.getAttributeNS(ANDROID, "strokeLineCap").equals("round") || !node.getAttributeNS(ANDROID, "strokeLineJoin").equals("round")))
                throw new IllegalArgumentException("Only the canonical round stroke is supported");
            paths.add(new VectorPath(parse(node.getAttributeNS(ANDROID, "pathData")), color(node.getAttributeNS(ANDROID, "fillColor")),
                color(stroke), stroke.isEmpty() ? 0 : Float.parseFloat(node.getAttributeNS(ANDROID, "strokeWidth"))));
        }
        List<byte[]> icoImages = new ArrayList<>();
        StringBuilder manifest = new StringBuilder("{\n  \"source\": \"artwork/ic_localshare.xml\",\n  \"source_sha256\": \"").append(hash(Files.readAllBytes(source))).append("\",\n  \"files\": {\n");
        for (int size : SIZES) {
            int scale = 8;
            BufferedImage large = new BufferedImage(size * scale, size * scale, BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = large.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                graphics.scale(size * scale / width, size * scale / height);
                for (VectorPath path : paths) {
                    if (path.fill != null) { graphics.setColor(path.fill); graphics.fill(path.path); }
                    if (path.stroke != null) { graphics.setColor(path.stroke); graphics.setStroke(new BasicStroke(path.width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)); graphics.draw(path.path); }
                }
            } finally { graphics.dispose(); }
            BufferedImage result = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
            graphics = result.createGraphics();
            try { graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC); graphics.drawImage(large, 0, 0, size, size, null); }
            finally { graphics.dispose(); }
            var bytes = new ByteArrayOutputStream(); ImageIO.write(result, "png", bytes);
            byte[] data = bytes.toByteArray(); String name = "localshare-" + size + ".png";
            Files.write(output.resolve(name), data);
            manifest.append("    \"").append(name).append("\": \"").append(hash(data)).append("\",\n");
            if (size <= 256) icoImages.add(data);
        }
        int headerSize = 6 + icoImages.size() * 16;
        int total = headerSize + icoImages.stream().mapToInt(b -> b.length).sum();
        ByteBuffer ico = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        ico.putShort((short) 0).putShort((short) 1).putShort((short) icoImages.size());
        int offset = headerSize;
        for (int i = 0; i < icoImages.size(); i++) {
            int size = SIZES[i]; byte[] data = icoImages.get(i);
            ico.put((byte) (size == 256 ? 0 : size)).put((byte) (size == 256 ? 0 : size)).put((byte) 0).put((byte) 0)
               .putShort((short) 1).putShort((short) 32).putInt(data.length).putInt(offset);
            offset += data.length;
        }
        icoImages.forEach(ico::put);
        Files.write(output.resolve("localshare.ico"), ico.array());
        manifest.append("    \"localshare.ico\": \"").append(hash(ico.array())).append("\"\n  }\n}\n");
        Files.writeString(output.resolve("manifest.json"), manifest);
        System.out.println("Rendered canonical Android vector at 8 PNG sizes and 7 ICO sizes");
    }

    private static Color color(String value) {
        if (value.isEmpty() || value.equals("@android:color/transparent")) return null;
        if (!value.matches("#[a-fA-F0-9]{6}")) throw new IllegalArgumentException("Unsupported color");
        return Color.decode(value);
    }
    private static String hash(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static Path2D.Double parse(String value) {
        var matcher = Pattern.compile("[MmHhVvLlZz]|[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)").matcher(value);
        List<String> tokens = new ArrayList<>(); while (matcher.find()) tokens.add(matcher.group());
        var path = new Path2D.Double(); double x = 0, y = 0; int index = 0;
        while (index < tokens.size()) {
            char command = tokens.get(index++).charAt(0);
            switch (command) {
                case 'M': x = Double.parseDouble(tokens.get(index++)); y = Double.parseDouble(tokens.get(index++)); path.moveTo(x,y); break;
                case 'h': x += Double.parseDouble(tokens.get(index++)); path.lineTo(x,y); break;
                case 'v': y += Double.parseDouble(tokens.get(index++)); path.lineTo(x,y); break;
                case 'l': x += Double.parseDouble(tokens.get(index++)); y += Double.parseDouble(tokens.get(index++)); path.lineTo(x,y); break;
                case 'z': case 'Z': path.closePath(); break;
                default: throw new IllegalArgumentException("Unsupported canonical vector command: " + command);
            }
        }
        return path;
    }
}
