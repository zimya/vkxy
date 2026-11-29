package me.cortex.voxy.client;

import me.cortex.voxy.common.Logger;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.player.LocalPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Driver for {@code ./gradlew runTestWorld}. Active only when -Dvoxy.testWorld=true.
 * <p>
 * Configurable via system properties (or Gradle -P/-D properties):
 * <ul>
 *   <li>{@code voxy.testWorld.mode}: {@code still} (default), {@code rotate}, {@code ascend}, or comma-separated (e.g. {@code rotate,ascend})</li>
 *   <li>{@code voxy.testWorld.view}: {@code keep} (default, keeps saved view), {@code up}, {@code down}, {@code level}, or pitch angle in degrees</li>
 *   <li>{@code voxy.testWorld.shots}: number of screenshots to take during active phase (default {@code 8})</li>
 *   <li>{@code voxy.testWorld.duration}: active run duration in seconds after warmup (default {@code 20})</li>
 * </ul>
 */
public final class VoxyTestWorld {
    private static final int WARMUP_TICKS = 100;
    private static final int TICKS_PER_SECOND = 20;
    private static final double ASCEND_SPEED_PER_TICK = 0.25; // 5 blocks/sec
    private static final float PITCH_UP = -30.0f;
    private static final float PITCH_DOWN = 30.0f;
    private static final float PITCH_LEVEL = 0.0f;

    private static final String DEFAULT_MODE = "still";
    private static final String DEFAULT_VIEW = "keep";
    private static final int DEFAULT_SHOTS = 8;
    private static final double DEFAULT_DURATION_SECONDS = 20.0;

    private static boolean rotate = false;
    private static boolean ascend = false;
    private static Float targetPitch = null;
    private static int shots = DEFAULT_SHOTS;
    private static int activeTicks = (int) (DEFAULT_DURATION_SECONDS * TICKS_PER_SECOND);

    private static int tick = 0;
    private static int shotsTaken = 0;
    private static float initialYaw = 0.0f;
    private static boolean initializedOrigin = false;

    private VoxyTestWorld() {}

    public static boolean enabled() {
        return Boolean.getBoolean("voxy.testWorld");
    }

    public static void init() {
        if (!enabled()) return;
        loadConfig();
        Logger.info(String.format(Locale.ROOT,
                "Voxy test world driver enabled (mode=%s, view=%s, shots=%d, duration=%.1fs [%d active ticks])",
                formatMode(), targetPitch == null ? "keep" : String.format(Locale.ROOT, "%.1f", targetPitch),
                shots, activeTicks / (double) TICKS_PER_SECOND, activeTicks));
        ClientTickEvents.END_CLIENT_TICK.register(VoxyTestWorld::onTick);
    }

    private static void loadConfig() {
        String modeProp = System.getProperty("voxy.testWorld.mode", DEFAULT_MODE).trim().toLowerCase(Locale.ROOT);
        rotate = false;
        ascend = false;
        if (!modeProp.isEmpty()) {
            for (String token : modeProp.split(",")) {
                String t = token.trim();
                switch (t) {
                    case "", "still" -> {}
                    case "rotate" -> rotate = true;
                    case "ascend" -> ascend = true;
                    default -> Logger.warn("Unknown voxy.testWorld.mode token: '" + t + "', ignoring");
                }
            }
        }

        String viewProp = System.getProperty("voxy.testWorld.view", DEFAULT_VIEW).trim().toLowerCase(Locale.ROOT);
        targetPitch = switch (viewProp) {
            case "", "keep" -> null;
            case "up" -> PITCH_UP;
            case "down" -> PITCH_DOWN;
            case "level" -> PITCH_LEVEL;
            default -> {
                try {
                    float parsed = Float.parseFloat(viewProp);
                    yield Math.max(-90.0f, Math.min(90.0f, parsed));
                } catch (NumberFormatException e) {
                    Logger.warn("Unknown voxy.testWorld.view value: '" + viewProp + "', falling back to keep");
                    yield null;
                }
            }
        };

        String shotsProp = System.getProperty("voxy.testWorld.shots");
        if (shotsProp != null && !shotsProp.isBlank()) {
            try {
                shots = Math.max(0, Integer.parseInt(shotsProp.trim()));
            } catch (NumberFormatException e) {
                Logger.warn("Invalid voxy.testWorld.shots value: '" + shotsProp + "', using default " + DEFAULT_SHOTS);
                shots = DEFAULT_SHOTS;
            }
        }

        String durationProp = System.getProperty("voxy.testWorld.duration");
        double durationSec = DEFAULT_DURATION_SECONDS;
        if (durationProp != null && !durationProp.isBlank()) {
            try {
                double parsed = Double.parseDouble(durationProp.trim());
                if (parsed > 0) {
                    durationSec = parsed;
                } else {
                    Logger.warn("voxy.testWorld.duration must be > 0, using default " + DEFAULT_DURATION_SECONDS);
                }
            } catch (NumberFormatException e) {
                Logger.warn("Invalid voxy.testWorld.duration value: '" + durationProp + "', using default " + DEFAULT_DURATION_SECONDS);
            }
        }
        activeTicks = Math.max(1, (int) Math.round(durationSec * TICKS_PER_SECOND));
    }

