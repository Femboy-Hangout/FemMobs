package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import kotlin.math.roundToInt

/**
 * Native Bedrock forms for admin tools that rely on clickable chat buttons or shift-click inventory menus on Java:
 * `/femmobs gui` and the `/villager` custom trader builder. Only invoked when [Bedrock.isBedrock] is true.
 *
 * Every action hops back onto `player.scheduler` before touching inventories, worlds, or mutable drafts (Folia-safe).
 */
object BedrockAdminForms {
    private fun onPlayer(plugin: FemMobsPlugin, player: Player, action: () -> Unit) {
        player.scheduler.run(plugin, { action() }, null)
    }

    // ---------------------------------------------------------------- /femmobs gui

    fun openMainMenu(plugin: FemMobsPlugin, player: Player) {
        val bossBattles = plugin.eventSpecs.values.count { it.difficulty == Difficulty.BOSS }
        val bosses = plugin.allProfiles().count { it.boss?.abilities?.isNotEmpty() == true }
        val scheduleText = if (plugin.schedule.enabled) "on (every ${plugin.schedule.everyMinutes} min)" else "off"
        val content = buildString {
            append("§7Automatic events: §f$scheduleText")
            append("\n§7Bedrock bridge: §f${Bedrock.summary()}")
        }
        BedrockForms.simple(player, "FemMobs v${plugin.pluginMeta.version}", content, listOf(
            BedrockForms.Button("Events", "${plugin.eventSpecs.size} configured ($bossBattles boss battles) · ${plugin.events.running.size} running") {
                onPlayer(plugin, player) { openEventList(plugin, player) }
            },
            BedrockForms.Button("Spawn mobs", "${plugin.allProfiles().size} profiles ($bosses with boss abilities)") {
                onPlayer(plugin, player) { openMobList(plugin, player) }
            },
            BedrockForms.Button("Traders", "${plugin.traders.count} saved custom traders") {
                onPlayer(plugin, player) { openTraderList(plugin, player, back = { openMainMenu(plugin, player) }) }
            },
            BedrockForms.Button("World mobs", "Structures ${onOff(plugin.structureSettings.enabled)} · Stacking ${onOff(plugin.stackSettings.enabled)}") {
                onPlayer(plugin, player) { openWorldForm(plugin, player) }
            },
            BedrockForms.Button("Open chest menu", "Use the classic inventory menu instead") {
                onPlayer(plugin, player) { plugin.openChestMainMenu(player) }
            },
        ))
    }

    private fun openEventList(plugin: FemMobsPlugin, player: Player) {
        val ordered = plugin.eventSpecs.values.sortedBy { it.difficulty.ordinal }
        val buttons = mutableListOf<BedrockForms.Button>()
        ordered.forEach { spec ->
            val running = plugin.events.statusOf(spec.key)
            val tag = spec.difficulty.label + if (spec.difficulty == Difficulty.BOSS) " battle" else " invasion"
            val sub = if (running != null) "§c● Running · $running" else "§7$tag · Idle"
            buttons += BedrockForms.Button(spec.name, sub) {
                onPlayer(plugin, player) { openEventAction(plugin, player, spec.key) }
            }
        }
        buttons += BedrockForms.Button("§e◀ Back to menu") { onPlayer(plugin, player) { openMainMenu(plugin, player) } }
        BedrockForms.simple(player, "FemMobs • Events", "Tap an event to start or stop it.", buttons)
    }

