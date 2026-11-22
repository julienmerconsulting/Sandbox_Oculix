import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Same raw detection as propose_images v2.py, in Java, both models through ONNX Runtime.
 *
 * v3 (OmniParser icon_detect, YOLOv9-E): full view, plus 640 tiles with 80 px overlap when the image
 * is larger than 640; letterbox 640 on grey 114 with a PIL-identical LANCZOS resize; conf 0.05;
 * NMS IoU 0.7. OmDet-Turbo: 640 tiles, each enlarged x2 LANCZOS, then the DETR processor resize to
 * 640x640 BILINEAR and ImageNet normalisation; text side read from the export (5 fixed words);
 * score 0.1, top 900 like the Hugging Face post-processing, no NMS (nms_threshold=1.0).
 * The selection (select_models) and the contours run next, through the OpenCV of the OculiX API
 * jar (Apertix): the kept regions are drawn on {@code <name>_proposed.png} and written, with the
 * rejected and the raw ones, to {@code <name>_proposed.json}.
 *
 * For every image it prints the same counters as propose_images v2.py, the time per pass, and the
 * matching against the "raw" list of the Python JSON when there is one (same source, IoU >= 0.9).
 *
 * The five paths below are the local defaults; each can be replaced by a -D property (bench.here,
 * bench.v3, bench.omdet, bench.images, bench.python), which is how the CI workflow runs it.
 *
 * java --enable-native-access=ALL-UNNAMED -cp "onnxruntime-1.31.1.jar;oculixapi-...-complete-win.jar"
 *      OnnxBench.java [--only dir] [--threads 4]
 */
public class OnnxBench {

    /** A path given by -D{@code property}=..., or the local default when the property is not set. */
    static Path at(String property, Path fallback) {
        String value = System.getProperty(property);
        return value == null || value.isBlank() ? fallback : Paths.get(value);
    }

    static final Path NETTOYER = Paths.get("C:\\Users\\DELL\\SikuliX_VNC_optimized\\.claude\\A NETTOYER");
    /** -Dbench.here: working folder, receives cache/ (optimised models) and out/ (results, run.log). */
    static final Path HERE = at("bench.here", NETTOYER.resolve("onnx-java-bench"));
    /** -Dbench.v3: the icon_detect v3 model.onnx. */
    static final Path V3_MODEL = at("bench.v3", NETTOYER.resolve("icon_detect_v3\\model.onnx"));
    /** -Dbench.omdet: folder of the OmDet-Turbo export (onnx, json manifest, three .bin tensors). */
    static final Path OMDET_DIR = at("bench.omdet", Paths.get("C:\\Users\\DELL\\SikuliX_VNC_optimized\\tmp\\omdet-onnx\\out"));
    /** -Dbench.images: root folder of the images to process (png, jpg), walked recursively. */
    static final Path ROOT = at("bench.images", Paths.get("C:\\Users\\DELL\\SikuliX_VNC_optimized\\tmp\\bench-detecteur"));
    /** -Dbench.python: folder of the Python JSON to compare with; no file there, no comparison. */
    static final Path PYTHON_OUT = at("bench.python", NETTOYER.resolve("bench-detecteur-lot\\out"));

    static final String[] VOCAB = {"object", "symbol", "pictogram", "small picture", "graphic element"};
    static final String[] V3_OUTPUTS = {"logits_8", "dist_8", "logits_16", "dist_16", "logits_32", "dist_32"};
    static final int[] STRIDES = {8, 16, 32};
    static final int SIZE = 640, TILE = 640, OVERLAP = 80;
    static final float V3_CONF = 0.05f, OMDET_CONF = 0.1f, V3_IOU = 0.7f;
    static final float[] MEAN = {123.675f, 116.28f, 103.53f};
    static final float[] STD = {58.395f, 57.12f, 57.375f};
    static final int BILINEAR = 0, LANCZOS = 1;

    static PrintStream log;

    // ------------------------------------------------------------------ journal

    static void say(String format, Object... args) {
        String line = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS")) + "  "
                + String.format(Locale.ROOT, format, args);
        System.out.println(line);
        log.println(line);
        log.flush();
    }

    static double seconds(long t0) {
        return (System.nanoTime() - t0) / 1e9;
    }

    // ------------------------------------------------------------------ image, PIL-identical resampling

    /** RGB image, 8 bits per channel, interleaved. */
    static final class Img {
        final int w, h;
        final int[] px;

        Img(int w, int h) {
            this.w = w;
            this.h = h;
            this.px = new int[w * h * 3];
        }

        int get(int x, int y, int c) {
            return px[(y * w + x) * 3 + c];
        }

        Img crop(int x0, int y0, int x1, int y1) {
            Img out = new Img(x1 - x0, y1 - y0);
            for (int y = 0; y < out.h; y++) {
                System.arraycopy(px, ((y0 + y) * w + x0) * 3, out.px, y * out.w * 3, out.w * 3);
            }
            return out;
        }
    }

    static Img load(Path file) throws IOException {
        BufferedImage bi = ImageIO.read(file.toFile());
        Img img = new Img(bi.getWidth(), bi.getHeight());
        int[] argb = bi.getRGB(0, 0, img.w, img.h, null, 0, img.w);
        for (int i = 0; i < argb.length; i++) {
            img.px[3 * i] = (argb[i] >> 16) & 0xff;
            img.px[3 * i + 1] = (argb[i] >> 8) & 0xff;
            img.px[3 * i + 2] = argb[i] & 0xff;
        }
        return img;
    }

    static double filter(int kind, double x) {
        if (kind == BILINEAR) {
            x = Math.abs(x);
            return x < 1.0 ? 1.0 - x : 0.0;
        }
        return (x >= -3.0 && x < 3.0) ? sinc(x) * sinc(x / 3.0) : 0.0;
    }

    static double sinc(double x) {
        if (x == 0.0) return 1.0;
        x *= Math.PI;
        return Math.sin(x) / x;
    }

    static final int PRECISION_BITS = 32 - 8 - 2;

    /** Pillow precompute_coeffs + normalize_coeffs_8bpc. bounds[2i] = xmin, bounds[2i+1] = count. */
    static int[][] coefficients(int inSize, int outSize, int kind, int[] bounds) {
        double scale = (double) inSize / outSize;
        double filterscale = Math.max(scale, 1.0);
        double support = (kind == LANCZOS ? 3.0 : 1.0) * filterscale;
        double ss = 1.0 / filterscale;
        int[][] kk = new int[outSize][];
        for (int xx = 0; xx < outSize; xx++) {
            double center = (xx + 0.5) * scale;
            int xmin = (int) (center - support + 0.5);
            if (xmin < 0) xmin = 0;
            int xmax = (int) (center + support + 0.5);
            if (xmax > inSize) xmax = inSize;
            xmax -= xmin;
            double[] k = new double[xmax];
            double ww = 0.0;
            for (int x = 0; x < xmax; x++) {
                double weight = filter(kind, (x + xmin - center + 0.5) * ss);
                k[x] = weight;
                ww += weight;
            }
            kk[xx] = new int[xmax];
            for (int x = 0; x < xmax; x++) {
                double v = ww != 0.0 ? k[x] / ww : k[x];
                kk[xx][x] = v < 0 ? (int) (-0.5 + v * (1 << PRECISION_BITS)) : (int) (0.5 + v * (1 << PRECISION_BITS));
            }
            bounds[2 * xx] = xmin;
            bounds[2 * xx + 1] = xmax;
        }
        return kk;
    }