    private static String formatMode() {
        if (!rotate && !ascend) return "still";
        if (rotate && ascend) return "rotate,ascend";
        return rotate ? "rotate" : "ascend";
    }

    private static void onTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) return;

        tick++;
        if (tick < WARMUP_TICKS) {
            if (tick % 20 == 0) {
                Logger.info("Test world warmup: tick " + tick + "/" + WARMUP_TICKS);
            }
            return;
        }

        if (!initializedOrigin) {
            initializedOrigin = true;
            initialYaw = player.getYRot();
            if (targetPitch != null) {
                player.setXRot(targetPitch);
            }
        }

        int t = tick - WARMUP_TICKS;
        if (t <= activeTicks) {
            if (targetPitch != null) {
                player.setXRot(targetPitch);
            }
            if (rotate) {
                float yaw = (initialYaw + (t * 360.0f / activeTicks)) % 360.0f;
                player.setYRot(yaw);
            }
            if (ascend) {
                player.setNoGravity(true);
                if (player.getAbilities().mayfly) {
                    player.getAbilities().flying = true;
                }
                player.setDeltaMovement(0.0, 0.0, 0.0);
                player.setPos(player.getX(), player.getY() + ASCEND_SPEED_PER_TICK, player.getZ());
            }
        }

        if (t % 20 == 0 && t <= activeTicks) {
            Logger.info(String.format(Locale.ROOT,
                    "Test world tick %d/%d: fps=%d, yaw=%.1f, pitch=%.1f, pos=(%.1f, %.1f, %.1f), voxy=%s",
                    t, activeTicks, mc.getFps(), player.getYRot(), player.getXRot(),
                    player.getX(), player.getY(), player.getZ(), collectVoxyDebug()));
        }

        while (shotsTaken < shots) {
            int scheduledTick = Math.max(1, (int) Math.round((shotsTaken + 1) * (double) activeTicks / shots));
            if (t < scheduledTick) break;
            int n = shotsTaken++;
            Logger.info(String.format(Locale.ROOT,
                    "Test world taking screenshot %d/%d (yaw=%.1f, pitch=%.1f, pos=(%.1f, %.1f, %.1f), voxy=%s)",
                    n + 1, shots, player.getYRot(), player.getXRot(),
                    player.getX(), player.getY(), player.getZ(), collectVoxyDebug()));
            Screenshot.grab(mc.gameDirectory, mc.gameRenderer.mainRenderTarget(),
                    msg -> Logger.info("Screenshot " + n + ": " + msg.getString()));
        }

        if (shotsTaken >= shots && t >= activeTicks + 20) {
            Logger.info("Test world finished, stopping");
            mc.stop();
        }
    }

    private static String collectVoxyDebug() {
        var voxy = me.cortex.voxy.client.core.IVoxyRenderSystemHolder.getNullable();
        List<String> debug = new ArrayList<>();
        if (voxy != null) {
            voxy.addDebugInfo(debug);
        }
        return String.join("; ", debug);
    }
}
