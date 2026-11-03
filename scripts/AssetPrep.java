import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;

/**
 * 把 AI 生成的猫咪素材转成安卓资源，避免把 30MB 原图塞进 APK。
 *
 * 输入：
 *   D:/x64_local/cat-rest-assets_assets/  图标 1024x1024 + 10 张 1920x1072 休息图
 * 输出：
 *   app/src/main/res/mipmap-*dpi/ic_launcher.png    各密度启动图标
 *   app/src/main/res/drawable-nodpi/tv_banner.png    Android TV 320x180 横幅
 *   app/src/main/res/drawable-nodpi/rest_XX.jpg      10 张休息图，1280 宽 JPEG
 *
 * 用法：javac -d /tmp/asprep scripts/AssetPrep.java && java -cp /tmp/asprep AssetPrep
 */
public class AssetPrep {

    private static final String SRC = "D:/x64_local/cat-rest-assets_assets";
    private static final String RES = "app/src/main/res";

    /** 1024x1024 的那张就是图标 */
    private static final String ICON = "95f93984-miora_edit_image-1793683291797-0-1ba58fc630dd.png";

    public static void main(String[] args) throws Exception {
        File srcDir = new File(SRC);
        File icon = new File(srcDir, ICON);
        if (!icon.isFile()) {
            System.err.println("找不到图标：" + icon);
            System.exit(1);
        }

        int[][] buckets = {
                {48, 0}, {72, 1}, {96, 2}, {144, 3}, {192, 4}
        };
        String[] names = {"mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"};

        BufferedImage iconImg = ImageIO.read(icon);
        System.out.println("图标源：" + iconImg.getWidth() + "x" + iconImg.getHeight());
        for (int i = 0; i < buckets.length; i++) {
            File out = new File(RES, names[i] + "/ic_launcher.png");
            out.getParentFile().mkdirs();
            BufferedImage scaled = scale(iconImg, buckets[i][0], buckets[i][0]);
            ImageIO.write(scaled, "png", out);
            System.out.println("  写入 " + out.getPath() + " " + scaled.getWidth() + "x" + scaled.getHeight());
        }

        // Android TV 横幅：320x180，深色底 + 图标居中，避免被系统拉伸变形
        BufferedImage banner = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
        Graphics2D bg = banner.createGraphics();
        bg.setColor(new java.awt.Color(0x0B0B0D));
        bg.fillRect(0, 0, 320, 180);
        bg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        bg.drawImage(iconImg, 70, 0, 180, 180, null);
        bg.dispose();
        File bannerOut = new File(RES, "drawable-nodpi/tv_banner.png");
        bannerOut.getParentFile().mkdirs();
        ImageIO.write(banner, "png", bannerOut);
        System.out.println("  写入 " + bannerOut.getPath() + " 320x180");

        // 休息图：文件名排序后依次编号
        File[] pngs = srcDir.listFiles((d, n) -> n.toLowerCase().endsWith(".png") && !n.equals(ICON));
        if (pngs == null || pngs.length == 0) {
            System.err.println("没有找到休息图");
            System.exit(1);
        }
        Arrays.sort(pngs);
        int idx = 1;
        for (File png : pngs) {
            BufferedImage img = ImageIO.read(png);
            if (img == null) continue;
            int w = 1280;
            int h = Math.round(img.getHeight() * (1280f / img.getWidth()));
            BufferedImage scaled = scale(img, w, h);
            File out = new File(RES, String.format("drawable-nodpi/rest_%02d.jpg", idx));
            out.getParentFile().mkdirs();
            writeJpeg(scaled, out, 0.85f);
            System.out.printf("  写入 %s %dx%d %.0fKB%n", out.getPath(), w, h, out.length() / 1024.0);
            idx++;
        }
        System.out.println("完成，共 " + (idx - 1) + " 张休息图");
    }

    private static BufferedImage scale(BufferedImage src, int w, int h) {
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        // 透明区域按深色底处理，PNG 转 JPEG 才不会出现白边
        g.setColor(new java.awt.Color(0x0B0B0D));
        g.fillRect(0, 0, w, h);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return dst;
    }

    private static void writeJpeg(BufferedImage img, File out, float quality) throws Exception {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);
        try (FileOutputStream fos = new FileOutputStream(out);
             ImageOutputStream ios = ImageIO.createImageOutputStream(fos)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, null), param);
        }
        writer.dispose();
    }
}
