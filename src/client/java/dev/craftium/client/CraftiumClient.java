package dev.craftium.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.craftium.client.compat.ClientCompat;
import dev.craftium.client.compat.Overlay;
import dev.craftium.client.interaction.Interactions;
import dev.craftium.client.platform.ClientPlatform;
import dev.craftium.core.*;
import dev.craftium.net.Packets;
import dev.craftium.platform.Platform;
import java.util.List;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.*;
import org.lwjgl.glfw.GLFW;

public final class CraftiumClient {
    public static KeyMapping editorKey, contextKey, builderKey, swapKey, replaceKey, replaceMaterialKey;
    public static final java.util.Map<Tool, KeyMapping> toolKeys = new java.util.EnumMap<>(Tool.class);
    private long lastBuilder;
    private long breakingSince, tinkerAt;
    private boolean rightWas;
    private BlockHitResult tinkerHit;
    private net.minecraft.world.level.block.Block tinkerBlock;
    private boolean hadWorld, toolCursor;
    private double lastLiquidOpacity = 1;

    private static final CraftiumClient INSTANCE = new CraftiumClient();

    private CraftiumClient() {}

    /** Sets up the shared client side; the loader's client entrypoint calls this once at startup. */
    public static void init() {
        INSTANCE.setup();
    }

    private void setup() {
        Overlay.install();
        ClientState.load();
        EditorBindings.load();
        AiBridge.install();
        ClientPlatform.receive(
                Packets.Bridge.TYPE, payload -> Minecraft.getInstance().execute(() -> receiveBridge(payload.bytes())));
        ClientCommands.register();
        ClientPlatform.receive(
                Packets.Download.TYPE, payload -> Minecraft.getInstance().execute(() -> ClientAssets.receive(payload)));
        editorKey = ClientCompat.key("key.craftium.editor", GLFW.GLFW_KEY_RIGHT_SHIFT);
        contextKey = ClientCompat.key("key.craftium.context", GLFW.GLFW_KEY_LEFT_ALT);
        builderKey = ClientCompat.key("key.craftium.builder", GLFW.GLFW_KEY_0);
        swapKey = ClientCompat.key("key.craftium.hotbar", GLFW.GLFW_KEY_UNKNOWN);
        replaceKey = ClientCompat.key("key.craftium.replace", GLFW.GLFW_KEY_R);
        replaceMaterialKey = ClientCompat.key("key.craftium.replace_material", GLFW.GLFW_KEY_UNKNOWN);
        for (Tool tool : Tool.values()) {
            if (tool.retired())
                continue; // the Surface Noise Painter is now the Surface Painter's Material mode, so it has no key
            var spec = tool.spec();
            toolKeys.put(tool, ClientCompat.key("key.craftium.tool." + spec.path(), spec.defaultKey()));
        }
        ClientPlatform.receive(Packets.MissingBlocks.TYPE, payload -> Minecraft.getInstance()
                .execute(() -> ClientState.setMissingBlocks(payload.ids())));
        ClientPlatform.receive(Packets.Progress.TYPE, payload -> Minecraft.getInstance()
                .execute(() ->
                        ClientState.setProgress(payload.verb(), payload.name(), payload.done(), payload.total())));
        ClientPlatform.receive(Packets.Report.TYPE, payload -> Minecraft.getInstance()
                .execute(() -> ClientCompat.setScreen(
                        Minecraft.getInstance(),
                        new ReportScreen(ClientCompat.screen(Minecraft.getInstance()), payload.text()))));
        ClientPlatform.receive(Packets.AiReply.TYPE, payload -> AiBridge.dataReceived(payload.json()));
        ClientPlatform.receive(Packets.Hello.TYPE, payload -> Minecraft.getInstance()
                .execute(() -> ClientHandshake.receive(payload.json(), false)));
        ClientPlatform.receive(
                Packets.Update.TYPE, payload -> Minecraft.getInstance().execute(() -> {
                    receiveStatus(payload.json());
                }));
        ClientPlatform.onDisconnect(() -> {
            ClientState.status = new Packets.Status(
                    "Disconnected", false, false, 0, new Point(0, 0, 0), new Point(0, 0, 0), 0, List.of(), 0, 0);
            ClientState.missingBlocks = List.of();
            ClientState.save();
            resetEditor();
            ClientState.clearPluginTools();
            ClientState.clearSavedSelections();
            placementSynced = "";
            ClientCommands.reset();
            ClientHandshake.disconnected();
            ClientAssets.clear();
            bridge.clear();
            BlockSearch.clear(); // another world may have other data packs, so its tags and tabs are looked up again
            PlacementPreview.update("");
            ClientState.blueprints = List.of();
            ClientState.libraryVersion++;
            ClientState.sharedPalettes = List.of();
            ClientState.sharedPalettesVersion++;
        });
        // What the shared placement mixins ask about the local player; only when the server runs the mod too, as it
        // must agree with the client.
        dev.craftium.runtime.PlayerCapabilities.client = player -> {
            var mc = Minecraft.getInstance();
            return player == mc.player && player.isCreative() && vanillaPlacement() ? ClientState.options : null;
        };
        ClientPlatform.onEndTick(this::tick);
        if (Boolean.getBoolean(
                "craftium.maximize")) { // set by the development run configuration, so the test client opens maximized
            var once = new boolean[1];
            ClientPlatform.onEndTick(mc -> {
                if (!once[0]) {
                    once[0] = true;
                    GLFW.glfwMaximizeWindow(ClientCompat.windowHandle());
                }
            });
        }
        Platform.onUseBlock((player, level, hand, hit) -> {
            var o = ClientState.options;
            boolean block = player.getMainHandItem().getItem() instanceof BlockItem;
            boolean tinker = player.getMainHandItem().isEmpty() && o.tinker;
            if (!level.isClientSide()
                    || !player.isCreative()
                    || !supported()
                    || ClientCompat.screen(Minecraft.getInstance()) != null) return InteractionResult.PASS;
            if (block && vanillaPlacement()) {
                syncPlacement();
                beginPlaceStroke();
                return InteractionResult.PASS;
            } // the game places the block; the mod bends it from the server and the client alike
            // Without the mod on the server, nothing there can bend vanilla placement, so the click is sent as an
            // editor request instead.
            if (block && o.placementCapabilities() || tinker)
                return InteractionResult.SUCCESS; // SUCCESS skips the server use, and the client swings the arm for it
            return InteractionResult.PASS;
        });
        ClientPlatform.onAttackBlock((player, level, hand, pos, face) -> level.isClientSide()
                        && player.isCreative()
                        && supported()
                        && (ClientState.symmetry() || ClientState.options.reach == Options.ReachMode.INFINITE)
                ? InteractionResult.FAIL
                : InteractionResult.PASS);
        ClientPlatform.addHud("builder", g -> {
            var mc = Minecraft.getInstance();
            if (mc.player == null || !mc.player.isCreative() || ClientCompat.screen(mc) != null) return;
            SelectionOverlay.tint(g);
            ReferenceImages.draw(g, false, 0, 0);
            int h = g.guiHeight();
            if (System.currentTimeMillis() < ClientState.noticeUntil)
                g.text(mc.font, ClientState.notice, 8, 8, 0xffffd891, false);
            BuilderMode.hud(g);
            BuilderWidget.draw(g);
            AiBridge.hud(g);
            if (ClientState.options.showKeyHints) {
                StringBuilder keys = new StringBuilder();
                for (int key : new int[] {
                    GLFW.GLFW_KEY_W,
                    GLFW.GLFW_KEY_A,
                    GLFW.GLFW_KEY_S,
                    GLFW.GLFW_KEY_D,
                    GLFW.GLFW_KEY_X,
                    GLFW.GLFW_KEY_Y,
                    GLFW.GLFW_KEY_Z
                })
                    if (GLFW.glfwGetKey(ClientCompat.windowHandle(), key) == GLFW.GLFW_PRESS)
                        keys.append((char) key).append(' ');
                if (ClientCompat.ctrlDown()) keys.append("Ctrl ");
                if (ClientCompat.shiftDown()) keys.append("Shift ");
                g.text(
                        mc.font,
                        keys.toString(),
                        g.guiWidth() - mc.font.width(keys.toString()) - 10,
                        h - 48,
                        0xffe6cf8b,
                        false);
            }
        });
    }