    static int clip8(int v) {
        v >>= PRECISION_BITS;
        return v <= 0 ? 0 : Math.min(v, 255);
    }

    /** Pillow Image.resize: horizontal pass first, then vertical, 8-bit between the two. */
    static Img resize(Img src, int ow, int oh, int kind) {
        Img cur = src;
        if (ow != cur.w) {
            int[] b = new int[2 * ow];
            int[][] kk = coefficients(cur.w, ow, kind, b);
            Img out = new Img(ow, cur.h);
            final Img in = cur;
            java.util.stream.IntStream.range(0, in.h).parallel().forEach(y -> {
                int row = y * in.w * 3, orow = y * ow * 3;
                for (int xx = 0; xx < ow; xx++) {
                    int n = b[2 * xx + 1], base = row + b[2 * xx] * 3;
                    int[] k = kk[xx];
                    int r = 1 << (PRECISION_BITS - 1), g = r, bl = r;
                    for (int x = 0; x < n; x++) {
                        int w = k[x], p = base + 3 * x;
                        r += in.px[p] * w;
                        g += in.px[p + 1] * w;
                        bl += in.px[p + 2] * w;
                    }
                    out.px[orow + 3 * xx] = clip8(r);
                    out.px[orow + 3 * xx + 1] = clip8(g);
                    out.px[orow + 3 * xx + 2] = clip8(bl);
                }
            });
            cur = out;
        }
        if (oh != cur.h) {
            int[] b = new int[2 * oh];
            int[][] kk = coefficients(cur.h, oh, kind, b);
            Img out = new Img(cur.w, oh);
            final Img in = cur;
            final int stride = in.w * 3;
            java.util.stream.IntStream.range(0, oh).parallel().forEach(yy -> {
                int ymin = b[2 * yy], n = b[2 * yy + 1];
                int[] k = kk[yy];
                int[] acc = new int[stride];
                Arrays.fill(acc, 1 << (PRECISION_BITS - 1));
                for (int y = 0; y < n; y++) {
                    int w = k[y], row = (ymin + y) * stride;
                    for (int i = 0; i < stride; i++) acc[i] += in.px[row + i] * w;
                }
                int orow = yy * stride;
                for (int i = 0; i < stride; i++) out.px[orow + i] = clip8(acc[i]);
            });
            cur = out;
        }
        return cur == src ? src.crop(0, 0, src.w, src.h) : cur;
    }

    // ------------------------------------------------------------------ proposals

    static final class Prop {
        double[] box;
        double score;
        String source, name, view;
        boolean cut;
        int[] tile;
        int id = -1;
        String role;
        double flat = Double.NaN;
    }

    /** One line of the Python "rejected" list: the proposal, why, and what blocked it. */
    static final class Rej {
        final Prop d;
        final String reason;
        final List<Prop> blockers;

        Rej(Prop d, String reason, List<Prop> blockers) {
            this.d = d;
            this.reason = reason;
            this.blockers = blockers;
        }
    }

    static List<Integer> tileStarts(int length, int size, int overlap) {
        if (length <= size) return List.of(0);
        TreeSet<Integer> s = new TreeSet<>();
        for (int v = 0; v <= length - size; v += size - overlap) s.add(v);
        s.add(length - size);
        return new ArrayList<>(s);
    }

    static Prop record(double[] b, double score, String source, String name, int x, int y, Img crop, Img image, String view) {
        Prop p = new Prop();
        p.cut = (x > 0 && b[0] < 2) || (y > 0 && b[1] < 2)
                || (x + crop.w < image.w && b[2] > crop.w - 2)
                || (y + crop.h < image.h && b[3] > crop.h - 2);
        p.box = new double[]{b[0] + x, b[1] + y, b[2] + x, b[3] + y};
        p.score = score;
        p.source = source;
        p.name = name;
        p.tile = new int[]{x, y, crop.w, crop.h};
        p.view = view;
        return p;
    }

    static double iou(double[] a, double[] b) {
        double iw = Math.min(a[2], b[2]) - Math.max(a[0], b[0]);
        double ih = Math.min(a[3], b[3]) - Math.max(a[1], b[1]);
        if (iw <= 0 || ih <= 0) return 0;
        double inter = iw * ih;
        double union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter;
        return union <= 0 ? 0 : inter / union;
    }

    /** torchvision nms: highest score first, drop the others above the IoU threshold. */
    static List<Integer> nms(List<double[]> boxes, List<Float> scores, float threshold) {
        Integer[] order = new Integer[boxes.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (i, j) -> Float.compare(scores.get(j), scores.get(i)));
        boolean[] dead = new boolean[order.length];
        List<Integer> keep = new ArrayList<>();
        for (int a = 0; a < order.length; a++) {
            if (dead[a]) continue;
            keep.add(order[a]);
            for (int b = a + 1; b < order.length; b++) {
                if (!dead[b] && iou(boxes.get(order[a]), boxes.get(order[b])) > threshold) dead[b] = true;
            }
        }
        return keep;
    }

    // ------------------------------------------------------------------ v3

    static double v3RunSeconds;