    private fun openEventAction(plugin: FemMobsPlugin, player: Player, eventKey: String) {
        val spec = plugin.eventSpecs[eventKey] ?: return openEventList(plugin, player)
        val running = plugin.events.statusOf(spec.key)
        val content = buildString {
            append("§7Type: §f${spec.difficulty.label}${if (spec.difficulty == Difficulty.BOSS) " battle" else " invasion"}")
            spec.boss?.let { boss ->
                val hp = boss.attributes[Attribute.MAX_HEALTH] ?: boss.health
                append("\n§7${if (spec.difficulty == Difficulty.BOSS) "Boss" else "Led by"}: §f${boss.name}${hp?.let { " (${it.roundToInt()} ❤)" } ?: ""}")
            }
            append("\n§7Mobs: §f${spec.rosterText()}")
            append("\n§7Lasts: §f${EventFeature.humanTime(spec.durationSeconds)} · " +
                if (spec.mode == EventMode.FIXED) "ends when cleared" else "keeps ${spec.mobs} alive")
            spec.rewards?.let { append("\n§7Rewards: §fyes (${it.minPlayers}+ players)") }
            append("\n§7Status: " + if (running != null) "§c● Running · $running" else "§8○ Idle")
        }
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("§aStart here...", "Choose radius (5–${plugin.maxEventRadius} blocks)") {
            onPlayer(plugin, player) { openEventRadiusForm(plugin, player, spec) }
        }
        if (plugin.events.isRunning(spec.key)) {
            buttons += BedrockForms.Button("§cStop event", "Ends it now and removes its mobs") {
                onPlayer(plugin, player) { plugin.events.stop(player, spec.key) }
            }
        }
        buttons += BedrockForms.Button("§e◀ Back to events") { onPlayer(plugin, player) { openEventList(plugin, player) } }
        BedrockForms.simple(player, "FemMobs • ${spec.name}", content, buttons)
    }

    private fun openEventRadiusForm(plugin: FemMobsPlugin, player: Player, spec: EventSpec) {
        val maxRadius = plugin.maxEventRadius.coerceAtLeast(5)
        val defaultRadius = 25.coerceIn(5, maxRadius)
        BedrockForms.custom(
            player = player,
            title = "Start • ${spec.name}",
            content = "§7Mobs spawn around your position up to the chosen radius.",
            fields = listOf(
                BedrockForms.Field.Slider("radius", Component.text("Radius (blocks)"), 5f, maxRadius.toFloat(), 5f, defaultRadius.toFloat()),
            ),
            onSubmit = { values ->
                val radius = values["radius"]?.toFloatOrNull()?.roundToInt()?.coerceIn(5, maxRadius) ?: defaultRadius
                onPlayer(plugin, player) { plugin.events.start(player, spec.key, radius) }
            },
        )
    }

    private fun openMobList(plugin: FemMobsPlugin, player: Player) {
        val profiles = plugin.allProfiles().toList()
        val summoners = profiles.flatMap { boss -> boss.boss?.abilities.orEmpty().mapNotNull { it.summon }.map { it to boss.name } }
            .groupBy({ it.first }, { it.second })
        val buttons = mutableListOf<BedrockForms.Button>()
        profiles.forEach { profile ->
            val abilities = profile.boss?.abilities.orEmpty()
            val role = when {
                abilities.isNotEmpty() -> "§6★ Boss"
                profile.boss != null -> "§6★ Mini-boss"
                profile.key in summoners -> "§5Minion"
                else -> "§7Mob"
            }
            val hp = (profile.attributes[Attribute.MAX_HEALTH] ?: profile.health)?.let { " · ${it.roundToInt()} ❤" } ?: ""
            buttons += BedrockForms.Button(profile.name, "$role§7$hp · ${profile.key}") {
                onPlayer(plugin, player) { openMobSpawnForm(plugin, player, profile, summoners[profile.key]) }
            }
        }
        buttons += BedrockForms.Button("§e◀ Back to menu") { onPlayer(plugin, player) { openMainMenu(plugin, player) } }
        BedrockForms.simple(player, "FemMobs • Spawn mobs", "Tap a mob profile to spawn it in front of you.", buttons)
    }