    private static final BridgeCodec.Assembler bridge = new BridgeCodec.Assembler();
    /**
     * Forgets everything the editor is in the middle of: selection jobs and popups, held gizmo drags, previews, the builder and its
     * search thread. Nothing built is touched. Used when leaving a world, and by {@code /craftium reset} when something has got stuck.
     */
    public static void resetEditor() {
        ClientState.selectionPending = false;
        ClientState.selectingSince = 0;
        ClientState.selectionSizeBefore = 0;
        ClientState.largeSelection = 0;
        ClientState.heldSelection = "";
        ClientState.boxCorners.clear();
        ClientState.pending = GhostBlocks.EMPTY;
        ClientState.clearPluginPreview();
        ClientState.clearAi();
        ClientState.sharedAi = List.of();
        ClientState.duplicatePending = false;
        ClientState.pendingPlacementOrigin = null;
        ShapeObject.cancel();
        TransformGizmo.cancel();
        PlacementPreview.cancel();
        BuilderMode.reset();
        SelectionOverlay.update("");
    }
    /** How far away another player's AI preview is still drawn, in blocks: past this it is out of sight, and drawing it costs a frame. */
    /** The pending data the waiting edit was last made from. */
    private static String pendingJson;

    private static final double SHARED_RANGE = 192;

    static void receiveStatus(String json) {
        var next = Packets.JSON.fromJson(json, Packets.Status.class);
        if (next != null && next.background()) {
            ClientState.updateShared(next);
            ClientState.updatePluginPreview(next);
            ClientState.updatePluginTools(next);
            ClientState.updateSavedSelections(next);
            ClientState.updatePalettes(next);
            return;
        } // somebody else's preview changed: not a reply to anything this client asked, and nothing else in it
        if (next != null) {
            ClientState.updateShared(next);
            ClientState.updatePluginPreview(next);
            ClientState.updatePluginTools(next);
            ClientState.updateSavedSelections(next);
            ClientState.updateJigsawReport(next);
            ClientState.updatePalettes(next);
            ClientState.status = next;
            if (next.error()) {
                if (next.message().startsWith("Too many edits waiting")) BuilderPrediction.rejectedNewest();
                else BuilderPrediction.rejected();
            } else if (next.message().startsWith("Applied ")) BuilderPrediction.confirmed(next.message());
            HistoryPulse.receive(next);
            checkLargeSelection(next);
            applyPivot(next.pivotUpdate());
            if (next.message().startsWith("Undid ") || next.message().startsWith("Redid "))
                ClientState.boxCorners.clear();
            ClientRestore.apply(next.restore());
            if (next.message().startsWith("Blueprint library")) {
                ClientState.blueprints = next.blueprints() == null ? List.of() : next.blueprints();
                ClientState.libraryVersion++;
            }
            if (ClientState.duplicatePending
                    && (next.message().startsWith("Copied ") || next.message().startsWith("Applied Cut "))) {
                ClientState.duplicatePending = false;
                PlacementPreview.begin(
                        ClientState.pendingPlacementOrigin == null ? next.min() : ClientState.pendingPlacementOrigin);
                ClientState.pendingPlacementOrigin = null;
            }
            if (next.error()) {
                ClientState.duplicatePending = false;
                ClientState.pendingPlacementOrigin = null;
            }
            if (ClientState.largeSelection > 0) ClientState.heldSelection = next.selectionData();
            else SelectionOverlay.update(next.selectionData());
            PlacementPreview.update(next.clipboardData());
            PlacementPreview.updateGhost(next.clipboardGhost());
            ClientState.pending = GhostBlocks.parse(next.pendingData(), pendingJson, ClientState.pending);
            pendingJson = next.pendingData();
            ClientState.updateAiSessions(next);
            if (next.entityUuid() != null && !next.entityUuid().isBlank()) {
                ClientState.options.entityUuid = next.entityUuid();
                if (next.entityNbt() != null && !next.entityNbt().isBlank())
                    ClientState.options.entityNbt = next.entityNbt();
            }
            if (next.error()) ClientState.notify(next.message());
            var mc = Minecraft.getInstance();
            if (ClientCompat.screen(mc) instanceof EditorScreen editor) editor.statusReceived();
            AiBridge.statusReceived(next);
        }
    }
    /** Opens the confirmation when a selection action has just selected a suspiciously large area. */
    private static void checkLargeSelection(Packets.Status next) {
        if (!ClientState.selectionPending) return;
        if (next.error()) {
            ClientState.selectionPending = false;
            ClientState.selectingSince = 0;
            return;
        }
        String message = next.message();
        if (message.startsWith("First corner"))
            ClientState.selectingSince =
                    0; // the first click of a box selects nothing yet, so there is nothing to wait for
        if (!(message.startsWith("Selected ")
                || message.startsWith("Lasso selected ")
                || message.startsWith("Magic Wand: "))) return;
        ClientState.selectionPending = false;
        ClientState.selectingSince = 0;
        int added = next.selectionSize() - ClientState.selectionSizeBefore;
        if (added < ClientState.options.largeSelectionThreshold) return;
        // A Magic Wand click that had its outline under the cursor was seen before it was made, so it needs no warning;
        // only a selection too big for that preview asks.
        var options = ClientState.options;
        if (!options.largeSelectionWarnings) return;
        var mc = Minecraft.getInstance();
        // Set at once, before this status is drawn, so the popup comes first and the selection is not built until it is
        // confirmed.
        if (ClientCompat.screen(mc) instanceof EditorScreen) ClientState.largeSelection = next.selectionSize();
    }
    /** Undo and redo carry the pivot back along with the selection: "none" for the selection's centre, else "x,y,z". */
    private static void applyPivot(String update) {
        if (update == null || update.isEmpty()) return;
        var o = ClientState.options;
        if (update.equals("none")) {
            o.pivotSet = false;
            return;
        }
        try {
            String[] part = update.split(",");
            o.pivotX = Double.parseDouble(part[0]);
            o.pivotY = Double.parseDouble(part[1]);
            o.pivotZ = Double.parseDouble(part[2]);
            o.pivotSet = true;
        } catch (RuntimeException e) {
            /* an unreadable pivot is left as it was */
        }
    }

    private static void receiveBridge(byte[] frame) {
        try {
            bridge.accept(frame).ifPresent(json -> {
                var message = Packets.JSON.fromJson(json, BridgeCodec.Message.class);
                if (message == null || message.version() != BridgeCodec.VERSION)
                    throw new IllegalArgumentException("Update both Craftium client and server");
                var mc = Minecraft.getInstance();
                switch (message.kind()) {
                    case "status" -> receiveStatus(message.data());
                    case "report" ->
                        ClientCompat.setScreen(mc, new ReportScreen(ClientCompat.screen(mc), message.data()));
                    case "progress" -> {
                        var p = Packets.JSON.fromJson(message.data(), Packets.Progress.class);
                        ClientState.setProgress(p.verb(), p.name(), p.done(), p.total());
                    }
                    case "ai_reply" -> AiBridge.dataReceived(message.data());
                    case "download" ->
                        ClientAssets.receive(Packets.JSON.fromJson(message.data(), Packets.Download.class));
                    case "hello" -> {
                        ClientHandshake.receive(message.data(), true);
                        if (ClientHandshake.problem() == null) send("status", null, null);
                    }
                    default -> throw new IllegalArgumentException("Unknown Craftium server message");
                }
            });
        } catch (RuntimeException e) {
            ClientState.notify("Craftium connection: " + e.getMessage());
        }
    }

