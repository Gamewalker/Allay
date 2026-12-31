package com.allay.plugin;

import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenBookPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Allay for NeoForge: what {@code AllayPlugin} is for Paper. It sends /allay questions, with a snapshot of the asking player, to the local
 * agent service and shows the reply. The snapshot is read on the server thread, where commands run; the HTTP call runs off it. Everything is
 * on the server side, so players need no mod to join, and in a single-player world the game's own server runs it.
 */
@Mod(AllayMod.ID)
public final class AllayMod {

    static final String ID = "allay";
    private static final Logger LOG = LogUtils.getLogger();

    /** Stands in for the server console, which has no UUID. */
    private static final UUID CONSOLE_ID = new UUID(0L, 0L);

    // config/allay-common.toml (scripts/install writes it). Never sent to clients, so the secret stays on the server.
    private static final ModConfigSpec.Builder CONFIG = new ModConfigSpec.Builder();
    static final ModConfigSpec.ConfigValue<String> AGENT_URL = CONFIG
            .comment("Base URL of the agent service (scripts/start-agent). Plain HTTP, this machine only.")
            .define("agent-url", "http://127.0.0.1:8765");
    static final ModConfigSpec.ConfigValue<String> SHARED_SECRET = CONFIG
            .comment("Must match ALLAY_SECRET (the file .agent-secret in the project).")
            .define("shared-secret", "");
    private static final ModConfigSpec.IntValue TIMEOUT_SECONDS = CONFIG
            .comment("How long to wait for the agent. A local model on a CPU needs 10 to 40 seconds; allow more for the first question.")
            .defineInRange("timeout-seconds", 120, 1, 3600);
    private static final ModConfigSpec.BooleanValue START_ENABLED = CONFIG
            .comment("Start the agent together with the server (or the single-player world) and stop it with it. An agent that already",
                    "answers is used and left alone. Its output goes to logs/allay-agent.log.")
            .define("agent-start.enabled", false);
    private static final ModConfigSpec.ConfigValue<List<? extends String>> START_COMMAND = CONFIG
            .comment("For example [\"/home/me/allay/.venv/bin/python\", \"-m\", \"agent.service\"]")
            .defineListAllowEmpty("agent-start.command", List.of(), () -> "", o -> o instanceof String);
    private static final ModConfigSpec.ConfigValue<String> START_DIR = CONFIG
            .comment("The Allay folder: the agent reads its .env and data/ from there.")
            .define("agent-start.working-dir", "");

    private final AskGuard guard = new AskGuard();
    private AgentClient agent;
    private AgentLauncher launcher;
    private boolean configured;

