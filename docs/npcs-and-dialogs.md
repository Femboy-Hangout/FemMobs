# NPCs and dialogs

[Back to the README](../README.md)

NPCs that stand in place, look at nearby players, and do something when right-clicked: open a dialog, open a FemQuests questline, send a message, run commands or play a sound. By default an NPC looks like a **player** with any skin, so no extra plugin (FancyNpcs, Citizens) is needed. Any other living entity type works too (villager, zombie, ...).

## How NPCs work

NPCs are saved in `plugins/FemMobs/npcs.yml`. Like FancyNpcs, they are **packet-only**: no entity exists in the world, so they cost the server almost nothing (nothing ticks, is saved or keeps chunks loaded). Each player within 48 blocks is sent the NPC once their client has its chunk, and sees it turn to look at them. They're sent as players, the same way FancyNpcs does it, so old Minecraft versions (through ViaVersion) and Bedrock can show them. Only an NPC with a line under its name (`description` or `server`) is a mannequin, which needs Minecraft 1.21.9 or newer. NPCs are sent again after a teleport, whenever the client drops and reloads their chunk. Each time, the copy the player had is removed first, so an old copy can't block the new one. `/npc debug [player]` (yourself without a name) says why each NPC near that player is or isn't on their screen, and points out NPCs nobody can see: one saved in another world at the same spot, one in a world that isn't loaded, or one that couldn't be built. On first start that file holds the server's quest givers from the old FancyNpcs setup (Jade, Hilda, Farmer Joe, Jack, Experius, Old Finn, The Arcane Brewer, Kyle) with their names, held items and `quest`, but **no location**: an NPC without a location isn't spawned anywhere until you stand at its spot and run `/npc movehere <id>` (`/npc list` shows them as `[not placed]`). In the file, plain held items are just a material name (`hand: IRON_AXE`); items with a name or enchantments are saved as base64 by `/npc equip`. Nothing is saved into the world, so deleting or editing an NPC never leaves an old copy behind. They can't be hurt, pushed, traded with or renamed. `/npc list` shows `[seen by N]` while players are near one, else `[placed]`.

## NPC commands

| Command | What it does |
| --- | --- |
| `/npc create <id> [name]` | Spawns an NPC where you stand, facing your direction, with your skin, and opens its menu (below). Ids use `a-z`, `0-9`, `_` and `-`. The name is MiniMessage (`<gold>Jack`; `&6` codes work too). |
| `/npc edit <id> [step]` | Opens the NPC's step-by-step chat menu: `look`, `gear`, `click`, `extras`, `done` (`close` closes it). |
| `/npc set <id> <option> <value>` | Changes one setting (see the table below). `none` clears a value. The NPC respawns with it right away. |
| `/npc equip <id> <slot>` | Gives the NPC a copy of the item in your hand: `hand`, `off_hand`, `head`, `chest`, `legs`, `feet`. With an empty hand the slot is cleared. |
| `/npc action <id> [add <action> \| remove <n> \| clear]` | Lists, adds or removes the NPC's click actions. |
| `/npc movehere <id>` | Moves the NPC to where you stand. |
| `/npc tp <id>` | Teleports you to the NPC. |
| `/npc copy <id> <new id>` | Copies an NPC to where you stand. |
| `/npc info <id>` / `list` | Shows one NPC's settings, or every NPC (`[seen by N]` while players are near it). |
| `/npc remove <id>` | Deletes the NPC. |
| `/npc import quests [here]` | Places every questline's unplaced NPC (the bundled ones keep their skin and settings) and creates one for a questline that has none, with `quest` already set. Each stands at its FancyNpcs NPC's spot with its skin, glow and size (when FancyNpcs has it), else at the quest file's `npc.location`. With `here` they stand in a circle around you instead. Questlines with no known spot are skipped and listed; NPCs already placed are never moved. |
| `/npc skins` | Lists the skin images and whether each is uploaded. |
| `/npc debug [player]` | For when someone can't see an NPC. Leave the name out to check yourself. For each NPC within 64 blocks: shown, or why not (too far, chunk not sent yet, waiting after a teleport, no view). It also points out an NPC saved in another world at about the same x/z (with a clickable `/npc movehere`), NPCs in a world that isn't loaded, ones that couldn't be built, and, when nothing is close, the nearest NPC in that world. |

