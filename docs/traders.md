# Custom traders

[Back to the README](../README.md)

Build villagers and wandering traders with your own trades, save them, and spawn them in front of you. Everything is done in chat with clickable buttons; nothing has to be typed into a config file.

## Commands

| Command | What it does |
| --- | --- |
| `/villager create <name>` | Starts building a new trader. Names use `a-z`, `0-9`, `_` and `-`. |
| `/villager edit <name>` | Reopens a saved trader in the builder. |
| `/villager spawn <name>` | Spawns a saved trader a few blocks in front of you, facing you. |
| `/villager apply <name>` | Replaces the trades of the villager or wandering trader you're looking at (within 8 blocks). Its look and level are kept. |
| `/villager list` | Lists saved traders with Spawn and Edit buttons. |
| `/villager delete <name>` | Deletes a saved trader. Already spawned traders keep their trades. |
| `/villager` | Shows your current draft again, or this command list. |

## The builder

The builder shows one part at a time. Click a part in the step bar to jump to it, or use **Back** / **Next**:

1. **Type**: villager or wandering trader.
2. **Profession**: armorer to weaponsmith (villagers only; unemployed and nitwit can't trade).
3. **Biome look**: desert, jungle, plains, savanna, snow, swamp, taiga (villagers only).
4. **Level**: Novice to Master badge (villagers only).
5. **Name & behavior**: optional name (MiniMessage colors work, e.g. `<gold>Bob`), and toggles for *Stay in place* (no AI; trading still works), *Can't be hurt*, *Silent*, and *Never despawns*.
6. **Trades**: add, edit, reorder, or remove trades. For each trade, hold an item and click **Use hand** to set **Cost 1**, optional **Cost 2**, and **Result**. The item is copied exactly, including amount, name, lore, enchantments, and custom plugin items. Each trade also has **Uses** (unlimited by default, because summoned traders can't restock), **Villager XP**, and **Fixed price** (on by default: reputation, discounts, and demand never change the price).
7. **Review**: summary, **Save**, and **Spawn preview** (spawns the draft without saving).

## Bedrock admins (Geyser and Floodgate)

Bedrock admins can't click chat buttons, so when **Geyser** or **Floodgate** is installed, `/villager`, `/villager list`, `/villager create <name>`, and `/villager edit <name>` automatically open native Bedrock forms instead: choose type, profession, biome look, level, name, behavior toggles, and trades (still copying held items from your main hand) without typing `/villager b ...` commands.

## Saving

Drafts live in memory until you save or discard them. Saved traders are written to `plugins/FemMobs/traders.yml`; items are stored in Paper's binary item format so they come back exactly, which is why trades are edited in-game rather than in the file.

Spawned and applied traders get the tag `femmobs.trader`. Tagged villagers never gain random trades on level-up and never lose or change their job, and villagers are given the XP their level needs so they keep their profession without a job site. Wandering traders with *Never despawns* have no despawn timer.