    private fun openMobSpawnForm(plugin: FemMobsPlugin, player: Player, profile: MobProfile, summonedBy: List<String>?) {
        val maxAmount = minOf(64, plugin.maxMobsPerEvent).coerceAtLeast(1)
        val abilities = profile.boss?.abilities.orEmpty()
        val content = buildString {
            append("§7Profile: §f${profile.key} (${profile.entityType.name.lowercase()})")
            (profile.attributes[Attribute.MAX_HEALTH] ?: profile.health)?.let { append("\n§7Health: §f${it.roundToInt()} ❤") }
            profile.attributes[Attribute.ATTACK_DAMAGE]?.let { append("\n§7Damage: §f$it + weapon") }
            profile.xp?.let { append("\n§7XP: §f$it") }
            if (abilities.isNotEmpty()) {
                append("\n§7Abilities: §f" + abilities.joinToString(", ") { a ->
                    a.type.name.lowercase() + (a.effect?.let { " (${it.key.key.replace('_', ' ')})" } ?: "")
                })
            }
            summonedBy?.let { append("\n§7Summoned by: §f${it.distinct().joinToString(", ")}") }
        }
        BedrockForms.custom(
            player = player,
            title = "Spawn • ${profile.name}",
            content = content,
            fields = listOf(
                BedrockForms.Field.Slider("amount", Component.text("Amount"), 1f, maxAmount.toFloat(), 1f, 1f),
            ),
            onSubmit = { values ->
                val amount = values["amount"]?.toFloatOrNull()?.roundToInt()?.coerceIn(1, maxAmount) ?: 1
                onPlayer(plugin, player) { plugin.spawnInFront(player, profile, amount) }
            },
        )
    }

    private fun openWorldForm(plugin: FemMobsPlugin, player: Player) {
        val s = plugin.structureSettings
        val st = plugin.stackSettings
        val types = s.types.values.toList()
        val fields = mutableListOf<BedrockForms.Field>(
            BedrockForms.Field.Toggle("structures", Component.text("Structure respawns (master switch)") , s.enabled),
            BedrockForms.Field.Toggle("stacking", Component.text("Mob stacking (natural ${st.max(StackSource.NATURAL)}, spawner ${st.max(StackSource.SPAWNER)})"), st.enabled),
        )
        types.forEach { type ->
            fields += BedrockForms.Field.Toggle("type:${type.key}", Component.text("Structure: ${type.name}"), type.enabled)
        }
        val content = "§7Active structures: §f${plugin.structures.activeCount} (${plugin.structures.aliveTotal}/${s.maxMobsTotal} mobs, ${plugin.structures.restingCount} resting)\n" +
            "§7Toggle any switches and submit to save."
        BedrockForms.custom(player, "FemMobs • World mobs", content, fields, onSubmit = { values ->
            val updates = linkedMapOf<String, Any>()
            val newStructures = values["structures"].toBoolean()
            if (newStructures != s.enabled) updates["structures.enabled"] = newStructures
            val newStacking = values["stacking"].toBoolean()
            if (newStacking != st.enabled) updates["mob-stacking.enabled"] = newStacking
            types.forEach { type ->
                val enabled = values["type:${type.key}"].toBoolean()
                if (enabled != type.enabled) updates["structures.types.${type.key}.enabled"] = enabled
            }
            if (updates.isNotEmpty()) {
                plugin.setConfigValues(player, updates, "Updated ${updates.size} world-mob setting(s).")
            }
        })
    }

    // ---------------------------------------------------------------- /villager trader builder

    fun openTraderList(plugin: FemMobsPlugin, player: Player, back: (() -> Unit)? = null) {
        val traders = plugin.traders
        val saved = traders.saved.toList()
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("§a+ Create new trader", "Build a custom villager or wandering trader") {
            onPlayer(plugin, player) { openNewTraderForm(plugin, player, back) }
        }
        saved.forEach { trader ->
            buttons += BedrockForms.Button(trader.key, "${traders.describeKind(trader)} · ${trader.trades.size} trade(s)") {
                onPlayer(plugin, player) { openTraderActions(plugin, player, trader, back) }
            }
        }
        if (back != null) buttons += BedrockForms.Button("§e◀ Back to menu") { onPlayer(plugin, player) { back() } }
        val content = if (saved.isEmpty()) "§7No traders saved yet. Tap Create new trader to build one."
        else "§7Saved traders (${saved.size}). Tap one to spawn, edit, apply, or delete."
        BedrockForms.simple(player, "FemMobs • Traders", content, buttons)
    }

