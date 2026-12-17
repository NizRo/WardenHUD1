package dev.deepdarkhud;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.ClipBlockStateContext;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.SculkShriekerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public class DeepDarkHud implements ClientModInitializer {
    private static final int GREEN = 0xFF55FF55, YELLOW = 0xFFFFFF55, RED = 0xFFFF5555, GRAY = 0xFFBBBBBB;

    private record Line(String text, int color) {}

    private final List<BlockPos> sensors = new ArrayList<>();
    private final List<BlockPos> shriekers = new ArrayList<>();
    private List<Line> lines = List.of();
    private int ticks;
    private Line wardenLine;
    private final Map<Integer, Double> wardenDistance = new HashMap<>();
    private final Map<Integer, Integer> approachTicks = new HashMap<>();
    private int attackTicks;
    private BlockPos attacked;
    private Object lastLevel;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        AttackBlockCallback.EVENT.register((player, level, hand, pos, side) -> {
            if (level.isClientSide()) {
                attacked = pos.immutable();
                attackTicks = 30;
            }
            return InteractionResult.PASS;
        });
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("deepdarkhud", "hud"), this::render);
    }

    private void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null
                || !mc.level.getBiome(mc.player.blockPosition()).is(Biomes.DEEP_DARK)) {
            lines = List.of();
            wardenLine = null;
            wardenDistance.clear();
            approachTicks.clear();
            sensors.clear();
            shriekers.clear();
            ticks = 0;
            return;
        }
        if (lastLevel != mc.level) {
            lastLevel = mc.level;
            ticks = 0;
            wardenDistance.clear();
            approachTicks.clear();
        }
        if (ticks % 5 == 0) checkWardens(mc);
        if (attackTicks > 0) attackTicks--;
        if (ticks++ % 10 == 0) scan(mc);
        if (ticks % 2 == 0 || lines.isEmpty()) update(mc);
    }

    private static boolean isSensor(BlockState s) {
        return s.is(Blocks.SCULK_SENSOR) || s.is(Blocks.CALIBRATED_SCULK_SENSOR);
    }

    /* Секции без скалка пропускаются по палитре, поэтому сканирование дешёвое. */
    private void scan(Minecraft mc) {
        sensors.clear();
        shriekers.clear();
        BlockPos p = mc.player.blockPosition();
        for (int cx = (p.getX() - 30) >> 4; cx <= (p.getX() + 30) >> 4; cx++) {
            for (int cz = (p.getZ() - 30) >> 4; cz <= (p.getZ() + 30) >> 4; cz++) {
                LevelChunk chunk = mc.level.getChunk(cx, cz);
                for (int i = 0; i < chunk.getSectionsCount(); i++) {
                    int baseY = mc.level.getSectionYFromSectionIndex(i) << 4;
                    if (baseY + 15 < p.getY() - 30 || baseY > p.getY() + 30) continue;
                    LevelChunkSection section = chunk.getSection(i);
                    if (!section.maybeHas(s -> isSensor(s) || s.is(Blocks.SCULK_SHRIEKER))) continue;
                    for (int x = 0; x < 16; x++)
                        for (int y = 0; y < 16; y++)
                            for (int z = 0; z < 16; z++) {
                                BlockState s = section.getBlockState(x, y, z);
                                if (isSensor(s)) sensors.add(new BlockPos((cx << 4) + x, baseY + y, (cz << 4) + z));
                                else if (s.is(Blocks.SCULK_SHRIEKER)) shriekers.add(new BlockPos((cx << 4) + x, baseY + y, (cz << 4) + z));
                            }
                }
            }
        }
    }

    /* Та же проверка шерсти на пути, что и в игре. */
    private static boolean occluded(Minecraft mc, BlockPos from, BlockPos to) {
        Vec3 start = Vec3.atCenterOf(from), end = Vec3.atCenterOf(to);
        for (Direction d : Direction.values()) {
            if (mc.level.isBlockInLine(new ClipBlockStateContext(start.relative(d, 1.0E-5), end,
                    s -> s.is(BlockTags.OCCLUDES_VIBRATION_SIGNALS))).getType() != HitResult.Type.BLOCK) return false;
        }
        return true;
    }

    private static boolean linked(Minecraft mc, BlockPos sensor, BlockPos shrieker) {
        return sensor.distSqr(shrieker) <= 64 && mc.level.getBlockState(shrieker).is(Blocks.SCULK_SHRIEKER)
                && !occluded(mc, sensor, shrieker);
    }

    private static boolean canSummon(Minecraft mc, BlockPos shrieker) {
        BlockState s = mc.level.getBlockState(shrieker);
        return s.is(Blocks.SCULK_SHRIEKER) && s.getValue(SculkShriekerBlock.CAN_SUMMON);
    }

    /* true: действие в точке pos может дойти до крикуна или Вардена. */
    private boolean dangerous(Minecraft mc, BlockPos pos, boolean breaking) {
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e.getType() == EntityType.WARDEN && e.blockPosition().distSqr(pos) <= 256
                    && !occluded(mc, pos, e.blockPosition())) return true;
        }
        for (BlockPos sensor : sensors) {
            BlockState s = mc.level.getBlockState(sensor);
            if (!isSensor(s) || (breaking && sensor.equals(pos))) continue;
            int r = s.is(Blocks.CALIBRATED_SCULK_SENSOR) ? 16 : 8;
            if (sensor.distSqr(pos) > r * r || occluded(mc, pos, sensor)) continue;
            for (BlockPos sh : shriekers) {
                if (linked(mc, sensor, sh)) return true;
            }
        }
        return false;
    }

    private static Line icon(boolean danger) {
        return danger ? new Line("§l!", RED) : new Line("§l✔", GREEN);
    }

    /* Цель Вардена клиенту не передаётся, поэтому смотрим на злость, позу и движение. */
    private void checkWardens(Minecraft mc) {
        boolean red = false, yellow = false;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof Warden warden)) continue;
            double d = warden.distanceTo(mc.player);
            Double before = wardenDistance.put(warden.getId(), d);
            /* Помним сближение 1,5 с, чтобы значок не мигал на коротких остановках. */
            int left = Math.max(0, approachTicks.getOrDefault(warden.getId(), 0) - 5);
            /* Варден сам стал ближе к тому месту, где стоит игрок. */
            double moved = Math.sqrt(warden.distanceToSqr(warden.xOld, warden.yOld, warden.zOld));
            if (before != null && before - d > 0.3 && moved > 0.01) left = 30;
            approachTicks.put(warden.getId(), left);
            if (d > 32) continue;
            boolean angry = warden.getClientAngerLevel() >= 80;
            if (angry && (left > 0 || d < 6 || warden.hasPose(Pose.ROARING))) red = true;
            else if (!angry && (left > 0 || warden.hasPose(Pose.SNIFFING))) yellow = true;
        }
        wardenLine = red ? new Line("\u00a7l! Варден", RED) : yellow ? new Line("\u00a7l! Варден", YELLOW) : null;
    }

    private void update(Minecraft mc) {
        List<Line> out = new ArrayList<>();
        if (!(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) {
            lines = out;
            return;
        }
        BlockPos pos = hit.getBlockPos();
        BlockState state = mc.level.getBlockState(pos);
        boolean attacking = (attackTicks > 0 && pos.equals(attacked))
                || (mc.screen == null && mc.options.keyAttack.isDown());

        if (attacking) {
            if (state.getDestroySpeed(mc.level, pos) >= 0)
                out.add(icon(!state.is(BlockTags.DAMPENS_VIBRATIONS) && dangerous(mc, pos, true)));
        } else if (state.getBlock() instanceof ChestBlock) {
            boolean bad = ChestBlock.isChestBlockedAt(mc.level, pos) || dangerous(mc, pos, false);
            if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
                bad |= ChestBlock.isChestBlockedAt(mc.level, other) || dangerous(mc, other, false);
            }
            out.add(icon(bad));
        } else if (state.getBlock() instanceof EnderChestBlock) {
            boolean blocked = mc.level.getBlockState(pos.above()).isRedstoneConductor(mc.level, pos.above());
            out.add(icon(blocked || dangerous(mc, pos, false)));
        } else if (mc.player.getMainHandItem().getItem() instanceof BlockItem item
                && !item.getBlock().defaultBlockState().is(BlockTags.DAMPENS_VIBRATIONS)) {
            BlockPos place = state.canBeReplaced() ? pos : pos.relative(hit.getDirection());
            out.add(icon(dangerous(mc, place, false)));
        }

        if (isSensor(state)) {
            int all = 0, summon = 0;
            for (BlockPos sh : shriekers) {
                if (linked(mc, pos, sh)) {
                    all++;
                    if (canSummon(mc, sh)) summon++;
                }
            }
            out.add(all == 0 ? new Line("Сенсор не связан с крикунами", GREEN)
                    : new Line("Связан с крикунами: " + all + " (призывают: " + summon + ")", summon > 0 ? RED : YELLOW));
        } else if (state.is(Blocks.SCULK_SHRIEKER)) {
            long n = sensors.stream().filter(s -> isSensor(mc.level.getBlockState(s)) && linked(mc, s, pos)).count();
            out.add(new Line("Связанных сенсоров: " + n
                    + (state.getValue(SculkShriekerBlock.CAN_SUMMON) ? ", призывает Вардена" : ", без призыва"), GRAY));
        }
        lines = out;
    }

    private void render(GuiGraphics g, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        List<Line> shown = new ArrayList<>(lines);
        if (wardenLine != null) shown.add(0, wardenLine);
        if (mc.options.hideGui || shown.isEmpty()) return;
        int y = g.guiHeight() - 72 - (shown.size() - 1) * 11;
        for (Line line : shown) {
            int w = mc.font.width(line.text());
            int x = (g.guiWidth() - w) / 2;
            g.fill(x - 3, y - 2, x + w + 3, y + 9, 0x90000000);
            g.drawString(mc.font, line.text(), x, y, line.color());
            y += 11;
        }
    }
}