    public AllayMod(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, CONFIG.build());
        NeoForge.EVENT_BUS.addListener(this::onServerStarting);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
    }

    private void onServerStarting(ServerStartingEvent event) {
        String secret = SHARED_SECRET.get();
        configured = !secret.isBlank();
        if (!configured) {
            LOG.warn("shared-secret is not set in config/allay-common.toml; /allay will not work until it is (scripts/install writes it).");
        }
        agent = new AgentClient(AGENT_URL.get(), secret, Duration.ofSeconds(TIMEOUT_SECONDS.get()));
        LOG.info("Allay enabled (agent: {})", AGENT_URL.get());
        launcher = null;
        if (configured && START_ENABLED.get()) {
            if (START_DIR.get().isBlank() || START_COMMAND.get().isEmpty()) {
                LOG.warn("agent-start is enabled but its command or working-dir is not set; start the agent yourself (scripts/start-agent).");
            } else {
                AgentLauncher starting = new AgentLauncher(List.copyOf(START_COMMAND.get()), Path.of(START_DIR.get()), logFile(), secret, agent);
                launcher = starting;
                Thread.ofVirtual().name("allay-agent-start").start(() -> startAgent(starting));
            }
        }
    }

    private void onServerStopping(ServerStoppingEvent event) {
        if (launcher != null) {
            launcher.stop();   // only an agent this mod started; one started by hand is left running
        }
    }

    private static Path logFile() {
        return FMLPaths.GAMEDIR.get().resolve("logs").resolve("allay-agent.log");
    }

    /** Off the server thread: start the agent if none is running, and say when it is ready (a model can take a while to load). */
    private static void startAgent(AgentLauncher launcher) {
        try {
            if (!launcher.startIfNeeded()) {
                LOG.info("An agent is already running; using it.");
                return;
            }
            LOG.info("Starting the agent (its log: {})", logFile());
            if (launcher.awaitReady(Duration.ofSeconds(120))) {
                LOG.info("The agent is ready.");
            } else {
                LOG.warn("The agent did not become ready. See {}; /allay will not answer until it does.", logFile());
            }
        } catch (IOException e) {
            LOG.warn("Could not start the agent: {} (start it yourself with scripts/start-agent)", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("allay")
                .executes(c -> ask(c.getSource(), ""))
                .then(Commands.argument("question", StringArgumentType.greedyString())
                        .executes(c -> ask(c.getSource(), StringArgumentType.getString(c, "question").trim()))));
        event.getDispatcher().register(Commands.literal("allay-explain").executes(c -> explain(c.getSource())));
    }

    private int ask(CommandSourceStack source, String question) {
        ServerPlayer player = source.getPlayer();
        UUID id = player != null ? player.getUUID() : CONSOLE_ID;
        switch (guard.begin(id, question, configured)) {
            case USAGE -> {
                return refuse(source, "Usage: /allay <question>", ChatFormatting.YELLOW);
            }
            case TOO_LONG -> {
                return refuse(source, "That question is too long (max " + AskGuard.MAX_QUESTION_LENGTH + " characters).", ChatFormatting.RED);
            }
            case NOT_CONFIGURED -> {
                return refuse(source, "Allay is not configured yet. Ask an admin.", ChatFormatting.RED);
            }
            case BUSY -> {
                return refuse(source, "Still thinking about your last question...", ChatFormatting.YELLOW);
            }
            case ACCEPTED -> {
                // continue below
            }
        }

        // On the server thread, now: this is what the player holds at the moment they ask.
        JsonObject state = player == null ? null : snapshot(player).toJson();
        MinecraftServer server = source.getServer();

        source.sendSystemMessage(Component.literal("Allay: thinking...").withStyle(ChatFormatting.GRAY));
        Thread.ofVirtual().name("allay-ask").start(() -> {
            Component reply;
            try {
                reply = format(agent.ask(id.toString(), question, state));
            } catch (Exception e) {
                reply = unavailable(e);
            } finally {
                guard.finish(id);
            }
            Component message = reply;
            // Reply on the server thread; the player may have logged out in the meantime.
            server.execute(() -> {
                if (player == null) {
                    source.sendSystemMessage(message);
                    return;
                }
                ServerPlayer target = server.getPlayerList().getPlayer(id);
                if (target != null) {
                    target.sendSystemMessage(message);
                }
            });
        });
        return 1;
    }

    /** /allay-explain: asks the service for the player's book (their last answers and the sources behind them) and opens it. */
    private int explain(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return refuse(source, "Only a player can open the notes book.", ChatFormatting.RED);
        }
        if (!configured) {
            return refuse(source, "Allay is not configured yet. Ask an admin.", ChatFormatting.RED);
        }
        UUID id = player.getUUID();
        MinecraftServer server = source.getServer();
        Thread.ofVirtual().name("allay-explain").start(() -> {
            ExplainBook book = null;
            Component failure = null;
            try {
                book = agent.explain(id.toString());
            } catch (Exception e) {
                failure = unavailable(e);
            }
            ExplainBook result = book;
            Component message = failure;
            server.execute(() -> {
                ServerPlayer target = server.getPlayerList().getPlayer(id);
                if (target == null) {
                    return;
                }
                if (message != null) {
                    target.sendSystemMessage(message);
                } else if (result.isEmpty()) {
                    target.sendSystemMessage(Component.literal("Nothing to show yet. Ask something with /allay <question> first.")
                            .withStyle(ChatFormatting.YELLOW));
                } else {
                    open(target, book(result));
                }
            });
        });
        return 1;
    }

    private static int refuse(CommandSourceStack source, String why, ChatFormatting colour) {
        source.sendSystemMessage(Component.literal(why).withStyle(colour));
        return 0;
    }

    private static Component unavailable(Exception e) {
        LOG.warn("Request to the agent service failed: {}", e.toString());
        return Component.literal("Allay is not available right now. Try again later.").withStyle(ChatFormatting.RED);
    }

    /** Reads the player. Server thread only. */
    static PlayerSnapshot snapshot(ServerPlayer player) {
        PlayerSnapshot snap = new PlayerSnapshot(player.getGameProfile().getName())
                .where(player.level().dimension().location().toString(),
                        player.level().getBiome(player.blockPosition()).unwrapKey().map(key -> key.location().toString()).orElse(null),
                        player.getX(), player.getY(), player.getZ())
                .vitals(player.getHealth(), player.getFoodData().getFoodLevel())
                .holding(itemId(player.getMainHandItem()));
        // main inventory, armor and off hand
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            snap.item(itemId(stack), stack.getCount());
        }
        return snap;
    }

    private static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    /** The answer as gold chat text, one line per line of text. */
    private static Component format(String answer) {
        return Component.literal(String.join("\n", Replies.lines(answer))).withStyle(ChatFormatting.GOLD);
    }

    /** The book as an item: a link line opens its address, a jump line changes page. */
    static ItemStack book(ExplainBook data) {
        List<Filterable<Component>> pages = data.pages().stream().map(page -> Filterable.passThrough(page(page))).toList();
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        book.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(Filterable.passThrough(data.title()), data.author(), 0, pages, true));
        return book;
    }

    private static Component page(List<ExplainBook.Line> lines) {
        MutableComponent page = Component.empty();
        for (int i = 0; i < lines.size(); i++) {
            page.append(line(lines.get(i)));
            if (i < lines.size() - 1) {
                page.append("\n");
            }
        }
        return page;
    }

    private static Component line(ExplainBook.Line line) {
        MutableComponent text = Component.literal(line.text());
        if (line.url() != null) {
            return text.withStyle(style -> style.withColor(ChatFormatting.BLUE).withUnderlined(true)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, line.url())));
        }
        if (line.jumpTo() != null) {
            return text.withStyle(style -> style.withColor(ChatFormatting.DARK_AQUA)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.CHANGE_PAGE, line.jumpTo().toString())));
        }
        return text;
    }

    /**
     * Opens a book without giving it to the player. The client can only open the book in its hand, so it is told, in this order, that the
     * selected slot holds the book, to open it, and what the slot really holds. The server's inventory is never changed.
     */
    private static void open(ServerPlayer player, ItemStack book) {
        int slot = 36 + player.getInventory().selected;      // the hotbar's slots in the player's own inventory menu
        int state = player.inventoryMenu.getStateId();
        player.connection.send(new ClientboundContainerSetSlotPacket(0, state, slot, book));
        player.connection.send(new ClientboundOpenBookPacket(InteractionHand.MAIN_HAND));
        player.connection.send(new ClientboundContainerSetSlotPacket(0, state, slot, player.getMainHandItem().copy()));
    }
}
