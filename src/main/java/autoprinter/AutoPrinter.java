package autoprinter;

import com.mojang.brigadier.arguments.LongArgumentType;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.world.RaycastContext;
import net.minecraft.util.hit.HitResult;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.gui.widget.ButtonWidget;
import org.lwjgl.glfw.GLFW;
import net.minecraft.client.gui.ParentElement;
import net.minecraft.client.input.KeyInput;
import net.minecraft.util.Identifier;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.*;

import net.minecraft.block.SlabBlock;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.block.Blocks;
import net.minecraft.block.Waterloggable;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.property.Property;
import java.util.*;
import java.util.regex.*;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.*;

public class AutoPrinter implements ClientModInitializer {
    static final int SCAN = 16;
    static final double REACH = 4.3;
    static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d,]+(?:\\.\\d+)?)\\s*([KMBT]?)", Pattern.CASE_INSENSITIVE);

    boolean running, autoConfirm, clickedConfirm, openGui;
    KeyBinding key;
    long maxEach = 0, budget = 0, spent = 0, pending = 0;
    BlockPos min, max, pillarBase;
    final Set<BlockPos> pillars = new HashSet<>(), broken = new HashSet<>();
    final Map<BlockPos, Integer> deferred = new HashMap<>(), comebacks = new HashMap<>();
    boolean cleanedPillars;
    int stockedLayer, buyNeed, pourLayer, sellStage, dug, dugAtRetry;
    boolean pouring;
    final Map<Item, Integer> baseline = new HashMap<>();
    final Set<BlockPos> skipped = new HashSet<>();
    boolean retried;
    boolean clearing;
    int ticks, wait, buyStage, buyFails;
    Item buying;
    BlockPos target;
    int targetSince, aim, have;
    List<BlockPos> path = new ArrayList<>();

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((d, r) -> d.register(literal("printer")
            .then(literal("start").executes(c -> { start(c.getSource().getClient()); return 1; }))
            .then(literal("stop").executes(c -> { stop(c.getSource().getClient(), "Stopped"); return 1; }))
            .then(literal("maxprice").then(argument("each", LongArgumentType.longArg(0)).executes(c -> {
                maxEach = LongArgumentType.getLong(c, "each"); return 1; })))
            .then(literal("budget").then(argument("total", LongArgumentType.longArg(0)).executes(c -> {
                budget = LongArgumentType.getLong(c, "total"); spent = 0; return 1; })))));
        key = KeyBindingHelper.registerKeyBinding(new KeyBinding("Open AutoPrinter", GLFW.GLFW_KEY_P,
            KeyBinding.Category.create(Identifier.of("autoprinter", "main"))));
        ClientCommandRegistrationCallback.EVENT.register((d, r) -> d.register(literal("printergui")
            .executes(c -> { openGui = true; return 1; })));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    void start(MinecraftClient mc) {
        running = true; buyStage = 0; buyFails = 0; target = null; path.clear(); aim = 0;
        if (!findBounds(mc)) { stop(mc, "Can't start: no schematic blocks found within 48 blocks. Load it, create a placement, enable rendering, stand close"); return; }
        clearing = true; pillarBase = null; cleanedPillars = false;
        pillars.clear(); broken.clear(); deferred.clear(); comebacks.clear(); sellStage = 0; dug = 0; dugAtRetry = 0; stockedLayer = Integer.MIN_VALUE; skipped.clear(); retried = false; pouring = false;
        baseline.clear(); // what you already carry is never dropped
        for (ItemStack st : mc.player.getInventory().getMainStacks())
            baseline.merge(st.getItem(), st.getCount(), Integer::sum);
        say(mc, "Started: clearing " + min.toShortString() + " to " + max.toShortString() + ". Max each $" + maxEach + ", budget $" + budget);
    }

    void stop(MinecraftClient mc, String why) {
        running = false;
        release(mc);
        say(mc, why);
    }

    void say(MinecraftClient mc, String s) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("[Printer] " + s), false);
    }

    void release(MinecraftClient mc) {
        mc.options.forwardKey.setPressed(false);
        mc.options.attackKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.sprintKey.setPressed(false);
        mc.options.sneakKey.setPressed(false);
    }

    void tick(MinecraftClient mc) {
        ticks++;
        while (key.wasPressed()) openGui = true;
        if (openGui && mc.currentScreen == null && mc.player != null) { openGui = false; release(mc); mc.setScreen(new PrinterScreen(this)); return; }
        if (!running) return;
        if (mc.player == null || mc.world == null) { running = false; release(mc); return; }
        if (wait > 0) { wait--; return; }
        if (buyStage > 0) { buy(mc); return; }
        if (mc.currentScreen != null) { release(mc); return; }

        var schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) { stop(mc, "No schematic placement loaded"); return; }

        if (clearing) { clear(mc); return; }
        if (pouring) { pour(mc); return; }

        if (target == null || !needed(mc, target)) {
            release(mc);
            target = findTarget(mc);
            targetSince = ticks; path.clear(); aim = 0;
            if (!running || clearing || pouring) { target = null; return; }
            if (target == null) {
                if (!skipped.isEmpty() && !retried) { retried = true; skipped.clear(); clearing = true; say(mc, "Retrying skipped blocks"); }
                else if (!cleanedPillars && pillars.stream().anyMatch(p -> mc.world.getBlockState(p).isOf(Blocks.COBBLESTONE))) {
                    cleanedPillars = true; pillars.clear(); clearing = true;
                }
                else if (dropExtra(mc)) return;
                else stop(mc, "Finished. Blocks skipped: " + skipped.size() + ", rails bent wrong: " + wrongRails(mc));
                return;
            }
        }
        if (ticks - targetSince > 800) { giveUp(mc); return; }

        if (target.getY() != stockedLayer) {
            release(mc);
            if (buyForLayer(mc, target.getY())) return;
            stockedLayer = target.getY();
        }
        BlockState want = schematic.getBlockState(target);
        Item item = want.getBlock().asItem();
        int slot = find(mc, item);
        if (slot < 0) { release(mc); buyNeed = needCount(mc, item); buying = item; buyStage = 1; buy(mc); return; }

        if (pillarBase != null || !inReach(mc.player.getBlockPos(), target) || !mc.player.isOnGround()) { move(mc); return; }
        release(mc);
        Vec3d mid = Vec3d.ofBottomCenter(mc.player.getBlockPos());
        if (Math.hypot(mid.x - mc.player.getX(), mid.z - mc.player.getZ()) > 0.35) {
            look(mc, new Vec3d(mid.x, mc.player.getEyeY(), mid.z));
            mc.options.sneakKey.setPressed(true);
            mc.options.forwardKey.setPressed(true);
            return;
        }
        if (slot > 8) { toHotbar(mc, slot, freeHotbar(mc)); return; }
        mc.player.getInventory().setSelectedSlot(slot);
        place(mc, want);
    }

    // Tries every support face, hit height and look direction until the game predicts the wanted orientation.
    void place(MinecraftClient mc, BlockState want) {
        mc.options.sneakKey.setPressed(true); // so clicking chests etc. places instead of opening
        float oldYaw = mc.player.getYaw(), oldPitch = mc.player.getPitch();
        boolean topUp = mc.world.getBlockState(target).isOf(want.getBlock()); // second half of a double slab
        // First pass looks straight at the block; other angles are only for directions that need them
        for (boolean direct : new boolean[]{true, false})
        for (Direction side : Direction.values()) {
            BlockPos support = topUp ? target : target.offset(side);
            if (mc.world.getBlockState(support).isReplaceable()) continue;
            Direction face = side.getOpposite();
            for (double dy : new double[]{-0.25, 0.25}) {
                Vec3d hit = topUp ? Vec3d.ofCenter(target)
                    : Vec3d.ofCenter(support).add(Vec3d.of(face.getVector()).multiply(0.5))
                        .add(0, face.getAxis().isHorizontal() ? dy : 0, 0);
                if (!sees(mc.player.getEyePos(), support, hit, topUp ? null : face)) continue;
                BlockHitResult result = new BlockHitResult(hit, topUp ? Direction.UP : face, support, false);
                for (float yaw : direct ? new float[]{0} : new float[]{0, 90, 180, -90})
                for (float pitch : direct ? new float[]{0} : new float[]{0, 75, -75}) {
                    if (direct) look(mc, hit);
                    else { mc.player.setYaw(yaw); mc.player.setPitch(pitch); }
                    if (want.getBlock() instanceof AbstractRailBlock)
                        mc.player.setYaw(railShape(want).contains("east_west")
                            || railShape(want).equals("ascending_east") || railShape(want).equals("ascending_west") ? 90 : 180);
                    var ctx = new ItemPlacementContext(mc.player, Hand.MAIN_HAND, mc.player.getMainHandStack(), result);
                    BlockState got = want.getBlock().getPlacementState(ctx);
                    if (got == null || !(topUp || sameDirection(want, got))) continue;
                    if (aim++ < 3) { wait = 1; return; } // let the server receive the rotation first
                    mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, result);
                    mc.player.swingHand(Hand.MAIN_HAND);
                    aim = 0; wait = 5;
                    return;
                }
            }
        }
        mc.player.setYaw(oldYaw); mc.player.setPitch(oldPitch);
        giveUp(mc);
    }

    void look(MinecraftClient mc, Vec3d p) {
        Vec3d d = p.subtract(mc.player.getEyePos());
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f);
        mc.player.setPitch((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    String railShape(BlockState state) {
        for (Property<?> p : state.getProperties())
            if (p.getName().equals("shape")) return state.get(p).toString().toLowerCase();
        return "";
    }

    int order(BlockState want) {
        if (!(want.getBlock() instanceof AbstractRailBlock)) return 0;
        String s = railShape(want);
        return s.equals("north_south") || s.equals("east_west") || s.startsWith("ascending") ? 1 : 2;
    }

    int wrongRails(MinecraftClient mc) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        int n = 0;
        for (BlockPos p : BlockPos.iterate(min, max)) {
            BlockState want = schematic.getBlockState(p);
            if (!(want.getBlock() instanceof AbstractRailBlock)) continue;
            if (!railShape(want).equals(railShape(mc.world.getBlockState(p)))) {
                n++;
                say(mc, "Check rail at " + p.toShortString());
            }
        }
        return n;
    }

    // Throws away one stack (or one item) gained since Start that the schematic doesn't use
    boolean dropExtra(MinecraftClient mc) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        Set<Item> used = new HashSet<>();
        for (BlockPos p : BlockPos.iterate(min, max)) used.add(schematic.getBlockState(p).getBlock().asItem());
        var inv = mc.player.getInventory().getMainStacks();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.get(i);
            if (st.isEmpty() || used.contains(st.getItem()) || st.isDamageable() || st.hasEnchantments()) continue;
            int extra = count(mc, st.getItem()) - baseline.getOrDefault(st.getItem(), 0);
            if (extra <= 0) continue;
            // throw away from the middle of the build
            look(mc, new Vec3d(2 * mc.player.getX() - (min.getX() + max.getX()) / 2.0, mc.player.getEyeY(),
                               2 * mc.player.getZ() - (min.getZ() + max.getZ()) / 2.0));
            mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId, i < 9 ? i + 36 : i,
                extra >= st.getCount() ? 1 : 0, SlotActionType.THROW, mc.player);
            wait = 4;
            return true;
        }
        return false;
    }

    boolean wantsSource(BlockPos p) {
        var f = SchematicWorldHandler.getSchematicWorld().getBlockState(p);
        return (f.isOf(Blocks.WATER) || f.isOf(Blocks.LAVA)) && f.getFluidState().isStill();
    }

    boolean sameSource(MinecraftClient mc, BlockPos p) {
        var want = SchematicWorldHandler.getSchematicWorld().getFluidState(p);
        var got = mc.world.getFluidState(p);
        return got.isStill() && got.getFluid() == want.getFluid();
    }

    // Every cell of the connected pool needs a full face or more of the same fluid on all sides and below
    boolean contained(MinecraftClient mc, BlockPos start) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        var fluid = schematic.getBlockState(start).getBlock();
        Set<BlockPos> seen = new HashSet<>(List.of(start));
        Deque<BlockPos> todo = new ArrayDeque<>(seen);
        while (!todo.isEmpty()) {
            BlockPos c = todo.poll();
            for (Direction d : new Direction[]{Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos n = c.offset(d);
                if (wantsSource(n) && schematic.getBlockState(n).isOf(fluid)) {
                    if (seen.add(n)) todo.add(n);
                } else if (!mc.world.getBlockState(n).isSideSolidFullSquare(mc.world, n, d.getOpposite())) return false;
            }
        }
        return true;
    }

    void pour(MinecraftClient mc) {
        if (target == null || !wantsSource(target) || sameSource(mc, target) || skipped.contains(target)) {
            release(mc);
            target = null; path.clear(); targetSince = ticks; aim = 0;
            for (BlockPos p : BlockPos.iterate(min, max)) { // lowest layer comes first
                if (p.getY() != pourLayer || !wantsSource(p) || sameSource(mc, p) || skipped.contains(p)) continue;
                if (!contained(mc, p)) { skipped.add(p.toImmutable()); say(mc, "Would leak, not pouring at " + p.toShortString()); continue; }
                target = p.toImmutable();
                break;
            }
            if (target == null) { if (sellBuckets(mc)) return; pouring = false; return; }
        }
        if (ticks - targetSince > 800) { giveUp(mc); return; }
        var want = SchematicWorldHandler.getSchematicWorld().getBlockState(target);
        Item bucket = want.isOf(Blocks.LAVA) ? Items.LAVA_BUCKET : Items.WATER_BUCKET;
        int slot = find(mc, bucket);
        if (slot < 0) { release(mc); buyNeed = 1; buying = bucket; buyStage = 1; buy(mc); return; }
        if (pillarBase != null || !inReach(mc.player.getBlockPos(), target) || !mc.player.isOnGround()) { move(mc); return; }
        release(mc);
        if (slot > 8) { toHotbar(mc, slot, freeHotbar(mc)); return; }
        mc.player.getInventory().setSelectedSlot(slot);
        mc.options.sneakKey.setPressed(true);
        for (Direction side : Direction.values()) {
            BlockPos support = target.offset(side);
            Direction face = side.getOpposite();
            if (!mc.world.getBlockState(support).isSideSolidFullSquare(mc.world, support, face)
                || mc.world.getBlockState(support).getBlock() instanceof Waterloggable) continue;
            Vec3d hit = Vec3d.ofCenter(support).add(Vec3d.of(face.getVector()).multiply(0.5));
            if (!sees(mc.player.getEyePos(), support, hit, face)) continue;
            look(mc, hit);
            if (aim++ < 3) { wait = 1; return; }
            mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND); // buckets pour where you look
            aim = 0; wait = 20;
            return;
        }
        giveUp(mc);
    }

    void toHotbar(MinecraftClient mc, int from, int hotbar) {
        int screenSlot = from < 9 ? from + 36 : from;
        mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId, screenSlot, hotbar, SlotActionType.SWAP, mc.player);
        wait = 3;
    }

    int freeHotbar(MinecraftClient mc) {
        for (int i = 1; i < 9; i++) if (mc.player.getInventory().getStack(i).isEmpty()) return i;
        return 8;
    }

    // Starts a purchase if this layer needs more of something than you carry
    boolean buyForLayer(MinecraftClient mc, int y) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        Map<Item, Integer> needs = new LinkedHashMap<>();
        for (BlockPos p : BlockPos.iterate(new BlockPos(min.getX(), y, min.getZ()), new BlockPos(max.getX(), y, max.getZ()))) {
            if (!needed(mc, p)) continue;
            BlockState want = schematic.getBlockState(p);
            boolean two = want.getBlock() instanceof SlabBlock && want.get(SlabBlock.TYPE) == SlabType.DOUBLE
                && mc.world.getBlockState(p).isReplaceable();
            needs.merge(want.getBlock().asItem(), two ? 2 : 1, Integer::sum);
        }
        for (var e : needs.entrySet()) {
            int missing = e.getValue() - count(mc, e.getKey());
            if (missing <= 0) continue;
            buying = e.getKey();
            buyNeed = Math.min(missing, buying.getMaxCount());
            buyStage = 1;
            return true;
        }
        return false;
    }

    // Opens /sell, shift-clicks the empty buckets in, closes. Returns true while busy.
    boolean sellBuckets(MinecraftClient mc) {
        int keep = baseline.getOrDefault(Items.BUCKET, 0);
        if (sellStage == 0) {
            if (count(mc, Items.BUCKET) <= keep) return false;
            mc.player.networkHandler.sendChatCommand("sell");
            sellStage = 1; wait = 30;
            return true;
        }
        if (mc.currentScreen instanceof HandledScreen<?> gui
            && gui.getScreenHandler() instanceof GenericContainerScreenHandler box) {
            for (int i = box.getRows() * 9; i < box.slots.size(); i++) {
                ItemStack st = box.getSlot(i).getStack();
                if (st.isOf(Items.BUCKET) && count(mc, Items.BUCKET) - st.getCount() >= keep) {
                    mc.interactionManager.clickSlot(box.syncId, i, 0, SlotActionType.QUICK_MOVE, mc.player);
                    wait = 5;
                    return true;
                }
            }
            mc.player.closeHandledScreen();
        } else say(mc, "/sell did not open a menu, keeping the buckets");
        sellStage = 0; wait = 20;
        pouring = false;
        return true;
    }

    boolean sameDirection(BlockState want, BlockState got) {
        for (Property<?> p : want.getProperties()) {
            String n = p.getName();
            if (!List.of("facing", "axis", "half", "type", "face", "hinge", "rotation").contains(n)) continue;
            if (n.equals("type") && want.getBlock() instanceof SlabBlock && want.get(SlabBlock.TYPE) == SlabType.DOUBLE) continue;
            if (!got.contains(p) || !got.get(p).equals(want.get(p))) return false;
        }
        return true;
    }

    boolean inReach(BlockPos feet, BlockPos t) {
        if (t.equals(feet) || t.equals(feet.up())) return false;
        Vec3d eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        if (eye.distanceTo(Vec3d.ofCenter(t)) > REACH) return false;
        // must also have a clear view from there, otherwise keep walking
        var world = MinecraftClient.getInstance().world;
        boolean solid = !world.getBlockState(t).isReplaceable();
        for (Direction side : Direction.values()) {
            BlockPos block = solid ? t : t.offset(side);
            if (world.getBlockState(block).isReplaceable()) continue;
            Direction face = solid ? side : side.getOpposite();
            Vec3d point = Vec3d.ofCenter(block).add(Vec3d.of(face.getVector()).multiply(0.5));
            if (sees(eye, block, point, face)) return true;
        }
        return false;
    }

    // True if a ray from the eye reaches this block (and face) before anything else
    boolean sees(Vec3d eye, BlockPos block, Vec3d point, Direction face) {
        var mc = MinecraftClient.getInstance();
        Vec3d end = point.add(point.subtract(eye).normalize().multiply(0.05));
        BlockHitResult r = mc.world.raycast(new RaycastContext(eye, end,
            RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, mc.player));
        return r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(block)
            && (face == null || r.getSide() == face);
    }

    boolean open(MinecraftClient mc, BlockPos p) {
        return mc.world.getBlockState(p).getCollisionShape(mc.world, p).isEmpty()
            && mc.world.getFluidState(p).isEmpty();
    }

    boolean stand(MinecraftClient mc, BlockPos p) {
        return open(mc, p) && open(mc, p.up()) && !open(mc, p.down());
    }

    // A* over standable blocks: walk, jump up 1, drop up to 3, sprint-jump gaps of 1-2.
    List<BlockPos> findPath(MinecraftClient mc) {
        BlockPos from = mc.player.getBlockPos();
        record Node(BlockPos pos, double cost, double score) {}
        var queue = new PriorityQueue<Node>(Comparator.comparingDouble(Node::score));
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        Map<BlockPos, Double> cost = new HashMap<>();
        queue.add(new Node(from, 0, 0)); cost.put(from, 0.0);
        BlockPos under = null;
        for (int n = 0; n < 4000 && !queue.isEmpty(); n++) {
            Node node = queue.poll();
            BlockPos c = node.pos();
            boolean near = target.getY() > c.getY() + 1
                && Math.hypot(target.getX() - c.getX(), target.getZ() - c.getZ()) <= 3;
            if (near && (under == null || c.getY() > under.getY())) under = c;
            if (inReach(c, target)) {
                LinkedList<BlockPos> out = new LinkedList<>();
                for (BlockPos p = c; !p.equals(from); p = parent.get(p)) out.addFirst(p);
                return out;
            }
            for (Direction d : Direction.Type.HORIZONTAL) {
                for (int len = 1; len <= 3; len++) {
                    BlockPos flat = c.offset(d, len);
                    for (int dy = 1; dy >= -3; dy--) {
                        BlockPos next = flat.up(dy);
                        if (!stand(mc, next) || (len > 1 && dy != 0)) continue;
                        if (dy == 1 && !open(mc, c.up(2))) continue;
                        boolean clear = true;
                        if (dy < 0) for (int y = dy + 1; y <= 1; y++) clear &= open(mc, flat.up(y));
                        for (int i = 1; i < len; i++)
                            for (int y = 0; y <= 2; y++) clear &= open(mc, c.offset(d, i).up(y));
                        if (!clear) continue;
                        double g = node.cost() + len + Math.abs(dy) * 0.5 + (len > 1 ? 2 : 0);
                        if (g < cost.getOrDefault(next, Double.MAX_VALUE)) {
                            cost.put(next, g); parent.put(next, c);
                            queue.add(new Node(next, g, g + Math.sqrt(next.getSquaredDistance(target))));
                        }
                    }
                }
            }
        }
        LinkedList<BlockPos> out = new LinkedList<>();
        if (under != null)
            for (BlockPos p = under; !p.equals(from); p = parent.get(p)) out.addFirst(p);
        return out;
    }

    // Jump and put cobblestone where you were standing
    void pillar(MinecraftClient mc) {
        if (pillarBase == null) {
            int slot = find(mc, Items.COBBLESTONE);
            if (slot < 0) { buying = Items.COBBLESTONE; buyNeed = 16; buyStage = 1; return; }
            if (slot > 8) { toHotbar(mc, slot, freeHotbar(mc)); return; }
            mc.player.getInventory().setSelectedSlot(slot);
            if (!mc.player.isOnGround()) return;
            pillarBase = mc.player.getBlockPos();
        }
        mc.player.setPitch(90);
        if (mc.player.getY() < pillarBase.getY() + 1.0) {
            mc.options.jumpKey.setPressed(true);
            if (mc.player.isOnGround() && ticks % 20 == 0) pillarBase = null; // jump failed, try again
            return;
        }
        BlockPos support = pillarBase.down();
        Vec3d hit = Vec3d.ofCenter(support).add(0, 0.5, 0);
        mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, new BlockHitResult(hit, Direction.UP, support, false));
        mc.player.swingHand(Hand.MAIN_HAND);
        pillars.add(pillarBase);
        pillarBase = null; path.clear(); wait = 8;
    }

    void move(MinecraftClient mc) {
        release(mc);
        if (pillarBase != null) { pillar(mc); return; }
        if (path.isEmpty() || ticks % 60 == 0) {
            if (!mc.player.isOnGround()) return;
            path = findPath(mc);
            if (path.isEmpty()) {
                BlockPos me = mc.player.getBlockPos();
                if (inReach(me, target)) return; // still settling
                double across = Math.hypot(target.getX() - me.getX(), target.getZ() - me.getZ());
                if (target.getY() > me.getY() + 1 && across <= 3.5 && open(mc, me.up(2)) && pillars.size() < 200) {
                    pillar(mc);
                } else if (pillars.contains(me.down()) && target.getY() <= me.getY()) { // dig back down
                    look(mc, Vec3d.ofCenter(me.down()));
                    mc.options.attackKey.setPressed(true);
                } else giveUp(mc);
                return;
            }
        }
        BlockPos next = path.get(0);
        Vec3d goal = Vec3d.ofBottomCenter(next), pos = mc.player.getEntityPos();
        double dist = Math.hypot(goal.x - pos.x, goal.z - pos.z);
        if (dist < 0.3 && Math.abs(goal.y - pos.y) < 0.6 && mc.player.isOnGround()) { path.remove(0); return; }
        look(mc, new Vec3d(goal.x, mc.player.getEyeY(), goal.z));
        mc.options.forwardKey.setPressed(true);
        boolean gap = dist > 1.4 && Math.abs(next.getY() - mc.player.getBlockY()) == 0
            && open(mc, BlockPos.ofFloored(pos.add(mc.player.getRotationVector().multiply(0.6)).add(0, -0.5, 0)));
        mc.options.sprintKey.setPressed(gap);
        mc.options.jumpKey.setPressed(mc.player.isOnGround() && (gap || next.getY() > pos.y + 0.6));
    }

    // The area is the box around every schematic block near the player
    boolean findBounds(MinecraftClient mc) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) return false;
        BlockPos me = mc.player.getBlockPos();
        int x1 = Integer.MAX_VALUE, y1 = x1, z1 = x1, x2 = Integer.MIN_VALUE, y2 = x2, z2 = x2;
        for (BlockPos p : BlockPos.iterate(me.add(-48, -32, -48), me.add(48, 64, 48))) {
            if (schematic.getBlockState(p).isAir()) continue;
            x1 = Math.min(x1, p.getX()); y1 = Math.min(y1, p.getY()); z1 = Math.min(z1, p.getZ());
            x2 = Math.max(x2, p.getX()); y2 = Math.max(y2, p.getY()); z2 = Math.max(z2, p.getZ());
        }
        if (x1 > x2) return false;
        min = new BlockPos(x1, y1, z1); max = new BlockPos(x2, y2, z2);
        return true;
    }

    boolean obstacle(MinecraftClient mc, BlockPos p) {
        BlockState got = mc.world.getBlockState(p);
        if (skipped.contains(p) || pillars.contains(p) && SchematicWorldHandler.getSchematicWorld().getBlockState(p).isAir() || got.isReplaceable() || got.getHardness(mc.world, p) < 0) return false;
        BlockState want = SchematicWorldHandler.getSchematicWorld().getBlockState(p);
        return !got.isOf(want.getBlock()) || !sameDirection(want, got);
    }

    // Breaks everything in the area that doesn't match the schematic, top layer first
    void clear(MinecraftClient mc) {
        BlockPos me = mc.player.getBlockPos();
        if (target == null || !obstacle(mc, target)) {
            if (target != null && !skipped.contains(target)) {
                dug++; broken.add(target);
                release(mc); target = null; wait = 3; // keep looking at it for 0.15 s
                return;
            }
            release(mc);
            target = null; path.clear(); targetSince = ticks;
            for (int y = max.getY(); y >= min.getY() && target == null; y--)
                for (BlockPos p : BlockPos.iterate(new BlockPos(min.getX(), y, min.getZ()), new BlockPos(max.getX(), y, max.getZ()))) {
                    if (!obstacle(mc, p)) continue;
                    if (broken.remove(p)) { // it came back
                        BlockPos back = p.toImmutable();
                        if (comebacks.merge(back, 1, Integer::sum) >= 3) { skipped.add(back); say(mc, "Keeps coming back: " + back.toShortString()); continue; }
                        deferred.put(back, dug + 10);
                    }
                    if (deferred.getOrDefault(p, 0) > dug) continue;
                    if (target == null || p.getSquaredDistance(me) < target.getSquaredDistance(me)) target = p.toImmutable();
                }
            if (target == null) {
                if (deferred.values().stream().anyMatch(v -> v > dug)) { deferred.clear(); return; } // fewer than 10 left
                if (!skipped.isEmpty() && dug > dugAtRetry) { dugAtRetry = dug; skipped.clear(); return; }
                if (dropExtra(mc)) return;
                if (!skipped.isEmpty()) say(mc, "Could not reach " + skipped.size() + " blocks to dig");
                clearing = false; say(mc, "Area clear, building"); return; }
        }
        // never break chests, spawners and other block entities
        if (mc.world.getBlockEntity(target) != null) { giveUp(mc); return; }
        if (ticks - targetSince > 600) { giveUp(mc); return; }
        if (pillarBase != null || target.equals(me.down()) && !pillars.contains(target) || !inReach(me, target)) {
            if (target.equals(me.down()) && !pillars.contains(target)) { // step off the block before breaking it
                for (Direction d : Direction.Type.HORIZONTAL)
                    if (stand(mc, me.offset(d))) { path = new ArrayList<>(List.of(me.offset(d))); break; }
                if (path.isEmpty()) { giveUp(mc); return; }
            }
            move(mc); return;
        }
        release(mc);
        BlockState state = mc.world.getBlockState(target);
        var inv = mc.player.getInventory();
        int pick = -1;
        for (int i = 0; i < 36 && pick < 0; i++)
            if (inv.getStack(i).isIn(ItemTags.PICKAXES)) pick = i;
        if (pick > 0 && !inv.getStack(0).isIn(ItemTags.PICKAXES)) { toHotbar(mc, pick, 0); return; }
        if (pick < 0) { stop(mc, "No pickaxe in your inventory"); return; }
        inv.setSelectedSlot(0);
        look(mc, Vec3d.ofCenter(target));
        // Hold left click while the crosshair is on a block that should go; the game does the mining
        if (mc.crosshairTarget instanceof BlockHitResult hit && obstacle(mc, hit.getBlockPos())
            && inside(hit.getBlockPos()) && !hit.getBlockPos().equals(me.down())
            && mc.world.getBlockEntity(hit.getBlockPos()) == null)
            mc.options.attackKey.setPressed(true);
    }

    boolean inside(BlockPos p) {
        return p.getX() >= min.getX() && p.getX() <= max.getX() && p.getY() >= min.getY()
            && p.getY() <= max.getY() && p.getZ() >= min.getZ() && p.getZ() <= max.getZ();
    }

    void giveUp(MinecraftClient mc) {
        say(mc, "Skipping " + target.toShortString());
        skipped.add(target); target = null; pillarBase = null; path.clear(); aim = 0;
        release(mc);
    }

    boolean needed(MinecraftClient mc, BlockPos pos) {
        BlockState want = SchematicWorldHandler.getSchematicWorld().getBlockState(pos);
        if (skipped.contains(pos) || want.isAir() || want.getBlock().asItem() == Items.AIR) return false;
        BlockState got = mc.world.getBlockState(pos);
        if (got.isReplaceable()) return true;
        return got.isOf(want.getBlock()) && want.getBlock() instanceof SlabBlock
            && want.get(SlabBlock.TYPE) == SlabType.DOUBLE && got.get(SlabBlock.TYPE) != SlabType.DOUBLE;
    }

    // Lowest unfinished layer only; a wrong block in a layer stops the build before going higher.
    BlockPos findTarget(MinecraftClient mc) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        BlockPos me = mc.player.getBlockPos();
        for (int y = min.getY(); y <= max.getY(); y++) {
            BlockPos best = null;
            boolean unfinished = false;
            for (BlockPos p : BlockPos.iterate(new BlockPos(min.getX(), y, min.getZ()),
                                               new BlockPos(max.getX(), y, max.getZ()))) {
                BlockState want = schematic.getBlockState(p);
                if (want.isAir()) continue;
                if (needed(mc, p)) {
                    unfinished = true;
                    boolean supported = !mc.world.getBlockState(p).isReplaceable();
                    for (Direction d : Direction.values()) supported |= !mc.world.getBlockState(p.offset(d)).isReplaceable();
                    if (supported && (best == null || order(want) < order(schematic.getBlockState(best))
                        || order(want) == order(schematic.getBlockState(best)) && p.getSquaredDistance(me) < best.getSquaredDistance(me)))
                        best = p.toImmutable();
                } else {
                    BlockState got = mc.world.getBlockState(p);
                    if (!skipped.contains(p) && want.getBlock().asItem() != Items.AIR && (!got.isOf(want.getBlock()) || !sameDirection(want, got))) {
                        clearing = true; // go back and break it
                        return null;
                    }
                }
            }
            if (unfinished) {
                if (best != null) return best;
                for (BlockPos p : BlockPos.iterate(new BlockPos(min.getX(), y, min.getZ()), new BlockPos(max.getX(), y, max.getZ())))
                    if (needed(mc, p)) skipped.add(p.toImmutable()); // nothing to place against, retry at the end
            }
            // solid blocks of this layer are done: fill its water and lava before going higher
            for (BlockPos p : BlockPos.iterate(new BlockPos(min.getX(), y, min.getZ()), new BlockPos(max.getX(), y, max.getZ())))
                if (wantsSource(p) && !sameSource(mc, p) && !skipped.contains(p)) {
                    pouring = true; pourLayer = y;
                    return null;
                }
        }
        return null;
    }

    int find(MinecraftClient mc, Item item) {
        var inv = mc.player.getInventory().getMainStacks();
        for (int i = 0; i < inv.size(); i++) if (inv.get(i).isOf(item)) return i;
        return -1;
    }

    // 1: send /ah, 2: click cheapest listing (buys instantly), 3: wait for the item
    void buy(MinecraftClient mc) {
        if (buyStage == 1) {
            if (maxEach <= 0 || budget <= 0) { stop(mc, "Set /printer maxprice and /printer budget first"); return; }
            if (mc.player.getInventory().getEmptySlot() < 0) { stop(mc, "Inventory full"); return; }
            mc.player.networkHandler.sendChatCommand("ah " + buying.getName().getString());
            buyStage = 2; wait = 30;
        } else if (buyStage == 2) {
            if (!(mc.currentScreen instanceof HandledScreen<?> hs)
                || !(hs.getScreenHandler() instanceof GenericContainerScreenHandler h)) { failBuy(mc, "AH did not open"); return; }
            int bestSlot = -1; long bestTotal = Long.MAX_VALUE;
            int need = buyNeed;
            for (int i = 0; i < (h.getRows() - 1) * 9; i++) {
                ItemStack st = h.getSlot(i).getStack();
                if (!st.isOf(buying) || st.getCount() < need) continue;
                long total = price(mc, st);
                if (total <= 0) continue;
                double each = (double) total / st.getCount();
                // cheapest total price among listings that are big enough
                if (each <= maxEach && spent + total <= budget && total < bestTotal) {
                    bestSlot = i; bestTotal = total;
                }
            }
            if (bestSlot < 0) report(mc, h, need);
            if (bestSlot < 0) { failBuy(mc, "No listing of " + need + "+ within limits for " + buying.getName().getString()); return; }
            have = count(mc, buying);
            spent += bestTotal; // the click buys immediately, so count it now
            mc.interactionManager.clickSlot(h.syncId, bestSlot, 0, SlotActionType.PICKUP, mc.player);
            buyStage = 3; clickedConfirm = false; wait = 30; pending = ticks;
        } else {
            if (count(mc, buying) > have) {
                if (mc.currentScreen != null) mc.player.closeHandledScreen();
                buyFails = 0; buyStage = 0; wait = 10;
            } else if (autoConfirm && !clickedConfirm && confirm(mc)) {
                clickedConfirm = true; wait = 20;
            } else if (ticks - pending > 600) {
                stop(mc, "Purchase not confirmed. Check your balance/inventory before restarting");
            } else {
                if (ticks - pending < 40) say(mc, "Waiting for item. If \"Are you sure?\" shows, click Yes yourself");
                wait = 20;
            }
        }
    }

    // Clicks a Yes/Confirm button or slot, if one is showing
    boolean confirm(MinecraftClient mc) {
        if (mc.currentScreen == null) return false;
        // Chest-style "Confirm Purchase": red pane, the item, green pane
        if (mc.currentScreen instanceof HandledScreen<?> gui
            && gui.getScreenHandler() instanceof GenericContainerScreenHandler box
            && box.getRows() == 3 && box.getSlot(13).getStack().isOf(buying)) {
            for (int i = 0; i < 27; i++) {
                ItemStack st = box.getSlot(i).getStack();
                if (st.isOf(Items.LIME_STAINED_GLASS_PANE) || st.isOf(Items.GREEN_STAINED_GLASS_PANE)) {
                    mc.interactionManager.clickSlot(box.syncId, i, 0, SlotActionType.PICKUP, mc.player);
                    return true;
                }
            }
        }
        if (pressYes(mc.currentScreen)) return true;
        if (mc.currentScreen instanceof HandledScreen<?> hs) {
            var h = hs.getScreenHandler();
            for (int i = 0; i < h.slots.size() - 36; i++)
                if (isYes(h.getSlot(i).getStack().getName())) {
                    mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.PICKUP, mc.player);
                    return true;
                }
        }
        return false;
    }

    // Dialog buttons sit inside nested containers, so search the whole tree
    boolean pressYes(ParentElement parent) {
        for (var child : parent.children()) {
            if (child instanceof ButtonWidget b && isYes(b.getMessage())) {
                b.onPress(new KeyInput(GLFW.GLFW_KEY_ENTER, 0, 0)); return true;
            }
            if (child instanceof ParentElement p && pressYes(p)) return true;
        }
        return false;
    }

    boolean isYes(Text t) {
        String s = t.getString().trim().toLowerCase();
        return s.equals("yes") || s.equals("confirm");
    }

    // How many of this item the schematic still needs, up to one stack
    int needCount(MinecraftClient mc, Item item) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        int max64 = item.getMaxCount(), n = 0;
        for (BlockPos p : BlockPos.iterate(min, max)) {
            BlockState want = schematic.getBlockState(p);
            if (want.getBlock().asItem() != item || mc.world.getBlockState(p).isOf(want.getBlock())) continue;
            boolean two = want.getBlock() instanceof SlabBlock && want.get(SlabBlock.TYPE) == SlabType.DOUBLE;
            n += two ? 2 : 1;
            if (n >= max64) return max64;
        }
        return Math.max(n, 1);
    }

    // Says why nothing was clicked, and shows one tooltip exactly as the bot reads it
    void report(MinecraftClient mc, GenericContainerScreenHandler h, int need) {
        int match = 0, small = 0, noPrice = 0, costly = 0;
        ItemStack sample = null;
        for (int i = 0; i < (h.getRows() - 1) * 9; i++) {
            ItemStack st = h.getSlot(i).getStack();
            if (st.isEmpty()) continue;
            if (sample == null) sample = st;
            if (!st.isOf(buying)) continue;
            if (match++ == 0) sample = st;
            long total = price(mc, st);
            if (st.getCount() < need) small++;
            else if (total <= 0) noPrice++;
            else if ((double) total / st.getCount() > maxEach || spent + total > budget) costly++;
        }
        say(mc, "Matching " + match + ", too small " + small + ", price unreadable " + noPrice + ", over limit " + costly);
        if (sample == null) { say(mc, "The menu looked empty"); return; }
        for (Text line : sample.getTooltip(Item.TooltipContext.create(mc.world), mc.player, TooltipType.BASIC))
            say(mc, "tooltip [" + line.getString() + "]");
    }

    int count(MinecraftClient mc, Item item) {
        int n = 0;
        for (ItemStack st : mc.player.getInventory().getMainStacks()) if (st.isOf(item)) n += st.getCount();
        return n;
    }

    void failBuy(MinecraftClient mc, String why) {
        if (mc.currentScreen != null) mc.player.closeHandledScreen();
        buyStage = 0; wait = 100;
        say(mc, why);
        if (++buyFails >= 3) stop(mc, "Stopped after 3 failed buys");
    }

    // Price is a bare line near the bottom of the tooltip, e.g. "$ 323M" or "$10"
    long price(MinecraftClient mc, ItemStack st) {
        var lines = st.getTooltip(Item.TooltipContext.create(mc.world), mc.player, TooltipType.BASIC);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).getString().replaceAll("\u00a7.", "").replace('\u00a0', ' ');
            if (line.toLowerCase().contains("worth")) continue; // item value, not the asking price
            Matcher m = PRICE.matcher(line);
            if (!m.find()) continue;
            double v = Double.parseDouble(m.group(1).replace(",", ""));
            v *= switch (m.group(2).toUpperCase()) { case "K" -> 1e3; case "M" -> 1e6; case "B" -> 1e9; case "T" -> 1e12; default -> 1; };
            return Math.round(v);
        }
        return -1;
    }
}