    private void tick(Minecraft mc) {
        InterfaceScale.restoreIfIdle(mc);
        ClientState.flushView();
        ClientState.flushSavedColours(); // colours chosen for BuildObjects go to the server once the picker is still
        EditorBindings.migrate(mc);
        if (mc.player == null || mc.level == null) {
            hadWorld = false;
            toolCursor = false;
            return;
        }
        ClientCommands.tick();
        BuilderMode.tick();
        BuilderWidget.tick();
        RulerStore.tick(mc);
        SelectingIndicator.tick(mc);
        if (BuilderMode.active() && held(contextKey) || BuilderWidget.active()) {
            if (!toolCursor) {
                mc.mouseHandler.releaseMouse();
                toolCursor = true;
            }
        } else if (toolCursor) {
            if (ClientCompat.screen(mc) == null) mc.mouseHandler.grabMouse();
            toolCursor = false;
        }
        if (lastLiquidOpacity != ClientState.options.liquidOpacity) {
            lastLiquidOpacity = ClientState.options.liquidOpacity;
            ClientCompat.rebuildChunks(mc);
        }
        if (!hadWorld) {
            hadWorld = true;
            ClientHandshake.checkForUpdates(false);
            if (supported() && ClientHandshake.problem() == null) send("status", null, null);
        }
        ClientHandshake.announce();
        while (editorKey.consumeClick()) {
            if (ClientCompat.screen(mc) instanceof EditorScreen) ClientCompat.setScreen(mc, null);
            else if (ClientCompat.screen(mc) == null) open(false);
        }
        while (contextKey.consumeClick()) {}
        while (builderKey.consumeClick()) {} // read from the key press itself, in BuilderMode.key
        if (supported()) syncPlacement();
        preview(mc);
        if (ClientCompat.screen(mc) != null) return;
        for (var entry : toolKeys.entrySet()) while (entry.getValue().consumeClick()) {}
        while (swapKey.consumeClick()) if (!ClientCompat.ctrlDown()) send("hotbar", null, null);
        while (replaceKey.consumeClick()) {
            ClientState.options.replaceMode = !ClientState.options.replaceMode;
            ClientCompat.overlayMessage(
                    mc, "Replace mode " + (ClientState.options.replaceMode ? "enabled" : "disabled"));
            mc.getSoundManager()
                    .play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                            net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
            ClientState.save();
        }
        while (replaceMaterialKey.consumeClick()) {
            ClientState.options.replaceMaterial = !ClientState.options.replaceMaterial;
            ClientCompat.overlayMessage(
                    mc, "Replace material " + (ClientState.options.replaceMaterial ? "enabled" : "disabled"));
            mc.getSoundManager()
                    .play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                            net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
            ClientState.save();
        }
        // Letting go of the place button closes the stroke the game's own placements belonged to.
        if (placeStrokeOpen
                && GLFW.glfwGetMouseButton(ClientCompat.windowHandle(), GLFW.GLFW_MOUSE_BUTTON_RIGHT)
                        != GLFW.GLFW_PRESS) {
            placeStrokeOpen = false;
            if (supported()) send("place_stroke_end", null, null);
        }
        if (!mc.player.isCreative() || !supported()) return;
        if (BuilderMode.active()) return;
        var o = ClientState.options;
        long now = System.currentTimeMillis();
        boolean left =
                GLFW.glfwGetMouseButton(ClientCompat.windowHandle(), GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        boolean right =
                GLFW.glfwGetMouseButton(ClientCompat.windowHandle(), GLFW.GLFW_MOUSE_BUTTON_RIGHT) == GLFW.GLFW_PRESS;
        // The click that changed the reach is not a click on the world: it is ignored for a tick, and until the button
        // is let go.
        if (guardLeft && !left) guardLeft = false;
        if (guardRight && !right) guardRight = false;
        if (clickGuard > 0 || guardLeft) left = false;
        if (clickGuard > 0 || guardRight) right = false;
        if (clickGuard > 0) clickGuard--;
        if (!left) breakingSince = 0;
        else if (breakingSince == 0) {
            breakingSince = now;
            ClientState.strokeId = System.nanoTime();
        } // a symmetric stroke is one undo step
        if (right
                && !rightWas
                && o.tinker
                && mc.player.getMainHandItem().isEmpty()
                && mc.hitResult instanceof BlockHitResult th
                && th.getType() == HitResult.Type.BLOCK) {
            tinkerHit = th;
            tinkerAt = now;
        }
        if (right && !rightWas && !placeStrokeOpen)
            ClientState.strokeId =
                    System.nanoTime(); // placing, like breaking, is one undo step for as long as the button is held
        rightWas = right;
        if (tinkerHit
                != null) { // one click is one change: held down it does not repeat; a click that lands during another
            // edit waits briefly for it
            if (now - tinkerAt > 500 || !supported()) tinkerHit = null;
            else if (!ClientState.status.busy()) {
                tinker(mc, o, tinkerHit);
                tinkerHit = null;
            }
        }
        if (now - lastBuilder > (o.fastPlace ? 70 : 125) && !ClientState.status.busy()) {
            BlockHitResult hit =
                    mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK ? b : null;
            if (hit == null && o.angelPlacement && right) hit = angelHit(mc);
            boolean canPlace = mc.player.getMainHandItem().getItem() instanceof BlockItem && o.placementCapabilities();
            if (hit != null && right && canPlace && vanillaPlacement()) {
                // The game places the block itself. It only needs a nudge where it would not click by itself: faster
                // than its own repeat, or at a point in the air.
                if (mc.hitResult != hit) {
                    var result = mc.gameMode.useItemOn(mc.player, net.minecraft.world.InteractionHand.MAIN_HAND, hit);
                    if (result.consumesAction()) mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    lastBuilder = now;
                }
            } else if (hit != null
                    && ((left && (ClientState.symmetry() || o.reach == Options.ReachMode.INFINITE))
                            || (right && canPlace))) {
                if (mc.player.getMainHandItem().getItem() instanceof BlockItem item)
                    ClientState.pick(
                            BuiltInRegistries.BLOCK.getKey(item.getBlock()).toString());
                send(left ? "builder_break" : "builder_place", point(hit.getBlockPos()), normal(hit));
                lastBuilder = now;
                if (left) {
                    mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                } // the attack callback still returns FAIL, which does not swing
            }
        }
    }
    /**
     * Tinker on the block aimed at: a click makes the change that block most likely needs, chosen from where on it you aim.
     * A sneaking click instead picks a specific property, which the following clicks on that block cycle; aiming at another block goes back to the smart choice.
     */
    private void tinker(Minecraft mc, Options o, BlockHitResult hit) {
        var state = mc.level.getBlockState(hit.getBlockPos());
        if (state.getBlock() != tinkerBlock) {
            tinkerBlock = state.getBlock();
            o.tinkerIndex = 0;
            o.tinkerManual = false;
        }
        var properties = dev.craftium.runtime.TinkerProperties.of(state);
        var location = hit.getLocation();
        var pos = hit.getBlockPos();
        o.tinkerX = location.x - pos.getX();
        o.tinkerY = location.y - pos.getY();
        o.tinkerZ = location.z - pos.getZ();
        var d = hit.getDirection();
        var aim = dev.craftium.runtime.TinkerRules.Aim.of(
                d.getStepX(), d.getStepY(), d.getStepZ(), o.tinkerX, o.tinkerY, o.tinkerZ);
        if (mc.player.isShiftKeyDown()) {
            if (properties.isEmpty()) {
                ClientState.notify("Tinker: this block has no properties");
                return;
            }
            mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            o.tinkerIndex = o.tinkerManual ? Math.floorMod(o.tinkerIndex + 1, properties.size()) : 0;
            o.tinkerManual = true;
            ClientState.notify("Tinker: picked "
                    + dev.craftium.runtime.TinkerProperties.describe(
                            state, dev.craftium.runtime.TinkerProperties.pick(state, o.tinkerIndex))
                    + " · click to change it");
            return;
        }
        var result = dev.craftium.runtime.TinkerRules.apply(state, aim, o.tinkerManual ? o.tinkerIndex : -1);
        if (result == null) {
            ClientState.notify("Tinker: this block has no properties");
            return;
        }
        mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
        ClientState.notify("Tinker: " + result.message());
        send("builder_place", point(hit.getBlockPos()), normal(hit));
    }

    /**
     * Whether Craftium reads this mapping's key itself instead of through the game's key presses: the editor's tool keys,
     * the builder's context key and the builder key. Where the game gives each key to only one mapping (1.21.1), these
     * are kept out of that lookup, so they never take a key away from another mod.
     */
    public static boolean readDirectly(KeyMapping mapping) {
        return mapping != null && (mapping == contextKey || mapping == builderKey || toolKeys.containsValue(mapping));
    }

    /** Whether a key mapping outside Craftium (the game's own or another mod's) is on this key. */
    public static boolean boundElsewhere(net.minecraft.client.input.KeyEvent event) {
        for (KeyMapping mapping : Minecraft.getInstance().options.keyMappings)
            if (!mapping.getName().startsWith("key.craftium.") && ClientCompat.matches(mapping, event)) return true;
        return false;
    }

    /**
     * Whether an in-world shortcut on a plain key (no Ctrl, Shift or Alt) steps aside for another mapping on the same key.
     * With the editor closed and the builder off, Craftium's shortcuts never take a key that another mod or the game
     * uses; the player can move either one in the controls screen.
     */
    public static boolean yieldsKey(net.minecraft.client.input.KeyEvent event) {
        return (event.modifiers() & 7) == 0 && boundElsewhere(event);
    }

    public static boolean held(KeyMapping mapping) {
        if (mapping.isUnbound()) return false;
        var key = InputConstants.getKey(mapping.saveString());
        long window = ClientCompat.windowHandle();
        return key.getType() == InputConstants.Type.MOUSE
                ? GLFW.glfwGetMouseButton(window, key.getValue()) == GLFW.GLFW_PRESS
                : ClientCompat.keyDown(key.getValue());
    }
    /** Steps the selection's display to the next style (silhouette, outline, all edges) and says which. Used by the editor and the Builder alike. */
    public static void cycleSelectionStyle() {
        var o = ClientState.options;
        var all = Options.SelectionStyle.values();
        var next = all[(o.selectionStyle.ordinal() + 1) % all.length];
        o.selectionStyle = next;
        ClientState.notify("Selection display: " + next.label);
        ClientState.save();
    }

    public static boolean ingameKey(net.minecraft.client.input.KeyEvent event, int action) {
        var mc = Minecraft.getInstance();
        if (action != GLFW.GLFW_PRESS
                || ClientCompat.screen(mc) != null
                || mc.player == null
                || !mc.player.isCreative()
                || !supported()) return false;
        if (!BuilderMode.active() && yieldsKey(event)) return false;
        if (EntityShortcuts.ingame(event)) return true;
        // Outside the builder the undo and redo chords still reach what the builder made, and nothing else.
        if (!BuilderMode.active()) {
            boolean undo = EditorBindings.matches(EditorControls.Action.UNDO, event);
            if (undo || EditorBindings.matches(EditorControls.Action.REDO, event)) {
                send(undo ? "builder_undo" : "builder_redo", null, null);
                return true;
            }
        }
        if (BuilderMode.active() && EditorBindings.matches(EditorControls.Action.CYCLE_SELECTION_STYLE, event)) {
            cycleSelectionStyle();
            return true;
        } // the Builder has no screen open, so this key is read here
        if (EditorBindings.matches(EditorControls.Action.INGAME_COPY, event)) {
            var hit = mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK ? b : null;
            if (hit != null) {
                send("pick_block", point(hit.getBlockPos()), normal(hit));
                return true;
            }
        }
        if (EditorBindings.matches(EditorControls.Action.INGAME_DELETE, event)
                || event.key() == GLFW.GLFW_KEY_BACKSPACE && (event.modifiers() & 7) == 0) {
            if (BuilderMode.active()) return false;
            var hit = mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK ? b : null;
            if (hit != null) {
                send("builder_break", point(hit.getBlockPos()), normal(hit));
                return true;
            }
        }
        return false;
    }
    /** Whether the game's own placements are being grouped into a stroke: opened by the first placement of a held button, closed when it is let go. */
    private static boolean placeStrokeOpen;

    private static void beginPlaceStroke() {
        if (placeStrokeOpen || !ClientState.options.recordPlayerBuilding) return;
        placeStrokeOpen = true;
        ClientState.strokeId = System.nanoTime();
        send("place_stroke", null, null);
    }
    /** Ticks left in which a click is ignored, and the buttons that were down for the click that began it and must be let go first. */
    private static int clickGuard;

    private static boolean guardLeft, guardRight;
    /** How many ticks a click on the Builder's own controls is kept from reaching the world. */
    private static final int CLICK_GUARD_TICKS = 1;
    /** Called when a click on the Builder's widget changes something the world click would act on, such as the reach: the click must not also break or place a block. */
    public static void guardClick(int button) {
        clickGuard = CLICK_GUARD_TICKS;
        if (button == 0) guardLeft = true;
        else if (button == 1) guardRight = true;
    }

    public static void open(boolean builder) {
        open(builder, false);
    }

    private static void open(boolean builder, boolean heldContext) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        ClientCompat.setScreen(mc, new EditorScreen(builder, heldContext));
        if (builder && ClientState.options.autoSwapToCreative && supported() && !mc.player.isCreative())
            send("gamemode_creative", null, null);
        else if (!builder && supported() && !mc.player.isSpectator()) send("gamemode_editor", null, null);
        if (supported()) send("status", null, null);
    }
    /** Whether the server runs the mod itself, so it can bend the game's own block placement. A Paper server reached over the bridge cannot. */
    public static boolean vanillaPlacement() {
        return supported() && ClientPlatform.canSend(Packets.Edit.TYPE);
    }

