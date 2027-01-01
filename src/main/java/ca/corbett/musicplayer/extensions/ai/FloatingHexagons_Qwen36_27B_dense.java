package ca.corbett.musicplayer.extensions.ai;

import ca.corbett.extras.properties.AbstractProperty;
import ca.corbett.extras.properties.DecimalProperty;
import ca.corbett.extras.properties.EnumProperty;
import ca.corbett.extras.properties.IntegerProperty;
import ca.corbett.extras.properties.LabelProperty;
import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizerContext;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.GeneralPath;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * FloatingHexagonsVisualizer renders a swarm of semi-transparent hexagons
 * that drift gently across the screen with a breeze-like motion.
 * Each hexagon uses radial gradients and layered glow strokes for a soft,
 * ethereal appearance. The background is a slowly shifting gradient.
 * <p>
 * Written by Qwen 3.6 27B dense.
 * <p>
 * Performance pass (visualizer_improvements.md §4.13, §4.2–§4.5):
 * <ul>
 *   <li>The full-screen {@code bgBuffer} that initialize() allocated and nobody ever drew
 *       is gone (§4.3: offscreen buffers get no OpenGL acceleration anyway).</li>
 *   <li>The moving background gradient blob is pre-rendered once into a half-resolution
 *       sprite (it's a smooth gradient — the upscaling is invisible) and panned per frame
 *       with a translated blit, replacing a full-screen RadialGradientPaint rasterization
 *       plus a full-screen base fill's worth of per-frame gradient work.</li>
 *   <li>Every particle's gradient paint, three glow colors, edge color, and stroke are
 *       built once at initialize() in <i>unit</i> hexagon space. Per frame, a particle is
 *       one shared unit path drawn through a scratch AffineTransform — no GeneralPath,
 *       RadialGradientPaint, Color, or BasicStroke construction in the render loop at all.</li>
 *   <li>On top of that, each particle's full artwork (glow layers, gradient fill, edge
 *       stroke, and its own alpha — all fixed for the particle's lifetime) is baked once
 *       into a sprite, reducing the per-frame cost to a single rotated blit. If the total
 *       sprite memory would exceed {@link #MAX_SPRITE_CACHE_BYTES} (a user-chosen swarm of
 *       very large hexagons — overdraw-bound regardless), the cache is declined and the
 *       particles fall back to the live unit-path rendering above.</li>
 *   <li>Motion advances by the host's per-frame delta
 *       ({@link VisualizerContext#getDeltaTimeSeconds()}) instead of by frame count (§4.5).</li>
 * </ul>
 */
public class FloatingHexagons_Qwen36_27B_dense extends VisualizationManager.Visualizer {

    public static final String NAME = "Floating hexagons (Qwen3.6-27B-dense)";

    private static final String COUNT_PROP = "Visualizers.Floating Hexagons (Qwen 27B).count";
    private static final String MIN_SIZE_PROP = "Visualizers.Floating Hexagons (Qwen 27B).minSize";
    private static final String MAX_SIZE_PROP = "Visualizers.Floating Hexagons (Qwen 27B).maxSize";
    private static final String DRIFT_SPEED_PROP = "Visualizers.Floating Hexagons (Qwen 27B).driftSpeed";
    private static final String BREEZE_STRENGTH_PROP = "Visualizers.Floating Hexagons (Qwen 27B).breezeStrength";
    private static final String GLOW_INTENSITY_PROP = "Visualizers.Floating Hexagons (Qwen 27B).glowIntensity";
    private static final String PALETTE_PROP = "Visualizers.Floating Hexagons (Qwen 27B).palette";

    /** The original per-frame motion constants were eyeballed at ~60fps; this restores
     * those same on-screen speeds under any achieved frame rate. */
    private static final float REFERENCE_FPS = 60f;

    /**
     * Upper bound on a single frame delta. The host hands us raw elapsed time
     * (VisualizerContext.getDeltaTimeSeconds()), which after a stall (GC pause, debugger
     * breakpoint, window occlusion) can be huge; integrating an unclamped delta would
     * teleport every particle by the entire stall duration. Clamping trades a little time
     * accuracy for stable-looking motion.
     */
    private static final double MAX_DELTA_SECONDS = 0.25;

    /**
     * Cap on total per-particle sprite memory. Past this point the sprite cache is declined
     * and particles render through the live unit-path code instead: a swarm that large is
     * overdraw-bound no matter how it's drawn, and we'd rather not spend hundreds of MB of
     * RAM on it. At default settings the cache costs a few MB.
     */
    private static final long MAX_SPRITE_CACHE_BYTES = 64L * 1024 * 1024;

    public enum Palette {
        AURORA("Aurora"),
        TWILIGHT("Twilight"),
        OCEAN("Ocean"),
        CLOUD("Cloud");

        private final String label;

        Palette(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private int width;
    private int height;
    private HexParticle[] particles;
    private Random rng;
    /** Accumulated clamped per-frame delta, in seconds: the continuous-phase clock for the
     *  breeze and pulse phases. A double is deliberate - these visualizers can run for days,
     *  and float accumulation degrades in precision long before anyone closes the music
     *  player. Render-thread only. */
    private double elapsedSeconds;

    // Configuration values (reloaded on initialize)
    private int count;
    private int minSize;
    private int maxSize;
    private double driftSpeed;
    private double breezeStrength;
    private double glowIntensity;
    private Palette palette;

    // Background (pre-rendered once in initialize):
    private double bgPhase;
    private BufferedImage blobSprite;
    private float blobRadius;
    private Color backgroundColor;
    private Color[] blobColors;
    private static final float[] BLOB_FRACTIONS = {0f, 0.5f, 1f};

    // Shared render scratch, all built once in initialize():
    private GeneralPath unitHexagonPath; // unit-radius hexagon, centered at origin
    private AffineTransform particleTransform;
    private AffineTransform blobTransform;

    public FloatingHexagons_Qwen36_27B_dense() {
        super(NAME);
    }

    public List<AbstractProperty> getProperties() {
        List<AbstractProperty> props = new ArrayList<>();
        props.add(LabelProperty.createLabel("Visualizers.Floating Hexagons (Qwen 27B).label",
                                            "<html>The " + NAME + " visualizer renders a swarm of semi-transparent<br>" +
                                                "hexagons that drift gently across the screen with a breeze-like<br>" +
                                                "motion. Each hexagon uses radial gradients and layered glow<br>" +
                                                "strokes for a soft, ethereal appearance.</html>"
        ));
        props.add(new IntegerProperty(COUNT_PROP, "Hexagon count:", 40, 8, 120, 2));
        props.add(new IntegerProperty(MIN_SIZE_PROP, "Min size:", 15, 5, 60, 1));
        props.add(new IntegerProperty(MAX_SIZE_PROP, "Max size:", 80, 30, 200, 5));
        AbstractProperty speedProp = new DecimalProperty(DRIFT_SPEED_PROP, "Drift speed:", 1.0, 0.2, 4.0, 0.1);
        speedProp.setHelpText("How fast the hexagons drift across the screen");
        props.add(speedProp);
        AbstractProperty breezeProp = new DecimalProperty(BREEZE_STRENGTH_PROP, "Breeze strength:", 3.0, 0.5, 12.0, 0.5);
        breezeProp.setHelpText("How strongly the breeze wavers the hexagons");
        props.add(breezeProp);
        AbstractProperty glowProp = new DecimalProperty(GLOW_INTENSITY_PROP, "Glow intensity:", 0.6, 0.0, 1.0, 0.05);
        glowProp.setHelpText("How pronounced the glow effect is around each hexagon");
        props.add(glowProp);
        props.add(new EnumProperty<>(PALETTE_PROP, "Color palette:", Palette.AURORA));
        return props;
    }

    @Override
    public void initialize(int width, int height) {
        this.width = width;
        this.height = height;
        this.rng = new Random(System.nanoTime());

        // Read configuration from the properties manager
        count = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager()
                                            .getProperty(COUNT_PROP)).getValue();
        minSize = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager()
                                              .getProperty(MIN_SIZE_PROP)).getValue();
        maxSize = ((IntegerProperty) AppConfig.getInstance().getPropertiesManager()
                                              .getProperty(MAX_SIZE_PROP)).getValue();
        driftSpeed = ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                 .getProperty(DRIFT_SPEED_PROP)).getValue();
        breezeStrength = ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                     .getProperty(BREEZE_STRENGTH_PROP)).getValue();
        glowIntensity = ((DecimalProperty) AppConfig.getInstance().getPropertiesManager()
                                                    .getProperty(GLOW_INTENSITY_PROP)).getValue();
        palette = ((EnumProperty<Palette>) AppConfig.getInstance().getPropertiesManager()
                                                    .getProperty(PALETTE_PROP)).getSelectedItem();

        elapsedSeconds = 0;
        releaseCachedArtwork();
        bgPhase = 0;

        backgroundColor = new Color(0.02f, 0.02f, 0.04f);
        buildBlobColors();
        buildBlobSprite();
        unitHexagonPath = createUnitHexagonPath();
        particleTransform = new AffineTransform();
        blobTransform = new AffineTransform();

        spawnParticles();
    }

    private void spawnParticles() {
        particles = new HexParticle[count];
        long totalSpriteBytes = 0;
        for (int i = 0; i < count; i++) {
            particles[i] = new HexParticle();
            totalSpriteBytes += (long) particles[i].sprite.getWidth()
                * particles[i].sprite.getHeight() * 4; // TYPE_INT_ARGB is 4 bytes/px
        }
        if (totalSpriteBytes > MAX_SPRITE_CACHE_BYTES) {
            for (HexParticle p : particles) {
                p.sprite.flush();
                p.sprite = null; // fall back to live unit-path rendering (see draw())
            }
        }
    }

    /**
     * Pre-renders the moving background gradient blob once, at half resolution. The blob is
     * a pure smooth gradient, so doubling it back up on each blit is visually lossless, and
     * the halved memory (and faster rasterization at build time) are free wins. The blob's
     * <i>shape</i> never changes — only its position — which is exactly the case sprite
     * caching was made for (§4.2).
     */
    private void buildBlobSprite() {
        blobRadius = 0.8f * Math.max(width, height);
        int side = (int)Math.ceil(blobRadius); // half-resolution of the 2*blobRadius diameter
        try {
            blobSprite = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = blobSprite.createGraphics();
            try {
                g.setPaint(new RadialGradientPaint(side / 2f, side / 2f, side / 2f,
                                                   BLOB_FRACTIONS, blobColors));
                g.fillRect(0, 0, side, side);
            }
            finally {
                g.dispose();
            }
        }
        catch (IllegalArgumentException e) {
            // Fallback if the gradient is invalid: render without the blob rather than crash.
            blobSprite = null;
        }
    }

    private void buildBlobColors() {
        // Deep dark background with a slowly shifting gradient overlay.
        // Base: near-black. These were allocated per frame in the original; the palette is
        // fixed for the whole run, so they're built once:
        switch (palette) {
            case AURORA:
                blobColors = new Color[]{
                    new Color(0.1f, 0.3f, 0.4f, 0.3f),
                    new Color(0.05f, 0.15f, 0.25f, 0.1f),
                    new Color(0f, 0f, 0f, 0f)
                };
                break;
            case TWILIGHT:
                blobColors = new Color[]{
                    new Color(0.25f, 0.1f, 0.3f, 0.3f),
                    new Color(0.1f, 0.05f, 0.2f, 0.1f),
                    new Color(0f, 0f, 0f, 0f)
                };
                break;
            case OCEAN:
                blobColors = new Color[]{
                    new Color(0.05f, 0.2f, 0.3f, 0.3f),
                    new Color(0.02f, 0.1f, 0.2f, 0.1f),
                    new Color(0f, 0f, 0f, 0f)
                };
                break;
            case CLOUD:
                blobColors = new Color[]{
                    new Color(0.15f, 0.15f, 0.2f, 0.3f),
                    new Color(0.08f, 0.08f, 0.12f, 0.1f),
                    new Color(0f, 0f, 0f, 0f)
                };
                break;
            default:
                blobColors = new Color[]{
                    new Color(0.1f, 0.2f, 0.3f, 0.3f),
                    new Color(0.05f, 0.1f, 0.2f, 0.1f),
                    new Color(0f, 0f, 0f, 0f)
                };
        }
    }

    @Override
    public void renderFrame(VisualizerContext context) {
        double deltaSeconds = clampDeltaSeconds(context.getDeltaTimeSeconds());
        elapsedSeconds += deltaSeconds;
        float frameScale = (float)deltaSeconds * REFERENCE_FPS; // 1.0 at 60fps, whatever the real rate
        Graphics2D g = context.getGraphics();
        bgPhase += 0.002 * frameScale;

        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        // Deliberately NOT setting KEY_RENDERING=VALUE_RENDER_QUALITY here (the original did):
        // measured on this pipeline, the quality hint makes scaled drawImage ~3.3x slower
        // (20ms vs 6ms for a 1080p blob blit) while being visually indistinguishable for
        // smooth gradients and straight-edged hexagons. Antialiasing stays on because the
        // fallback path draws thin strokes whose edges need it.

        // The particle loop installs absolute transforms on g, so remember the host's
        // transform and restore it before returning — the host draws its pause icon and
        // text overlay on this same Graphics2D afterwards:
        AffineTransform hostTransform = g.getTransform();

        drawBackground(g);

        // Update and render each particle
        for (HexParticle p : particles) {
            p.update(elapsedSeconds, frameScale, breezeStrength, driftSpeed);
            p.draw(g);
        }

        g.setTransform(hostTransform);
    }

    private void drawBackground(Graphics2D g) {
        g.setColor(backgroundColor);
        g.fillRect(0, 0, width, height);

        // Pan the pre-rendered blob sprite to its current position. The gradient itself
        // is never rasterized in the render loop anymore. The sprite is half-resolution, so
        // the transform scales it back up 2x (visually lossless for a smooth gradient):
        if (blobSprite != null) {
            float phaseShift = (float) Math.sin(bgPhase);
            float cx = width * (0.5f + 0.3f * phaseShift);
            float cy = height * (0.5f + 0.2f * (float) Math.sin(bgPhase * 0.7));
            float spriteHalf = blobSprite.getWidth() / 2f;
            float scale = blobRadius / spriteHalf;
            blobTransform.setToIdentity();
            blobTransform.translate(cx - spriteHalf * scale, cy - spriteHalf * scale);
            blobTransform.scale(scale, scale);
            g.drawImage(blobSprite, blobTransform, null);
        }
    }

    @Override
    public void stop() {
        if (particles != null) {
            for (HexParticle p : particles) {
                if (p.sprite != null) {
                    p.sprite.flush();
                }
            }
        }
        releaseCachedArtwork();
        particles = null;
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

    private void releaseCachedArtwork() {
        if (blobSprite != null) {
            blobSprite.flush();
            blobSprite = null;
        }
    }

    /**
     * A unit-radius hexagon centered at the origin. Every particle draws this same path
     * through a translate/rotate/scale transform, which reproduces the original's
     * per-particle path construction (center + size*(cos/sin of rot+i*60)) exactly, with
     * none of the per-frame trigonometry and allocation.
     */
    private static GeneralPath createUnitHexagonPath() {
        GeneralPath path = new GeneralPath();
        for (int i = 0; i < 6; i++) {
            double angle = Math.toRadians(i * 60.0);
            float px = (float)Math.cos(angle);
            float py = (float)Math.sin(angle);
            if (i == 0) {
                path.moveTo(px, py);
            }
            else {
                path.lineTo(px, py);
            }
        }
        path.closePath();
        return path;
    }

    // ---- Inner particle class ----

    private class HexParticle {
        float x, y;
        float size;
        float rotation; // degrees, as in the original
        float alpha;
        Color baseColor;
        Color edgeColor;

        // Breeze motion parameters (unique per particle for organic feel)
        float phaseX, phaseY, phaseRot;
        float freqX, freqY, freqRot;
        float driftDx, driftDy;

        // Pre-built render artifacts (fixed for the particle's whole life):
        final RadialGradientPaint fillPaint; // in unit hexagon space
        final Color[] glowColors;            // index 0..2 = glow layers 1..3
        final Color strokeColor;
        final BasicStroke edgeStroke;        // width 0.8/size: the scale(size) transform restores 0.8px
        /** Baked full artwork (glow + fill + stroke + alpha), or null if the sprite cache
         * was declined for memory. Nulled in place by the memory guard, hence not final. */
        BufferedImage sprite;

        HexParticle() {
            x = rng.nextFloat() * width;
            y = rng.nextFloat() * height;
            size = minSize + rng.nextFloat() * (maxSize - minSize);
            rotation = rng.nextFloat() * 360f;
            alpha = 0.12f + rng.nextFloat() * 0.28f;

            // Color from palette
            float[] hsl = paletteHsl(rng);
            baseColor = Color.getHSBColor(hsl[0], hsl[1], hsl[2]);
            edgeColor = Color.getHSBColor(hsl[0], hsl[1] * 0.5f, Math.min(1f, hsl[2] * 1.5f));

            // Unique motion parameters
            phaseX = rng.nextFloat() * 2 * (float) Math.PI;
            phaseY = rng.nextFloat() * 2 * (float) Math.PI;
            phaseRot = rng.nextFloat() * 2 * (float) Math.PI;
            freqX = 0.003f + rng.nextFloat() * 0.008f;
            freqY = 0.002f + rng.nextFloat() * 0.007f;
            freqRot = 0.001f + rng.nextFloat() * 0.004f;
            driftDx = (rng.nextFloat() - 0.5f) * 0.5f;
            driftDy = (rng.nextFloat() - 0.5f) * 0.3f;

            // Main fill: the original painted a radial gradient centered on the particle
            // with radius size*0.9. In unit space that's radius 0.9 at the origin:
            Color centerColor = new Color(baseColor.getRed(), baseColor.getGreen(), baseColor.getBlue(),
                                          (int)(alpha * 255));
            Color edgeColorA = new Color(baseColor.getRed(), baseColor.getGreen(), baseColor.getBlue(),
                                         (int)(alpha * 0.15f * 255));
            fillPaint = new RadialGradientPaint(0f, 0f, 0.9f,
                                                new float[]{0f, 1f},
                                                new Color[]{centerColor, edgeColorA});

            // Glow layers: same relative alphas as the original's per-frame construction:
            glowColors = new Color[3];
            for (int layer = 1; layer <= 3; layer++) {
                float glowAlpha = alpha * 0.15f * (float)glowIntensity / layer;
                glowColors[layer - 1] = new Color(baseColor.getRed(), baseColor.getGreen(),
                                                  baseColor.getBlue(), (int)(glowAlpha * 255));
            }

            int strokeAlpha = Math.min(255, (int)(alpha * 1.5f * 255));
            strokeColor = new Color(edgeColor.getRed(), edgeColor.getGreen(),
                                    edgeColor.getBlue(), strokeAlpha);
            edgeStroke = new BasicStroke(0.8f / size);

            sprite = renderSprite();
        }

        /**
         * Bakes this particle's complete artwork once, at its final size and alpha: the
         * glow layers, radial gradient fill, and edge stroke, layered exactly as the
         * original's per-frame draw() did. Rendering goes through the same unit-space
         * artifacts as the fallback path (unitHexagonPath, fillPaint, glowColors,
         * edgeStroke), so the sprite and the fallback cannot drift apart.
         */
        private BufferedImage renderSprite() {
            // The widest glow layer reaches size*(1 + 3*0.12*glowIntensity); plus margin
            // for the edge stroke and antialiased pixels:
            float glowExtent = size * (1.0f + 3 * 0.12f * (float)glowIntensity);
            int side = (int)Math.ceil(glowExtent * 2f) + 6;
            BufferedImage image = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = image.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                float spriteCenter = side / 2f;
                AffineTransform st = new AffineTransform(); // one-time local scratch

                if (glowIntensity > 0.01) {
                    for (int layer = 3; layer >= 1; layer--) {
                        float glowScale = size * (1.0f + layer * 0.12f * (float)glowIntensity);
                        st.setToIdentity();
                        st.translate(spriteCenter, spriteCenter);
                        st.scale(glowScale, glowScale);
                        g.setTransform(st);
                        g.setColor(glowColors[layer - 1]);
                        g.fill(unitHexagonPath);
                    }
                }

                st.setToIdentity();
                st.translate(spriteCenter, spriteCenter);
                st.scale(size, size);
                g.setTransform(st);
                g.setPaint(fillPaint);
                g.fill(unitHexagonPath);

                g.setStroke(edgeStroke);
                g.setColor(strokeColor);
                g.draw(unitHexagonPath);
            }
            finally {
                g.dispose();
            }
            return image;
        }

        /**
         * Returns an HSL color from the current palette.
         * Returns float[3] = {hue, saturation, brightness}
         */
        float[] paletteHsl(Random rng) {
            float hue, sat, bright;
            switch (palette) {
                case AURORA:
                    // Teals, greens, soft blues, lavenders
                    float hueChoice = rng.nextFloat();
                    if (hueChoice < 0.3f) {
                        hue = 0.45f + rng.nextFloat() * 0.1f;  // teal-green
                    } else if (hueChoice < 0.6f) {
                        hue = 0.52f + rng.nextFloat() * 0.08f; // blue
                    } else {
                        hue = 0.75f + rng.nextFloat() * 0.1f;  // lavender
                    }
                    sat = 0.3f + rng.nextFloat() * 0.4f;
                    bright = 0.5f + rng.nextFloat() * 0.35f;
                    break;
                case TWILIGHT:
                    // Purples, magentas, warm pinks
                    hue = 0.7f + rng.nextFloat() * 0.2f;
                    sat = 0.25f + rng.nextFloat() * 0.45f;
                    bright = 0.45f + rng.nextFloat() * 0.35f;
                    break;
                case OCEAN:
                    // Blues, teals, cyans
                    hue = 0.5f + rng.nextFloat() * 0.12f;
                    sat = 0.2f + rng.nextFloat() * 0.4f;
                    bright = 0.4f + rng.nextFloat() * 0.4f;
                    break;
                case CLOUD:
                    // Whites, soft grays, barely-tinted pastels
                    hue = rng.nextFloat();
                    sat = 0.02f + rng.nextFloat() * 0.1f;
                    bright = 0.6f + rng.nextFloat() * 0.3f;
                    break;
                default:
                    hue = rng.nextFloat();
                    sat = 0.3f;
                    bright = 0.6f;
            }
            return new float[]{hue, sat, bright};
        }

        void update(double elapsedSeconds, float frameScale, double breezeStr, double driftSpd) {
            // Gentle sine-wave breeze motion (layered for organic feel). The original used a
            // frame counter; elapsed-time equivalents at the reference frame rate preserve
            // the original speeds under any achieved frame rate (§4.5):
            double frameEq = elapsedSeconds * REFERENCE_FPS;
            float breezeX = (float)(Math.sin(frameEq * freqX + phaseX) * breezeStr
                + Math.sin(frameEq * freqX * 1.7f + phaseX * 2.3f) * breezeStr * 0.3f);
            float breezeY = (float)(Math.sin(frameEq * freqY + phaseY) * breezeStr
                + Math.sin(frameEq * freqY * 1.3f + phaseY * 1.7f) * breezeStr * 0.3f);

            x += (driftDx * (float)driftSpd + breezeX) * frameScale;
            y += (driftDy * (float)driftSpd + breezeY) * frameScale;
            rotation += (float)(Math.sin(frameEq * freqRot + phaseRot)) * 0.3f * frameScale;

            // Wrap around screen edges with padding
            float pad = size * 1.5f;
            if (x < -pad) x = width + pad;
            else if (x > width + pad) x = -pad;
            if (y < -pad) y = height + pad;
            else if (y > height + pad) y = -pad;
        }

        void draw(Graphics2D g) {
            if (sprite != null) {
                // The fast path: one rotated blit. Glow, gradient, stroke, and alpha are
                // all baked into the sprite, so there is nothing left to allocate or
                // rasterize per frame beyond the blit itself:
                float halfSprite = sprite.getWidth() / 2f;
                particleTransform.setToIdentity();
                particleTransform.translate(x, y);
                particleTransform.rotate(Math.toRadians(rotation));
                particleTransform.translate(-halfSprite, -halfSprite);
                g.drawImage(sprite, particleTransform, null);
                return;
            }

            // Fallback (only when the sprite cache was declined for memory): draw the
            // shared unit path through the pre-built paints via transform. Still zero
            // per-frame allocations, just more rasterization work per particle.
            double rotRad = Math.toRadians(rotation);

            // Glow layers: draw larger, more transparent versions first (as original):
            if (glowIntensity > 0.01) {
                for (int layer = 3; layer >= 1; layer--) {
                    float glowScale = size * (1.0f + layer * 0.12f * (float)glowIntensity);
                    applyParticleTransform(g, rotRad, glowScale);
                    g.setColor(glowColors[layer - 1]);
                    g.fill(unitHexagonPath);
                }
            }

            // Main fill with radial gradient (unit space; the transform supplies size):
            applyParticleTransform(g, rotRad, size);
            g.setPaint(fillPaint);
            g.fill(unitHexagonPath);

            // Crisp edge stroke:
            g.setStroke(edgeStroke);
            g.setColor(strokeColor);
            g.draw(unitHexagonPath);
        }

        private void applyParticleTransform(Graphics2D g, double rotRad, float scale) {
            particleTransform.setToIdentity();
            particleTransform.translate(x, y);
            particleTransform.rotate(rotRad);
            particleTransform.scale(scale, scale);
            g.setTransform(particleTransform);
        }
    }
}