    static List<double[]> v3Predict(OrtEnvironment env, OrtSession session, String input, Img img) throws Exception {
        double scale = Math.min((double) SIZE / img.w, (double) SIZE / img.h);
        int rw = (int) (img.w * scale), rh = (int) (img.h * scale);
        int pl = (SIZE - rw) / 2, pt = (SIZE - rh) / 2;
        Img resized = resize(img, rw, rh, LANCZOS);
        float[] chw = new float[3 * SIZE * SIZE];
        for (int c = 0; c < 3; c++) {
            Arrays.fill(chw, c * SIZE * SIZE, (c + 1) * SIZE * SIZE, 114f / 255f);
            for (int y = 0; y < rh; y++) {
                for (int x = 0; x < rw; x++) {
                    chw[c * SIZE * SIZE + (y + pt) * SIZE + x + pl] = resized.get(x, y, c) / 255.0f;
                }
            }
        }
        List<double[]> boxes = new ArrayList<>();
        List<Float> scores = new ArrayList<>();
        long t0 = System.nanoTime();
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), new long[]{1, 3, SIZE, SIZE});
             OrtSession.Result result = session.run(Map.of(input, tensor))) {
            v3RunSeconds += seconds(t0);
            for (int level = 0; level < 3; level++) {
                OnnxTensor lg = (OnnxTensor) result.get(V3_OUTPUTS[2 * level]).get();
                OnnxTensor ds = (OnnxTensor) result.get(V3_OUTPUTS[2 * level + 1]).get();
                long[] shape = lg.getInfo().getShape();
                int gh = (int) shape[2], gw = (int) shape[3], stride = STRIDES[level], cells = gh * gw;
                float[] l = new float[cells];
                float[] d = new float[4 * cells];
                lg.getFloatBuffer().get(l);
                ds.getFloatBuffer().get(d);
                for (int y = 0; y < gh; y++) {
                    for (int x = 0; x < gw; x++) {
                        int i = y * gw + x;
                        float s = (float) (1.0 / (1.0 + Math.exp(-l[i])));
                        if (!(s > V3_CONF)) continue;
                        float ax = (x + 0.5f) * stride, ay = (y + 0.5f) * stride;
                        float x1 = ax - d[i] * stride, y1 = ay - d[cells + i] * stride;
                        float x2 = ax + d[2 * cells + i] * stride, y2 = ay + d[3 * cells + i] * stride;
                        boxes.add(new double[]{(x1 - pl) / scale, (y1 - pt) / scale, (x2 - pl) / scale, (y2 - pt) / scale});
                        scores.add(s);
                    }
                }
            }
        }
        List<double[]> out = new ArrayList<>();
        for (int k : nms(boxes, scores, V3_IOU)) {
            double[] b = boxes.get(k);
            out.add(new double[]{clamp(b[0], img.w), clamp(b[1], img.h), clamp(b[2], img.w), clamp(b[3], img.h), scores.get(k)});
        }
        return out;
    }

    static double clamp(double v, double hi) {
        return Math.max(0, Math.min(hi, v));
    }

    // ------------------------------------------------------------------ OmDet

    static double omdetRunSeconds;

    static List<double[]> omdetPredict(OrtEnvironment env, OrtSession session, Map<String, OnnxTensor> text, Img crop) throws Exception {
        Img big = resize(crop, crop.w * 2, crop.h * 2, LANCZOS);
        Img in = resize(big, SIZE, SIZE, BILINEAR);
        float[] chw = new float[3 * SIZE * SIZE];
        for (int c = 0; c < 3; c++) {
            for (int y = 0; y < SIZE; y++) {
                for (int x = 0; x < SIZE; x++) {
                    chw[c * SIZE * SIZE + y * SIZE + x] = (in.get(x, y, c) - MEAN[c]) / STD[c];
                }
            }
        }
        float[] coords, logits;
        int queries, classes;
        long t0 = System.nanoTime();
        try (OnnxTensor pixels = OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), new long[]{1, 3, SIZE, SIZE})) {
            Map<String, OnnxTensor> feeds = new LinkedHashMap<>(text);
            feeds.put("pixel_values", pixels);
            try (OrtSession.Result result = session.run(feeds)) {
                omdetRunSeconds += seconds(t0);
                OnnxTensor co = (OnnxTensor) result.get("coords").get();
                OnnxTensor cl = (OnnxTensor) result.get("class_logits").get();
                long[] shape = cl.getInfo().getShape();
                queries = (int) shape[1];
                classes = (int) shape[2];
                coords = new float[queries * 4];
                logits = new float[queries * classes];
                co.getFloatBuffer().get(coords);
                cl.getFloatBuffer().get(logits);
            }
        }
        // HF post-processing: sigmoid, top-k over (query, class) with k = number of queries, threshold.
        Integer[] order = new Integer[queries * classes];
        float[] score = new float[order.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
            score[i] = (float) (1.0 / (1.0 + Math.exp(-logits[i])));
        }
        Arrays.sort(order, (i, j) -> Float.compare(score[j], score[i]));
        List<double[]> out = new ArrayList<>();
        double bw = big.w, bh = big.h;
        for (int r = 0; r < queries; r++) {
            int idx = order[r];
            if (!(score[idx] > OMDET_CONF)) continue;
            int q = idx / classes, label = idx % classes;
            if (label >= VOCAB.length) continue;
            double cx = coords[4 * q], cy = coords[4 * q + 1], w = coords[4 * q + 2], h = coords[4 * q + 3];
            double x1 = clamp((cx - 0.5 * w) * bw, bw), y1 = clamp((cy - 0.5 * h) * bh, bh);
            double x2 = clamp((cx + 0.5 * w) * bw, bw), y2 = clamp((cy + 0.5 * h) * bh, bh);
            out.add(new double[]{x1 / 2, y1 / 2, x2 / 2, y2 / 2, score[idx], label});
        }
        return out;
    }

    static OnnxTensor loadText(OrtEnvironment env, Map<?, ?> manifest, String name) throws Exception {
        Map<?, ?> info = (Map<?, ?>) ((Map<?, ?>) manifest.get("tensors")).get(name);
        List<?> shapeList = (List<?>) info.get("shape");
        long[] shape = shapeList.stream().mapToLong(v -> ((Number) v).longValue()).toArray();
        ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(OMDET_DIR.resolve(name + ".bin"))).order(ByteOrder.LITTLE_ENDIAN);
        return OnnxTensor.createTensor(env, bytes.asFloatBuffer(), shape);
    }

    // ------------------------------------------------------------------ propose_images v2.py l.31-56: boxes

    static double pArea(double[] b) {
        return Math.max(0.0, b[2] - b[0]) * Math.max(0.0, b[3] - b[1]);
    }

    static double pInter(double[] a, double[] b) {
        return Math.max(0.0, Math.min(a[2], b[2]) - Math.max(a[0], b[0]))
                * Math.max(0.0, Math.min(a[3], b[3]) - Math.max(a[1], b[1]));
    }

    static double pIou(double[] a, double[] b) {
        double i = pInter(a, b);
        return i / (pArea(a) + pArea(b) - i + 1e-9);
    }

    static double pIom(double[] a, double[] b) {
        return pInter(a, b) / (Math.min(pArea(a), pArea(b)) + 1e-9);
    }

    static double pRatio(double[] b) {
        double w = b[2] - b[0], h = b[3] - b[1];
        return Math.min(w, h) > 0 ? Math.max(w / h, h / w) : Double.POSITIVE_INFINITY;
    }

    /** Python key(d): (-score, *box, source, name). */
    static final java.util.Comparator<Prop> KEY = (a, b) -> {
        int c = Double.compare(-a.score, -b.score);
        for (int i = 0; c == 0 && i < 4; i++) c = Double.compare(a.box[i], b.box[i]);
        if (c == 0) c = a.source.compareTo(b.source);
        if (c == 0) c = (a.name == null ? "" : a.name).compareTo(b.name == null ? "" : b.name);
        return c;
    };

    // ------------------------------------------------------------------ propose_images v2.py l.59-112: image filters

    /** What select_models and radio_contours need from the image: RGB pixels, grey Mat, Sobel gradients. */
    static final class Ctx {
        Img rgb;
        int W, H;
        org.opencv.core.Mat gray;
        float[] gx, gy;
    }

    static Ctx context(Img rgb) {
        Ctx ctx = new Ctx();
        ctx.rgb = rgb;
        ctx.W = rgb.w;
        ctx.H = rgb.h;
        byte[] bytes = new byte[rgb.px.length];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) rgb.px[i];
        org.opencv.core.Mat mat = new org.opencv.core.Mat(rgb.h, rgb.w, org.opencv.core.CvType.CV_8UC3);
        mat.put(0, 0, bytes);
        ctx.gray = new org.opencv.core.Mat();
        org.opencv.imgproc.Imgproc.cvtColor(mat, ctx.gray, org.opencv.imgproc.Imgproc.COLOR_RGB2GRAY);
        org.opencv.core.Mat sx = new org.opencv.core.Mat(), sy = new org.opencv.core.Mat();
        org.opencv.imgproc.Imgproc.Sobel(ctx.gray, sx, org.opencv.core.CvType.CV_32F, 1, 0, 3);
        org.opencv.imgproc.Imgproc.Sobel(ctx.gray, sy, org.opencv.core.CvType.CV_32F, 0, 1, 3);
        ctx.gx = new float[rgb.w * rgb.h];
        ctx.gy = new float[rgb.w * rgb.h];
        sx.get(0, 0, ctx.gx);
        sy.get(0, 0, ctx.gy);
        return ctx;
    }

    /** Python int(round(n)): round half to even. */
    static int pyRound(double n) {
        return (int) Math.rint(n);
    }

    static double flatSurround(Ctx ctx, double[] b, int margin) {
        int W = ctx.W, H = ctx.H;
        int x1 = Math.max(0, Math.min(W, pyRound(b[0]))), y1 = Math.max(0, Math.min(H, pyRound(b[1])));
        int x2 = Math.max(0, Math.min(W, pyRound(b[2]))), y2 = Math.max(0, Math.min(H, pyRound(b[3])));
        int l = Math.max(0, x1 - margin), t = Math.max(0, y1 - margin);
        int r = Math.min(W, x2 + margin), bt = Math.min(H, y2 + margin);
        int[] bins = new int[4096];
        int count = 0, best = 0;
        for (int y = t; y < bt; y++) {
            for (int x = l; x < r; x++) {
                if (y >= y1 && y < y2 && x >= x1 && x < x2) continue;
                int bin = (ctx.rgb.get(x, y, 0) / 16) * 256 + (ctx.rgb.get(x, y, 1) / 16) * 16 + ctx.rgb.get(x, y, 2) / 16;
                best = Math.max(best, ++bins[bin]);
                count++;
            }
        }
        return count == 0 ? 0.0 : (double) best / count;
    }

    static double frameSupport(Ctx ctx, double[] b) {
        int W = ctx.W, H = ctx.H;
        int x1 = Math.max(1, pyRound(b[0])), y1 = Math.max(1, pyRound(b[1]));
        int x2 = Math.min(W - 1, pyRound(b[2])), y2 = Math.min(H - 1, pyRound(b[3]));
        if (x2 - x1 < 8 || y2 - y1 < 8) return 0.0;
        return Math.max(Math.min(vertical(ctx, x1, y1, y2), vertical(ctx, x2, y1, y2)),
                Math.min(horizontal(ctx, y1, x1, x2), horizontal(ctx, y2, x1, x2)));
    }

    /** Share of the rows y1..y2 where |gx| goes above 35 within 3 px of column x. */
    static double vertical(Ctx ctx, int x, int y1, int y2) {
        int from = Math.max(0, x - 3), to = Math.min(ctx.W, x + 4), hits = 0;
        for (int y = y1; y < y2; y++) {
            float max = 0;
            for (int c = from; c < to; c++) max = Math.max(max, Math.abs(ctx.gx[y * ctx.W + c]));
            if (max > 35) hits++;
        }
        return (double) hits / (y2 - y1);
    }

    /** Share of the columns x1..x2 where |gy| goes above 35 within 3 px of row y. */
    static double horizontal(Ctx ctx, int y, int x1, int x2) {
        int from = Math.max(0, y - 3), to = Math.min(ctx.H, y + 4), hits = 0;
        for (int x = x1; x < x2; x++) {
            float max = 0;
            for (int r = from; r < to; r++) max = Math.max(max, Math.abs(ctx.gy[r * ctx.W + x]));
            if (max > 35) hits++;
        }
        return (double) hits / (x2 - x1);
    }

    // ------------------------------------------------------------------ propose_images v2.py l.115-263: selection rules

    static void reject(List<Rej> audit, Prop d, String reason, List<Prop> blockers) {
        if (audit != null) audit.add(new Rej(d, reason, blockers));
    }

    static List<Prop> deduplicate(List<Prop> ds, List<Rej> audit) {
        List<Prop> sorted = new ArrayList<>(ds);
        sorted.sort(KEY);
        List<Prop> out = new ArrayList<>();
        for (Prop d : sorted) {
            Prop blocker = null;
            for (Prop o : out) {
                if (pIou(d.box, o.box) > 0.5
                        || (pIom(d.box, o.box) > 0.95
                        && Math.min(pArea(d.box), pArea(o.box)) / Math.max(pArea(d.box), pArea(o.box)) > 0.35)) {
                    blocker = o;
                    break;
                }
            }
            if (blocker != null) reject(audit, d, "duplicate_same_model", List.of(blocker));
            else out.add(d);
        }
        return out;
    }

    static List<Prop> suppressGroups(List<Prop> ds, List<Rej> audit) {
        List<Prop> out = new ArrayList<>();
        for (Prop d : ds) {
            double[] b = d.box;
            double A = pArea(b), side = Math.max(b[2] - b[0], b[3] - b[1]);
            if (side < 128) {
                out.add(d);
                continue;
            }
            List<Prop> inside = new ArrayList<>();
            for (Prop c : ds) {
                if (c != d && 0 < pArea(c.box) && pArea(c.box) < 0.75 * A
                        && pInter(b, c.box) / (pArea(c.box) + 1e-9) > 0.95
                        && c.score >= Math.min(d.score * 0.5, 0.15)) {
                    inside.add(c);
                }
            }
            List<Prop> pair = null;
            for (int i = 0; i < inside.size() && pair == null; i++) {
                Prop a = inside.get(i);
                for (int j = i + 1; j < inside.size(); j++) {
                    Prop c = inside.get(j);
                    double dx = (a.box[0] + a.box[2]) / 2 - (c.box[0] + c.box[2]) / 2;
                    double dy = (a.box[1] + a.box[3]) / 2 - (c.box[1] + c.box[3]) / 2;
                    if (pIou(a.box, c.box) < 0.1 && Math.sqrt(dx * dx + dy * dy) > 0.6 * side) {
                        pair = List.of(a, c);
                        break;
                    }
                }
            }
            if (pair != null) reject(audit, d, "group_with_separated_children", pair);
            else out.add(d);
        }
        return out;
    }

    static List<Prop> discardFragments(List<Prop> ds, List<Rej> audit) {
        List<Prop> out = new ArrayList<>();
        for (Prop d : ds) {
            Prop blocker = null;
            for (Prop o : ds) {
                if (o != d && o.score >= 0.8 * d.score && pArea(d.box) < 0.25 * pArea(o.box)
                        && pInter(d.box, o.box) / (pArea(d.box) + 1e-9) > 0.95) {
                    blocker = o;
                    break;
                }
            }
            if (blocker != null) reject(audit, d, "nested_fragment", List.of(blocker));
            else out.add(d);
        }
        return out;
    }

    static boolean isCaption(Prop d, Prop o) {
        double ow = o.box[2] - o.box[0], oh = o.box[3] - o.box[1];
        double gap = d.box[1] - o.box[3];
        return o != d
                && o.score >= d.score
                && d.box[2] - d.box[0] > 1.3 * ow
                && -0.1 * oh <= gap && gap < 0.75 * oh
                && d.box[3] - d.box[1] < 1.7 * oh
                && Math.abs((d.box[0] + d.box[2] - o.box[0] - o.box[2]) / 2) < 0.4 * ow;
    }

    static List<Prop> removeBlocked(List<Prop> ds, List<Prop> candidates,
                                    java.util.function.BiPredicate<Prop, Prop> predicate, String reason, List<Rej> audit) {
        List<Prop> out = new ArrayList<>();
        for (Prop d : ds) {
            Prop blocker = null;
            for (Prop o : candidates) {
                if (predicate.test(d, o)) {
                    blocker = o;
                    break;
                }
            }
            if (blocker != null) reject(audit, d, reason, List.of(blocker));
            else out.add(d);
        }
        return out;
    }

    /** Several independent, much smaller objects spread in two dimensions; empty list otherwise. */
    static List<Prop> containerChildren(Prop parent, List<Prop> candidates) {
        double[] b = parent.box;
        List<Prop> children = new ArrayList<>();
        for (Prop d : candidates) {
            if (d != parent && 0 < pArea(d.box) && pArea(d.box) < 0.1 * pArea(b)
                    && pInter(b, d.box) / pArea(d.box) > 0.95) {
                children.add(d);
            }
        }
        children.sort(KEY);
        List<Prop> independent = new ArrayList<>();
        for (Prop d : children) {
            boolean overlaps = false;
            for (Prop o : independent) {
                if (pIom(d.box, o.box) > 0.1) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) independent.add(d);
        }
        if (independent.size() < 3) return List.of();
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (Prop d : independent) {
            double cx = (d.box[0] + d.box[2]) / 2, cy = (d.box[1] + d.box[3]) / 2;
            minX = Math.min(minX, cx);
            maxX = Math.max(maxX, cx);
            minY = Math.min(minY, cy);
            maxY = Math.max(maxY, cy);
        }
        if (maxX - minX > 0.3 * (b[2] - b[0]) && maxY - minY > 0.3 * (b[3] - b[1])) return independent;
        return List.of();
    }

    // ------------------------------------------------------------------ propose_images v2.py l.266-396: select_models, radio_contours

    static Prop copy(Prop p) {
        Prop d = new Prop();
        d.box = p.box.clone();
        d.score = p.score;
        d.source = p.source;
        d.name = p.name;
        d.view = p.view;
        d.cut = p.cut;
        d.tile = p.tile;
        d.id = p.id;
        return d;
    }

    static List<Prop> selectModels(List<Prop> raw, Ctx ctx, List<Rej> rejected) {
        int W = ctx.W, H = ctx.H;
        List<Prop> prepared = new ArrayList<>();
        for (Prop rawD : raw) {
            Prop d = copy(rawD);
            double[] b = d.box;
            String reason = null;
            boolean finite = Double.isFinite(d.score);
            for (double v : b) finite &= Double.isFinite(v);
            if (!finite) {
                reason = "non-finite";
            } else {
                b[0] = Math.max(0, Math.min(W, b[0]));
                b[1] = Math.max(0, Math.min(H, b[1]));
                b[2] = Math.max(0, Math.min(W, b[2]));
                b[3] = Math.max(0, Math.min(H, b[3]));
                if (Math.min(b[2] - b[0], b[3] - b[1]) < 12) reason = "too small / degenerate";
                else if (d.cut) reason = "partial interior tile edge";
                else if (d.score <= (d.source.equals("v3") ? V3_CONF : OMDET_CONF)) reason = "score";
            }
            if (reason == null) {
                double flat = flatSurround(ctx, b, 8);
                d.flat = flat;
                double frame = flat >= 0.6 ? frameSupport(ctx, b) : 0.0;
                double side = Math.max(b[2] - b[0], b[3] - b[1]);
                boolean isUi = d.source.equals("v3")
                        && (d.score >= 0.45 || (flat >= 0.6 && (side <= 40 || frame >= 0.65)));
                if (flat >= 0.6 && side > 40 && frame < 0.65 && d.score < (d.source.equals("v3") ? 0.45 : 0.2)) {
                    reason = "unframed low-confidence region";
                }
                if (pRatio(b) > 8) {
                    reason = "sliver / text line";
                } else if (pRatio(b) > 2 && (!isUi || (d.score < 0.2 && frameSupport(ctx, b) < 0.65))) {
                    reason = "label";
                }
                d.role = isUi ? "ui" : "icon";
            }
            if (reason != null) rejected.add(new Rej(d, reason, List.of()));
            else prepared.add(d);
        }
        List<Prop> pv3 = new ArrayList<>(), pom = new ArrayList<>();
        for (Prop d : prepared) {
            if (d.source.equals("v3")) pv3.add(d);
            else if (d.source.equals("omdet")) pom.add(d);
        }
        List<Prop> v3 = deduplicate(suppressGroups(pv3, rejected), rejected);
        List<Prop> om = discardFragments(deduplicate(suppressGroups(pom, rejected), rejected), rejected);
        om = removeBlocked(om, om, OnnxBench::isCaption, "caption_below_icon", rejected);
        List<Prop> controls = new ArrayList<>();
        for (Prop d : v3) {
            List<Prop> children = containerChildren(d, om);
            if (!children.isEmpty()) reject(rejected, d, "container_with_independent_children", children);
            else controls.add(d);
        }
        List<Prop> ui = new ArrayList<>(), weak = new ArrayList<>();
        for (Prop d : controls) (d.role.equals("ui") ? ui : weak).add(d);
        // Containers are excluded before local control authority is applied.
        om = removeBlocked(om, ui, (d, o) -> pIom(d.box, o.box) > 0.65, "overlap_with_v3_control", rejected);
        List<Prop> uiAndOm = new ArrayList<>(ui);
        uiAndOm.addAll(om);
        weak = removeBlocked(weak, uiAndOm, (d, o) -> pIom(d.box, o.box) > 0.5, "weak_v3_overlaps_selected_object", rejected);
        List<Prop> kept = new ArrayList<>(ui);
        kept.addAll(om);
        kept.addAll(weak);
        return kept;
    }

    static List<Prop> radioContours(Ctx ctx, List<Prop> models) {
        org.opencv.core.Mat edges = new org.opencv.core.Mat();
        org.opencv.imgproc.Imgproc.Canny(ctx.gray, edges, 5, 20);
        org.opencv.imgproc.Imgproc.dilate(edges, edges, new org.opencv.core.Mat());
        List<org.opencv.core.MatOfPoint> contours = new ArrayList<>();
        org.opencv.core.Mat hierarchy = new org.opencv.core.Mat();
        org.opencv.imgproc.Imgproc.findContours(edges, contours, hierarchy,
                org.opencv.imgproc.Imgproc.RETR_TREE, org.opencv.imgproc.Imgproc.CHAIN_APPROX_SIMPLE);
        List<Prop> found = new ArrayList<>();
        for (int ci = 0; ci < contours.size(); ci++) {
            org.opencv.core.MatOfPoint c = contours.get(ci);
            org.opencv.core.Rect r = org.opencv.imgproc.Imgproc.boundingRect(c);
            double w = r.width, h = r.height;
            if (Math.min(w, h) < 8 || Math.max(w, h) > 32 || Math.max(w / h, h / w) > 1.35) continue;
            if (hierarchy.get(0, ci)[2] < 0) continue; // A ring must enclose a hole.
            double perimeter = org.opencv.imgproc.Imgproc.arcLength(new org.opencv.core.MatOfPoint2f(c.toArray()), true);
            double A = org.opencv.imgproc.Imgproc.contourArea(c);
            if (perimeter == 0 || 4 * Math.PI * A / (perimeter * perimeter) < 0.72) continue;
            double[] b = {r.x + 1, r.y + 1, r.x + r.width - 1, r.y + r.height - 1};
            if (flatSurround(ctx, b, 6) < 0.80) continue;
            boolean taken = false;
            for (Prop d : models) {
                if (pIom(b, d.box) > 0.5) {
                    taken = true;
                    break;
                }
            }
            if (taken) continue;
            Prop p = new Prop();
            p.box = b;
            p.score = 0.0;
            p.source = "contours";
            p.name = "small round control";
            p.role = "ui";
            found.add(p);
        }
        return deduplicate(found, null);
    }

    // ------------------------------------------------------------------ propose_images v2.py l.642-669: drawing and report

    static boolean openCvLoaded;

    /** v3 lime, omdet cyan, contours orange; 2 px outline; index above the box, black stroke. */
    static void draw(Img image, List<Prop> kept, Path output) throws IOException {
        BufferedImage bi = new BufferedImage(image.w, image.h, BufferedImage.TYPE_INT_RGB);
        int[] rgb = new int[image.w * image.h];
        for (int i = 0; i < rgb.length; i++) rgb[i] = (image.px[3 * i] << 16) | (image.px[3 * i + 1] << 8) | image.px[3 * i + 2];
        bi.setRGB(0, 0, image.w, image.h, rgb, 0, image.w);
        java.awt.Graphics2D g = bi.createGraphics();
        g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 10));
        for (int index = 0; index < kept.size(); index++) {
            Prop d = kept.get(index);
            java.awt.Color color = d.source.equals("v3") ? new java.awt.Color(0, 255, 0)
                    : d.source.equals("omdet") ? new java.awt.Color(0, 255, 255) : new java.awt.Color(255, 165, 0);
            int x0 = (int) d.box[0], y0 = (int) d.box[1], x1 = (int) d.box[2], y1 = (int) d.box[3];
            g.setColor(color);
            g.drawRect(x0, y0, x1 - x0, y1 - y0);
            g.drawRect(x0 + 1, y0 + 1, x1 - x0 - 2, y1 - y0 - 2);
            String label = Integer.toString(index);
            int tx = x0, ty = Math.max(0, y0 - 12) + 9;
            g.setColor(java.awt.Color.BLACK);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) if (dx != 0 || dy != 0) g.drawString(label, tx + dx, ty + dy);
            g.setColor(color);
            g.drawString(label, tx, ty);
        }
        g.dispose();
        ImageIO.write(bi, "png", output.toFile());
    }

    static String propJson(Prop p, String rejected, List<Prop> blockers) {
        StringBuilder sb = new StringBuilder("{");
        sb.append(String.format(Locale.ROOT, "\"box\": [%.3f, %.3f, %.3f, %.3f], \"score\": %.6f, \"source\": %s, \"name\": %s",
                p.box[0], p.box[1], p.box[2], p.box[3], p.score, quote(p.source), quote(p.name == null ? "" : p.name)));
        if (p.tile != null) {
            sb.append(String.format(Locale.ROOT, ", \"cut\": %s, \"tile\": [%d, %d, %d, %d], \"view\": %s",
                    p.cut, p.tile[0], p.tile[1], p.tile[2], p.tile[3], quote(p.view)));
        }
        if (p.id >= 0) sb.append(", \"id\": ").append(p.id);
        if (!Double.isNaN(p.flat)) sb.append(String.format(Locale.ROOT, ", \"flat_surround\": %.6f", p.flat));
        if (p.role != null) sb.append(", \"role\": ").append(quote(p.role));
        if (rejected != null) {
            sb.append(", \"rejected\": ").append(quote(rejected)).append(", \"blocked_by\": [");
            for (int i = 0; i < blockers.size(); i++) {
                Prop o = blockers.get(i);
                sb.append(String.format(Locale.ROOT, "%s{\"id\": %d, \"source\": %s, \"box\": [%.3f, %.3f, %.3f, %.3f]}",
                        i > 0 ? ", " : "", o.id, quote(o.source), o.box[0], o.box[1], o.box[2], o.box[3]));
            }
            sb.append("]");
        }
        return sb.append("}").toString();
    }

    /**
     * First load: ONNX Runtime optimises the graph and saves it under cache\. Next loads read that
     * file with optimisation switched off. The cache is rebuilt when the source model is newer.
     */
    static OrtSession open(OrtEnvironment env, Path model, int threads) throws Exception {
        Path cache = HERE.resolve("cache");
        Files.createDirectories(cache);
        Path optimised = cache.resolve(model.getFileName().toString().replaceFirst("\\.onnx$", "") + ".opt.onnx");
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(threads);
        options.setInterOpNumThreads(1);
        // Worker threads sleep between two computations instead of spinning on the CPU.
        if (noSpin) options.addConfigEntry("session.intra_op.allow_spinning", "0");
        if (Files.exists(optimised)
                && Files.getLastModifiedTime(optimised).compareTo(Files.getLastModifiedTime(model)) >= 0) {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
            say("  cache : %s", optimised.getFileName());
            return env.createSession(optimised.toString(), options);
        }
        options.setOptimizedModelFilePath(optimised.toString());
        say("  premier chargement, modele optimise ecrit dans %s", optimised);
        return env.createSession(model.toString(), options);
    }

    /** No spinning by default: 9 % faster on a 2-core i3 and the keyboard stays responsive (measured 11/11/2026). */
    static boolean noSpin = true;
    static boolean lowPriority;
    static int limit;

    /**
     * Windows: the whole process, native ONNX Runtime threads included, drops to "below normal", so
     * any other program that wants the CPU goes first. Elsewhere: nothing yet (nice would do it).
     */
    static void lowerPriority() {
        if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
            say("  priorite basse : non codee hors Windows");
            return;
        }
        final int belowNormal = 0x00004000; // BELOW_NORMAL_PRIORITY_CLASS
        com.sun.jna.platform.win32.Kernel32 kernel = com.sun.jna.platform.win32.Kernel32.INSTANCE;
        boolean ok = kernel.SetPriorityClass(kernel.GetCurrentProcess(),
                new com.sun.jna.platform.win32.WinDef.DWORD(belowNormal));
        say("  priorite du processus : %s", ok ? "inferieure a la normale" : "ECHEC SetPriorityClass");
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        String only = null;
        int threads = 4;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--only")) only = args[++i];
            else if (args[i].equals("--threads")) threads = Integer.parseInt(args[++i]);
            else if (args[i].equals("--limit")) limit = Integer.parseInt(args[++i]);
            else if (args[i].equals("--no-spin")) noSpin = true;
            else if (args[i].equals("--spin")) noSpin = false;
            else if (args[i].equals("--low-priority")) lowPriority = true;
        }
        Path out = HERE.resolve("out");
        Files.createDirectories(out);
        log = new PrintStream(Files.newOutputStream(out.resolve("run.log"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
        System.setOut(new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8));

        Path base = only == null ? ROOT : ROOT.resolve(only);
        List<Path> images;
        try (Stream<Path> walk = Files.walk(base)) {
            images = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g)$"))
                    .filter(p -> !p.getFileName().toString().contains("_proposed"))
                    .filter(p -> {
                        Path rel = ROOT.relativize(p.getParent() == null ? p : p.getParent());
                        for (Path part : rel) if (part.toString().endsWith("_out")) return false;
                        return true;
                    })
                    .sorted().collect(Collectors.toList());
        }
        if (limit > 0 && images.size() > limit) images = new ArrayList<>(images.subList(0, limit));
        say("==== %d images sous %s | Java %s | %d threads | no-spin=%s | low-priority=%s",
                images.size(), base, System.getProperty("java.version"), threads, noSpin, lowPriority);
        if (lowPriority) lowerPriority();

        OrtEnvironment env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(threads);
        options.setInterOpNumThreads(1);
        long t0 = System.nanoTime();
        OrtSession v3 = open(env, V3_MODEL, threads);
        String v3Input = v3.getInputNames().iterator().next();
        say("v3 charge en %.1f s (entree %s, sorties %s)", seconds(t0), v3Input, v3.getOutputNames());
        t0 = System.nanoTime();
        OrtSession omdet = open(env, OMDET_DIR.resolve("omdet_turbo_image.onnx"), threads);
        Map<?, ?> manifest = (Map<?, ?>) Json.parse(Files.readString(OMDET_DIR.resolve("omdet_turbo_image.json")));
        Map<String, OnnxTensor> text = new LinkedHashMap<>();
        for (String name : List.of("class_features", "task_features", "task_mask")) text.put(name, loadText(env, manifest, name));
        say("OmDet charge en %.1f s (vocabulaire %s)", seconds(t0), manifest.get("vocab"));

        for (int n = 0; n < images.size(); n++) {
            Path file = images.get(n);
            Path rel = ROOT.relativize(file);
            say("---- [%d/%d] %s", n + 1, images.size(), rel);
            Img image = load(file);
            List<Prop> raw = new ArrayList<>();

            v3RunSeconds = 0;
            long tv3 = System.nanoTime();
            List<Object[]> views = new ArrayList<>();
            views.add(new Object[]{0, 0, image, "full"});
            if (Math.max(image.w, image.h) > SIZE) {
                for (int y : tileStarts(image.h, SIZE, OVERLAP)) for (int x : tileStarts(image.w, SIZE, OVERLAP)) {
                    views.add(new Object[]{x, y, image.crop(x, y, Math.min(x + SIZE, image.w), Math.min(y + SIZE, image.h)), "tile"});
                }
            }
            int v3Count = 0;
            for (Object[] v : views) {
                Img crop = (Img) v[2];
                for (double[] b : v3Predict(env, v3, v3Input, crop)) {
                    raw.add(record(b, b[4], "v3", "widget", (int) v[0], (int) v[1], crop, image, (String) v[3]));
                    v3Count++;
                }
            }
            double v3Seconds = seconds(tv3);
            say("     v3: %d vues, %d propositions, %.2f s (dont inference ONNX %.2f s)", views.size(), v3Count, v3Seconds, v3RunSeconds);

            omdetRunSeconds = 0;
            long tom = System.nanoTime();
            int tiles = 0, omCount = 0;
            for (int y : tileStarts(image.h, TILE, OVERLAP)) for (int x : tileStarts(image.w, TILE, OVERLAP)) {
                Img crop = image.crop(x, y, Math.min(x + TILE, image.w), Math.min(y + TILE, image.h));
                for (double[] b : omdetPredict(env, omdet, text, crop)) {
                    raw.add(record(b, b[4], "omdet", VOCAB[(int) b[5]], x, y, crop, image, "tile"));
                    omCount++;
                }
                tiles++;
            }
            double omdetSeconds = seconds(tom);
            say("     OmDet: %d tuiles, %d propositions, %.2f s (dont inference ONNX %.2f s)", tiles, omCount, omdetSeconds, omdetRunSeconds);

            Path json = out.resolve(rel.getParent() == null ? Paths.get("") : rel.getParent());
            Files.createDirectories(json);
            String stem = file.getFileName().toString().replaceFirst("\\.[^.]+$", "");
            // propose_images v2.py main(): ids, selection, contours, drawing, report.
            for (int k = 0; k < raw.size(); k++) raw.get(k).id = k;
            if (!openCvLoaded) {
                org.sikuli.support.Commons.loadOpenCV();
                openCvLoaded = true;
            }
            long tsel = System.nanoTime();
            Ctx ctx = context(image);
            List<Rej> rejected = new ArrayList<>();
            List<Prop> kept = selectModels(raw, ctx, rejected);
            kept.addAll(radioContours(ctx, kept));
            double selectionSeconds = seconds(tsel);
            rejected.sort((a, b) -> Integer.compare(a.d.id, b.d.id));

            Path png = json.resolve(stem + "_proposed.png");
            draw(image, kept, png);
            StringBuilder sb = new StringBuilder("{\n");
            sb.append("  \"image\": ").append(quote(file.toString())).append(",\n");
            sb.append("  \"pipeline_version\": \"2-java\",\n");
            sb.append(String.format(Locale.ROOT, "  \"size\": [%d, %d],\n", image.w, image.h));
            sb.append(String.format(Locale.ROOT,
                    "  \"timings\": {\"v3_inference_s\": %.3f, \"omdet_inference_s\": %.3f, \"selection_s\": %.3f},\n",
                    v3Seconds, omdetSeconds, selectionSeconds));
            sb.append("  \"kept\": [\n");
            for (int k = 0; k < kept.size(); k++) sb.append("    ").append(propJson(kept.get(k), null, null)).append(k + 1 < kept.size() ? ",\n" : "\n");
            sb.append("  ],\n  \"rejected\": [\n");
            for (int k = 0; k < rejected.size(); k++) {
                Rej r = rejected.get(k);
                sb.append("    ").append(propJson(r.d, r.reason, r.blockers)).append(k + 1 < rejected.size() ? ",\n" : "\n");
            }
            sb.append("  ],\n  \"raw\": [\n");
            for (int k = 0; k < raw.size(); k++) sb.append("    ").append(propJson(raw.get(k), null, null)).append(k + 1 < raw.size() ? ",\n" : "\n");
            sb.append("  ]\n}\n");
            Files.writeString(json.resolve(stem + "_proposed.json"), sb.toString(), StandardCharsets.UTF_8);
            say("     selection %.2f s : %d regions conservees, %d rejets. %s", selectionSeconds, kept.size(), rejected.size(), png);
        }
        say("==== Termine. Journal : %s", out.resolve("run.log"));
    }

    // ------------------------------------------------------------------ comparison with the Python JSON

    static void compare(Path rel, String stem, List<Prop> javaRaw) throws IOException {
        Path parent = rel.getParent() == null ? PYTHON_OUT : PYTHON_OUT.resolve(rel.getParent());
        Path pyJson = parent.resolve(stem + "_proposed.json");
        if (!Files.exists(pyJson)) {
            say("     pas de JSON Python a comparer (%s)", pyJson);
            return;
        }
        Map<?, ?> py = (Map<?, ?>) Json.parse(Files.readString(pyJson));
        Map<?, ?> timings = (Map<?, ?>) py.get("timings");
        say("     Python : v3 %.2f s, OmDet %.2f s", num(timings.get("v3_inference_s")), num(timings.get("omdet_inference_s")));
        List<Prop> pyRaw = new ArrayList<>();
        for (Object o : (List<?>) py.get("raw")) {
            Map<?, ?> m = (Map<?, ?>) o;
            Prop p = new Prop();
            p.box = ((List<?>) m.get("box")).stream().mapToDouble(v -> ((Number) v).doubleValue()).toArray();
            p.score = num(m.get("score"));
            p.source = (String) m.get("source");
            p.name = (String) m.get("name");
            p.view = (String) m.get("view");
            p.tile = ((List<?>) m.get("tile")).stream().mapToInt(v -> ((Number) v).intValue()).toArray();
            pyRaw.add(p);
        }
        // Exact comparison: same model, same word, same view, same tile; inside each group both sides
        // are sorted the same way (score, then box) and compared line by line.
        Map<String, List<Prop>> jg = groups(javaRaw), pg = groups(pyRaw);
        for (String source : List.of("v3", "omdet")) {
            int jn = 0, pn = 0, compared = 0, groupMismatch = 0;
            double maxCoord = 0, maxScore = 0;
            TreeSet<String> keys = new TreeSet<>(jg.keySet());
            keys.addAll(pg.keySet());
            for (String key : keys) {
                if (!key.startsWith(source + "|")) continue;
                List<Prop> j = jg.getOrDefault(key, List.of()), p = pg.getOrDefault(key, List.of());
                jn += j.size();
                pn += p.size();
                if (j.size() != p.size()) {
                    groupMismatch++;
                    say("     %-5s groupe %s : Java %d / Python %d", source, key, j.size(), p.size());
                    continue;
                }
                for (int k = 0; k < j.size(); k++) {
                    for (int c = 0; c < 4; c++) maxCoord = Math.max(maxCoord, Math.abs(j.get(k).box[c] - p.get(k).box[c]));
                    maxScore = Math.max(maxScore, Math.abs(j.get(k).score - p.get(k).score));
                    compared++;
                }
            }
            say("     %-5s Java %d / Python %d / comparees ligne a ligne %d, groupes differents %d, ecart max %.3f px, score %.6f",
                    source, jn, pn, compared, groupMismatch, maxCoord, maxScore);
        }
    }

    static Map<String, List<Prop>> groups(List<Prop> raw) {
        Map<String, List<Prop>> g = new java.util.TreeMap<>();
        for (Prop p : raw) {
            String key = p.source + "|" + p.name + "|" + p.view + "|" + Arrays.toString(p.tile);
            g.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
        }
        for (List<Prop> list : g.values()) {
            list.sort((a, b) -> {
                int s = Double.compare(b.score, a.score);
                for (int c = 0; s == 0 && c < 4; c++) s = Double.compare(a.box[c], b.box[c]);
                return s;
            });
        }
        return g;
    }

    static double num(Object o) {
        return o == null ? Double.NaN : ((Number) o).doubleValue();
    }

    static String toJson(String image, List<Prop> raw) {
        StringBuilder sb = new StringBuilder("{\n  \"image\": ").append(quote(image)).append(",\n  \"raw\": [\n");
        for (int i = 0; i < raw.size(); i++) {
            Prop p = raw.get(i);
            sb.append(String.format(Locale.ROOT,
                    "    {\"box\": [%.3f, %.3f, %.3f, %.3f], \"score\": %.6f, \"source\": %s, \"name\": %s, \"cut\": %s, \"tile\": [%d, %d, %d, %d], \"view\": %s}",
                    p.box[0], p.box[1], p.box[2], p.box[3], p.score, quote(p.source), quote(p.name), p.cut,
                    p.tile[0], p.tile[1], p.tile[2], p.tile[3], quote(p.view)));
            sb.append(i + 1 < raw.size() ? ",\n" : "\n");
        }
        return sb.append("  ]\n}\n").toString();
    }

    static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // ------------------------------------------------------------------ minimal JSON reader

    static final class Json {
        final String s;
        int i;

        Json(String s) {
            this.s = s;
        }

        static Object parse(String s) {
            return new Json(s).value();
        }

        void skip() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        Object value() {
            skip();
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<>();
                i++;
                skip();
                if (s.charAt(i) == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    skip();
                    String k = string();
                    skip();
                    i++; // ':'
                    m.put(k, value());
                    skip();
                    if (s.charAt(i++) == '}') return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<>();
                i++;
                skip();
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                while (true) {
                    l.add(value());
                    skip();
                    if (s.charAt(i++) == ']') return l;
                }
            }
            if (c == '"') return string();
            if (s.startsWith("true", i)) {
                i += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", i)) {
                i += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            if (s.startsWith("NaN", i)) {
                i += 3;
                return Double.NaN;
            }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            return Double.parseDouble(s.substring(start, i));
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            i++; // opening quote
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u': sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: sb.append(e);
                }
            }
        }
    }
}
