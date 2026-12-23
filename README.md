# Bobby Server Side

A client mod for Minecraft (Fabric). If a server runs **Voxy Server Side** (also called **LOD Server Support**), this mod asks the
server for the land around you and saves it into [Bobby](https://modrinth.com/mod/bobby). So you can see far away land you've never been to.

- **On the server:** Voxy Server Side or LOD Server Support. Nothing else to set up.
- **On your side:** Bobby, Fabric API, Fabric Language Kotlin and this mod. You don't need Voxy, the server's mod or Sky's Map Exposer.
  If you do have the server's mod installed too, this mod uses the chunks it gets, so the server isn't asked twice.

Each chunk is converted in memory, saved into Bobby, and then dropped from memory. No Voxy data is saved to your disk.

## What gets replaced

| What Bobby has | What happens |
|---|---|
| Nothing | The server's chunk is saved |
| Land filled in from BlueMap (only if you also use Sky's Map Exposer) | Replaced |
| An older copy from the server | Replaced |
| Land you explored, and the server's copy is newer | Updated, but ores, chests and anything else the server hides stay how you saw them |
| Land you explored, and the server's copy is older | Left alone |
| Land you explored in another Minecraft version | Left alone until you run Bobby's own `/bobby upgrade` |

Chunks that are loaded around you right now are never touched.

## Commands

- `/bobbyserver`: shows what it's doing, or why it's not doing anything
- `/bobbyserver on` · `off`
- `/bobbyserver distance <chunks>`: how far to ask for. `0` (the default) uses your render distance
- `/bobbyserver visited update` · `keep`: whether land you explored gets updated

## If you run low on memory

Bobby keeps every chunk in your render distance in memory, so a high render distance needs a lot of it. Above 80% memory use,
this mod still saves land but stops showing new chunks. Above 90%, it stops asking for land too. It starts again by itself
when there's room. It tells you in chat at most once an hour, and `/bobbyserver` always shows it. This doesn't limit what Bobby loads itself.

## Limits

- The server doesn't send what's inside chests or on signs. It doesn't send mobs, item frames or paintings either.
- The server decides how far and how fast it sends. It may generate new land when you ask for it.
- Bobby's "dynamic multi-world" setting has to be off.
- Some servers ask that their land isn't copied into map mods. On those servers, this mod does nothing if you have Xaero's World Map
  or JourneyMap, because map mods draw whatever Bobby shows. (If you also have the server's mod installed, this mod can't tell.)
- It doesn't check Bobby's `bobby-fallback` world. The server's land is saved and shown over it.
- If a network has several worlds behind one address (like a lobby and a survival world), Bobby keeps them all in one folder. That's
  how Bobby works, with or without this mod.
- The server only reports changes inside the distance it sends. If something is built just outside of it, you may not see it until you rejoin.
- If you have the server's mod installed too, it never asks for a chunk twice. Chunks it got before you added this mod, or while this mod
  was off, only come again after its `/lss reset` command.
- It uses version 20 of the server mod's messages. If the server only supports another version, you won't get any land.

## Credits

The message format, the section reader, the block names and the sky light code are from
[LOD Server Support](https://github.com/VoX/lod-server-support) by VoX (MIT). See `THIRD-PARTY-NOTICES`.
