package com.skystormer.bobbyserverside

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

object BobbyServerSide : ClientModInitializer {

    private fun has(vararg ids: String) = ids.any(FabricLoader.getInstance()::isModLoaded)

    /** True if the server's mod is also installed on the client. Then it asks for the chunks and shares them with me ([OtherMod]). */
    val otherMod by lazy { has("lss", "vss", "voxy-server-side") }
    private val mapMod by lazy { has("xaeroworldmap", "journeymap") }

    private var welcome: Protocol.Welcome? = null
    private var flags = 0
    private var greetedAt = 0L
    private var told = false
    private var greetingOwed = false

    var land: Land? = null
        private set
    private var landProblem: String? = null
    private var otherModProblem: String? = null

    override fun onInitializeClient() {
        Commands.register()
        if (!has("bobby")) {
            Log.warn("Bobby is not installed, so there is nothing to do")
            return
        }
        if (!otherMod) listen()
        else try {
            OtherMod.listen()
        } catch (e: LinkageError) {
            otherModProblem = "This version of Voxy Server Side cannot hand its chunks on"
            Log.warn("{}: {}", otherModProblem, e.toString())
        }
        ClientPlayConnectionEvents.JOIN.register { _, _, client -> client.execute(::greet) }
        ClientPlayConnectionEvents.DISCONNECT.register { _, client -> client.execute(::left) }
        // These only fire for real chunks. Bobby adds its own chunks in a different way.
        ClientChunkEvents.CHUNK_LOAD.register { level, chunk -> landOf(level)?.loadedReal(chunk.pos.x(), chunk.pos.z()) }
        ClientChunkEvents.CHUNK_UNLOAD.register { level, chunk -> landOf(level)?.unloadedReal(chunk.pos.x(), chunk.pos.z()) }
        ClientTickEvents.END_CLIENT_TICK.register(::tick)
        if (System.getProperty("bobbyserverside.test") != null) runCatching { Class.forName("com.skystormer.bobbyserverside.TestDriver").getMethod("start").invoke(null) }
    }

