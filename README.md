# Bobby Server Side

A client mod for Minecraft (Fabric). On a server running **Voxy Server Side** or **LOD Server Support**, it asks the
server for the land around you and saves it into [Bobby](https://modrinth.com/mod/bobby), so you see it without having been there.

- **On the server:** Voxy Server Side or LOD Server Support, unchanged.
- **On your side:** Bobby, Fabric API, Fabric Language Kotlin and this mod. Neither Voxy nor the server's mod.
  With the server's mod installed here too, its chunks are used, and the server is not asked twice.

Each chunk is turned into Bobby's form in memory, saved, and let go of. No Voxy data is written to disk.

## What replaces what

| Bobby has | A copy comes from the server |
|---|---|
| Nothing, or land filled in from BlueMap by Sky's Map Exposer | Taken whole |
| An older copy from the server | Taken whole |
| Land you visited, and the server's copy is newer | Updated, but ores, chests and sections the server hides stay as you saw them |
| Land you visited, and the server's copy is older | Left alone |
| Land you visited in another version of Minecraft | Left alone, until Bobby's own `/bobby upgrade` |

Chunks the server has loaded for you are never touched.

## Commands

- `/bobbyserver`: what it is doing, or why it is doing nothing
- `/bobbyserver on` · `off`
- `/bobbyserver distance <chunks>`: how far to ask for; `0` (the start setting) is your render distance
- `/bobbyserver visited update` · `keep`: whether land you visited is updated

## When memory runs short

Bobby keeps every chunk within your render distance in memory, so a high render distance needs a lot of it. Above 80% in use,
land is still saved but no more of it is shown; above 90% none is asked for either. Once there is room it carries on by itself.
Chat says so once, and then not again for an hour; `/bobbyserver` always does. What Bobby loads itself, such as when you join, is not held back.

## Limits

- What is in chests, on signs and so on is not sent, nor are mobs, item frames and paintings.
- The server decides how far and how fast it sends, and may generate land you ask for.
- Bobby's "dynamic multi-world" setting has to be off.
- On a server that asks for its land not to be copied into map mods, it does nothing while Xaero's World Map or JourneyMap is installed
  (unless the server's mod is on your side too: this mod is not told then).
- Land from Bobby's `bobby-fallback` world is not looked at: the server's is saved and shown over it.
- Servers behind one address (a lobby and a survival world) share one folder in Bobby, with or without this mod.
- The server only tells of changes within the distance it sends to. What is built just beyond that while you are away may
  show only after you rejoin.
- With the server's mod on your side too, it never sends a chunk twice: what came before this mod was there, or while it was
  off, comes only after that mod's `/lss reset`.
- It speaks version 20 of the server mod's messages. A server speaking only another version sends nothing.

## Credits

The message format, the section reader, block names and the sky light estimate are from
[LOD Server Support](https://github.com/VoX/lod-server-support) by VoX (MIT). See `THIRD-PARTY-NOTICES`.
