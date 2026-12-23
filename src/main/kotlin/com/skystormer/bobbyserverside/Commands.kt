package com.skystormer.bobbyserverside

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource

/** `/bobbyserver`: what it is doing, and its few settings. */
object Commands {
    fun register() = ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
        dispatcher.register(
            ClientCommands.literal("bobbyserver").executes { status().forEach(BobbyServerSide::say); 1 }
                .then(set("on", "Switched on.") { BobbyServerSide.switch(true) })
                .then(set("off", "Switched off. What is in Bobby stays there.") { BobbyServerSide.switch(false) })
                .then(
                    ClientCommands.literal("distance").then(
                        ClientCommands.argument("chunks", IntegerArgumentType.integer(0, Settings.MAX_DISTANCE)).executes {
                            change { distance = IntegerArgumentType.getInteger(it, "chunks") }
                            BobbyServerSide.say("Asking for up to ${BobbyServerSide.distance()} chunks around you.")
                            1
                        },
                    ),
                )
                .then(
                    ClientCommands.literal("visited")
                        .then(set("update", "Land you visited is updated when the server has a newer copy.") { updateSeen(true) })
                        .then(set("keep", "Land you visited stays as it is now.") { updateSeen(false) }),
                ),
        )
    }

    private fun set(name: String, said: String, how: Settings.() -> Unit) = ClientCommands.literal(name).executes { _: CommandContext<FabricClientCommandSource> ->
        change(how)
        BobbyServerSide.say(said)
        1
    }

    private fun Settings.updateSeen(update: Boolean) {
        updateSeen = update
        BobbyServerSide.land?.wanted?.lookAgain()
    }

    private fun change(how: Settings.() -> Unit) = Settings.current.run {
        how()
        save()
    }

    fun status(): List<String> {
        val land = BobbyServerSide.land
        val lines = mutableListOf(BobbyServerSide.problem() ?: if (BobbyServerSide.otherMod) "Voxy Server Side is installed here too, so its chunks are used." else "Asking for up to ${BobbyServerSide.distance()} chunks around you.")
        if (land != null && land.received.get() > 0) {
            lines += "Received ${land.received} chunks (${"%.1f".format(land.receivedBytes.get() / 1048576.0)} MB), saved ${land.saved}" +
                " (${land.merged} over land you visited), left ${land.kept} as they were, ${land.failed} failed."
            lines += "Being saved: ${land.inWork}. Still to come: ${land.wanted.waitingFor}."
            if (land.leftOut > 0) lines += "Saved but not shown yet: ${land.leftOut}."
        }
        MemoryGuard.describe()?.let(lines::add)
        return lines
    }
}