    private fun listen() {
        PayloadTypeRegistry.serverboundPlay().run {
            register(Protocol.GameVersion.TYPE, Protocol.GameVersion.CODEC)
            register(Protocol.Hello.TYPE, Protocol.Hello.CODEC)
            register(Protocol.Ask.TYPE, Protocol.Ask.CODEC)
        }
        PayloadTypeRegistry.clientboundPlay().run {
            register(Protocol.Welcome.TYPE, Protocol.Welcome.CODEC)
            register(Protocol.Chunk.TYPE, Protocol.Chunk.CODEC)
            register(Protocol.Answers.TYPE, Protocol.Answers.CODEC)
            register(Protocol.Changed.TYPE, Protocol.Changed.CODEC)
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Welcome.TYPE) { it, _ ->
            // After a plugin reload, the server sends this to ask for a new hello.
            // Answer at most once a minute.
            greetingOwed = it.version != Protocol.VERSION && (greetingOwed || welcome?.version == Protocol.VERSION)
            if (it.flags >= 0) flags = it.flags
            welcome = it
            Log.info("The server answered: version {}, {}, {} chunks, flags {}", it.version, if (it.enabled) "on" else "off", it.distance, flags)
            if (!told && problem() == null) {
                told = true
                say("This server sends land. Saving up to ${distance()} chunks around you into Bobby.")
            }
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Chunk.TYPE) { it, _ -> land?.receive(it) }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Answers.TYPE) { it, _ ->
            land?.run { it.chunks.forEach(wanted::answered) }
        }
        ClientPlayNetworking.registerGlobalReceiver(Protocol.Changed.TYPE) { it, _ ->
            land?.run { it.chunks.forEach(wanted::changed) }
        }
    }

    private fun greet() {
        left()
        sendGreeting()
    }

    private fun sendGreeting() {
        greetingOwed = false
        greetedAt = System.currentTimeMillis()
        if (otherMod || !ClientPlayNetworking.canSend(Protocol.Hello.TYPE)) return
        if (ClientPlayNetworking.canSend(Protocol.GameVersion.TYPE)) {
            ClientPlayNetworking.send(Protocol.GameVersion(SharedConstants.getCurrentVersion().dataVersion().version()))
        }
        ClientPlayNetworking.send(Protocol.Hello(Protocol.VERSION, Protocol.CAPABILITIES))
    }

    private fun left() {
        welcome = null
        flags = 0
        told = false
        closeLand()
    }

    private fun closeLand() {
        land?.close()
        land = null
        landProblem = null
    }

    /** Turning it off works right away: anything I asked for is cancelled. */
    fun switch(on: Boolean) {
        Settings.current.enabled = on
        Settings.current.save()
        if (!on && !otherMod && welcome?.enabled == true) land?.let { ClientPlayNetworking.send(it.withdraw()) }
    }

    private fun landOf(level: net.minecraft.client.multiplayer.ClientLevel): Land? {
        land?.let { if (it.level === level) return it }
        land?.close()
        // Start at the first chunk, so I know which chunks are real from the beginning.
        val made = Land.of(level)
        land = made.getOrNull()
        landProblem = made.exceptionOrNull()?.message
        return land
    }

    private fun tick(client: Minecraft) {
        // Do this even if I missed the leave event, or the old world would stay in memory.
        val level = client.level ?: return closeLand()
        if (landProblem != null) return
        val land = landOf(level) ?: return
        val problem = problem()
        MemoryGuard.tickGame(say = problem == null)
        if (greetingOwed && System.currentTimeMillis() - greetedAt > GREET_EVERY_MS) sendGreeting()
        land.show()
        land.forgetFar(distance(), welcome?.distance?.takeIf { it > 0 } ?: Int.MAX_VALUE)
        if (otherMod || problem != null || client.player?.isDeadOrDying != false) return
        land.ask(distance())?.let(ClientPlayNetworking::send)
    }

    /** How far to ask: your render distance or your setting, but never further than the server sends. */
    fun distance(): Int {
        val mine = Settings.current.distance.takeIf { it > 0 } ?: Minecraft.getInstance().options.renderDistance().get()
        return welcome?.let { minOf(mine, it.distance) } ?: mine
    }

    /** The reason I'm not asking for land, or null if everything is fine. */
    fun problem(): String? {
        val welcome = welcome
        return when {
            !has("bobby") -> "Bobby is not installed."
            !Settings.current.enabled -> "Switched off (/bobbyserver on)."
            Minecraft.getInstance().level == null -> "Not in a world."
            landProblem != null -> "$landProblem."
            otherMod -> otherModProblem?.let { "$it." }
            welcome == null -> when {
                !ClientPlayNetworking.canSend(Protocol.Hello.TYPE) -> "This server does not run Voxy Server Side or LOD Server Support."
                System.currentTimeMillis() - greetedAt < ANSWERS_WITHIN_MS -> "Waiting for the server to answer."
                else -> "The server did not answer: it probably runs a much older or newer version of that mod."
            }
            welcome.version != Protocol.VERSION -> "The server speaks version ${welcome.version} of its messages, and this mod ${Protocol.VERSION}."
            !welcome.enabled -> when {
                flags and Protocol.FLAG_OFF_PERMISSION != 0 -> "The server only sends land to players with permission for it."
                flags and Protocol.FLAG_OFF_WORLD != 0 -> "The server sends no land in this world."
                else -> "The server has sending land switched off."
            }
            // Map mods draw what Bobby shows, so saving it would put it on the map anyway.
            flags and Protocol.FLAG_NO_MAPS != 0 && mapMod ->
                "This server asks that its land is not copied into map mods, and yours would map what Bobby shows."
            welcome.distance <= 0 -> "The server sends no land in this world."
            else -> null
        }
    }

    fun say(text: String) {
        Minecraft.getInstance().gui.hud.chat.addClientSystemMessage(Component.literal("§7[Bobby Server Side]§r $text"))
    }

    private const val ANSWERS_WITHIN_MS = 10_000L
    private const val GREET_EVERY_MS = 60_000L
}
