package com.allay.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenBookPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** The mod in a real Minecraft server, with a player whose packets are caught and a stand-in for the agent service. */
@GameTestHolder(AllayMod.ID)
@PrefixGameTestTemplate(false)
public class AllayModTest {

    @GameTest(template = "empty", timeoutTicks = 100_000)      // the test server ticks as fast as it can: this is seconds, not minutes
    public static void aQuestionCarriesThePlayersItemsAndTheAnswerAndTheBookComeBack(GameTestHelper test) throws Exception {
        List<JsonObject> asked = new CopyOnWriteArrayList<>();
        HttpServer agent = agent(asked);
        AllayMod.AGENT_URL.set("http://127.0.0.1:" + agent.getAddress().getPort());
        AllayMod.SHARED_SECRET.set("s3cret");
        NeoForge.EVENT_BUS.post(new ServerStartingEvent(test.getLevel().getServer()));      // read the config again, as a start does

        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        ServerPlayer player = join(test, connection);
        player.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 2));
        player.getInventory().offhand.set(0, new ItemStack(Items.IRON_INGOT, 1));
        List<Object> sent = new ArrayList<>();
        command(player, "allay what am I missing?");

        test.startSequence().thenWaitUntil(() -> {
            read(channel, sent);
            test.assertTrue(chat(sent).contains("Two sticks.\nThree iron ingots."), "no answer yet, the chat is " + chat(sent));
        }).thenExecute(() -> {
            test.assertTrue(chat(sent).contains("Allay: thinking..."), "the question is acknowledged");
            JsonObject request = asked.getFirst();
            JsonObject state = request.getAsJsonObject("state");
            test.assertValueEqual(request.get("question").getAsString(), "what am I missing?", "question");
            test.assertValueEqual(request.get("playerUuid").getAsString(), player.getStringUUID(), "player");
            test.assertValueEqual(state.get("dimension").getAsString(), "minecraft:overworld", "dimension");
            test.assertTrue(state.get("biome").getAsString().startsWith("minecraft:"), "the biome is an id");
            test.assertValueEqual(state.get("holding").getAsString(), "minecraft:iron_ingot", "holding");
            test.assertValueEqual(state.get("inventory").toString(), "[{\"id\":\"minecraft:iron_ingot\",\"count\":3}]", "inventory");
            sent.clear();
            command(player, "allay-explain");
        }).thenWaitUntil(() -> {
            read(channel, sent);
            test.assertTrue(sent.stream().anyMatch(ClientboundOpenBookPacket.class::isInstance), "no book yet");
        }).thenExecute(() -> {
            List<Object> packets = sent.stream()
                    .filter(p -> p instanceof ClientboundOpenBookPacket || p instanceof ClientboundContainerSetSlotPacket).toList();
            int open = packets.indexOf(packets.stream().filter(ClientboundOpenBookPacket.class::isInstance).findFirst().orElseThrow());
            var shown = (ClientboundContainerSetSlotPacket) packets.get(open - 1);
            var restored = (ClientboundContainerSetSlotPacket) packets.get(open + 1);
            var page = shown.getItem().get(DataComponents.WRITTEN_BOOK_CONTENT).getPages(false).getFirst();
            test.assertValueEqual(page.getString(), "wiki", "page");
            test.assertValueEqual(page.getSiblings().getFirst().getStyle().getClickEvent().getValue(), "https://minecraft.wiki/", "link");
            test.assertTrue(ItemStack.matches(new ItemStack(Items.IRON_INGOT, 2), restored.getItem()), "the hand shows what it really holds again");
            test.assertValueEqual(restored.getSlot(), shown.getSlot(), "slot");
            agent.stop(0);
            test.getLevel().getServer().getPlayerList().remove(player);
        }).thenSucceed();
    }

    /** Answers like the agent service, and keeps what it was asked. */
    private static HttpServer agent(List<JsonObject> asked) throws IOException {
        HttpServer agent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        agent.createContext("/", exchange -> {
            asked.add(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes())).getAsJsonObject());
            boolean right = "s3cret".equals(exchange.getRequestHeaders().getFirst("X-Agent-Secret"));
            byte[] reply = (exchange.getRequestURI().getPath().equals("/ask") ? "{\"answer\": \"Two sticks.\\nThree iron ingots.\"}"
                    : "{\"title\": \"Allay notes\", \"author\": \"Allay\", \"pages\": [{\"lines\": [{\"text\": \"wiki\", \"url\": \"https://minecraft.wiki/\"}]}]}")
                    .getBytes();
            exchange.sendResponseHeaders(right ? 200 : 401, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        agent.start();
        return agent;
    }

    private static ServerPlayer join(GameTestHelper test, Connection connection) {
        var server = test.getLevel().getServer();
        GameProfile profile = new GameProfile(UUID.randomUUID(), "Tester");
        ServerPlayer player = new ServerPlayer(server, test.getLevel(), profile, ClientInformation.createDefault());
        server.getPlayerList().placeNewPlayer(connection, player, CommonListenerCookie.createInitial(profile, false));
        return player;
    }

    private static void command(ServerPlayer player, String command) {
        player.getServer().getCommands().performPrefixedCommand(player.createCommandSourceStack(), command);
    }

    private static void read(EmbeddedChannel channel, List<Object> sent) {
        channel.runPendingTasks();
        for (Object packet = channel.readOutbound(); packet != null; packet = channel.readOutbound()) {
            if (packet instanceof ClientboundBundlePacket bundle) {
                bundle.subPackets().forEach(sent::add);
            } else {
                sent.add(packet);
            }
        }
    }

    private static List<String> chat(List<Object> sent) {
        return sent.stream().filter(ClientboundSystemChatPacket.class::isInstance)
                .map(p -> ((ClientboundSystemChatPacket) p).content().getString()).toList();
    }
}