    private fun openNewTraderForm(plugin: FemMobsPlugin, player: Player, back: (() -> Unit)?) {
        BedrockForms.custom(
            player = player,
            title = "New Trader",
            content = "§7Use letters, numbers, underscores or hyphens (max 32 chars).",
            fields = listOf(BedrockForms.Field.Text("name", Component.text("Trader ID"), "", "e.g. blacksmith")),
            onSubmit = { values ->
                val name = values["name"]?.trim().orEmpty()
                if (name.isEmpty()) onPlayer(plugin, player) { openTraderList(plugin, player, back) }
                else onPlayer(plugin, player) { plugin.traders.create(player, name) }
            },
            closed = { onPlayer(plugin, player) { openTraderList(plugin, player, back) } },
        )
    }

    private fun openTraderActions(plugin: FemMobsPlugin, player: Player, spec: TraderSpec, back: (() -> Unit)?) {
        val traders = plugin.traders
        val content = buildString {
            append("§7Type: §f${traders.describeKind(spec)}")
            append("\n§7Display name: §f${traders.displayName(spec)}")
            append("\n§7Trades (${spec.trades.size}):")
            spec.trades.take(6).forEachIndexed { i, t -> append("\n§7  #${i + 1} §f${traders.tradeText(t)}") }
            if (spec.trades.size > 6) append("\n§7  ...and ${spec.trades.size - 6} more")
        }
        BedrockForms.simple(player, "Trader • ${spec.key}", content, listOf(
            BedrockForms.Button("§aSpawn in front of you") { onPlayer(plugin, player) { traders.spawnSaved(player, spec.key) } },
            BedrockForms.Button("Edit in builder") { onPlayer(plugin, player) { traders.edit(player, spec.key) } },
            BedrockForms.Button("Apply trades to target", "Look at a villager or wandering trader within 8 blocks") {
                onPlayer(plugin, player) { traders.applyToTarget(player, spec.key) }
            },
            BedrockForms.Button("§cDelete trader") {
                onPlayer(plugin, player) {
                    BedrockForms.modal(
                        player = player,
                        title = "Delete '${spec.key}'?",
                        content = "Delete saved trader '${spec.key}'? Already spawned traders keep their trades.",
                        yesLabel = "§cDelete",
                        noLabel = "Cancel",
                        onYes = {
                            onPlayer(plugin, player) {
                                traders.delete(player, spec.key)
                                openTraderList(plugin, player, back)
                            }
                        },
                        onNo = { onPlayer(plugin, player) { openTraderActions(plugin, player, spec, back) } },
                    )
                }
            },
            BedrockForms.Button("§e◀ Back to traders") { onPlayer(plugin, player) { openTraderList(plugin, player, back) } },
        ))
    }

