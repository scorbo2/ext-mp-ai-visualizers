package ca.corbett.musicplayer.extensions.ai;

import ca.corbett.extras.gradient.ColorSelectionType;
import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.ColorProperty;
import ca.corbett.extras.properties.DecimalProperty;
import ca.corbett.extras.properties.IntegerProperty;
import ca.corbett.extras.properties.LabelProperty;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizerContext;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RadialGradientPaint;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Draws semi-transparent hexagons that drift gently across the screen at varying sizes
 * with an animated, visually impressive dynamic background featuring pulsing gradients
 * and glowing effects.
 * This was written by GitHub Copilot / Claude Sonnet 4.6.
 * <p>
 * Performance pass (visualizer_improvements.md §4.13): the two pulsing radial gradients
 * and every hexagon's fill/outline artwork are pre-rendered into cached images once in
 * initialize(), so the render loop is black-fill + image blits only — no per-frame
 * gradient rasterization, no per-frame Color/Polygon/Paint allocations. Motion advances by
 * the host's per-frame delta (VisualizerContext.getDeltaTimeSeconds()) rather than by frame
 * count, so the on-screen speed is the same whatever frame rate is achieved.
 * <p>
 * One deliberate visual compromise: the gradient layers pulse in intensity (via global
 * alpha) instead of shifting hue, because hue-shifting would require re-rasterizing the
 * full gradient every frame, which is exactly the cost we removed. At these low alphas
 * over a dark background the two are very hard to tell apart.
 */
public class FloatingHexagons_Copilot extends VisualizationManager.Visualizer {

    public static final String NAME = "Floating hexagons (copilot/sonnet)";
    private static final String colorPropName = "Visualizers.Floating Hexagons (copilot).hexagonColor";
    private static final String countPropName = "Visualizers.Floating Hexagons (copilot).count";
    private static final String minSizePropName = "Visualizers.Floating Hexagons (copilot).minSize";
    private static final String maxSizePropName = "Visualizers.Floating Hexagons (copilot).maxSize";
    private static final String speedPropName = "Visualizers.Floating Hexagons (copilot).speed";
    private static final String opacityPropName = "Visualizers.Floating Hexagons (copilot).opacity";

    /** The original per-frame motion constants were eyeballed at ~60fps; this restores
     * those same on-screen speeds under any achieved frame rate. */
    private static final float REFERENCE_FPS = 60f;
    private static final float TWO_PI = (float) (Math.PI * 2.0);

    /**
     * Upper bound on a single frame delta. The host hands us raw elapsed time
     * (VisualizerContext.getDeltaTimeSeconds()), which after a stall (GC pause, debugger
     * breakpoint, window occlusion) can be huge; integrating an unclamped delta would
     * teleport every hexagon by the entire stall duration. Clamping trades a little time
     * accuracy for stable-looking motion.
     */
    private static final double MAX_DELTA_SECONDS = 0.25;

    /** Floor for the gradient layers' intensity pulse. The pre-rendered layers use the
     * brightest (pulse=1) colors, so alpha modulates between this floor and 1.0 — the
     * layers never fully disappear, matching the original's always-visible base glow. */
    private static final float GRADIENT_PULSE_FLOOR = 0.45f;

    /** Lookup table of background-glow colors indexed by pulse intensity, so the render
     * loop never allocates a Color. Built once at class-load; intensity-only dependent. */
    private static final int GLOW_LUT_SIZE = 64;
    private static final Color[] GLOW_COLORS = buildGlowColorLut();

    private static final Random RANDOM = new Random();

    private Color hexagonColor;
    private int count;
    private int minSize;
    private int maxSize;
    private float speed;
    private float opacity;
    private final List<FloatingHexagon> hexagons = new ArrayList<>();
    private int width;
    private int height;
    private float backgroundPhase = 0f;
    private final List<BackgroundGlow> backgroundGlows = new ArrayList<>();

