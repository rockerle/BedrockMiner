package bedrockminer.bm.mixins;

import bedrockminer.bm.client.BmClient;
import bedrockminer.bm.client.Miner;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
public class MultiPlayerGameModeMixin {

    @Unique
    private Miner bedrockminer$miner;
    @Unique
    private boolean bedrockminer$clickMine = false;
    @Unique
    private boolean bedrockminer$interacting = false;

    @Shadow
    @Final
    private Minecraft minecraft;

    @Unique
    private Miner bedrockminer$getMiner() {
        if (minecraft.player == null || minecraft.level == null) {
            return null;
        }
        if (bedrockminer$miner == null || bedrockminer$miner.getPlayer() != minecraft.player) {
            if (bedrockminer$miner != null) {
                bedrockminer$miner.reset();
            }
            bedrockminer$miner = new Miner(minecraft.player);
        }
        return bedrockminer$miner;
    }

    @Inject(at = @At("HEAD"), method = "startDestroyBlock", cancellable = true)
    public void bedrockminer$onStartDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        if (!bedrockminer$clickMine || minecraft.player == null) {
            return;
        }
        Miner m = bedrockminer$getMiner();
        if (m == null) {
            return;
        }
        if (m.isRunning()) {
            cir.setReturnValue(false);
            cir.cancel();
            return;
        }
        Block targetBlock = minecraft.player.level().getBlockState(pos).getBlock();
        if (m.getTargetBlocks().contains(targetBlock)) {
            m.start(pos, direction);
            cir.setReturnValue(false);
            cir.cancel();
        }
    }

    @Inject(at = @At("TAIL"), method = "tick")
    public void bedrockminer$tick(CallbackInfo ci) {
        if (minecraft.player == null || minecraft.level == null) {
            if (bedrockminer$miner != null) {
                bedrockminer$miner.reset();
                bedrockminer$miner = null;
            }
            return;
        }
        Miner m = bedrockminer$getMiner();
        if (m != null && m.isRunning()) {
            try {
                m.tick();
            } catch (Exception e) {
                m.reset();
            }
        }
        while (BmClient.toggleMiner.consumeClick()) {
            if (bedrockminer$clickMine) {
                bedrockminer$clickMine = false;
                if (bedrockminer$miner != null) {
                    bedrockminer$miner.reset();
                }
                bedrockminer$miner = null;
            } else {
                bedrockminer$clickMine = true;
            }
            minecraft.player.displayClientMessage(
                    Component.literal(String.format("Toggle bedrock miner %s", bedrockminer$clickMine ? "§2on" : "§4off")),
                    true
            );
        }

        if (bedrockminer$interacting) {
            bedrockminer$interacting = false;
        }
    }

    @Inject(at = @At("HEAD"), method = "useItem", cancellable = true)
    public void bedrockminer$onUseItem(Player player, InteractionHand hand, CallbackInfoReturnable<InteractionResult> cir) {
        if (!bedrockminer$interacting
                && bedrockminer$clickMine
                && minecraft.hitResult != null
                && minecraft.hitResult.getType() == HitResult.Type.BLOCK) {
            Miner m = bedrockminer$getMiner();
            if (m == null || m.isRunning()) {
                return;
            }
            bedrockminer$interacting = true;
            Block toAdd = player.level().getBlockState(((BlockHitResult) minecraft.hitResult).getBlockPos()).getBlock();
            if (Miner.isBlacklisted(toAdd)) {
                player.displayClientMessage(
                        Component.literal("§cProtected admin block cannot be added: ").append(toAdd.getName()),
                        false
                );
                cir.setReturnValue(InteractionResult.FAIL);
                cir.cancel();
                return;
            }
            if (m.getTargetBlocks().contains(toAdd)) {
                m.removeTargetBlock(toAdd);
                player.displayClientMessage(
                        Component.literal("Removed ").append(toAdd.getName()).append(" from target block list"),
                        false
                );
            } else if (m.addTargetBlock(toAdd)) {
                player.displayClientMessage(
                        Component.literal("Added ").append(toAdd.getName()).append(" to target block list"),
                        false
                );
            }
            cir.setReturnValue(InteractionResult.FAIL);
            cir.cancel();
        }
    }
}