    internal fun openTraderBuilder(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, notice: String? = null) {
        val traders = plugin.traders
        val spec = draft.spec
        val flags = listOfNotNull(
            "stays in place".takeIf { spec.stayInPlace },
            "can't be hurt".takeIf { spec.invulnerable },
            "silent".takeIf { spec.silent },
            "never despawns".takeIf { spec.neverDespawn },
        ).joinToString(", ").ifEmpty { "none" }
        val incomplete = spec.trades.count { !it.complete }
        val content = buildString {
            if (!notice.isNullOrBlank()) append("§c$notice\n\n")
            append("§7Type: §f${traders.describeKind(spec)}")
            append("\n§7Name: §f${spec.name?.let { MiniText.plain(it) } ?: "none"}")
            append("\n§7Behavior: §f$flags")
            append("\n§7Trades: §f${spec.trades.size}" + if (incomplete > 0) " §c($incomplete incomplete)" else "")
        }
        BedrockForms.simple(player, "Trader Builder • ${spec.key}", content, listOf(
            BedrockForms.Button("Type & Appearance", traders.describeKind(spec)) {
                onPlayer(plugin, player) { openTraderAppearanceForm(plugin, player, draft) }
            },
            BedrockForms.Button("Name & Behavior", "${spec.name?.let { MiniText.plain(it) } ?: "No name"} · $flags") {
                onPlayer(plugin, player) { openTraderBehaviorForm(plugin, player, draft) }
            },
            BedrockForms.Button(
                "Trades (${spec.trades.size})",
                if (incomplete > 0) "§c$incomplete incomplete · tap to add or edit" else "Add, reorder, or edit trades",
            ) {
                onPlayer(plugin, player) { openTraderTradesList(plugin, player, draft) }
            },
            BedrockForms.Button("Spawn preview", "Test-spawn this draft without saving") {
                onPlayer(plugin, player) {
                    traders.spawnDraft(player, spec)
                    openTraderBuilder(plugin, player, draft)
                }
            },
            BedrockForms.Button("§aSave trader", "Write to traders.yml") {
                onPlayer(plugin, player) {
                    val error = traders.saveDraft(player, draft)
                    if (error != null) openTraderBuilder(plugin, player, draft, error)
                    else openTraderSavedForm(plugin, player, spec.key)
                }
            },
            BedrockForms.Button("§cDiscard changes") {
                onPlayer(plugin, player) {
                    BedrockForms.modal(
                        player = player,
                        title = "Discard '${spec.key}'?",
                        content = "Throw away your unsaved changes to '${spec.key}'?",
                        yesLabel = "§cDiscard",
                        noLabel = "Keep editing",
                        onYes = { onPlayer(plugin, player) { traders.discardDraft(player) } },
                        onNo = { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } },
                    )
                }
            },
        ))
    }

    private fun openTraderSavedForm(plugin: FemMobsPlugin, player: Player, key: String) {
        BedrockForms.simple(player, "Saved '$key'", "§aSaved trader '$key' to traders.yml.", listOf(
            BedrockForms.Button("§aSpawn now", "Spawn in front of you") { onPlayer(plugin, player) { plugin.traders.spawnSaved(player, key) } },
            BedrockForms.Button("Edit again") { onPlayer(plugin, player) { plugin.traders.edit(player, key) } },
            BedrockForms.Button("Done") {},
        ))
    }

    private fun openTraderAppearanceForm(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft) {
        val spec = draft.spec
        val professions = TraderSpec.professions()
        val biomes = TraderSpec.biomes()
        val kindOptions = listOf("villager" to Component.text("Villager"), "wandering" to Component.text("Wandering trader"))
        val profOptions = professions.map { it.toString() to Component.text(prettyKey(it)) }
        val biomeOptions = biomes.map { it.toString() to Component.text(prettyKey(it)) }
        BedrockForms.custom(
            player = player,
            title = "Type & Appearance • ${spec.key}",
            content = "§7Profession, biome look, and level apply when Kind is Villager.",
            fields = listOf(
                BedrockForms.Field.Select("kind", Component.text("Kind"), kindOptions, if (spec.kind == TraderKind.WANDERING_TRADER) 1 else 0),
                BedrockForms.Field.Select("profession", Component.text("Profession"), profOptions, professions.indexOf(spec.profession).coerceAtLeast(0)),
                BedrockForms.Field.Select("biome", Component.text("Biome look"), biomeOptions, biomes.indexOf(spec.biome).coerceAtLeast(0)),
                BedrockForms.Field.Slider("level", Component.text("Level badge (1–5)"), 1f, 5f, 1f, spec.level.toFloat()),
            ),
            onSubmit = { values ->
                onPlayer(plugin, player) {
                    spec.kind = if (values["kind"] == "wandering") TraderKind.WANDERING_TRADER else TraderKind.VILLAGER
                    values["profession"]?.let(NamespacedKey::fromString)?.takeIf { it in professions }?.let { spec.profession = it }
                    values["biome"]?.let(NamespacedKey::fromString)?.takeIf { it in biomes }?.let { spec.biome = it }
                    values["level"]?.toFloatOrNull()?.roundToInt()?.coerceIn(1, 5)?.let { spec.level = it }
                    openTraderBuilder(plugin, player, draft)
                }
            },
            closed = { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } },
        )
    }

    private fun openTraderBehaviorForm(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft) {
        val spec = draft.spec
        BedrockForms.custom(
            player = player,
            title = "Name & Behavior • ${spec.key}",
            content = "§7MiniMessage colors work in the name (e.g. <gold>Bob). Leave blank for no name.",
            fields = listOf(
                BedrockForms.Field.Text("name", Component.text("Display name"), spec.name ?: "", "<gold>Bob"),
                BedrockForms.Field.Toggle("stay", Component.text("Stay in place (no AI)"), spec.stayInPlace),
                BedrockForms.Field.Toggle("invulnerable", Component.text("Can't be hurt"), spec.invulnerable),
                BedrockForms.Field.Toggle("silent", Component.text("Silent"), spec.silent),
                BedrockForms.Field.Toggle("despawn", Component.text("Never despawns"), spec.neverDespawn),
            ),
            onSubmit = { values ->
                onPlayer(plugin, player) {
                    spec.name = values["name"]?.trim()?.takeIf { it.isNotEmpty() }
                    spec.stayInPlace = values["stay"].toBoolean()
                    spec.invulnerable = values["invulnerable"].toBoolean()
                    spec.silent = values["silent"].toBoolean()
                    spec.neverDespawn = values["despawn"].toBoolean()
                    openTraderBuilder(plugin, player, draft)
                }
            },
            closed = { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } },
        )
    }

    private fun openTraderTradesList(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft) {
        val traders = plugin.traders
        val spec = draft.spec
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("§a+ Add trade", "Create a new trade using held items") {
            onPlayer(plugin, player) {
                spec.trades += TradeSpec()
                openTradeEditor(plugin, player, draft, spec.trades.lastIndex)
            }
        }
        spec.trades.forEachIndexed { index, trade ->
            val uses = if (trade.maxUses == TradeSpec.UNLIMITED) "unlimited" else "${trade.maxUses} uses"
            val sub = if (trade.complete) "$uses · ${if (trade.fixedPrice) "fixed price" else "dynamic price"}"
            else "§cIncomplete (needs Cost 1 and Result)"
            buttons += BedrockForms.Button("#${index + 1} ${traders.tradeText(trade)}", sub) {
                onPlayer(plugin, player) { openTradeEditor(plugin, player, draft, index) }
            }
        }
        buttons += BedrockForms.Button("§e◀ Back to builder") { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } }
        val content = if (spec.trades.isEmpty()) "§7No trades yet. Hold an item and add a trade."
        else "§7Tap a trade to edit it, reorder it, or remove it."
        BedrockForms.simple(player, "Trades • ${spec.key}", content, buttons)
    }

    private fun openTradeEditor(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, index: Int, notice: String? = null) {
        val spec = draft.spec
        val trade = spec.trades.getOrNull(index) ?: return openTraderTradesList(plugin, player, draft)
        val n = index + 1
        fun itemDesc(stack: ItemStack?, empty: String) = stack?.let {
            "${it.amount}x ${PlainTextComponentSerializer.plainText().serialize(it.effectiveName())}"
        } ?: empty
        val uses = if (trade.maxUses == TradeSpec.UNLIMITED) "unlimited" else "${trade.maxUses}"
        val content = buildString {
            if (!notice.isNullOrBlank()) append("§c$notice\n\n")
            append("§7Hold an item in your main hand and tap a slot to copy its exact stack.\n")
            append("\n§7Cost 1: §f${itemDesc(trade.cost1, "§cnot set")}")
            append("\n§7Cost 2: §f${itemDesc(trade.cost2, "§8none")}")
            append("\n§7Result: §f${itemDesc(trade.result, "§cnot set")}")
            append("\n§7Uses: §b$uses §7· XP: §b${trade.villagerXp} §7· Fixed price: §f${if (trade.fixedPrice) "ON" else "OFF"}")
        }
        fun setFromHand(setter: (ItemStack) -> Unit) = onPlayer(plugin, player) {
            val held = player.inventory.itemInMainHand.takeUnless { it.type.isAir }?.clone()
            if (held == null) openTradeEditor(plugin, player, draft, index, "Hold an item in your main hand first.")
            else { setter(held); openTradeEditor(plugin, player, draft, index) }
        }
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("Set Cost 1 from hand", itemDesc(trade.cost1, "Not set")) { setFromHand { trade.cost1 = it } }
        buttons += BedrockForms.Button("Set Cost 2 from hand", itemDesc(trade.cost2, "Optional")) { setFromHand { trade.cost2 = it } }
        if (trade.cost2 != null) {
            buttons += BedrockForms.Button("Clear Cost 2") {
                onPlayer(plugin, player) { trade.cost2 = null; openTradeEditor(plugin, player, draft, index) }
            }
        }
        buttons += BedrockForms.Button("Set Result from hand", itemDesc(trade.result, "Not set")) { setFromHand { trade.result = it } }
        buttons += BedrockForms.Button("Uses, XP & Fixed price", "Uses: $uses · XP: ${trade.villagerXp}") {
            onPlayer(plugin, player) { openTradeSettingsForm(plugin, player, draft, index) }
        }
        if (index > 0) {
            buttons += BedrockForms.Button("Move up") {
                onPlayer(plugin, player) {
                    spec.trades.add(index - 1, spec.trades.removeAt(index))
                    openTradeEditor(plugin, player, draft, index - 1)
                }
            }
        }
        if (index < spec.trades.lastIndex) {
            buttons += BedrockForms.Button("Move down") {
                onPlayer(plugin, player) {
                    spec.trades.add(index + 1, spec.trades.removeAt(index))
                    openTradeEditor(plugin, player, draft, index + 1)
                }
            }
        }
        buttons += BedrockForms.Button("§cRemove trade") {
            onPlayer(plugin, player) {
                spec.trades.removeAt(index)
                openTraderTradesList(plugin, player, draft)
            }
        }
        buttons += BedrockForms.Button("§e◀ Back to trades") {
            onPlayer(plugin, player) { openTraderTradesList(plugin, player, draft) }
        }
        BedrockForms.simple(player, "Trade #$n • ${spec.key}", content, buttons)
    }

    private fun openTradeSettingsForm(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, index: Int) {
        val trade = draft.spec.trades.getOrNull(index) ?: return openTraderTradesList(plugin, player, draft)
        val unlimited = trade.maxUses == TradeSpec.UNLIMITED
        val currentUses = if (unlimited) "16" else trade.maxUses.toString()
        BedrockForms.custom(
            player = player,
            title = "Trade #${index + 1} Settings",
            fields = listOf(
                BedrockForms.Field.Toggle("unlimited", Component.text("Unlimited uses (recommended)"), unlimited),
                BedrockForms.Field.Text("uses", Component.text("Max uses (if not unlimited)"), currentUses, "16"),
                BedrockForms.Field.Text("xp", Component.text("Villager XP"), trade.villagerXp.toString(), "0"),
                BedrockForms.Field.Toggle("fixed", Component.text("Fixed price (no discounts/demand)"), trade.fixedPrice),
            ),
            onSubmit = { values ->
                onPlayer(plugin, player) {
                    var error: String? = null
                    if (values["unlimited"].toBoolean()) {
                        trade.maxUses = TradeSpec.UNLIMITED
                    } else {
                        val parsed = values["uses"]?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                        if (parsed != null) trade.maxUses = parsed else error = "Uses must be a number above 0."
                    }
                    val xp = values["xp"]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
                    if (xp != null) trade.villagerXp = xp else error = error ?: "XP must be 0 or more."
                    trade.fixedPrice = values["fixed"].toBoolean()
                    openTradeEditor(plugin, player, draft, index, error)
                }
            },
            closed = { onPlayer(plugin, player) { openTradeEditor(plugin, player, draft, index) } },
        )
    }

    private fun onOff(on: Boolean) = if (on) "on" else "off"
    private fun prettyKey(key: NamespacedKey) = key.key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
}
