package ca.corbett.musicplayer.extensions.ai;

import ca.corbett.musicplayer.AppConfig;
import ca.corbett.musicplayer.extensions.MusicPlayerExtensionManager;
import ca.corbett.musicplayer.ui.SpectrumAudioAnalysis;
import ca.corbett.musicplayer.ui.VisualizationManager;
import ca.corbett.musicplayer.ui.VisualizerContext;
import ca.corbett.musicplayer.ui.WaveformPeaksAccess;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless smoke test: every visualizer in this extension must initialize, survive a
 * burst of renderFrame() calls, draw something, and stop cleanly. The 5.0 API migration
 * (Issue #131) changed how frames arrive - the host now hands each visualizer a
 * {@link VisualizerContext} instead of a bare (Graphics2D, trackInfo) pair - so this test
 * drives the visualizers exactly the way the 5.0 render loop does.
 * <p>
 * The performance work (sprite caching, pre-rendered backgrounds, transform-based drawing)
 * touched the guts of all three render loops, so this is the cheapest possible regression
 * net - it runs in well under a second and catches NPEs, bad image types, and blank frames.
 */
class VisualizerRenderSmokeTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 180;
    private static final int FRAMES = 10;

    /** The HIGH-cadence frame interval (25 ms) the host's render loop targets. */
    private static final double NORMAL_DELTA_SECONDS = 0.025;

    /**
     * One deliberately absurd delta, simulating a GC pause or debugger stall. The host hands
     * visualizers raw elapsed time and leaves the clamping to them (VisualizerContext
     * contract), so this frame proves each visualizer survives a stall without teleporting
     * its motion or exploding.
     */
    private static final double STALL_DELTA_SECONDS = 30.0;
    private static final int STALL_FRAME_INDEX = 5;

    /**
     * The VisualizerData generation these test frames claim to carry. Nothing loads or changes
     * tracks here, so every frame legitimately comes from one snapshot; the visualizers' optional
     * generation-change resets therefore never fire mid-burst, matching real continuous playback.
     */
    private static final long SINGLE_SNAPSHOT_GENERATION = 1L;

    @BeforeAll
    static void registerExtensionConfigProperties() {
        // Mirror the application's startup flow: the extension is added to the extension
        // manager (which collects its createConfigProperties()), and AppConfig's
        // PropertiesManager is then (re)built from the internal properties plus every enabled
        // extension's properties. That list is snapshotted at construction - PropertiesManager
        // has no public add - so the extension must be registered before AppConfig is first
        // touched, or initialize()'s getProperty() calls return null and every visualizer dies
        // with an NPE before it ever draws a pixel.
        MusicPlayerExtensionManager.getInstance().addExtension(new AiVisualizerExtension(), true);
        AppConfig.getInstance().reinitialize();
    }

    @Test
    void renderFrames_allVisualizers_shouldDrawContentAndStopCleanly() {
        VisualizationManager.Visualizer[] visualizers = {
            new FloatingHexagons_Copilot(),
            new FloatingHexagons_Qwen36_35B_A3B(),
            new FloatingHexagons_Qwen36_27B_dense()
        };

        for (VisualizationManager.Visualizer visualizer : visualizers) {
            BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = image.createGraphics();

            // GIVEN a fresh visualizer and a blank target surface,
            // WHEN it initializes and renders a burst of frames through the 5.0 context API,
            // THEN nothing should throw (AppConfig was bootstrapped by registerExtensionConfigProperties):
            assertDoesNotThrow(() -> {
                visualizer.initialize(WIDTH, HEIGHT);
                for (int frame = 0; frame < FRAMES; frame++) {
                    visualizer.renderFrame(newContext(g, frame));
                }
            }, visualizer.getName() + " failed during initialize/renderFrame");

            // THEN the frame must not be blank (every visualizer has at least a
            //      non-zero background or artwork somewhere on screen):
            assertTrue(hasNonBlackPixel(image),
                       visualizer.getName() + " rendered a blank frame");

            // AND stopping must release everything without throwing:
            assertDoesNotThrow(visualizer::stop, visualizer.getName() + " failed during stop()");
            g.dispose();
        }
    }

    /**
     * Builds a frame context the way the 5.0 render loop does, minus the things a headless
     * test JVM cannot have: no track is playing (trackInfo null - always legal), no analysis
     * data exists yet (the neutral SpectrumAudioAnalysis/WaveformPeaksAccess instances report
     * unavailability and zeros, exactly as AudioPanel does before the first decode), and no
     * display configuration (null - the context contract says visualizers must tolerate it).
     * All frames share one generation, as they would during uninterrupted playback of one track.
     */
    private static VisualizerContext newContext(Graphics2D graphics, int frame) {
        double deltaSeconds = (frame == STALL_FRAME_INDEX) ? STALL_DELTA_SECONDS : NORMAL_DELTA_SECONDS;
        long frameTimeNanos = frame * (long)(NORMAL_DELTA_SECONDS * 1_000_000_000L);
        return new VisualizerContext(graphics,
                                     null,
                                     new SpectrumAudioAnalysis(null),
                                     new WaveformPeaksAccess(null),
                                     SINGLE_SNAPSHOT_GENERATION,
                                     null,
                                     frameTimeNanos,
                                     deltaSeconds,
                                     frame,
                                     WIDTH,
                                     HEIGHT);
    }

    private static boolean hasNonBlackPixel(BufferedImage image) {
        for (int y = 0; y < HEIGHT; y += 5) {
            for (int x = 0; x < WIDTH; x += 5) {
                if ((image.getRGB(x, y) & 0xFFFFFF) != 0) {
                    return true;
                }
            }
        }
        return false;
    }
}