    private static String placementSynced = "";
    /**
     * Tells the server the capabilities it reads on its own, as soon as one changes, so a toggle takes effect at once
     * without the editor being closed. Placement then finds them there, and so does breaking.
     */
    private static void syncPlacement() {
        var o = ClientState.options;
        String key = o.symmetryX + "," + o.symmetryY + "," + o.symmetryZ + "," + o.symmetryRotations + ","
                + o.symmetryOrigin + "," + o.symmetryHalfX + o.symmetryHalfY + o.symmetryHalfZ + "," + o.replaceMode
                + o.replaceMaterial + o.forcePlace + o.noUpdates + o.fastPlace + o.reach + o.farReach + o.angelPlacement
                + o.preventInteractions + o.noClip + o.blockStep;
        if (key.equals(placementSynced)) return;
        placementSynced = key;
        send("capabilities", null, null);
    }
    /**
     * A click on the empty block four blocks ahead. The game treats air as replaceable, so it places into the clicked block itself,
     * which makes that block the place for the ghost and the placement alike.
     */
    static BlockHitResult angelHit(Minecraft mc) {
        Vec3 at = mc.player.getEyePosition().add(mc.player.getLookAngle().scale(4));
        return new BlockHitResult(
                at, net.minecraft.core.Direction.UP, net.minecraft.core.BlockPos.containing(at), false);
    }
    /** The longest step in blocks per tick this client may take, or infinity when the server does not mind. */
    public static double stepLimit() {
        return ClientHandshake.fastMovement() ? Double.POSITIVE_INFINITY : ClientHandshake.SAFE_STEP;
    }

