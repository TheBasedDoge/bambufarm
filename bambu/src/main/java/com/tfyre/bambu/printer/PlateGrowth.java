package com.tfyre.bambu.printer;

import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import javax.imageio.ImageIO;

/**
 * Has anything been printed on the plate? Measured, no model involved.
 * <p>
 * A textured plate has a fixed pattern of speckles, and during the first layers neither the camera nor the plate moves.
 * So the plate still looks like it did when the layer began, speckle for speckle - except where plastic now covers it:
 * there the pattern is gone and the surface is smooth. Both have to be true to count, because the print head's light
 * changes the speckles without making anything smooth. Places that didn't even match themselves between two early
 * pictures (glare, the dark far edge, the head) are left out.
 * <p>
 * Made after 2026-12-21, when a clogged P1S-3 traced a part in the air for 16 minutes and gemma4 called each picture of
 * the bare plate "good". Asked directly whether there was plastic on the plate it did no better: black on dark speckle,
 * it called 49-66 of 70 real prints bare. On the same pictures, where the plate could be read, this found 735 to 15,900
 * pixels of plastic on real prints and at most 201 on the clogged one.
 */
final class PlateGrowth {

    static final int W = 640;
    static final int H = 360;

    /** Two pictures show the same speckles above this correlation, and different ones below {@link #GONE}. */
    private static final double SAME = 0.55;
    private static final double GONE = 0.45;
    /** Smooth: less than this share of the speckle contrast that was there. */
    private static final double SMOOTH = 0.62;

    private static final int WINDOW = 6;

    /** The plate as a P1's camera sees it while the first layers print (it sits just under the nozzle). */
    private static final Polygon P1_PLATE = new Polygon(new int[] {150, 310, 500, 615, 615, 550, 320, 30},
            new int[] {37, 30, 42, 80, 280, 280, 215, 105}, 8);

    /** One picture, prepared: its speckle pattern with brightness and contrast taken out, and how strong the speckle is. */
    record Frame(float[] speckle, float[] contrast) {
    }

    /**
     * @param plastic  new plastic, in pixels of a 640 x 360 picture, that counts as "something is being printed"
     * @param readable share of the plate, 0-1, that has to be readable for "nothing there" to mean anything
     */
    record Limits(int plastic, double readable) {
    }

    /**
     * @param readable share of the plate that can be judged, 0-1
     * @param plastic  pixels where the speckles have given way to something smooth
     */
    record Reading(double readable, int plastic) {

        boolean printed(final Limits limits) {
            return plastic >= limits.plastic();
        }

        boolean bare(final Limits limits) {
            return readable >= limits.readable() && !printed(limits);
        }
    }

    private final boolean[] plate = new boolean[W * H];
    private final int plateSize;