    // Pre-rendered artwork, rebuilt in initialize() and released in stop():
    private BufferedImage gradientLayerPrimary;
    private BufferedImage gradientLayerSecondary;
    private float primaryLayerMaxRadius;
    private float secondaryLayerMaxRadius;
    private float centerX;
    private float centerY;
    private float maxDistanceFromCenter;
    /** Scratch transform for positioning/scaling the gradient layer blits (render thread only). */
    private final AffineTransform layerTransform = new AffineTransform();

    public FloatingHexagons_Copilot() {
        super(NAME);
    }

    public List<AbstractProperty> getProperties() {
        List<AbstractProperty> props = new ArrayList<>();
        props.add(LabelProperty.createLabel("Visualizers.Floating Hexagons (copilot).label",
                                            "<html>The " + NAME + " visualizer shows translucent hexagons<br>" +
                                                "floating slowly across the screen at different sizes.</html>"));
        props.add(new ColorProperty(colorPropName, "Hexagon color:", ColorSelectionType.SOLID)
                      .setSolidColor(new Color(80, 180, 255)));
        props.add(new IntegerProperty(countPropName, "Hexagon count:", 18, 4, 200, 1));
        props.add(new IntegerProperty(minSizePropName, "Minimum size:", 28, 8, 240, 1));
        props.add(new IntegerProperty(maxSizePropName, "Maximum size:", 96, 12, 360, 1));
        props.add(new DecimalProperty(speedPropName, "Float speed:", 1.0, 0.1, 4.0, 0.1));
        props.add(new DecimalProperty(opacityPropName, "Opacity:", 0.28, 0.05, 0.75, 0.01));
        return props;
    }

    @Override
    public void initialize(int width, int height) {
        this.width = width;
        this.height = height;

        hexagonColor = ((ColorProperty)AppConfig.getInstance().getPropertiesManager()
                                                .getProperty(colorPropName)).getSolidColor();
        count = ((IntegerProperty)AppConfig.getInstance().getPropertiesManager().getProperty(countPropName))
            .getValue();
        minSize = ((IntegerProperty)AppConfig.getInstance().getPropertiesManager().getProperty(minSizePropName))
            .getValue();
        maxSize = ((IntegerProperty)AppConfig.getInstance().getPropertiesManager().getProperty(maxSizePropName))
            .getValue();
        speed = (float)((DecimalProperty)AppConfig.getInstance().getPropertiesManager().getProperty(speedPropName))
            .getValue();
        opacity = (float)((DecimalProperty)AppConfig.getInstance().getPropertiesManager()
                                                    .getProperty(opacityPropName))
            .getValue();

        count = clamp(count, 1, 200);
        if (minSize > maxSize) {
            int temp = minSize;
            minSize = maxSize;
            maxSize = temp;
        }
        minSize = Math.max(4, minSize);
        maxSize = Math.max(minSize, maxSize);

        releaseCachedArtwork();
        hexagons.clear();
        backgroundGlows.clear();
        backgroundPhase = 0f;

        centerX = width / 2f;
        centerY = height / 2f;
        maxDistanceFromCenter = (float)Math.sqrt(centerX * centerX + centerY * centerY);

        for (int i = 0; i < count; i++) {
            FloatingHexagon hexagon = createHexagon();
            hexagon.sprite = renderHexagonSprite(hexagon);
            hexagons.add(hexagon);
        }

        for (int i = 0; i < 3; i++) {
            backgroundGlows.add(new BackgroundGlow(
                RANDOM.nextFloat() * width,
                RANDOM.nextFloat() * height,
                0.003f + RANDOM.nextFloat() * 0.007f
            ));
        }

        buildGradientLayers();
    }