    public static boolean supported() {
        return Minecraft.getInstance().getConnection() != null
                && (ClientPlatform.canSend(Packets.Edit.TYPE) || ClientPlatform.canSend(Packets.Bridge.TYPE));
    }
    /**
     * The previews of the player's AI sessions, each in a colour of its own, and named when the session has a label or there are several.
     */
    private static void drawAiSessions(Minecraft mc) {
        var sessions = ClientState.aiSessions;
        for (var view : sessions) {
            var info = view.info();
            if (view.id().equals(ClientState.highlightId)
                    && System.nanoTime() < ClientState.highlightUntil
                    && info.min() != null
                    && info.max() != null
                    && System.nanoTime() / 250_000_000L % 2
                            == 0) { // flashed for a few seconds when the player asks to see where it is
                Overlay.box(
                        new AABB(
                                info.min().x(),
                                info.min().y(),
                                info.min().z(),
                                info.max().x() + 1,
                                info.max().y() + 1,
                                info.max().z() + 1),
                        dev.craftium.core.AiSessions.shade(0xffc9a0ff, view.slot()),
                        3f,
                        0x30c9a0ff);
            }
            var ghost = view.ghost();
            if (ghost.total() == 0 || ClientState.aiHidden.contains(view.id())) continue;
            ghost.draw(new Point(0, 0, 0), true);
            String label = view.info().label();
            if (label.isEmpty() && sessions.size() < 2) continue;
            var at = ghost.labelAt();
            if (at != null)
                Overlay.text(
                        label.isEmpty() ? "AI preview" : label,
                        at,
                        dev.craftium.core.AiSessions.shade(0xffc9a0ff, view.slot()),
                        0xbb151c26,
                        .04f);
        }
    }

    /** Sends an AI action for one AI session (and, for a rename, the name). The session rides on this one request only. */
    public static void sendAi(String action, String session, String label) {
        sendAi(action, session, label, null, null);
    }
    /** As above, for a read of the world: the two corners of the area travel as the request's target and normal. */
    public static void sendAi(String action, String session, String label, Point from, Point to) {
        var o = ClientState.options;
        o.aiSession = session == null ? "" : session;
        o.aiLabel = label == null ? "" : label;
        try {
            send(action, from, to);
        } finally {
            o.aiSession = "";
            o.aiLabel = "";
        }
    }
    /**
     * Sends an AI action for the one session it can mean: the only session there is or, to apply or discard, the only one with a preview. With
     * several it could mean, the player is told to choose in Build sessions instead of one being picked for them.
     */
    public static void sendAiToOnly(String action) {
        var sessions = ClientState.aiSessions;
        ClientState.AiSessionView target = null;
        if (sessions.size() == 1) target = sessions.get(0);
        else if (action.equals("ai_apply") || action.equals("ai_cancel")) {
            int n = 0;
            for (var view : sessions)
                if (view.ghost().total() > 0) {
                    target = view;
                    n++;
                }
            if (n != 1) target = null;
        }
        if (target == null) {
            ClientState.notify(
                    sessions.isEmpty()
                            ? "No AI session yet"
                            : "Several AI sessions are open: choose one in Build sessions");
            return;
        }
        sendAi(action, target.id(), null);
    }

    public static void send(String action, Point target, Point normal) {
        if (!supported()) {
            ClientState.notify("Install Craftium on this server to edit worlds");
            return;
        }
        if (ClientHandshake.problem() != null) {
            ClientState.notify(ClientHandshake.problem());
            return;
        }
        var options = ClientState.options;
        boolean colours = action.equals("autoshade") && options.shadeAutomatic
                || action.equals("use")
                        && (options.script.contains("getBlockRGB") || options.script.contains("findClosestBlockToRGB"))
                || options.maskScript.contains("getBlockRGB")
                || options.maskScript.contains("findClosestBlockToRGB");
        options.scriptColours =
                colours ? new java.util.ArrayList<>(BlockColours.snapshot()) : new java.util.ArrayList<>();
        // A screen-space stroke names the blocks the ring covers, as the preview shows them. The Gradient Painter names
        // those of the ring swept along its line itself.
        var ring = action.equals("use") && target != null ? ScreenFootprint.active(options) : null;
        var mc = Minecraft.getInstance();
        if (!(action.equals("use") && options.tool == dev.craftium.core.Tool.GRADIENT_PAINTER))
            options.screenBlocks = ring == null || mc.level == null
                    ? ""
                    : dev.craftium.core.BlockList.encode(ScreenFootprint.covered(
                            mc.level,
                            options,
                            new net.minecraft.core.BlockPos(target.x(), target.y(), target.z()),
                            ring));
        ClientAssets.expect(action);
        if (action.equals("select_box")
                || action.equals("lasso_select")
                || action.equals("use") && ClientState.options.tool.selection()) {
            ClientState.selectionPending = true;
            ClientState.selectingSince = System.currentTimeMillis();
            ClientState.selectionSizeBefore = ClientState.status.selectionSize();
        }
        double scale = options.modifyTranslateScale;
        if (!ClientHandshake.serverHas(Handshake.MODIFY_EXPANSION))
            options.modifyTranslateScale =
                    1; // an older server would stretch the offset by it instead of widening the sweep
        try {
            String request = Packets.JSON.toJson(new Packets.Request(
                    action,
                    target,
                    normal,
                    ClientState.options,
                    action.equals("use")
                                    || action.equals("builder_break")
                                    || action.equals("builder_place")
                                    || action.equals("place_stroke")
                            ? ClientState.strokeId
                            : 0));
            if (ClientPlatform.canSend(Packets.Edit.TYPE)) ClientPlatform.send(new Packets.Edit(request));
            else
                for (byte[] frame : BridgeCodec.encode(Packets.JSON.toJson(new BridgeCodec.Message("edit", request))))
                    ClientPlatform.send(new Packets.Bridge(frame));
        } finally {
            options.scriptColours = new java.util.ArrayList<>();
            options.screenBlocks = "";
            options.modifyTranslateScale = scale;
        }
    }
    /** Opens the Materials window if it is closed; the game tests use it. */
    public static void showMaterials() {
        WorkspaceLayout.show("materials");
    }

    public static Point point(net.minecraft.core.BlockPos p) {
        return new Point(p.getX(), p.getY(), p.getZ());
    }

    public static Point normal(BlockHitResult hit) {
        var d = hit.getDirection();
        return new Point(d.getStepX(), d.getStepY(), d.getStepZ());
    }