## NPC options

| Option | Values | Default |
| --- | --- | --- |
| `name` | MiniMessage text shown above the NPC | the id |
| `skin` | an image in `plugins/FemMobs/skins/` (`miner.png`), an image URL, a player name (`Notch`), `texture:<value>[:<signature>]`, or `none` for the default skin | your skin |
| `slim` | `true` for the slim (Alex) arm model | `false` |
| `type` | any living entity type (`mannequin`, `villager`, `zombie`, ...) | `mannequin` (shown as a player) |
| `show-name` | show the name above the head | `true` |
| `description` | mannequins only: the small line under the name | none |
| `look-at-players` / `look-distance` | turn the head to the nearest player within this many blocks | `true` / `6` |
| `glowing` / `glow-color` | outline and its color (`gold`, `aqua`, ...; white on Folia) | off |
| `scale` | size, 0.0625 to 16 | `1` |
| `pose` | e.g. `crouching`, `sleeping`, `swimming` (tab completion lists the poses mannequins allow) | standing |
| `collidable` | players bump into it | `false` |
| `dialog` | the dialog a right-click opens | none |
| `quest` | the FemQuests questline this NPC gives out | none |
| `server` | a server's name on the proxy: a right-click goes there, and its player count or "maintenance" shows under the name (see [NPCs that lead to a server](#npcs-that-lead-to-a-server)) | none |
| `cooldown` | seconds between clicks per player | `1` |
| `permission` | only players with this permission can use the NPC | none |
| `protect` | nobody can change blocks this close to it (0 to 32 blocks, `off`, or `default`) | `npcs.protect-radius` for NPCs with a `quest`, else off |

## Protected spots

Blocks around every NPC with a `quest` are protected: 5 blocks in every direction, up and down too (`npcs.protect-radius` in `config.yml`, 0 turns it off). The spot belongs to the NPC, so it moves with `/npc movehere` and goes away with `/npc remove`. `/npc set <id> protect <blocks>` gives one NPC its own size, also one without a quest.

Players can't break or place blocks there, empty or fill buckets, light fires, trample crops, or hang and break paintings and item frames. Explosions, fire, pistons, endermen, falling blocks, trees and water or lava from outside can't change it either. Doors, chests and buttons still work, and so does fighting. Admins (`femmobs.admin`) can build there in creative. Hostile mobs don't spawn there naturally (`npcs.protect-from-mobs`), but can walk in.

Players can still claim the land with a claim plugin; the blocks in the spot stay locked for them too.

## NPCs that lead to a server

`/npc set <id> server smp` makes an NPC for a hub: a right-click sends the player to `smp`, and the small line under the name shows how many players are on it, or that it's in maintenance.

- Put the same FemMobs jar in the **Velocity** proxy's `plugins/` too and restart the proxy. There it only sends the player counts and what the [Maintenance](https://hangar.papermc.io/kennytv/Maintenance) plugin has in maintenance, every 2 seconds. Without Maintenance the NPCs just show the player counts.
- Use the server's name from `velocity.toml`. `/npc info <id>` shows what the proxy says about it, or that nothing was heard.
- The line replaces `description`; until the proxy has been heard, the NPC shows its `description`. The news travels through a player's connection, so that lasts about 2 seconds after the first player joins.
- Maintenance for the whole network counts for every server.
- The texts are `npc-server:` in `messages.yml`. Only mannequins can show the line; other types still send the player.

