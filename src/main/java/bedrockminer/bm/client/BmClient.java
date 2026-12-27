package bedrockminer.bm.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;

@Environment(EnvType.CLIENT)
public class BmClient implements ClientModInitializer {

    public static KeyMapping toggleMiner;

    @Override
    public void onInitializeClient() {
        toggleMiner = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.bedrockminer.toggle_miner",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_B,
                "key.category.bedrockminer.category"));

        ClientTickEvents.END_CLIENT_TICK.register(client -> Miner.onEndClientTick());
    }
}