    public static BlockHitResult raycast(double guiX, double guiY) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return null;
        var camera = ClientCompat.camera(mc);
        float nx = (float) (guiX / mc.getWindow().getGuiScaledWidth() * 2 - 1),
                ny = (float) (1 - guiY / mc.getWindow().getGuiScaledHeight() * 2);
        Vec3 direction = ClientCompat.ray(camera, nx, ny);
        Vec3 start = ClientCompat.cameraPosition(camera);
        BlockHitResult hit;
        SlabSplit.suppress(true); // the whole of a double slab is aimed at, not one half
        try {
            hit = mc.level.clip(new ClipContext(
                    start,
                    start.add(direction.scale(256)),
                    ClipContext.Block.OUTLINE,
                    ClientState.options.solidFluids
                                    || ClientState.options.selectLiquids
                                            && ClientState.options.tool == Tool.MAGIC_SELECT
                            ? ClipContext.Fluid.ANY
                            : ClipContext.Fluid.NONE,
                    mc.player));
        } finally {
            SlabSplit.suppress(false);
        }
        return hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }
    /** The transform handles: the builder's, or the editor's with the box corners and the point being dragged. Drawn each frame. */
    /** The saved selections that are not swapped in, each drawn like the selection (its style, width and fills) in its own colour, unless it is hidden with the eye. They only show while the editor is open. The one being looked at is the live selection and is drawn by the selection overlay, in its colour. */
    private static void drawSavedSelections() {
        var cone = viewCone();
        for (var saved : ClientState.savedSelections()) {
            boolean hovered = ClientState.hoverSaved != 0 && ClientState.savedUnder(saved, ClientState.hoverSaved)
                    || ClientState.hoverWorld
                            == saved.id(); // the one the pointer is on in the Hierarchy shows, with what is under it
            if (saved.active() || saved.size() == 0 || ClientState.savedHidden(saved.id()) && !hovered) continue;
            int colour = ClientState.savedColor(saved.id());
            var o = ClientState.options;
            var shape = ClientState.savedShape(saved.id());
            if (shape == null) continue; // its blocks have not arrived: nothing is drawn, never a box in their place
            if (!onScreen(cone, shape)) continue; // off the screen: drawing it costs as much as one in view
            // the same style, width and fills as the selection, in the entry's colour
            shape.drawPlain(
                    Vec3.ZERO,
                    colour,
                    (float) o.selectionWidth,
                    colour & 0xffffff | o.selectionFill & 0xff000000,
                    colour & 0xffffff | o.selectionInsideFill & 0xff000000,
                    true,
                    false);
        }
        // The blocks a BuildObject keeps out of the world because something solid was in the way are part of its
        // selection and are drawn as such: the same outline, whole where nothing is
        // in front of it and translucent behind blocks, so the whole shape can be followed even where it is buried.
        // They show with the BuildObject: while it is selected or hovered
        // (only its blocks in the world can be pointed at, never the buried ones), or while its eye is open.
        var o = ClientState.options;
        float lineWidth = (float) o.selectionWidth;
        boolean dragged =
                TransformGizmo
                        .draggingModel(); // the hidden blocks of what is selected are dragged with it, drawn below
        // where they
        // would land, not where they were
        if (dragged != hiddenWereDragged) {
            if (dragged) ClientState.requestHiddenBlocks();
            else ClientState.clearHiddenBlocks();
            hiddenWereDragged = dragged;
        } // the blocks themselves are asked for when a drag begins, and let go of when it ends
        for (var saved : ClientState.savedSelections()) {
            var xray = ClientState.xrayShape(saved.id());
            if (xray == null) continue;
            boolean selected = ClientState.savedSelected(saved);
            if (dragged && selected) continue;
            if (!selected && !ClientState.xrayShown(saved) && !ClientState.savedHovered(saved)) continue;
            if (!onScreen(cone, xray)) continue;
            int colour = ClientState.savedColor(saved.id());
            if (selected)
                xray.drawPlain(
                        Vec3.ZERO,
                        colour,
                        lineWidth,
                        o.selectionFill,
                        o.selectionInsideFill,
                        true,
                        false); // as the selection itself
            else
                xray.drawPlain(
                        Vec3.ZERO,
                        colour,
                        lineWidth,
                        colour & 0xffffff | o.selectionFill & 0xff000000,
                        colour & 0xffffff | o.selectionInsideFill & 0xff000000,
                        true,
                        false); // as a BuildObject that is not selected
        }
        if (dragged) {
            var ghost =
                    ClientState.hiddenGhost(); // client-side only: the selection itself holds just the blocks in the
            // world, so no
            // tool can reach what is under the hidden ones
            if (ghost != null) {
                // exactly as the selection's own destination preview is drawn (see SelectionOverlay#draw), so it is
                // depth-tested in the same way
                var looking = ClientState.activeSaved();
                int colour = looking != null ? ClientState.savedColor(looking.id()) : o.selectionColor;
                var landing = TransformGizmo.landingHidden(
                        ghost.points()); // a rotate or scale: the cells they land in, as for the selection
                if (landing != null) landing.drawLive(Vec3.ZERO, colour, lineWidth, o.selectionFill, true);
                else
                    ghost.shape()
                            .draw(
                                    Vec3.ZERO,
                                    TransformGizmo::shapeLine,
                                    colour,
                                    o.selectionFill,
                                    false,
                                    o.selectionStyle,
                                    TransformGizmo::eyeInShape);
                drawHiddenBlocks(landing != null);
            }
        }
    }

    private static boolean hiddenWereDragged;
    /**
     * What the camera can see this frame, to leave out the BuildObjects that are off the screen: every one with its eye open used to be drawn each frame wherever
     * it was, so the frame cost grew with all of them. Widened by a margin, so one at the edge is never dropped.
     */
    private static dev.craftium.core.ViewCone viewCone() {
        var mc = Minecraft.getInstance();
        var camera = ClientCompat.camera(mc);
        var eye = ClientCompat.cameraPosition(camera);
        var forward = camera.rotation().transform(new org.joml.Vector3f(0, 0, -1)); // as the game makes its own
        var window = mc.getWindow();
        double aspect = window.getHeight() == 0 ? 1 : (double) window.getWidth() / window.getHeight();
        return new dev.craftium.core.ViewCone(
                eye.x, eye.y, eye.z, forward.x, forward.y, forward.z, ClientCompat.fov(mc, camera), aspect, 10);
    }

    private static boolean onScreen(dev.craftium.core.ViewCone cone, OutlineShape shape) {
        var b = shape.bounds();
        return b == null || cone.sees(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
    }
    /**
     * The hidden blocks of what is selected as the blocks they are, where the drag would put them (the preview tint, like the blocks of the selection): a move shifts them by whole blocks,
     * a rotate or a scale puts each in the cell the transform lands it in. Only once the server has sent them, and only when it sent all of them for a rotate or a scale.
     */
    private static void drawHiddenBlocks(boolean resampled) {
        var tint = ClientState.options.previewTint;
        if (!resampled) {
            var by = TransformGizmo.moveDelta();
            if (by == null) return;
            for (var held : ClientState.hiddenBlocksSelected()) held.draw(by, false, false);
            return;
        }
        var from = TransformGizmo.landingHiddenCells();
        var states = ClientState.hiddenBlockStates();
        if (from == null || states == null) return;
        if (blocksFor != from || blocksStates != states) {
            var places = new java.util.ArrayList<net.minecraft.core.BlockPos>(from.size());
            var list = new java.util.ArrayList<net.minecraft.world.level.block.state.BlockState>(from.size());
            for (var e : from.entrySet()) {
                var state = states.get(e.getValue());
                if (state == null) continue;
                places.add(new net.minecraft.core.BlockPos(
                        e.getKey().x(), e.getKey().y(), e.getKey().z()));
                list.add(state);
            }
            blocksFor = from;
            blocksStates = states;
            landedPlaces = places;
            landedStates = list;
        }
        if (!landedStates.isEmpty())
            dev.craftium.client.compat.Overlay.cachedBlockStates(landedStates, landedPlaces, tint);
    }

    private static java.util.Map<dev.craftium.core.Point, dev.craftium.core.Point> blocksFor;
    private static java.util.Map<dev.craftium.core.Point, net.minecraft.world.level.block.state.BlockState>
            blocksStates;
    private static List<net.minecraft.core.BlockPos> landedPlaces = List.of();
    private static List<net.minecraft.world.level.block.state.BlockState> landedStates = List.of();
    /** Every ruler: its line (or circle), its length, and a knob at each end. The end being dragged shows where it will land, and the length with it. */
    private static void drawRulers(EditorScreen screen) {
        var o = ClientState.options;
        boolean editing = screen != null && !screen.toolActive(); // the rulers can be picked up when no tool is chosen
        int picked = editing ? screen.handleIndex() : -1;
        Vec3 live = editing ? TransformGizmo.liveNode() : null;
        int index = 0;
        for (var ruler : ClientState.rulers) {
            Vec3 start = centre(ruler.a), end = ruler.b == null ? null : centre(ruler.b);
            int first = index, second = index + 1;
            if (live != null
                    && (picked == first
                            || end != null
                                    && picked
                                            == second)) { // the knob under the gizmo follows the drag, settled onto the
                // block it will land on
                Vec3 landing = new Vec3(
                        Math.round(live.x - .5) + .5, Math.round(live.y - .5) + .5, Math.round(live.z - .5) + .5);
                if (picked == first) start = landing;
                else end = landing;
                // The block it will land on is outlined, as a single block of a selection is.
                Overlay.box(
                        new AABB(
                                landing.x - .5,
                                landing.y - .5,
                                landing.z - .5,
                                landing.x + .5,
                                landing.y + .5,
                                landing.z + .5),
                        o.rulerKnobSelectedColor,
                        2,
                        o.rulerKnobSelectedColor & 0xffffff | 0x33000000);
            }
            if (end != null
                    && live != null
                    && (picked == first
                            || picked
                                    == second)) { // while an end is being moved: the first block the ruler runs into is
                // marked with a white cube
                var hit = firstBlockOnRuler(start, end);
                if (hit != null)
                    Overlay.box(
                            new AABB(
                                    hit.getX() - .01,
                                    hit.getY() - .01,
                                    hit.getZ() - .01,
                                    hit.getX() + 1.01,
                                    hit.getY() + 1.01,
                                    hit.getZ() + 1.01),
                            0xffffffff,
                            2,
                            0x55ffffff);
            }
            if (end != null) {
                double length = start.distanceTo(end);
                double thickness = ruler == ClientState.selectedRuler() ? RULER_LINE_HALF * 1.6 : RULER_LINE_HALF;
                bar(start, end, thickness, lineColor(o, start, end));
                if (ruler.mode == Options.RulerMode.CIRCLE) {
                    for (int j = 0; j < 96; j++) {
                        double x = j * Math.PI / 48, y = (j + 1) * Math.PI / 48;
                        bar(
                                start.add(Math.cos(x) * length, 0, Math.sin(x) * length),
                                start.add(Math.cos(y) * length, 0, Math.sin(y) * length),
                                RULER_LINE_HALF * .75,
                                o.rulerLineColor);
                    }
                }
                // The length sits on the middle of the line, as big as the setting says. The game hangs text below the
                // point it is given, so the point
                // is raised by half the height of a line of text (nine pixels) to leave the text itself centred on the
                // line.
                float scale =
                        .05f * (float) Math.clamp(o.rulerLabelSize, Options.RULER_LABEL_MIN, Options.RULER_LABEL_MAX);
                Overlay.text(
                        Ruler.showSpan(
                                (int) Math.round(Math.abs(end.x - start.x)) + 1,
                                (int) Math.round(Math.abs(end.y - start.y)) + 1,
                                (int) Math.round(Math.abs(end.z - start.z)) + 1),
                        start.add(end).scale(.5).add(cameraUp().scale(4.5 * scale)),
                        o.rulerTextColor,
                        o.rulerTextBackground,
                        scale);
            }
            knob(start, picked == first ? o.rulerKnobSelectedColor : o.rulerKnobColor, picked == first);
            if (end != null)
                knob(end, picked == second ? o.rulerKnobSelectedColor : o.rulerKnobColor, picked == second);
            index += end == null ? 1 : 2;
        }
    }
    /**
     * The first block along the ruler, walking from its start towards its end, that is not air. The block the walk begins in is skipped,
     * since a ruler's ends sit on blocks. Null if the ruler runs through nothing.
     */
    private static net.minecraft.core.BlockPos firstBlockOnRuler(Vec3 start, Vec3 end) {
        var level = Minecraft.getInstance().level;
        if (level == null) return null;
        Vec3 along = end.subtract(start);
        double length = along.length();
        if (length < 1e-6) return null;
        var origin = net.minecraft.core.BlockPos.containing(start);
        for (double d = .05; d <= length; d += .05) {
            var pos = net.minecraft.core.BlockPos.containing(start.add(along.scale(d / length)));
            if (!pos.equals(origin) && !level.getBlockState(pos).isAir()) return pos;
        }
        return null;
    }
    /** The ruler is made of real size: its line is this thick and its knobs this big in blocks, so they grow and shrink with distance like the blocks around them. */
    private static final double RULER_LINE_HALF = .04, RULER_KNOB_HALF = .07, RULER_KNOB_SELECTED_HALF = .09;
    /** A knob: a small solid cube. */
    private static void knob(Vec3 at, int color, boolean selected) {
        double h = selected ? RULER_KNOB_SELECTED_HALF : RULER_KNOB_HALF;
        Overlay.box(
                new AABB(at.x - h, at.y - h, at.z - h, at.x + h, at.y + h, at.z + h),
                color & 0xffffff,
                1,
                color); // no outline of its own: an outline is a fixed number of pixels wide
    }
    /** A line of real thickness from {@code a} to {@code b}: a square bar, drawn as four faces, each facing both ways. */
    private static void bar(Vec3 a, Vec3 b, double half, int color) {
        Vec3 along = b.subtract(a);
        double length = along.length();
        if (length < 1e-6) return;
        along = along.scale(1 / length);
        Vec3 up = Math.abs(along.y) < .9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 u = along.cross(up).normalize().scale(half),
                v = along.cross(u).normalize().scale(half);
        Vec3[] from = {
            a.add(u).add(v),
            a.subtract(u).add(v),
            a.subtract(u).subtract(v),
            a.add(u).subtract(v)
        };
        Vec3[] to = {
            b.add(u).add(v),
            b.subtract(u).add(v),
            b.subtract(u).subtract(v),
            b.add(u).subtract(v)
        };
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            Overlay.face(from[i], from[j], to[j], to[i], color);
            Overlay.face(to[i], to[j], from[j], from[i], color);
        }
    }
    /** A line that runs along one world axis takes that axis's colour; any other line takes the ruler's own. */
    private static int lineColor(Options o, Vec3 a, Vec3 b) {
        boolean x = Math.abs(b.x - a.x) > 1e-6, y = Math.abs(b.y - a.y) > 1e-6, z = Math.abs(b.z - a.z) > 1e-6;
        if (x && !y && !z) return o.rulerAxisXColor;
        if (y && !x && !z) return o.rulerAxisYColor;
        if (z && !x && !y) return o.rulerAxisZColor;
        return o.rulerLineColor;
    }
    /** Which way is up on the screen, as a direction in the world: the way the camera's own up is, so it holds when the view is tilted. */
    private static Vec3 cameraUp() {
        var camera = ClientCompat.camera(Minecraft.getInstance());
        Vec3 forward = ClientCompat.ray(camera, 0, 0).normalize(),
                above = ClientCompat.ray(camera, 0, .3f).normalize();
        Vec3 up = above.subtract(forward.scale(above.dot(forward)));
        return up.lengthSqr() < 1e-9 ? new Vec3(0, 1, 0) : up.normalize();
    }

    private static Vec3 centre(Point p) {
        return new Vec3(p.x() + .5, p.y() + .5, p.z() + .5);
    }

    private static void handles(EditorScreen screen) {
        if (screen == null) {
            var anchor = BuilderMode.gizmoAnchor();
            if (anchor != null) TransformGizmo.display(anchor, BuilderMode.gizmoAxes());
            return;
        }
        Interactions.of(ClientState.options.tool).drawHandles(screen.context());
        TransformGizmo.draw(screen);
        Point handle = screen.handlePoint();
        if (handle != null && ClientState.options.tool != Tool.BOX_SELECT) {
            Vec3 anchor = TransformGizmo.nodeAnchor(handle, screen.handleIndex());
            int[] colors = {0xffff7777, 0xff8bef9a, 0xff78b9ff};
            for (int axis = 0; axis < 3; axis++)
                Overlay.line(
                        anchor,
                        anchor.add(axis == 0 ? 3 : 0, axis == 1 ? 3 : 0, axis == 2 ? 3 : 0),
                        colors[axis],
                        screen.handleAxis() == axis ? 4 : 2);
        }
    }
    /** Whether the waiting edit is drawn with an outline round the blocks it places: always for the Shape tool, and for the Paint, Sculpt and Terrain tools unless the player turned block preview outlines off. */
    static boolean outlinesBlocks(dev.craftium.core.Options o) {
        if (o.tool == Tool.SHAPE) return true;
        return o.blockPreviewOutline
                && (o.tool.group.equals("Paint") || o.tool.group.equals("Sculpt") || o.tool.group.equals("Terrain"));
    }

    /** What the world shows for the editor this tick; package-private so the overlay test can record it. */
    static void preview(Minecraft mc) {
        var screen = ClientCompat.screen(mc) instanceof EditorScreen editor
                ? editor
                : ClientCompat.screen(mc) instanceof StudioScreen studio ? studio.editor() : null;
        var hit = screen == null ? null : screen.target();
        try (var collector = Overlay.begin(mc)) {
            WorldDiagnostics.draw(mc);
            BuilderMode.draw();
            AngelGhost.draw(mc);
            ReplaceGhost.draw(mc);
            HistoryPulse.draw();
            if (screen != null && screen.bucketDragging()) MagicPreview.drawBucket(mc, screen.bucketTarget());
            else {
                MagicPreview.draw(mc, hit);
                ClickPreview.draw(mc, screen != null && screen.toolActive() ? hit : null);
            }
            // The painters replace every block they touch by design, so tinting those red would only hide the paint.
            var tool = ClientState.options.tool;
            ClientState.pending.tintReplaced = tool.spec().buildsOnRelease() && tool != Tool.PAINTER;
            // The Terrain tools that cut the ground away (Elevation lowering, Flatten and Slope cutting, an inverted
            // Rock
            // carving) show those blocks in the same red; what they only raise or swap is shown as the ghost it
            // becomes.
            ClientState.pending.redRemoved =
                    tool == Tool.ELEVATION || tool == Tool.FLATTEN || tool == Tool.SLOPE || tool == Tool.ROCK;
            ClientState.pending.draw(
                    new Point(0, 0, 0),
                    true,
                    outlinesBlocks(ClientState.options)); // the waiting edit: its blocks only, but with the outline for
            // the Shape tool and the Paint, Sculpt and Terrain tools
            ClientState.pluginPending.draw(new Point(0, 0, 0), true);
            drawAiSessions(mc);
            // The AI previews other players are holding, in their own colour and with the owner's name, as far away as
            // they are worth drawing.
            if (ClientState.options.showSharedAiPreviews && mc.player != null)
                for (var other : ClientState.sharedAi)
                    if (other.ghost().within(mc.player.getX(), mc.player.getY(), mc.player.getZ(), SHARED_RANGE)) {
                        other.ghost().draw(new Point(0, 0, 0), true);
                        var at = other.ghost().labelAt();
                        if (at != null) Overlay.text(other.owner() + "'s AI preview", at, 0xff9ff0e4, 0xbb151c26, .04f);
                    }
            if (ClientState.options.showMarkerGizmos || ClientState.options.showDisplayGizmos) {
                int count = 0;
                for (var entity : mc.level.entitiesForRendering()) {
                    boolean show =
                            entity instanceof net.minecraft.world.entity.Marker && ClientState.options.showMarkerGizmos
                                    || entity instanceof net.minecraft.world.entity.Display
                                            && ClientState.options.showDisplayGizmos;
                    if (!show || entity.distanceToSqr(mc.player) > 128 * 128 || ++count > 256) continue;
                    Vec3 at = entity.position();
                    int color = entity.getUUID().toString().equals(ClientState.options.entityUuid)
                            ? 0xffffd66d
                            : 0xffe6edf7;
                    Overlay.point(at, color, 6);
                    Overlay.box(new AABB(at.add(-.08, -.08, -.08), at.add(.08, .08, .08)), color, 1, 0);
                }
            }
            if (ClientState.options.showAnnotations && ClientState.status.annotations() != null)
                for (var note : ClientState.status.annotations()) {
                    Point a = note.from(), b = note.to();
                    Vec3 start = new Vec3(a.x() + .5, a.y() + .5, a.z() + .5),
                            end = new Vec3(b.x() + .5, b.y() + .5, b.z() + .5);
                    if (note.mode().equals("IMAGE")) {
                        AnnotationImages.draw(note);
                        continue;
                    }
                    if (note.mode().equals("DRAW")
                            && note.points() != null
                            && note.points().size() > 1) {
                        for (int i = 1; i < note.points().size(); i++) {
                            Point a0 = note.points().get(i - 1),
                                    b0 = note.points().get(i);
                            Overlay.line(
                                    new Vec3(a0.x() + .5, a0.y() + .5, a0.z() + .5),
                                    new Vec3(b0.x() + .5, b0.y() + .5, b0.z() + .5),
                                    note.color(),
                                    note.width());
                        }
                        continue;
                    }
                    if (note.mode().equals("TEXT"))
                        Overlay.text(
                                note.text(),
                                new net.minecraft.core.BlockPos(a.x(), a.y(), a.z()),
                                note.color(),
                                0x88151c26,
                                .025f);
                    else if (note.mode().equals("BOX"))
                        Overlay.box(new AABB(start, end).inflate(.02), note.color(), note.width(), 0);
                    else Overlay.line(start, end, note.color(), note.width());
                }
            drawRulers(screen);
            if (screen != null) drawSavedSelections();
            // The handles follow the camera and the pointer, so they are drawn every frame and not with the tick's
            // batch.
            Overlay.frame(() -> handles(screen));
            if (screen == null) return;
            // The Gradient Painter's start and end are a list of their own; the line tools draw their control points
            var nodes = ClientState.options.tool == dev.craftium.core.Tool.GRADIENT_PAINTER
                    ? ClientState.options.gradientAnchors
                    : ClientState.options.nodes;
            for (int i = 0; i < nodes.size(); i++) {
                Point n = nodes.get(i);
                Vec3 at = new Vec3(n.x() + .5, n.y() + .5, n.z() + .5);
                Overlay.point(at, 0xffe6cf8b, 5);
                if (i > 0) {
                    Point before = nodes.get(i - 1);
                    Overlay.line(new Vec3(before.x() + .5, before.y() + .5, before.z() + .5), at, 0xff8ac9fc, 2);
                }
            }
            var s = ClientState.status;
            if (screen.showSelection()) SelectionOverlay.draw(TransformGizmo.selectionPreview());
            PlacementPreview.draw();
            ShapeObject.draw(mc);
            // What the chosen tool shows for the block under the cursor: its preview, or the outline of its brush.
            Interactions.of(ClientState.options.tool).drawWorld(screen.context(), mc, hit);
        }
    }
}