    @Override
    public void renderFrame(VisualizerContext context) {
        Graphics2D graphics = context.getGraphics();
        float frameScale = (float)clampDeltaSeconds(context.getDeltaTimeSeconds()) * REFERENCE_FPS; // 1.0 at 60fps, whatever the real rate

        drawAnimatedBackground(graphics, frameScale);
        graphics.setComposite(AlphaComposite.SrcOver);

        for (FloatingHexagon hexagon : hexagons) {
            int halfSprite = hexagon.size + 1; // sprite side is 2*size+2, artwork centered
            graphics.drawImage(hexagon.sprite,
                               Math.round(hexagon.x) - halfSprite,
                               Math.round(hexagon.y) - halfSprite,
                               null);

            hexagon.x += (hexagon.vx + (float)Math.sin(hexagon.phase) * hexagon.wobble) * frameScale;
            hexagon.y += (hexagon.vy + (float)Math.cos(hexagon.phase * 0.7f) * (hexagon.wobble * 0.55f)) * frameScale;
            hexagon.phase += hexagon.phaseStep * frameScale;
            wrap(hexagon);
        }

        for (BackgroundGlow glow : backgroundGlows) {
            glow.update(frameScale);
        }
    }

    private void drawAnimatedBackground(Graphics2D graphics, float frameScale) {
        graphics.setColor(Color.BLACK);
        graphics.fillRect(0, 0, width, height);

        backgroundPhase += 0.008f * frameScale;
        if (backgroundPhase > TWO_PI) {
            backgroundPhase -= TWO_PI;
        }

        drawGradientLayers(graphics);
        graphics.setComposite(AlphaComposite.SrcOver);
        drawBackgroundGlows(graphics);
    }

    private void drawGradientLayers(Graphics2D graphics) {
        float pulsePrimary = (float)Math.sin(backgroundPhase) * 0.5f + 0.5f;
        float pulseSec = (float)Math.sin(backgroundPhase * 0.7f) * 0.5f + 0.5f;

        // The pre-rendered layers use their maximum radii, so the pulse scales them down:
        float radiusPrimary = maxDistanceFromCenter * (0.3f + pulsePrimary * 0.2f);
        drawGradientLayer(graphics,
                          gradientLayerPrimary,
                          primaryLayerMaxRadius,
                          radiusPrimary,
                          GRADIENT_PULSE_FLOOR + (1f - GRADIENT_PULSE_FLOOR) * pulsePrimary);

        float pulse2 = (float)Math.sin(backgroundPhase * 1.5f) * 0.5f + 0.5f;
        float radiusSecondary = maxDistanceFromCenter * (0.15f + pulse2 * 0.1f);
        drawGradientLayer(graphics,
                          gradientLayerSecondary,
                          secondaryLayerMaxRadius,
                          radiusSecondary,
                          GRADIENT_PULSE_FLOOR + (1f - GRADIENT_PULSE_FLOOR) * pulse2);
    }