## Skins from images

 Like FancyNpcs: put a 64x64 skin `.png` in `plugins/FemMobs/skins/` and run `/npc set <id> skin <file>.png` (set `slim true` first for thin arms). FemMobs uploads the image to [MineSkin](https://mineskin.org) once, which turns it into a skin every player sees, and caches the result in `skin-cache.yml`; until then the NPC wears the default skin. Changing the image uploads it again. `/npc skins` lists the images and whether each is ready. It works without an account; with many uploads, a free MineSkin API key in `config.yml` (`npcs.mineskin-api-key`) raises the rate limit. The server's NPC skins are bundled and copied into the folder on first start.

## What a right-click does

 If the NPC has actions, they run in order. Without actions it opens its `dialog`, or else its `quest`, or else sends the player to its `server`. Each click also counts for FemQuests `talk` objectives under the NPC's id, its plain name and its questline.

Actions run on a right-click (`/npc action <id> add <action>`) and from dialog buttons; the list is under [Actions](#actions).

### The NPC menu

`/npc create` and `/npc edit` show a menu in chat with clickable buttons, in five steps (click a step's name to jump to it):

- **Look:** name, skin (yours, a player's, an image URL, a file from `skins/`, or the default), slim arms, type, size, pose.
- **Gear:** hold an item and click `[Use hand]` for each slot (an empty hand clears it).
- **On click:** the FemQuests questline, the dialog (or `[New dialog]`, which makes one with `/dialog create` and gives it to the NPC), and click actions (message, command, console command, sound).
- **Extras:** glowing and its color, looking at players, name tag, the line under the name, the server it leads to, solid, click cooldown, permission.
- **Done:** a summary, plus move here, teleport, copy, all settings, remove.

The menu keeps no draft: each button runs the matching `/npc set`, `/npc equip` or `/npc action` command, which saves the NPC right away, and the menu is drawn again. So everything it does can be typed too, and closing it loses nothing. Buttons for things you type (a name, a skin, a message) fill the command into chat for you to finish. Bedrock chat can't click, so Bedrock admins use the commands.

## Dialogs and conversations

Dialogs are what NPCs say. Each `.yml` file in `plugins/FemMobs/dialogs/` (subfolders too) holds any number of them; one file per NPC works well. FemMobs ships none: [examples/dialogs.yml](examples/dialogs.yml) shows every option, with comments and a conversation that remembers you; copy it into the folder to start from it. Edit them and run `/femmobs reload`.

A dialog is shown either as a **conversation in chat** (`style: chat`, the default): the NPC's lines as "Jack » ..." with clickable `[ answers ]`, styled exactly like FemQuests' conversations; or as a **dialog window** (`style: window`): Paper's screen with buttons and fields (Minecraft 1.21.6+). The default is `dialogs.default-style` in `config.yml`. Only the newest dialog's buttons work, so old chat buttons can't be clicked again.

| Command | What it does |
| --- | --- |
| `/dialog list` | Every dialog and its file; click one to try it. |
| `/dialog open <dialog> [player]` | Opens a dialog for you or another player (also from the console, command blocks or other plugins). |
| `/dialog memory <player> [set <flag> \| unset <flag> \| clear]` | What conversations remember about a player (a name or UUID). |
| `/dialog import` | Converts FancyDialogs `.json` dialogs (from `plugins/FancyDialogs/data/dialogs/` and `plugins/FemMobs/dialogs/import/`) into `dialogs/fancydialogs.yml`. |

### Making dialogs with commands

Simple dialogs can be made in game, without editing files. They're saved in `dialogs/made-in-game.yml`, which FemMobs rewrites on every change (so it keeps no comments); dialogs in your other files can be opened and tried but only changed in the file. Each change takes effect right away, without `/femmobs reload`. For a player the dialog's editor (with clickable buttons) is shown after every change.

| Command | What it does |
| --- | --- |
| `/dialog create <id> [npc]` | A new dialog with one line and a Goodbye button. With an NPC id it becomes that NPC's dialog. |
| `/dialog edit <id>` | The dialog's editor: title, style, lines, buttons and what comes after, all clickable. |
| `/dialog line <id> add <text>` | Adds a line. `set <n> <text>`, `remove <n>`, `up <n>` and `down <n>` change one. `<player>` or `{player}` is the player's name. |
| `/dialog button <id> add <label> \| <action> [\| <action> ...]` | Adds a button, e.g. `Goodbye \| close` or `Tell me more \| dialog jack_more`. Actions are the ones under [Actions](#actions). With no action it just closes. `remove`, `up`, `down <n>` change one. |
| `/dialog title <id> <text\|none>` | The window title (`none`: the NPC's name). |
| `/dialog style <id> <chat\|window\|default>` | Chat lines or a dialog window (`default`: `dialogs.default-style`). |
| `/dialog then <id> <action\|none>` | What happens after the lines, e.g. `quest` to go straight on to the NPC's questline. |
| `/dialog delete <id>` | Deletes a dialog made in game. |

Conditions, memory, fields and redirects are still written in the files.

```yaml
jack_hello:
  title: "<npc>"                 # default: the NPC's name
  style: chat                    # chat or window
  redirect:                      # checked first: open another dialog instead
    - if: jack.met
      to: jack_again
  text:
    - "Oh, a new face! I'm Jack."
    - text: "<gray>You look like you can swing an axe.</gray>"
      if: permission some.rank   # a line only some players see
  on-open: ["set jack.met"]      # remember that this player met Jack
  buttons:
    - label: "Got any work?"
      if: quest-npc
      actions: [quest]           # opens Jack's FemQuests questline
    - label: "Who are you?"
      goto: jack_about           # opens another dialog
    - label: "Can I have some wood?"
      if: "!jack.gave_wood"       # only until he has given it
      actions: ["console give {player} oak_log 16", "set jack.gave_wood"]
    - label: "Bye"
  footer:                        # small print under the answers (a window shows it above its buttons)
    - "<gray><i>* Jack only gives wood once."
```

### Text

 MiniMessage and `&` codes. Placeholders: `<player>`, `<npc>` (the NPC's name), `{player}`, `{npc}` (its id), `{<field key>}` and PlaceholderAPI `%placeholders%`.

### Actions

Actions (dialog buttons, `on-open`, `close-actions`, and NPC actions):

| Action | Example |
| --- | --- |
| `message <text>` | `message <gray>The guard nods at <player>.` |
| `command <command>` | `command spawn`: runs as the player, with their permissions |
| `console <command>` | `console give {player} bread 3` |
| `sound <key> [volume] [pitch]` | `sound entity.villager.yes` |
| `goto <dialog>` (or `dialog <dialog>`) | `goto town_info`; on a button, `goto: town_info` is the short form |
| `random <a>,<b>,<c>` | opens one of them at random |
| `set <flag>` / `unset <flag>` | remembers or forgets something about this player |
| `quest [questline]` | opens the NPC's own FemQuests questline, or the one named (`then: quest` runs it right after the dialog's lines) |
| `server <name>` | sends the player to another server (Velocity/BungeeCord) |
| `close` | closes the dialog window |

FancyDialogs' action names (`player_command`, `console_command`, `open_dialog`, `open_random_dialog`, `send_to_server`) work too.

### Conditions

Conditions (`if:` on lines, buttons, fields and redirects; a list means all of them; `!` in front means "not"):

| Condition | True when |
| --- | --- |
| `jack.met` (or `flag jack.met`) | the player has this memory flag |
| `permission <node>` | the player has the permission |
| `chance 25%` | random |
| `match {color} = red` | two texts are equal after placeholders (ignoring case) |
| `quest-npc` | the NPC gives out a FemQuests questline |
| `bedrock` (or `geyser`) | the player is connected on Bedrock Edition (via Geyser or Floodgate) |

### Memory

 flags are remembered per player for good (`dialog-memory.yml`, survives restarts). Name them after the NPC (`jack.met`, `jack.gave_wood`) so they don't clash.

### Fields (window style only)

`inputs:` with `type: text` (`initial`, `max-length`, `max-lines`), `select` (`options` with `value`, `display`, `initial`), `checkbox` (`initial: true`) or `number` (`min`, `max`, `step`, `initial`). What the player entered is `{key}` in the actions of the button they press, and in the dialogs those open. See `example_form` in `examples.yml`.

### Window options

 `close` (close button label), `close-actions`, `columns` (buttons per row), `can-close-with-escape`, and `width` on buttons and fields.

### Bedrock players (Geyser and Floodgate)

FemMobs supports Bedrock players when **Geyser-Spigot**, **Floodgate**, or both are installed (Geyser-only standalone servers, Bedrock players using Java accounts through Geyser, and Floodgate-only backend servers behind Velocity/BungeeCord are all detected automatically). `/femmobs status` shows which bridges are active, and `/npc debug <player>` shows whether a player is detected as Java or Bedrock (with device/input info when available).

- **Dialogs as Bedrock forms:** Bedrock players can't click chat answers or open Java dialog windows, so any dialog with answers or fields opens as a native Bedrock form, whatever its `style`: the dialog's title, its lines and footer as the text, and one button per answer (with each button's `tooltip:` shown as a gray subtitle line). A window's close button (`close:`) is the last button, dismissing a window form runs its `close-actions`, and the `close` action closes the player's open Bedrock form. Fields come first in a custom form (text boxes, dropdowns, toggles and sliders), then the answers; with only one answer, submitting the fields picks it. Colours map to the nearest Minecraft colour, since Bedrock forms have no hex colours. Lines with nothing to answer stay in chat. `/dialog list` also opens as a tappable form for Bedrock admins.
- **If a form can't be sent or built** (for example when FemMobs can't reach Geyser's or Floodgate's form classes): the player gets a chest menu instead: the dialog's lines on a book in the top row and one slot per answer (fields keep their starting values). The log says at start-up whether Bedrock forms are on, and warns once (instead of failing silently) if Geyser or Floodgate can't be used or refuses a form. Bedrock admins get the normal chest menus for `/femmobs gui` and `/villager` in that case.
- **Branching on client type:** Use `if: bedrock` or `if: "!bedrock"` on lines, buttons, fields, or redirects when you want different wording or actions for Bedrock vs Java players.
- **NPC interaction and skins:** Bedrock touch/controller clients often tap (attack) mannequin NPCs instead of right-clicking, so left-clicking an NPC also talks to it for Bedrock players (`npcs.bedrock-left-click: true` in `config.yml`). Java players still only interact with right-click. When a Bedrock admin runs `/npc create`, FemMobs uses their loaded skin texture (or the default skin) rather than their prefixed Floodgate username.
- **Floodgate usernames in commands:** `/npc debug [player]`, `/dialog open <dialog> [player]`, and `/dialog memory <player>` accept quoted names for Floodgate prefixes or spaces (e.g. `"*Steve"`).
- **Without Geyser or Floodgate:** Everyone gets the normal Java dialogs and behaviour. FemQuests' own conversations (`quest`) come from FemQuests, not from these dialogs.

## Quest NPCs (FemQuests)

An NPC gives out a FemQuests questline with `quest: <questline>` in `npcs.yml` (the quest file's name without `.yml`; `/npc set jack quest timber`, tab completion lists them). What a right-click does then:

- **Only `quest:`**: straight into the FemQuests conversation (offer, progress, turn-in).
- **`quest:` and `dialog:`**: the NPC says its dialog first, and `then: quest` in that dialog continues into the FemQuests conversation in the same chat, so it reads as one conversation:

```yaml
# npcs.yml                      # dialogs/quests.yml
jack:                           jack:
  quest: timber                   title: "Jack"
  dialog: jack                    text:
                                    - text: "Ah, a new face! I'm Jack."
                                      if: "!jack.met"   # only the first time
                                  on-open: ["set jack.met"]
                                  then: quest
```

  The first time a player talks to Jack, he introduces himself and the quest offer follows. After that the greeting is skipped and he goes straight to his quests. Drop the `if:` to have him say it every time, or give the dialog buttons and put `actions: [quest]` on one of them to let the player choose first (`quest_giver` in `examples.yml`).
- **Only `dialog:`**: a normal conversation that never touches FemQuests (the bus driver).

To add a quest NPC: `/npc create <id> <name>`, `/npc set <id> quest <questline>`, write an intro dialog for it like the one above, `/npc set <id> dialog <id>`, then `/femmobs reload`.

FemQuests then uses this NPC's real position in its "return to Jack (x, y, z)" messages, boss bar and `/femquests npc list`. If the quest file still names a FancyNpcs NPC that exists, that one wins. Both plugins find each other at runtime; either works without the other.

### Finding them again

When a player has a quest ready to turn in, that quest's NPC glows for them (only them), in gold by default, so it's easy to spot from a distance. It stops once the quest is handed in. Because Bedrock Edition has no glowing outline shader, Bedrock players (with Geyser or Floodgate) see a per-player colored particle cue above quest-ready NPCs instead. Controlled by `npcs.glow-when-quest-ready`, `npcs.quest-ready-glow-color`, and `npcs.bedrock-quest-ready-particles` in `config.yml`; needs FemQuests 1.6.2 or newer.
