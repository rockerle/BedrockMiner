package bedrockminer.bm.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class Miner {

    private static final double MAX_INTERACT_REACH_SQ = 4.5 * 4.5;
    private static final int WAIT_BLOCK_TIMEOUT_TICKS = 25;
    private static final int EXTEND_TIMEOUT_TICKS = 40;
    private static final int CLEANUP_MIN_TICKS = 3;
    private static final int CLEANUP_MAX_TICKS = 14;

    private static final Set<Block> BLACKLISTED_BLOCKS = Set.of(
            Blocks.BARRIER,
            Blocks.COMMAND_BLOCK,
            Blocks.CHAIN_COMMAND_BLOCK,
            Blocks.REPEATING_COMMAND_BLOCK,
            Blocks.STRUCTURE_BLOCK,
            Blocks.STRUCTURE_VOID,
            Blocks.JIGSAW
    );

    private static Miner activeInstance;

    private Task currentTask;
    private final LocalPlayer player;
    private final ClientPacketListener netHandler;
    private final MultiPlayerGameMode interactionManager;
    private boolean alreadyRunning;
    private BlockPos bedrockBlock;
    private Block targetBlockType;
    private BlockPos supportBlock;
    private BlockPos torchPos;
    private BlockPos cleanupPistonPos;
    private BlockPos cleanupTargetPos;
    private Block cleanupTargetBlock;
    private PistonPlacement pistonPlacement;
    private Item pistonType;
    private Item pickaxeType;
    private Direction lockedLookDir;

    // Pre-staged hotbar slots (0..8) so mineBedrock() never sends container swap packets
    private int pickaxeSlot = -1;
    private int pistonSlot1 = -1;
    private int pistonSlot2 = -1;
    private int torchSlot = -1;
    private int supportSlot = -1;

    private int stateTicks = 0;
    private int stageDelay = 0;

    private final List<Item> allowedTools = List.of(
            Items.NETHERITE_PICKAXE,
            Items.DIAMOND_PICKAXE,
            Items.GOLDEN_PICKAXE
    );
    private final List<Item> allowedSupportBlocks = List.of(Items.NETHERRACK, Items.SLIME_BLOCK);
    private final List<Block> allowedBlocksToMine = new ArrayList<>(List.of(Blocks.BEDROCK));
    private final Holder<Enchantment> effRegEntry;

    public Miner(LocalPlayer player) {
        this.player = player;
        this.netHandler = player.connection;
        this.interactionManager = Minecraft.getInstance().gameMode;
        this.alreadyRunning = false;
        this.currentTask = Task.NOTHING;
        Registry<Enchantment> enchantmentRegistry =
                player.level().registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        this.effRegEntry = enchantmentRegistry.getHolderOrThrow(Enchantments.EFFICIENCY);
    }

    public LocalPlayer getPlayer() {
        return this.player;
    }

    public static boolean isBlacklisted(Block block) {
        return block == null || BLACKLISTED_BLOCKS.contains(block);
    }

    /**
     * Runs at END_CLIENT_TICK (after LocalPlayer.sendPosition()) so our look direction
     * packet is always the last rotation the server sees before LivingEntity.tick() syncs yHeadRot.
     */
    public static void onEndClientTick() {
        Miner active = activeInstance;
        if (active == null || !active.alreadyRunning || active.lockedLookDir == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.player == active.player && mc.level != null) {
            active.sendLookDirection(active.lockedLookDir);
        }
    }

    //-------------------- Miner State Machine -------------------------
    public void tick() {
        if (interactionManager == null || player.level() == null) {
            this.reset();
            return;
        }
        switch (currentTask) {
            case STAGE_HOTBAR -> {
                if (pistonPlacement == null || torchPos == null) {
                    this.reset();
                    break;
                }
                if (stageDelay > 0) {
                    stageDelay--;
                    break;
                }
                this.currentTask = Task.PLACEPISTON;
            }
            case PLACEPISTON -> {
                if (pistonPlacement == null || torchPos == null) {
                    this.reset();
                    break;
                }
                Direction placeLookDir = pistonPlacement.dir().getOpposite();
                this.lockedLookDir = placeLookDir;
                sendLookDirection(placeLookDir);
                if (!selectHotbarOrFallback(pistonSlot1, false, pistonType)) {
                    player.displayClientMessage(Component.literal("§4Need at least 2 pistons in inventory!"), true);
                    this.reset();
                    break;
                }
                placePistonAtTarget(pistonPlacement.pos());
                this.stateTicks = 0;
                this.currentTask = Task.WAITPISTON;
            }
            case WAITPISTON -> {
                if (pistonPlacement == null || torchPos == null) {
                    this.reset();
                    break;
                }
                Block placedBlock = player.level().getBlockState(pistonPlacement.pos()).getBlock();
                if (isPistonBlock(placedBlock)) {
                    this.stateTicks = 0;
                    if (supportBlock != null) {
                        this.currentTask = Task.PLACESUPPORT;
                    } else {
                        Direction replaceDir = getDirFromBedrockToPiston(pistonPlacement.pos());
                        this.lockedLookDir = replaceDir;
                        sendLookDirection(replaceDir);
                        this.currentTask = Task.REDSTONETORCH;
                    }
                    break;
                }
                stateTicks++;
                if (stateTicks > WAIT_BLOCK_TIMEOUT_TICKS) {
                    player.displayClientMessage(Component.literal("§4Piston placement failed or rejected by server"), true);
                    this.reset();
                }
            }
            case PLACESUPPORT -> {
                if (supportBlock == null || pistonPlacement == null || torchPos == null) {
                    this.reset();
                    break;
                }
                if (!selectHotbarOrFallback(supportSlot, false, allowedSupportBlocks)) {
                    player.displayClientMessage(Component.literal("§4Need slime block or netherrack for torch support"), true);
                    this.reset();
                    break;
                }
                if (!placeBlockAgainstNeighbor(supportBlock)) {
                    player.displayClientMessage(Component.literal("§ePlace a block nearby to support the redstone torch"), true);
                    this.reset();
                    break;
                }
                this.stateTicks = 0;
                this.currentTask = Task.WAITSUPPORT;
            }
            case WAITSUPPORT -> {
                if (supportBlock == null || pistonPlacement == null || torchPos == null) {
                    this.reset();
                    break;
                }
                stateTicks++;
                if (stateTicks >= 1 && !player.level().getBlockState(supportBlock).canBeReplaced()) {
                    Direction replaceDir = getDirFromBedrockToPiston(pistonPlacement.pos());
                    this.lockedLookDir = replaceDir;
                    sendLookDirection(replaceDir);
                    this.stateTicks = 0;
                    this.currentTask = Task.REDSTONETORCH;
                    break;
                }
                if (stateTicks > WAIT_BLOCK_TIMEOUT_TICKS) {
                    player.displayClientMessage(Component.literal("§4Support block placement timed out"), true);
                    this.reset();
                }
            }
            case REDSTONETORCH -> {
                if (torchPos == null || pistonPlacement == null) {
                    this.reset();
                    break;
                }
                if (!selectHotbarOrFallback(torchSlot, false, Items.REDSTONE_TORCH)) {
                    player.displayClientMessage(Component.literal("§4No redstone torch found in inventory"), true);
                    this.reset();
                    break;
                }
                BlockPos basePos = torchPos.below();
                interactionManager.useItemOn(
                        player,
                        InteractionHand.MAIN_HAND,
                        faceHitResult(basePos, Direction.UP)
                );
                // Pre-select pickaxe and lock look direction toward bedrock while waiting for extension
                Direction replaceDir = getDirFromBedrockToPiston(pistonPlacement.pos());
                this.lockedLookDir = replaceDir;
                sendLookDirection(replaceDir);
                selectHotbarOrFallback(pickaxeSlot, true, pickaxeType);
                this.stateTicks = 0;
                this.currentTask = Task.MINEPISTON;
            }
            case MINEPISTON -> {
                if (stateTicks > EXTEND_TIMEOUT_TICKS || this.pistonPlacement == null) {
                    player.displayClientMessage(Component.literal("§4Piston did not extend in time, try again"), true);
                    this.reset();
                    break;
                }
                BlockPos pPos = this.pistonPlacement.pos();
                Direction replaceDir = getDirFromBedrockToPiston(pPos);
                this.lockedLookDir = replaceDir;
                sendLookDirection(replaceDir);

                BlockState pistonState = player.level().getBlockState(pPos);
                if (pistonState.getBlock() == Blocks.MOVING_PISTON) {
                    stateTicks++;
                    break;
                }
                if (pistonState.hasProperty(BlockStateProperties.EXTENDED)
                        && pistonState.getValue(BlockStateProperties.EXTENDED)) {
                    Direction actualFacing = pistonState.hasProperty(BlockStateProperties.FACING)
                            ? pistonState.getValue(BlockStateProperties.FACING)
                            : this.pistonPlacement.dir();
                    BlockState headState = player.level().getBlockState(pPos.relative(actualFacing));
                    if (headState.getBlock() == Blocks.MOVING_PISTON) {
                        stateTicks++;
                        break;
                    }
                    if (!player.onGround() || player.isUnderWater()) {
                        stateTicks++;
                        break;
                    }
                    mineBedrock();
                    this.lockedLookDir = null;
                    this.cleanupPistonPos = pPos;
                    this.cleanupTargetPos = this.bedrockBlock;
                    this.cleanupTargetBlock = this.targetBlockType;
                    this.stateTicks = 0;
                    this.currentTask = Task.CLEANUP;
                } else {
                    stateTicks++;
                }
            }
            case CLEANUP -> {
                stateTicks++;
                boolean targetBroken = cleanupTargetPos == null
                        || cleanupTargetBlock == null
                        || player.level().getBlockState(cleanupTargetPos).getBlock() != cleanupTargetBlock;
                if (stateTicks < CLEANUP_MIN_TICKS || (!targetBroken && stateTicks < CLEANUP_MAX_TICKS)) {
                    break;
                }
                selectHotbarOrFallback(pickaxeSlot, true, pickaxeType);
                if (cleanupPistonPos != null && !player.level().getBlockState(cleanupPistonPos).isAir()) {
                    breakBlock(cleanupPistonPos, true);
                }
                if (supportBlock != null && !player.level().getBlockState(supportBlock).isAir()) {
                    breakBlock(supportBlock, false);
                }
                if (!targetBroken) {
                    player.displayClientMessage(Component.literal("§eTarget not broken (server lag or headless pistons disabled)"), true);
                }
                this.reset();
            }
            case NOTHING -> this.reset();
        }
    }

    public void start(BlockPos bp, Direction offsetDir) {
        this.reset();
        Block clickedBlock = player.level().getBlockState(bp).getBlock();
        if (isBlacklisted(clickedBlock)) {
            player.displayClientMessage(Component.literal("§cProtected admin block cannot be broken"), true);
            return;
        }
        if (!player.onGround() || player.isUnderWater()) {
            player.displayClientMessage(Component.literal("§eStand firmly on ground (out of water) to break bedrock"), true);
            return;
        }

        this.bedrockBlock = bp;
        this.targetBlockType = clickedBlock;

        BlockPos targetPistonPos = bp.relative(offsetDir);
        Direction extendDir = player.level().getBlockState(targetPistonPos.relative(Direction.UP)).isAir()
                ? Direction.UP
                : canPistonExtend(targetPistonPos);

        if (extendDir == null
                || !player.level().getBlockState(targetPistonPos).canBeReplaced()
                || targetPistonPos.equals(player.blockPosition())
                || targetPistonPos.equals(player.blockPosition().above())
                || player.level().isOutsideBuildHeight(targetPistonPos)
                || !isWithinReach(targetPistonPos)) {
            player.displayClientMessage(Component.literal("§eCouldn't find valid piston location"), true);
            this.reset();
            return;
        }
        this.pistonPlacement = new PistonPlacement(targetPistonPos, extendDir);

        if (!checkPickaxe()) {
            player.displayClientMessage(Component.literal("§5No Pickaxe with Efficiency V in inventory found!"), true);
            this.reset();
            return;
        }
        if (countItem(Items.REDSTONE_TORCH) < 1) {
            player.displayClientMessage(Component.literal("§4No redstone torch found in inventory!"), true);
            this.reset();
            return;
        }
        if (countItem(Items.PISTON) >= 2) {
            this.pistonType = Items.PISTON;
        } else if (countItem(Items.STICKY_PISTON) >= 2) {
            this.pistonType = Items.STICKY_PISTON;
        } else {
            player.displayClientMessage(Component.literal("§4Need at least 2 pistons (or sticky pistons) in inventory!"), true);
            this.reset();
            return;
        }

        this.torchPos = findRedstoneTorchPlace(pistonPlacement.pos(), pistonPlacement.dir());
        if (this.torchPos == null) {
            player.displayClientMessage(Component.literal("§eCouldn't find valid redstone torch spot (place a nearby block)"), true);
            this.reset();
            return;
        }
        if (this.supportBlock != null && countItems(allowedSupportBlocks) < 1) {
            player.displayClientMessage(Component.literal("§4Need slime block or netherrack for torch support"), true);
            this.reset();
            return;
        }

        // Pre-stage all needed items into distinct hotbar slots BEFORE placing anything
        int swappedCount = stageHotbarSlots();
        if (swappedCount < 0) {
            player.displayClientMessage(Component.literal("§4Failed to prepare items in hotbar"), true);
            this.reset();
            return;
        }

        this.alreadyRunning = true;
        this.stateTicks = 0;
        this.stageDelay = swappedCount > 0 ? 2 : 0;
        Direction placeLookDir = pistonPlacement.dir().getOpposite();
        this.lockedLookDir = placeLookDir;
        sendLookDirection(placeLookDir);
        this.currentTask = swappedCount > 0 ? Task.STAGE_HOTBAR : Task.PLACEPISTON;
        activeInstance = this;
    }

    public boolean isRunning() {
        return this.alreadyRunning;
    }

    public void reset() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        this.alreadyRunning = false;
        this.bedrockBlock = null;
        this.targetBlockType = null;
        this.supportBlock = null;
        this.torchPos = null;
        this.cleanupPistonPos = null;
        this.cleanupTargetPos = null;
        this.cleanupTargetBlock = null;
        this.pistonPlacement = null;
        this.pistonType = null;
        this.lockedLookDir = null;
        this.pickaxeSlot = -1;
        this.pistonSlot1 = -1;
        this.pistonSlot2 = -1;
        this.torchSlot = -1;
        this.supportSlot = -1;
        this.stateTicks = 0;
        this.stageDelay = 0;
        this.currentTask = Task.NOTHING;
    }

    //-------------------- Inventory Staging & Actions -------------------------
    /**
     * Stages pickaxe, piston(s), redstone torch, and optional support block into distinct
     * hotbar slots (0..8) before the sequence begins so mineBedrock() never sends swap packets.
     *
     * @return number of backpack-to-hotbar swaps performed, or -1 if staging failed
     */
    private int stageHotbarSlots() {
        boolean[] reserved = new boolean[9];
        int swaps = 0;

        int pick = findSlot(true, List.of(pickaxeType), 1, -1);
        if (pick < 0) return -1;
        if (pick >= 9) {
            int target = allocateHotbarSlot(reserved);
            swapIntoHotbar(pick, target);
            pick = target;
            swaps++;
        }
        reserved[pick] = true;
        this.pickaxeSlot = pick;

        int pSlot = findSlot(false, List.of(pistonType), 2, -1);
        if (pSlot >= 0) {
            if (pSlot >= 9) {
                int target = allocateHotbarSlot(reserved);
                swapIntoHotbar(pSlot, target);
                pSlot = target;
                swaps++;
            }
            reserved[pSlot] = true;
            this.pistonSlot1 = pSlot;
            this.pistonSlot2 = pSlot;
        } else {
            // Pistons are split across two 1-count stacks: stage both onto hotbar
            int p1 = findSlot(false, List.of(pistonType), 1, -1);
            if (p1 < 0) return -1;
            if (p1 >= 9) {
                int target = allocateHotbarSlot(reserved);
                swapIntoHotbar(p1, target);
                p1 = target;
                swaps++;
            }
            reserved[p1] = true;
            this.pistonSlot1 = p1;

            int p2 = findSlot(false, List.of(pistonType), 1, p1);
            if (p2 < 0) return -1;
            if (p2 >= 9) {
                int target = allocateHotbarSlot(reserved);
                swapIntoHotbar(p2, target);
                p2 = target;
                swaps++;
            }
            reserved[p2] = true;
            this.pistonSlot2 = p2;
        }

        int tSlot = findSlot(false, List.of(Items.REDSTONE_TORCH), 1, -1);
        if (tSlot < 0) return -1;
        if (tSlot >= 9) {
            int target = allocateHotbarSlot(reserved);
            swapIntoHotbar(tSlot, target);
            tSlot = target;
            swaps++;
        }
        reserved[tSlot] = true;
        this.torchSlot = tSlot;

        if (this.supportBlock != null) {
            int sSlot = findSlot(false, allowedSupportBlocks, 1, -1);
            if (sSlot < 0) return -1;
            if (sSlot >= 9) {
                int target = allocateHotbarSlot(reserved);
                swapIntoHotbar(sSlot, target);
                sSlot = target;
                swaps++;
            }
            reserved[sSlot] = true;
            this.supportSlot = sSlot;
        }

        return swaps;
    }

    private int allocateHotbarSlot(boolean[] reserved) {
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (!reserved[i] && inv.getItem(i).isEmpty()) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            if (!reserved[i]) {
                return i;
            }
        }
        return 0;
    }

    private void swapIntoHotbar(int backpackSlot, int hotbarSlot) {
        interactionManager.handleInventoryMouseClick(
                player.inventoryMenu.containerId,
                backpackSlot,
                hotbarSlot,
                ClickType.SWAP,
                player
        );
    }

    private int findSlot(boolean requireEfficiency, List<Item> items, int minCount, int excludeSlot) {
        Inventory inv = player.getInventory();
        // Prefer hotbar first, then main inventory
        for (int i = 0; i < 36; i++) {
            if (i == excludeSlot) continue;
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getCount() >= minCount && items.contains(stack.getItem())) {
                if (!requireEfficiency || EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, stack) >= 5) {
                    return i;
                }
            }
        }
        return -1;
    }

    private int countItem(Item item) {
        Inventory inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private int countItems(List<Item> items) {
        int total = 0;
        for (Item item : items) {
            total += countItem(item);
        }
        return total;
    }

    private boolean checkPickaxe() {
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack tempStack = inv.getItem(i);
            if (!tempStack.isEmpty()
                    && allowedTools.contains(tempStack.getItem())
                    && EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, tempStack) >= 5) {
                pickaxeType = tempStack.getItem();
                return true;
            }
        }
        return false;
    }

    private boolean selectHotbarOrFallback(int stagedSlot, boolean requireEfficiency, Item item) {
        if (item == null) return false;
        return selectHotbarOrFallback(stagedSlot, requireEfficiency, List.of(item));
    }

    private boolean selectHotbarOrFallback(int stagedSlot, boolean requireEfficiency, List<Item> items) {
        Inventory inv = player.getInventory();
        if (stagedSlot >= 0 && stagedSlot < 9) {
            ItemStack stack = inv.getItem(stagedSlot);
            if (!stack.isEmpty() && items.contains(stack.getItem())
                    && (!requireEfficiency || EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, stack) >= 5)) {
                setSelectedHotbarSlot(stagedSlot);
                return true;
            }
        }
        int slot = findSlot(requireEfficiency, items, 1, -1);
        if (slot < 0) {
            return false;
        }
        if (slot < 9) {
            setSelectedHotbarSlot(slot);
        } else {
            int hotbarSlot = pickSwapHotbarSlot();
            swapIntoHotbar(slot, hotbarSlot);
            setSelectedHotbarSlot(hotbarSlot);
        }
        return true;
    }

    private boolean selectHotbarOnly(int stagedSlot, boolean requireEfficiency, Item item) {
        if (item == null) return false;
        Inventory inv = player.getInventory();
        if (stagedSlot >= 0 && stagedSlot < 9) {
            ItemStack stack = inv.getItem(stagedSlot);
            if (!stack.isEmpty() && stack.getItem() == item
                    && (!requireEfficiency || EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, stack) >= 5)) {
                setSelectedHotbarSlot(stagedSlot);
                return true;
            }
        }
        // Fallback scan strictly within hotbar 0..8 (no container swap packets!)
        for (int i = 0; i < 9; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem() == item
                    && (!requireEfficiency || EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, stack) >= 5)) {
                setSelectedHotbarSlot(i);
                return true;
            }
        }
        return false;
    }

    private int pickSwapHotbarSlot() {
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (!(allowedTools.contains(s.getItem()) && EnchantmentHelper.getItemEnchantmentLevel(effRegEntry, s) >= 5)) {
                return i;
            }
        }
        return inv.selected;
    }

    private void setSelectedHotbarSlot(int slot) {
        player.getInventory().selected = slot;
        netHandler.send(new ServerboundSetCarriedItemPacket(slot));
    }

    //-------------------- Placement Checks ------------------------------------
    private static boolean isPistonBlock(Block block) {
        return block == Blocks.PISTON || block == Blocks.STICKY_PISTON;
    }

    private Direction canPistonExtend(BlockPos pistonBody) {
        for (Direction d : Direction.values()) {
            if (d == Direction.UP) continue;
            if (player.level().getBlockState(pistonBody.relative(d)).canBeReplaced()) {
                return d;
            }
        }
        return null;
    }

    private BlockPos findRedstoneTorchPlace(BlockPos pistonBody, Direction facing) {
        this.supportBlock = null;
        // Pass 1: prefer a spot that ALREADY has a valid solid floor beneath it (no support block needed)
        for (Direction d : Direction.values()) {
            if (d == facing || d == Direction.UP) continue;
            BlockPos probePos = pistonBody.relative(d);
            if (probePos.equals(bedrockBlock)
                    || player.level().isOutsideBuildHeight(probePos)
                    || !isWithinReach(probePos)) {
                continue;
            }
            if (player.level().getBlockState(probePos).isAir()) {
                BlockPos belowPos = probePos.below();
                if (!player.level().isOutsideBuildHeight(belowPos)
                        && Block.canSupportCenter(player.level(), belowPos, Direction.UP)
                        && isWithinReach(belowPos)) {
                    return probePos;
                }
            }
        }
        // Pass 2: pick a spot where a support block can be legally placed against a real solid neighbor
        for (Direction d : Direction.values()) {
            if (d == facing || d == Direction.UP) continue;
            BlockPos probePos = pistonBody.relative(d);
            if (probePos.equals(bedrockBlock)
                    || player.level().isOutsideBuildHeight(probePos)
                    || !isWithinReach(probePos)) {
                continue;
            }
            if (player.level().getBlockState(probePos).isAir()) {
                BlockPos belowPos = probePos.below();
                if (player.level().getBlockState(belowPos).isAir()
                        && !belowPos.equals(player.blockPosition())
                        && !belowPos.equals(player.blockPosition().above())
                        && !player.level().isOutsideBuildHeight(belowPos)
                        && isWithinReach(belowPos)
                        && hasPlaceableNeighbor(belowPos, pistonBody)) {
                    this.supportBlock = belowPos;
                    return probePos;
                }
            }
        }
        return null;
    }

    private boolean hasPlaceableNeighbor(BlockPos targetPos, BlockPos futurePistonPos) {
        for (Direction d : Direction.values()) {
            BlockPos neighbor = targetPos.relative(d);
            if (neighbor.equals(futurePistonPos)
                    || !player.level().getBlockState(neighbor).canBeReplaced()) {
                return true;
            }
        }
        return false;
    }

    private boolean isWithinReach(BlockPos pos) {
        Vec3 eye = player.getEyePosition();
        double cx = Math.clamp(eye.x, pos.getX(), pos.getX() + 1.0);
        double cy = Math.clamp(eye.y, pos.getY(), pos.getY() + 1.0);
        double cz = Math.clamp(eye.z, pos.getZ(), pos.getZ() + 1.0);
        double dx = eye.x - cx;
        double dy = eye.y - cy;
        double dz = eye.z - cz;
        return (dx * dx + dy * dy + dz * dz) <= MAX_INTERACT_REACH_SQ;
    }

    //-------------------- World Interactions ----------------------------------
    private void mineBedrock() {
        BlockPos pPos = this.pistonPlacement.pos();

        // 1. Switch to pre-staged Efficiency V pickaxe (pure hotbar packet, no container swaps)
        selectHotbarOnly(pickaxeSlot, true, pickaxeType);
        // 2. Instantly break redstone torch -> queues piston retraction block-event for tick end
        breakBlock(this.torchPos, false);
        // 3. Break extended piston at pPos before tick end (START + STOP via vanilla 0.7F threshold)
        breakBlock(pPos, true);
        // 4. Send look rotation so replacement piston faces INTO bedrockBlock
        sendLookDirection(getDirFromBedrockToPiston(pPos));
        // 5. Switch to pre-staged piston slot and place replacement piston facing INTO bedrockBlock
        selectHotbarOnly(pistonSlot2, false, pistonType);
        placePistonAtTarget(pPos);
        // 6. Switch back to pickaxe ready for CLEANUP
        selectHotbarOnly(pickaxeSlot, true, pickaxeType);

        this.pistonPlacement = null;
        this.torchPos = null;
    }

    private Direction getDirFromBedrockToPiston(BlockPos pistonPos) {
        return dirFromDelta(
                pistonPos.getX() - bedrockBlock.getX(),
                pistonPos.getY() - bedrockBlock.getY(),
                pistonPos.getZ() - bedrockBlock.getZ()
        );
    }

    private void placePistonAtTarget(BlockPos pistonPos) {
        if (pistonPos == null || bedrockBlock == null) {
            return;
        }
        Direction faceOnBedrock = getDirFromBedrockToPiston(pistonPos);
        interactionManager.useItemOn(
                player,
                InteractionHand.MAIN_HAND,
                faceHitResult(bedrockBlock, faceOnBedrock)
        );
    }

    private boolean placeBlockAgainstNeighbor(BlockPos targetPos) {
        for (Direction d : Direction.values()) {
            BlockPos neighbor = targetPos.relative(d);
            if (!player.level().getBlockState(neighbor).canBeReplaced()) {
                interactionManager.useItemOn(
                        player,
                        InteractionHand.MAIN_HAND,
                        faceHitResult(neighbor, d.getOpposite())
                );
                return true;
            }
        }
        return false;
    }

    private static BlockHitResult faceHitResult(BlockPos clickedPos, Direction clickedFace) {
        Vec3 hitPos = Vec3.atCenterOf(clickedPos).add(
                clickedFace.getStepX() * 0.5,
                clickedFace.getStepY() * 0.5,
                clickedFace.getStepZ() * 0.5
        );
        return new BlockHitResult(hitPos, clickedFace, clickedPos, false);
    }

    private void sendLookDirection(Direction lookDir) {
        netHandler.send(new ServerboundMovePlayerPacket.Rot(
                dirToYaw(lookDir),
                dirToPitch(lookDir),
                player.onGround()
        ));
    }

    private void breakBlock(BlockPos blockPos, boolean sendStopPacket) {
        if (blockPos == null) {
            return;
        }
        Direction face = faceTowardPlayer(blockPos);
        netHandler.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                blockPos,
                face
        ));
        if (sendStopPacket) {
            netHandler.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    blockPos,
                    face
            ));
        }
    }

    private Direction faceTowardPlayer(BlockPos pos) {
        Vec3 diff = player.getEyePosition().subtract(Vec3.atCenterOf(pos));
        double ax = Math.abs(diff.x);
        double ay = Math.abs(diff.y);
        double az = Math.abs(diff.z);
        if (ay >= ax && ay >= az) {
            return diff.y >= 0 ? Direction.UP : Direction.DOWN;
        }
        if (ax >= az) {
            return diff.x >= 0 ? Direction.EAST : Direction.WEST;
        }
        return diff.z >= 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static Direction dirFromDelta(int dx, int dy, int dz) {
        if (dy > 0) return Direction.UP;
        if (dy < 0) return Direction.DOWN;
        if (dx > 0) return Direction.EAST;
        if (dx < 0) return Direction.WEST;
        if (dz > 0) return Direction.SOUTH;
        if (dz < 0) return Direction.NORTH;
        return Direction.UP;
    }

    //-------------------- Util ------------------------------------------------
    public List<Block> getTargetBlocks() {
        return allowedBlocksToMine;
    }

    public boolean addTargetBlock(Block b) {
        if (isBlacklisted(b)) {
            return false;
        }
        if (!allowedBlocksToMine.contains(b)) {
            allowedBlocksToMine.add(b);
        }
        return true;
    }

    public void removeTargetBlock(Block b) {
        allowedBlocksToMine.remove(b);
    }

    private float dirToYaw(Direction d) {
        return switch (d) {
            case NORTH -> 180.0f;
            case EAST -> 270.0f;
            case SOUTH -> 0.0f;
            case WEST -> 90.0f;
            default -> player.getYRot();
        };
    }

    private float dirToPitch(Direction d) {
        return switch (d) {
            case UP -> -90.0f;
            case DOWN -> 90.0f;
            default -> 0.0f;
        };
    }

    private record PistonPlacement(BlockPos pos, Direction dir) {
    }

    private enum Task {
        STAGE_HOTBAR,
        PLACEPISTON,
        WAITPISTON,
        PLACESUPPORT,
        WAITSUPPORT,
        REDSTONETORCH,
        MINEPISTON,
        CLEANUP,
        NOTHING
    }
}