    /**
     * Blits one pre-rendered gradient layer at the current pulse radius and intensity.
     * The two AlphaComposite.getInstance() calls below are the only per-frame allocations
     * in the entire render loop (two small objects, bounded per frame) — everything else
     * is blits of cached artwork. Graphics has no float-coordinate drawImage overload, so
     * positioning goes through a scratch AffineTransform, which also keeps the pulse motion
     * subpixel-smooth instead of snapping to whole pixels.
     */
    private void drawGradientLayer(Graphics2D graphics,
                                   BufferedImage layer,
                                   float layerMaxRadius,
                                   float radius,
                                   float alpha) {
        if (layer == null || radius <= 0f || layerMaxRadius <= 0f) {
            return;
        }
        graphics.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha));

        float scale = radius / layerMaxRadius;
        float halfScaledImage = (layer.getWidth() / 2f) * scale; // keep the layer's center on screen center
        layerTransform.setToIdentity();
        layerTransform.translate(centerX - halfScaledImage, centerY - halfScaledImage);
        layerTransform.scale(scale, scale);
        graphics.drawImage(layer, layerTransform, null);
    }

    private void drawBackgroundGlows(Graphics2D graphics) {
        for (BackgroundGlow glow : backgroundGlows) {
            float intensity = (float)Math.sin(glow.phase) * 0.5f + 0.5f;
            int lutIndex = Math.min(GLOW_LUT_SIZE - 1, Math.round(intensity * (GLOW_LUT_SIZE - 1)));
            graphics.setColor(GLOW_COLORS[lutIndex]);

            int glowRadius = (int)(100 + intensity * 100);
            graphics.fillOval(
                (int)glow.x - glowRadius,
                (int)glow.y - glowRadius,
                glowRadius * 2,
                glowRadius * 2
            );
        }
    }

    @Override
    public void stop() {
        hexagons.clear();
        backgroundGlows.clear();
        releaseCachedArtwork();
    }

    private FloatingHexagon createHexagon() {
        int size = minSize + RANDOM.nextInt((maxSize - minSize) + 1);
        float baseSpeed = Math.max(0.1f, speed);
        float direction = (float)(RANDOM.nextFloat() * Math.PI * 2.0);
        float travelSpeed = baseSpeed * (0.20f + RANDOM.nextFloat() * 0.45f);
        float wobble = Math.max(0.15f, size * 0.015f);

        return new FloatingHexagon(
            RANDOM.nextFloat() * width,
            RANDOM.nextFloat() * height,
            (float)Math.cos(direction) * travelSpeed,
            (float)Math.sin(direction) * travelSpeed * 0.75f,
            size,
            wobble,
            0.01f + (RANDOM.nextFloat() * 0.02f),
            0.55f + (RANDOM.nextFloat() * 0.45f));
    }

    /**
     * Pre-renders one hexagon's fill + outline at its exact final size and alpha. Each
     * hexagon's color and alpha are fixed for the whole run (they derive only from
     * initialize()-time settings), so the finished artwork can be baked once and blitted
     * thereafter — one drawImage replaces two polygon fills, two Color allocations, and
     * a Polygon allocation per hexagon per frame.
     */
    private BufferedImage renderHexagonSprite(FloatingHexagon hexagon) {
        int side = hexagon.size * 2 + 2; // 1px margin around the rounded polygon edges
        BufferedImage sprite = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = sprite.createGraphics();
        try {
            Polygon polygon = new Polygon();
            float spriteCenter = side / 2f;
            for (int i = 0; i < 6; i++) {
                double angle = Math.toRadians(60.0 * i - 30.0);
                polygon.addPoint(
                    Math.round(spriteCenter + (float)Math.cos(angle) * hexagon.size),
                    Math.round(spriteCenter + (float)Math.sin(angle) * hexagon.size));
            }

            int fillAlpha = clamp(Math.round(255.0f * opacity * hexagon.alphaScale), 0, 255);
            int outlineAlpha = clamp(Math.round(255.0f * opacity * 0.45f * hexagon.alphaScale), 0, 255);
            g.setColor(new Color(hexagonColor.getRed(), hexagonColor.getGreen(),
                                 hexagonColor.getBlue(), fillAlpha));
            g.fillPolygon(polygon);
            g.setColor(new Color(255, 255, 255, outlineAlpha));
            g.drawPolygon(polygon);
        }
        finally {
            g.dispose();
        }
        return sprite;
    }

    /**
     * Pre-renders the two background gradient layers at their maximum (pulse=1) radii.
     * RadialGradientPaint with a transparent final stop is NO_CYCLE by default, so the
     * square images only need to be as large as the gradient's diameter — pixels beyond
     * the radius contribute nothing, exactly as in the original full-screen fillRect.
     */
    private void buildGradientLayers() {
        primaryLayerMaxRadius = maxDistanceFromCenter * 0.5f;   // radius at pulsePrimary=1
        secondaryLayerMaxRadius = maxDistanceFromCenter * 0.25f; // radius at pulse2=1

        // Colors frozen at the pulse=1 state; per-frame pulsing is applied via alpha.
        Color[] primaryColors = {
            new Color(130, 200, 230, 30), // (50+80, 100+100, 150+80, 30)
            new Color(60, 110, 200, 15),  // (20+40, 50+60, 100+100, 15)
            new Color(0, 0, 0, 0)
        };
        Color[] secondaryColors = {
            new Color(180, 200, 250, 20), // (80+100, 150+50, 200+50, 20)
            new Color(100, 180, 255, 0)
        };

        gradientLayerPrimary = renderGradientLayerImage(primaryLayerMaxRadius,
                                                        new float[]{0f, 0.4f, 1f},
                                                        primaryColors);
        gradientLayerSecondary = renderGradientLayerImage(secondaryLayerMaxRadius,
                                                          new float[]{0f, 1f},
                                                          secondaryColors);
    }

    private BufferedImage renderGradientLayerImage(float radius, float[] fractions, Color[] colors) {
        int side = (int)Math.ceil(radius * 2f) + 2;
        BufferedImage image = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setPaint(new RadialGradientPaint(side / 2f, side / 2f, radius, fractions, colors));
            g.fillRect(0, 0, side, side);
        }
        finally {
            g.dispose();
        }
        return image;
    }

    private void releaseCachedArtwork() {
        if (gradientLayerPrimary != null) {
            gradientLayerPrimary.flush();
            gradientLayerPrimary = null;
        }
        if (gradientLayerSecondary != null) {
            gradientLayerSecondary.flush();
            gradientLayerSecondary = null;
        }
        for (FloatingHexagon hexagon : hexagons) {
            if (hexagon.sprite != null) {
                hexagon.sprite.flush();
                hexagon.sprite = null;
            }
        }
    }

    private void wrap(FloatingHexagon hexagon) {
        int margin = hexagon.size;
        if (hexagon.x < -margin) {
            hexagon.x = width + margin;
        }
        else if (hexagon.x > width + margin) {
            hexagon.x = -margin;
        }

        if (hexagon.y < -margin) {
            hexagon.y = height + margin;
        }
        else if (hexagon.y > height + margin) {
            hexagon.y = -margin;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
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

    private static Color[] buildGlowColorLut() {
        Color[] lut = new Color[GLOW_LUT_SIZE];
        for (int i = 0; i < GLOW_LUT_SIZE; i++) {
            float intensity = (float)i / (GLOW_LUT_SIZE - 1);
            lut[i] = new Color(
                clamp((int)(100 * intensity), 0, 255),
                clamp((int)(150 * intensity), 0, 255),
                clamp((int)(200 * intensity), 0, 255),
                clamp((int)(40 * intensity), 0, 255)
            );
        }
        return lut;
    }

    private static final class FloatingHexagon {
        private float x;
        private float y;
        private float vx;
        private float vy;
        private final int size;
        private final float wobble;
        private final float phaseStep;
        private final float alphaScale;
        private float phase;
        /** Pre-rendered fill+outline artwork, set once in initialize(). */
        private BufferedImage sprite;

        private FloatingHexagon(float x, float y, float vx, float vy, int size, float wobble,
                                float phaseStep, float alphaScale) {
            this.x = x;
            this.y = y;
            this.vx = vx;
            this.vy = vy;
            this.size = size;
            this.wobble = wobble;
            this.phaseStep = phaseStep;
            this.alphaScale = alphaScale;
            this.phase = RANDOM.nextFloat() * (float)(Math.PI * 2.0);
        }
    }

    private static final class BackgroundGlow {
        private float x;
        private float y;
        private float speed;
        private float phase;

        private BackgroundGlow(float x, float y, float speed) {
            this.x = x;
            this.y = y;
            this.speed = speed;
            this.phase = RANDOM.nextFloat() * (float)(Math.PI * 2.0);
        }

        private void update(float frameScale) {
            phase += speed * frameScale;
            if (phase > TWO_PI) {
                phase -= TWO_PI;
            }
        }
    }
}