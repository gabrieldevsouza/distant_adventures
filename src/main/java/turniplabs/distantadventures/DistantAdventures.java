package turniplabs.distantadventures;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.halplibe.HalpLibe;
import turniplabs.halplibe.event.defs.CommonEvents;
import turniplabs.halplibe.util.dependency.Key;

/**
 * Fabric / Babric mod entrypoint for Distant Adventures on Better Than Adventure (BTA) 8.0.1.
 *
 * <p>Registers the mod with HalpLibe, loads persistent configuration from
 * {@code config/distant_adventures.properties}, and initializes the {@link LodManager}
 * lifecycle before the game window enters the main loop.</p>
 */
public class DistantAdventures implements ModInitializer {
    public static final String MOD_ID = HalpLibe.registerMod("distantadventures", true);
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        DistantAdventuresConfig.getInstance().load();
        CommonEvents.BEFORE_GAME_START.listen(Key.of(MOD_ID), this::beforeGameStart);
        CommonEvents.AFTER_GAME_START.listen(Key.of(MOD_ID), this::afterGameStart);
        LOGGER.info("Distant Adventures initialized! Persistent cache and dual solid/translucent rendering active.");
    }

    public void beforeGameStart() {
        LodManager.getInstance();
    }

    public void afterGameStart() {
        LOGGER.info("Distant Adventures ready. Press F6 in-game to toggle LODs.");
    }
}