    PlateGrowth() {
        int n = 0;
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                if (P1_PLATE.contains(x, y)) {
                    plate[y * W + x] = true;
                    n++;
                }
            }
        }
        plateSize = n;
    }

    static Optional<Frame> prepare(final byte[] jpeg) {
        try {
            final BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
            return img == null ? Optional.empty() : Optional.of(prepare(img));
        } catch (IOException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    static Frame prepare(final BufferedImage img) {
        final float[] a = grey(img);
        final float[] mean = box(box(a, 2), 2);
        final float[] h = new float[a.length];
        final float[] hh = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            h[i] = a[i] - mean[i];
            hh[i] = h[i] * h[i];
        }
        final float[] var = box(hh, 4);
        final float[] bright = box(a, 4);
        final float[] contrast = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            final float sd = (float) Math.sqrt(Math.max(var[i], 0.25f));
            h[i] /= sd;
            contrast[i] = sd / (bright[i] + 8);
        }
        return new Frame(h, contrast);
    }

    /** What the plate shows in {@code recent} that it didn't in {@code early}. Something must be there in every recent one. */
    Reading measure(final List<Frame> early, final List<Frame> recent) {
        final int n = W * H;
        final boolean[] readable = new boolean[n];
        for (int i = 0; i < early.size(); i++) {
            for (int j = i + 1; j < early.size(); j++) {
                final float[] c = match(early.get(i), early.get(j));
                for (int k = 0; k < n; k++) {
                    readable[k] |= plate[k] && c[k] > SAME;
                }
            }
        }
        final float[] best = new float[n];
        Arrays.fill(best, -1);
        for (final Frame r : recent) {
            for (final Frame e : early) {
                final float[] c = match(e, r);
                for (int k = 0; k < n; k++) {
                    best[k] = Math.max(best[k], c[k]);
                }
            }
        }
        final boolean[] covered = new boolean[n];
        final float[] was = new float[early.size()];
        int judged = 0;
        for (int k = 0; k < n; k++) {
            if (!readable[k]) {
                continue;
            }
            judged++;
            if (best[k] >= GONE) {
                continue;
            }
            for (int i = 0; i < was.length; i++) {
                was[i] = early.get(i).contrast()[k];
            }
            Arrays.sort(was);
            // The second-strongest: plastic may already be there in the later of the early pictures, and one of them may
            // have the edge of the head in this spot.
            final float before = was[Math.max(0, was.length - 2)];
            float now = 0;
            for (final Frame r : recent) {
                now = Math.max(now, r.contrast()[k]);
            }
            covered[k] = now < SMOOTH * before;
        }
        return new Reading(judged / (double) plateSize, count(open(covered)));
    }

    /** Local correlation of two speckle patterns, best over a shift of a pixel or two (the plate drops a little per layer). */
    private static float[] match(final Frame a, final Frame b) {
        final int n = W * H;
        final float[] best = new float[n];
        Arrays.fill(best, -1);
        final float[] aa = new float[n];
        final float[] bb = new float[n];
        for (int k = 0; k < n; k++) {
            aa[k] = a.speckle()[k] * a.speckle()[k];
            bb[k] = b.speckle()[k] * b.speckle()[k];
        }
        final float[] ea = box(aa, WINDOW);
        final float[] eb = box(bb, WINDOW);
        final float[] ab = new float[n];
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int y = 0; y < H; y++) {
                    final int yy = Math.floorMod(y - dy, H) * W;
                    for (int x = 0; x < W; x++) {
                        ab[y * W + x] = a.speckle()[y * W + x] * b.speckle()[yy + Math.floorMod(x - dx, W)];
                    }
                }
                final float[] s = box(ab, WINDOW);
                for (int y = 0; y < H; y++) {
                    final int yy = Math.floorMod(y - dy, H) * W;
                    for (int x = 0; x < W; x++) {
                        final int k = y * W + x;
                        final float c = (float) (s[k] / Math.sqrt(Math.max(ea[k] * eb[yy + Math.floorMod(x - dx, W)], 1e-6)));
                        if (c > best[k]) {
                            best[k] = c;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static float[] grey(final BufferedImage img) {
        BufferedImage s = img;
        // Halve until the last step so the speckles are averaged, not skipped.
        while (s.getWidth() >= 2 * W && s.getHeight() >= 2 * H) {
            s = scale(s, s.getWidth() / 2, s.getHeight() / 2);
        }
        if (s.getWidth() != W || s.getHeight() != H) {
            s = scale(s, W, H);
        }
        final int[] rgb = s.getRGB(0, 0, W, H, null, 0, W);
        final float[] out = new float[W * H];
        for (int i = 0; i < out.length; i++) {
            out[i] = 0.299f * (rgb[i] >> 16 & 0xFF) + 0.587f * (rgb[i] >> 8 & 0xFF) + 0.114f * (rgb[i] & 0xFF);
        }
        return out;
    }

    private static BufferedImage scale(final BufferedImage img, final int w, final int h) {
        final BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    /** Mean over a (2r+1)-square, smaller at the edges. */
    private static float[] box(final float[] v, final int r) {
        final float[] tmp = new float[v.length];
        for (int y = 0; y < H; y++) {
            double sum = 0;
            for (int x = 0; x < Math.min(r, W); x++) {
                sum += v[y * W + x];
            }
            for (int x = 0; x < W; x++) {
                if (x + r < W) {
                    sum += v[y * W + x + r];
                }
                if (x - r - 1 >= 0) {
                    sum -= v[y * W + x - r - 1];
                }
                tmp[y * W + x] = (float) (sum / (Math.min(W - 1, x + r) - Math.max(0, x - r) + 1));
            }
        }
        final float[] out = new float[v.length];
        final double[] sum = new double[W];
        for (int y = 0; y < Math.min(r, H); y++) {
            for (int x = 0; x < W; x++) {
                sum[x] += tmp[y * W + x];
            }
        }
        for (int y = 0; y < H; y++) {
            final int rows = Math.min(H - 1, y + r) - Math.max(0, y - r) + 1;
            for (int x = 0; x < W; x++) {
                if (y + r < H) {
                    sum[x] += tmp[(y + r) * W + x];
                }
                if (y - r - 1 >= 0) {
                    sum[x] -= tmp[(y - r - 1) * W + x];
                }
                out[y * W + x] = (float) (sum[x] / rows);
            }
        }
        return out;
    }

    /** Drops specks: a pixel stays only when it is part of a solid 3 x 3 square. */
    private static boolean[] open(final boolean[] m) {
        final boolean[] out = new boolean[m.length];
        for (int y = 1; y < H - 1; y++) {
            for (int x = 1; x < W - 1; x++) {
                boolean solid = true;
                for (int dy = -1; dy <= 1 && solid; dy++) {
                    for (int dx = -1; dx <= 1 && solid; dx++) {
                        solid = m[(y + dy) * W + x + dx];
                    }
                }
                if (solid) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            out[(y + dy) * W + x + dx] = true;
                        }
                    }
                }
            }
        }
        return out;
    }

    private static int count(final boolean[] m) {
        int n = 0;
        for (final boolean b : m) {
            n += b ? 1 : 0;
        }
        return n;
    }

    /** {@code list} without its first entries, at most {@code n} long. */
    static <T> List<T> last(final List<T> list, final int n) {
        return new ArrayList<>(list.subList(Math.max(0, list.size() - n), list.size()));
    }
}
