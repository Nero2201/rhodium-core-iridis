package dev.iridis.shaderpack;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/**
 * Iris-compatible shaderpack keybindings registered natively into Minecraft 26.4's Controls menu:
 * <ul>
 *   <li>{@code O} — Open Iridis Metal Shaders & Performance screen</li>
 *   <li>{@code K} — Toggle active shaderpack ON / OFF</li>
 *   <li>{@code R} — Hot-reload active shaderpack and options</li>
 * </ul>
 */
public final class IridisKeyBindings {
    public static final KeyMapping.Category CATEGORY =
        KeyMapping.Category.register(Identifier.fromNamespaceAndPath("iridis", "shaders"));

    public static final KeyMapping OPEN_SHADERS = new KeyMapping(
        "key.iridis.shaderpack_screen", InputConstants.Type.KEYBOARD, InputConstants.KEY_O, CATEGORY
    );
    public static final KeyMapping TOGGLE_SHADERS = new KeyMapping(
        "key.iridis.toggle_shaders", InputConstants.Type.KEYBOARD, InputConstants.KEY_K, CATEGORY
    );
    public static final KeyMapping RELOAD_SHADERS = new KeyMapping(
        "key.iridis.reload_shaders", InputConstants.Type.KEYBOARD, InputConstants.KEY_R, CATEGORY
    );

    public static final KeyMapping[] ALL = new KeyMapping[] {
        OPEN_SHADERS, TOGGLE_SHADERS, RELOAD_SHADERS
    };

    private IridisKeyBindings() {}
}
