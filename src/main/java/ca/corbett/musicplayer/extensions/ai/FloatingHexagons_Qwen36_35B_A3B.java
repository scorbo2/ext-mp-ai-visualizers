package ca.corbett.musicplayer.extensions.ai;

import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.DecimalProperty;
import ca.corbett.extras.properties.EnumProperty;
import ca.corbett.extras.properties.IntegerProperty;
import ca.corbett.extras.properties.LabelProperty;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizerContext;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.Transparency;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * FloatingHexagonsVisualizer displays gently drifting hexagons across a soft, shifting gradient
 * background. Each hexagon has a translucent gradient fill, a subtle glow, and a faint wireframe
 * outline. They drift with a gentle sine-wave motion simulating a soft breeze, with slight rotation
 * and layered depth for visual richness.
 * <p>
 * Written by Qwen 3.6 35B A3B.
 * <p>
 * Performance pass (visualizer_improvements.md §4.13, §4.2–§4.5):
 * <ul>
 *   <li>The background used to be re-rasterized into a private {@code BufferedImage} through a
 *       freshly-acquired {@code Graphics2D} every frame, then copied to the screen — software
 *       rendering paid twice, and the OpenGL pipeline never saw it (§4.3). The background is now
 *       rendered into a display-compatible image at most every {@link #BG_PHASE_UPDATE_STEP}
 *       radians of phase (the background shifts slowly; this is imperceptible) and blitted
 *       thereafter, using one reusable Graphics2D on the render thread.</li>
 *   <li>Each hexagon used to rebuild a Path2D, a RadialGradientPaint (bound to absolute
 *       coordinates, so uncachable across positions), two BasicStrokes, and four Colors every
 *       frame. All of that artwork is now baked once per palette color into a sprite; per frame
 *       a hexagon is one scaled drawImage with a cached AlphaComposite from a lookup table.
 *       Alpha layering is preserved exactly: sprite layers are baked at their original
 *       <i>relative</i> alphas and the per-hexagon alpha is applied globally at blit time.</li>
 *   <li>Motion and pulses advance by the host's per-frame delta
 *       ({@link VisualizerContext#getDeltaTimeSeconds()}) instead of by frame count (§4.5).
 *       The old code also fed {@code System.currentTimeMillis()} into sine phases, which as a
 *       float loses precision at epoch-second magnitudes — the clamped, accumulated elapsed
 *       time fixes that latent aliasing too.</li>
 * </ul>
 * One small visual compromise: the wireframe outline is baked into the sprite, so it scales with
 * the hexagon instead of being a fixed 1px stroke. At the outline's faint alpha this is not
 * perceptibly different.
 */
public class FloatingHexagons_Qwen36_35B_A3B extends VisualizationManager.Visualizer {

    public static final String NAME = "Floating hexagons (Qwen3.6-36B-A3B)";

    private static final String BREEZE_STRENGTH_PROP = "Visualizers.Floating Hexagons (Qwen 36B).breezeStrength";
    private static final String HEX_DENSITY_PROP = "Visualizers.Floating Hexagons (Qwen 36B).hexDensity";
    private static final String SIZE_VARIATION_PROP = "Visualizers.Floating Hexagons (Qwen 36B).sizeVariation";
    private static final String GLOW_INTENSITY_PROP = "Visualizers.Floating Hexagons (Qwen 36B).glowIntensity";
    private static final String ROTATION_SPEED_PROP = "Visualizers.Floating Hexagons (Qwen 36B).rotationSpeed";
    private static final String COLOR_PALETTE_PROP = "Visualizers.Floating Hexagons (Qwen 36B).colorPalette";

    private static final String BACKGROUND_STYLE_PROP = "Visualizers.Floating Hexagons (Qwen 36B).backgroundStyle";

    /** The original per-frame motion constants were eyeballed at ~60fps; this restores
     * those same on-screen speeds under any achieved frame rate. */
    private static final float REFERENCE_FPS = 60f;

    /**
     * Upper bound on a single frame delta. The host hands us raw elapsed time
     * (VisualizerContext.getDeltaTimeSeconds()), which after a stall (GC pause, debugger
     * breakpoint, window occlusion) can be huge; integrating an unclamped delta would
     * teleport every hexagon by the entire stall duration. Clamping trades a little time
     * accuracy for stable-looking motion.
     */
    private static final double MAX_DELTA_SECONDS = 0.25;

    /** Minimum phase advance between background re-renders. The background styles animate
     * slowly enough that updating a few times a second is visually identical to every frame. */
    private static final float BG_PHASE_UPDATE_STEP = 0.05f;

    /** Resolution of the AlphaComposite lookup table. 256 steps of alpha is far finer than
     * anything the eye can resolve on these translucent shapes, and it removes the last
     * per-frame allocation (AlphaComposite.getInstance) from the hexagon loop. */
    private static final int ALPHA_LUT_STEPS = 256;

    private int width;
    private int height;

    private float breezeStrength;
    private int hexCount;
    private float sizeFactor;
    private float glowIntensity;
    private float rotationSpeed;
    private ColorPalette palette;
    private BackgroundStyle bgStyle;

    private final java.util.List<Hexagon> hexagons = new ArrayList<>();
    private final Random rand = new Random();
    /** Accumulated clamped per-frame delta, in seconds: the continuous-phase clock for the
     *  sine-wave drift, pulses, and rotation. A double is deliberate - these visualizers can
     *  run for days, and float accumulation degrades in precision long before anyone closes
     *  the music player. Render-thread only. */
    private double elapsedSeconds;
    private float bgPhase;
    private float bgLastRenderedPhase = Float.NEGATIVE_INFINITY;

    // Pre-rendered artwork, rebuilt in initialize() and released in stop():
    private BufferedImage bgBuffer;
    private Graphics2D bgGraphics;
    private BufferedImage[] hexagonSprites; // indexed by palette color index (0..4)
    private float hexagonSpriteRadius;
    private AlphaComposite[] alphaLut;
    /** Scratch transform for positioning/scaling the hexagon sprite blits (render thread only). */
    private final AffineTransform spriteTransform = new AffineTransform();

    public enum ColorPalette {
        PASTEL_SKY("Pastel sky", new int[][]{
            {173, 216, 255}, // light sky blue
            {200, 180, 240}, // soft lavender
            {176, 224, 200}, // mint
            {255, 200, 220}, // soft pink
            {200, 230, 255}, // periwinkle
        }),
        AURORA("Aurora", new int[][]{
            {100, 255, 200}, // mint green
            {150, 200, 255}, // soft blue
            {200, 150, 255}, // lavender
            {100, 200, 255}, // cyan-blue
            {255, 180, 220}, // pink
        }),
        SUNSET("Sunset", new int[][]{
            {255, 180, 130}, // peach
            {255, 200, 160}, // light apricot
            {255, 160, 180}, // soft rose
            {255, 220, 180}, // pale apricot
            {240, 180, 220}, // mauve
        }),
        OCEAN("Ocean breeze", new int[][]{
            {120, 200, 240}, // ocean blue
            {150, 220, 230}, // aqua
            {180, 210, 240}, // sky blue
            {100, 180, 220}, // deep sky
            {200, 230, 240}, // seafoam
        }),
        GARDEN("Garden", new int[][]{
            {200, 240, 200}, // light green
            {255, 220, 230}, // pale pink
            {255, 240, 180}, // pale yellow
            {220, 200, 255}, // light purple
            {255, 200, 200}, // pale red
        });

        private final String label;
        private final int[][] colors;

        ColorPalette(String label, int[][] colors) {
            this.label = label;
            this.colors = colors;
        }

        @Override
        public String toString() {
            return label;
        }

        public int[][] getColors() {
            return colors;
        }
    }

    public enum BackgroundStyle {
        GRADIENT_SHIFT("Shifting gradient"),
        SOFT_CLOUDS("Soft clouds"),
        SUBTLE_STARS("Subtle stars");

        private final String label;

        BackgroundStyle(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private static class Hexagon {
        float x, y;
        float vx, vy;
        float baseSize;
        float rotation;
        float rotationSpeed;
        float phase;
        float driftPhase;
        int colorIndex;
        // The per-hexagon color lives in the pre-baked sprite (indexed by colorIndex),
        // so there is no Color field here anymore.
        float wobbleSpeed;
        float wobbleAmplitude;
        float depth; // 0=far, 1=near (affects size, speed, alpha)
        float depthAlpha; // precomputed 0.15 + depth*0.35, the static part of the hexagon alpha

        Hexagon(float x, float y, float size, float depth, Random r) {
            this.x = x;
            this.y = y;
            this.baseSize = size;
            this.depth = depth;
            this.depthAlpha = 0.15f + depth * 0.35f;
            this.rotation = r.nextFloat() * (float) Math.PI * 2;
            this.rotationSpeed = (r.nextFloat() - 0.5f) * 0.005f;
            this.phase = r.nextFloat() * (float) Math.PI * 2;
            this.driftPhase = r.nextFloat() * (float) Math.PI * 2;
            this.wobbleSpeed = 0.3f + r.nextFloat() * 0.7f;
            this.wobbleAmplitude = 0.3f + r.nextFloat() * 0.7f;
            this.colorIndex = r.nextInt(5);
        }
    }

    public FloatingHexagons_Qwen36_35B_A3B() {
        super(NAME);
    }

    public List<AbstractProperty> getProperties() {
        List<AbstractProperty> props = new ArrayList<>();
        props.add(LabelProperty.createLabel("Visualizers.Floating Hexagons (Qwen 36B).label",
                                            "<html>The " + NAME + " visualizer shows gently drifting hexagons<br>" +
                                                "across a soft, shifting background. Each hexagon has a translucent<br>" +
                                                "gradient fill with a subtle glow and faint wireframe outline.</html>"
        ));
        props.add(new DecimalProperty(BREEZE_STRENGTH_PROP, "Breeze strength:", 1.0, 0.1, 5.0, 0.1));
        props.add(new IntegerProperty(HEX_DENSITY_PROP, "Hexagon count:", 25, 5, 80, 1));
        props.add(new DecimalProperty(SIZE_VARIATION_PROP, "Size range:", 1.0, 0.3, 3.0, 0.1));
        props.add(new DecimalProperty(GLOW_INTENSITY_PROP, "Glow intensity:", 0.5, 0.0, 1.0, 0.1));
        props.add(new DecimalProperty(ROTATION_SPEED_PROP, "Rotation speed:", 1.0, 0.0, 3.0, 0.1));
        props.add(new EnumProperty<ColorPalette>(COLOR_PALETTE_PROP, "Color palette:", ColorPalette.PASTEL_SKY));
        props.add(new EnumProperty<BackgroundStyle>(BACKGROUND_STYLE_PROP, "Background style:", BackgroundStyle.GRADIENT_SHIFT));
        return props;
    }

    @Override
    public void initialize(int width, int height) {
        this.width = width;
        this.height = height;

        breezeStrength = (float) ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                             .getProperty(BREEZE_STRENGTH_PROP)).getValue();
        hexCount = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager()
                                               .getProperty(HEX_DENSITY_PROP)).getValue();
        sizeFactor = (float) ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                         .getProperty(SIZE_VARIATION_PROP)).getValue();
        glowIntensity = (float) ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                            .getProperty(GLOW_INTENSITY_PROP)).getValue();
        rotationSpeed = (float) ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                            .getProperty(ROTATION_SPEED_PROP)).getValue();
        palette = ((EnumProperty<ColorPalette>) AppConfig.getInstance().getPropertiesManager()
                                                         .getProperty(COLOR_PALETTE_PROP)).getSelectedItem();
        bgStyle = ((EnumProperty<BackgroundStyle>) AppConfig.getInstance().getPropertiesManager()
                                                            .getProperty(BACKGROUND_STYLE_PROP)).getSelectedItem();

        elapsedSeconds = 0;
        releaseCachedArtwork();
        bgPhase = 0;
        bgLastRenderedPhase = Float.NEGATIVE_INFINITY;

        // Initialize hexagons
        hexagons.clear();
        float minDim = Math.min(width, height);
        float maxBaseSize = 2f;

        for (int i = 0; i < hexCount; i++) {
            float depth = 0.2f + (rand.nextFloat() * 0.8f);
            float size = (minDim / (hexCount > 40 ? 12 : 18)) * (0.4f + depth * 0.6f) * (0.5f + rand.nextFloat() * (sizeFactor - 0.5f));
            Hexagon hex = new Hexagon(
                rand.nextFloat() * width,
                rand.nextFloat() * height,
                size,
                depth,
                rand
            );
            hex.vx = (0.2f + depth * 0.5f) * breezeStrength * (0.5f + rand.nextFloat() * 0.5f);
            hex.vy = (0.1f + depth * 0.3f) * breezeStrength * (rand.nextFloat() * 0.4f - 0.2f);
            maxBaseSize = Math.max(maxBaseSize, hex.baseSize);
            hexagons.add(hex);
        }

        buildAlphaLut();
        buildHexagonSprites(maxBaseSize);

        // The background buffer is created lazily on the first renderFrame(), because
        // createCompatibleImage() needs the display's GraphicsConfiguration, which only
        // arrives with the render call's VisualizerContext (§4.3/§4.4).
    }

    @Override
    public void renderFrame(VisualizerContext context) {
        double deltaSeconds = clampDeltaSeconds(context.getDeltaTimeSeconds());
        elapsedSeconds += deltaSeconds;
        float frameScale = (float)deltaSeconds * REFERENCE_FPS; // 1.0 at 60fps, whatever the real rate

        Graphics2D g = context.getGraphics();
        renderBackground(g, context.getGraphicsConfiguration(), frameScale);

        double time = elapsedSeconds;

        for (Hexagon hex : hexagons) {
            // Update position with gentle sine-wave drift
            float driftX = (float) Math.sin(time * hex.wobbleSpeed + hex.driftPhase) * hex.wobbleAmplitude * breezeStrength;
            float driftY = (float) Math.cos(time * hex.wobbleSpeed * 0.7f + hex.driftPhase + 1.0f) * hex.wobbleAmplitude * breezeStrength * 0.5f;

            hex.x += (hex.vx + driftX * 0.3f) * frameScale;
            hex.y += (hex.vy + driftY * 0.3f) * frameScale;

            // Wrap around edges with margin
            float margin = hex.baseSize * 2;
            if (hex.x > width + margin) hex.x = -margin;
            if (hex.x < -margin) hex.x = width + margin;
            if (hex.y > height + margin) hex.y = -margin;
            if (hex.y < -margin) hex.y = height + margin;

            // Update rotation (kept for parity with the original; the baked sprite does
            // not rotate, exactly as the original's un-rotated path did):
            hex.rotation += hex.rotationSpeed * rotationSpeed * frameScale;

            drawHexagon(g, hex, (float) time);
        }
    }

    private void renderBackground(Graphics2D g, GraphicsConfiguration graphicsConfiguration, float frameScale) {
        bgPhase += 0.002f * breezeStrength * frameScale;

        if (bgBuffer == null) {
            // Compatible with the actual display device: under the OpenGL pipeline this
            // blits as a texture instead of a software copy (§4.3, §4.4). The configuration
            // may legitimately be null on surfaces that don't expose one - the context
            // contract says visualizers must tolerate it - so fall back to a plain image:
            if (graphicsConfiguration != null) {
                bgBuffer = graphicsConfiguration.createCompatibleImage(width, height, Transparency.OPAQUE);
            }
            else {
                bgBuffer = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            }
            // One Graphics2D for the life of the buffer, reused on the render thread (§4.13):
            bgGraphics = bgBuffer.createGraphics();
        }

        // The background styles shift slowly; re-rasterizing them at most every
        // BG_PHASE_UPDATE_STEP radians cuts the full-screen gradient work by ~25x while
        // remaining visually identical. The per-frame cost is one blit.
        if (Math.abs(bgPhase - bgLastRenderedPhase) >= BG_PHASE_UPDATE_STEP) {
            renderBackgroundStyle(bgGraphics);
            bgLastRenderedPhase = bgPhase;
        }

        g.drawImage(bgBuffer, 0, 0, null);
    }

    private void renderBackgroundStyle(Graphics2D bg) {
        // The buffer's Graphics2D is persistent now, so its state carries over between
        // re-renders. Every style must start from a known composite or the base fill
        // would blend against whatever the previous style left behind:
        bg.setComposite(AlphaComposite.SrcOver);
        bg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        switch (bgStyle) {
            case GRADIENT_SHIFT:
                renderGradientBackground(bg);
                break;
            case SOFT_CLOUDS:
                renderCloudBackground(bg);
                break;
            case SUBTLE_STARS:
                renderStarsBackground(bg);
                break;
        }
    }

    private void renderGradientBackground(Graphics2D bg) {
        float phase1 = bgPhase;
        float phase2 = bgPhase * 1.3f + 1.0f;

        int w = width;
        int h = height;

        // Blend between palette colors based on time
        int[][] colors = palette.getColors();
        float t1 = (float) Math.sin(phase1) * 0.5f + 0.5f;
        float t2 = (float) Math.sin(phase2) * 0.5f + 0.5f;

        Color c1 = interpolateColor(colors[0], colors[1], t1);
        Color c2 = interpolateColor(colors[2], colors[3], t2);
        Color c3 = interpolateColor(colors[4], colors[0], (t1 + t2) * 0.5f);

        // Create a multi-stop gradient
        java.awt.GradientPaint gp1 = new java.awt.GradientPaint(
            0f, 0f, c1, w, h, c2, false);
        java.awt.GradientPaint gp2 = new java.awt.GradientPaint(
            w, 0f, c3, 0, h, c1, false);

        bg.setColor(new Color(240, 248, 255));
        bg.fillRect(0, 0, w, h);
        bg.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.3f));
        bg.setPaint(gp1);
        bg.fillRect(0, 0, w, h);
        bg.setPaint(gp2);
        bg.fillRect(0, 0, w, h);
    }

    private void renderCloudBackground(Graphics2D bg) {
        int w = width;
        int h = height;

        // Base light color
        bg.setColor(new Color(245, 248, 252));
        bg.fillRect(0, 0, w, h);

        // Soft cloud-like shapes
        bg.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.15f));
        int[][] colors = palette.getColors();

        for (int i = 0; i < 6; i++) {
            float cx = ((float) Math.sin(bgPhase * 0.3f + i * 1.7f) * 0.5f + 0.5f) * w;
            float cy = ((float) Math.cos(bgPhase * 0.2f + i * 2.3f) * 0.5f + 0.5f) * h;
            float radiusX = 150 + i * 40;
            float radiusY = 80 + i * 25;

            Color c = new Color(colors[i % 5][0], colors[i % 5][1], colors[i % 5][2]);
            java.awt.RadialGradientPaint rgp = new java.awt.RadialGradientPaint(
                cx, cy, radiusX,
                new float[]{0f, 0.6f, 1.0f},
                new Color[]{new Color(c.getRed(), c.getGreen(), c.getBlue(), 80),
                    new Color(c.getRed(), c.getGreen(), c.getBlue(), 30),
                    new Color(c.getRed(), c.getGreen(), c.getBlue(), 0)});

            bg.setPaint(rgp);
            bg.fillOval((int) (cx - radiusX), (int) (cy - radiusY),
                        (int) (radiusX * 2), (int) (radiusY * 2));
        }
    }

    private void renderStarsBackground(Graphics2D bg) {
        int w = width;
        int h = height;

        // Dark base
        bg.setColor(new Color(20, 25, 40));
        bg.fillRect(0, 0, w, h);

        // Subtle gradient overlay
        float t = (float) Math.sin(bgPhase) * 0.5f + 0.5f;
        Color overlay1 = interpolateColor(new Color(30, 40, 80), new Color(40, 20, 60), t);
        Color overlay2 = interpolateColor(new Color(20, 50, 70), new Color(50, 30, 50), t);

        java.awt.GradientPaint gp = new java.awt.GradientPaint(
            0f, 0f, overlay1, w, h, overlay2, false);
        bg.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.5f));
        bg.setPaint(gp);
        bg.fillRect(0, 0, w, h);

        // Twinkling stars
        int[][] colors = palette.getColors();
        for (int i = 0; i < 50; i++) {
            float sx = ((i * 137.508f) % w);
            float sy = ((i * 97.31f) % h);
            float twinkle = (float) Math.sin(bgPhase * 2 + i) * 0.5f + 0.5f;
            float size = 1 + twinkle * 2;
            Color starColor = new Color(colors[i % 5][0], colors[i % 5][1], colors[i % 5][2],
                                        (int) (twinkle * 180));

            bg.setColor(starColor);
            bg.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.2f + twinkle * 0.5f));
            bg.fillOval((int) sx, (int) sy, (int) size, (int) size);
        }
    }

    /**
     * Blits the hexagon's pre-baked sprite at its current size and alpha. The sprite already
     * contains the glow stroke, radial gradient fill, wireframe, and inner highlight at their
     * original <i>relative</i> alphas, so applying the hexagon's own alpha globally here
     * reproduces the original four-layer compositing exactly — with zero per-frame object
     * creation.
     */
    private void drawHexagon(Graphics2D g, Hexagon hex, float time) {
        int r = (int) hex.baseSize;
        if (r < 2) {
            return;
        }

        float pulse = (float) Math.sin(time * 0.5 + hex.phase) * 0.05f;
        float alpha = Math.max(0.05f, Math.min(0.6f, hex.depthAlpha + pulse));
        int lutIndex = Math.min(ALPHA_LUT_STEPS, Math.max(0, Math.round(alpha * ALPHA_LUT_STEPS)));
        g.setComposite(alphaLut[lutIndex]);

        BufferedImage sprite = hexagonSprites[hex.colorIndex];
        // Graphics has no float-coordinate drawImage overload; the scratch transform keeps
        // placement and scaling float-exact (the original drew float-precision paths) and
        // allocates nothing per frame:
        float scale = (float)r / hexagonSpriteRadius;
        float halfScaledSprite = (sprite.getWidth() / 2f) * scale;
        spriteTransform.setToIdentity();
        spriteTransform.translate(hex.x - halfScaledSprite, hex.y - halfScaledSprite);
        spriteTransform.scale(scale, scale);
        g.drawImage(sprite, spriteTransform, null);
    }

    /**
     * Pre-renders the complete hexagon artwork (glow, gradient fill, wireframe, inner
     * highlight) once per palette color, at the largest hexagon size in the current run.
     * Smaller hexagons blit the sprite scaled down. RadialGradientPaint is bound to absolute
     * coordinates and could never be reused across positions, but a baked sprite can — the
     * gradient shape is identical everywhere, only its placement changes (§4.2).
     */
    private void buildHexagonSprites(float maxRadius) {
        hexagonSpriteRadius = maxRadius;
        int[][] colors = palette.getColors();

        // The glow stroke is 0.15*r wide and centered on the path, so it extends 0.075*r
        // beyond the hexagon; plus a small margin for antialiased edges:
        int halfSide = (int)Math.ceil(maxRadius * 1.075f) + 3;
        int side = halfSide * 2;
        float spriteCenter = side / 2f;

        hexagonSprites = new BufferedImage[colors.length];
        for (int colorIndex = 0; colorIndex < colors.length; colorIndex++) {
            int[] c = colors[colorIndex];
            BufferedImage sprite = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = sprite.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

                Path2D.Float hexPath = createHexagonPath(spriteCenter, spriteCenter, maxRadius);

                // Glow (only when enabled — same threshold as the original):
                if (glowIntensity > 0.1f) {
                    g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, glowIntensity * 0.3f));
                    g.setColor(new Color(c[0], c[1], c[2]));
                    g.setStroke(new BasicStroke(maxRadius * 0.15f));
                    g.draw(hexPath);
                }

                // Gradient fill (NO_CYCLE, matching the original's explicit cycle method):
                g.setComposite(AlphaComposite.SrcOver);
                Color fillColor = new Color(c[0], c[1], c[2]);
                Color lightFill = new Color(Math.min(255, c[0] + 60), Math.min(255, c[1] + 60), Math.min(255, c[2] + 60));
                Color darkFill = new Color(Math.max(0, c[0] - 30), Math.max(0, c[1] - 30), Math.max(0, c[2] - 30));
                g.setPaint(new RadialGradientPaint(
                    spriteCenter, spriteCenter, maxRadius * 0.8f,
                    new float[]{0f, 0.5f, 1.0f},
                    new Color[]{lightFill, fillColor, darkFill},
                    RadialGradientPaint.CycleMethod.NO_CYCLE));
                g.fill(hexPath);

                // Wireframe outline (relative alpha 0.5, color alpha 120 — as original):
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.5f));
                g.setColor(new Color(c[0], c[1], c[2], 120));
                g.setStroke(new BasicStroke(1f));
                g.draw(hexPath);

                // Inner highlight for depth (relative alpha 0.2, white at alpha 40):
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.2f));
                g.setColor(new Color(255, 255, 255, 40));
                g.fill(createHexagonPath(spriteCenter, spriteCenter, maxRadius * 0.5f));
            }
            finally {
                g.dispose();
            }
            hexagonSprites[colorIndex] = sprite;
        }
    }

    private static Path2D.Float createHexagonPath(float centerX, float centerY, float radius) {
        Path2D.Float hexPath = new Path2D.Float();
        for (int i = 0; i < 6; i++) {
            double angle = Math.PI / 3 * i - Math.PI / 6;
            float px = (float) (centerX + radius * Math.cos(angle));
            float py = (float) (centerY + radius * Math.sin(angle));
            if (i == 0) {
                hexPath.moveTo(px, py);
            }
            else {
                hexPath.lineTo(px, py);
            }
        }
        hexPath.closePath();
        return hexPath;
    }

    private void buildAlphaLut() {
        alphaLut = new AlphaComposite[ALPHA_LUT_STEPS + 1];
        for (int i = 0; i <= ALPHA_LUT_STEPS; i++) {
            alphaLut[i] = AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                                                     (float)i / ALPHA_LUT_STEPS);
        }
    }

    private void releaseCachedArtwork() {
        if (bgGraphics != null) {
            bgGraphics.dispose();
            bgGraphics = null;
        }
        if (bgBuffer != null) {
            bgBuffer.flush();
            bgBuffer = null;
        }
        if (hexagonSprites != null) {
            for (BufferedImage sprite : hexagonSprites) {
                if (sprite != null) {
                    sprite.flush();
                }
            }
            hexagonSprites = null;
        }
        hexagonSpriteRadius = 0;
        alphaLut = null;
    }

    private Color interpolateColor(int[] c1, int[] c2, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int r = (int) (c1[0] * (1 - t) + c2[0] * t);
        int g = (int) (c1[1] * (1 - t) + c2[1] * t);
        int b = (int) (c1[2] * (1 - t) + c2[2] * t);
        return new Color(Math.min(255, Math.max(0, r)),
                         Math.min(255, Math.max(0, g)),
                         Math.min(255, Math.max(0, b)));
    }

    private Color interpolateColor(Color c1, Color c2, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int r = (int) (c1.getRed() * (1 - t) + c2.getRed() * t);
        int g = (int) (c1.getGreen() * (1 - t) + c2.getGreen() * t);
        int b = (int) (c1.getBlue() * (1 - t) + c2.getBlue() * t);
        return new Color(Math.min(255, Math.max(0, r)),
                         Math.min(255, Math.max(0, g)),
                         Math.min(255, Math.max(0, b)));
    }

    @Override
    public void stop() {
        hexagons.clear();
        releaseCachedArtwork();
        elapsedSeconds = 0;
    }

    /**
     * Clamps the host's raw per-frame delta into a range that motion can safely integrate.
     * nanoTime() is monotonic on supported platforms, but the negative guard costs nothing
     * and turns a hypothetical 3am platform bug into a stationary frame instead of a
     * backwards one.
     */
    private static double clampDeltaSeconds(double deltaSeconds) {
        if (deltaSeconds > MAX_DELTA_SECONDS) {
            return MAX_DELTA_SECONDS;
        }
        return Math.max(0, deltaSeconds);
    }
}