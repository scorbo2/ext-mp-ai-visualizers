package ca.corbett.musicplayer.extensions.ai;

import ca.corbett.musicplayer.ui.VisualizationManager;
import org.junit.jupiter.api.Test;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless smoke test: every visualizer in this extension must initialize, survive a
 * burst of renderFrame() calls, draw something, and stop cleanly. The performance work
 * (sprite caching, pre-rendered backgrounds, transform-based drawing) touched the guts
 * of all three render loops, so this is the cheapest possible regression net — it runs
 * in well under a second and catches NPEs, bad image types, and blank frames.
 */
class VisualizerRenderSmokeTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 180;
    private static final int FRAMES = 10;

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
            // WHEN it initializes and renders a burst of frames,
            // THEN nothing should throw (AppConfig bootstraps on first initialize):
            assertDoesNotThrow(() -> {
                visualizer.initialize(WIDTH, HEIGHT);
                for (int frame = 0; frame < FRAMES; frame++) {
                    visualizer.renderFrame(g, null);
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