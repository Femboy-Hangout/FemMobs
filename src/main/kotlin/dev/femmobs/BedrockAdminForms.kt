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
        val scheduleText = if (plugin.schedule.enabled) t("admin.bedrock.schedule-on", "minutes" to plugin.schedule.everyMinutes) else onOffText(false)
        val content = buildString {
            append("§7${t("admin.menu.info.schedule")}: §f$scheduleText")
            append("\n§7${t("admin.bedrock.bridge")}: §f${Bedrock.summary()}")
        }
        BedrockForms.simple(player, t("admin.menu.info.name", "version" to plugin.pluginMeta.version), content, listOf(
            BedrockForms.Button(t("admin.menu.events.name"), t("admin.bedrock.events-about", "count" to plugin.eventSpecs.size, "bosses" to bossBattles, "running" to plugin.events.running.size)) {
                onPlayer(plugin, player) { openEventList(plugin, player) }
            },
            BedrockForms.Button(t("admin.menu.mobs.name"), t("admin.bedrock.mobs-about", "count" to plugin.allProfiles().size, "bosses" to bosses)) {
                onPlayer(plugin, player) { openMobList(plugin, player) }
            },
            BedrockForms.Button(t("admin.menu.traders.name"), t("admin.bedrock.traders-about", "count" to plugin.traders.count)) {
                onPlayer(plugin, player) { openTraderList(plugin, player, back = { openMainMenu(plugin, player) }) }
            },
            BedrockForms.Button(t("admin.menu.world.name"), t("admin.bedrock.world-about", "structures" to onOffText(plugin.structureSettings.enabled), "stacking" to onOffText(plugin.stackSettings.enabled))) {
                onPlayer(plugin, player) { openWorldForm(plugin, player) }
            },
            BedrockForms.Button(t("admin.bedrock.chest-menu"), t("admin.bedrock.chest-menu-about")) {
                onPlayer(plugin, player) { plugin.openChestMainMenu(player) }
            },
        ))
    }

    private fun openEventList(plugin: FemMobsPlugin, player: Player) {
        val ordered = plugin.eventSpecs.values.sortedBy { it.difficulty.ordinal }
        val buttons = mutableListOf<BedrockForms.Button>()
        ordered.forEach { spec ->
            val running = plugin.events.statusOf(spec.key)
            val sub = if (running != null) "§c${t("admin.menu.event.running", "status" to running)}" else "§7${t("admin.bedrock.event-idle", "kind" to eventKind(spec))}"
            buttons += BedrockForms.Button(spec.name, sub) {
                onPlayer(plugin, player) { openEventAction(plugin, player, spec.key) }
            }
        }
        buttons += BedrockForms.Button("§e◀ ${t("admin.menu.back-to-menu")}") { onPlayer(plugin, player) { openMainMenu(plugin, player) } }
        BedrockForms.simple(player, t("admin.menu.sub-title", "title" to t("admin.menu.events.name")), t("admin.bedrock.events-tap"), buttons)
    }

    private fun openEventAction(plugin: FemMobsPlugin, player: Player, eventKey: String) {
        val spec = plugin.eventSpecs[eventKey] ?: return openEventList(plugin, player)
        val running = plugin.events.statusOf(spec.key)
        val content = buildString {
            append("§7${t("admin.menu.trader.type")}: §f${eventKind(spec)}")
            spec.boss?.let { boss ->
                val hp = boss.attributes[Attribute.MAX_HEALTH] ?: boss.health
                append("\n§7${t(if (spec.difficulty == Difficulty.BOSS) "admin.menu.event.boss" else "admin.menu.event.led-by")}: " +
                    "§f${boss.name}${hp?.let { t("admin.menu.event.health-suffix", "health" to it.roundToInt()) } ?: ""}")
            }
            append("\n§7${t("admin.menu.event.mobs")}: §f${spec.rosterText()}")
            append("\n§7${t("admin.menu.event.lasts")}: §f" + t(if (spec.mode == EventMode.FIXED) "admin.bedrock.lasts-fixed" else "admin.menu.event.lasts-timed",
                "time" to EventFeature.humanTime(spec.durationSeconds), "mobs" to spec.mobs))
            spec.rewards?.let { append("\n§7${t("admin.menu.event.rewards")}: §f${t("admin.bedrock.rewards-value", "players" to it.minPlayers)}") }
            append("\n§7${t("admin.bedrock.status")}: " + if (running != null) "§c${t("admin.menu.event.running", "status" to running)}" else "§8${t("admin.menu.event.idle")}")
        }
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("§a${t("admin.bedrock.start-here")}", t("admin.bedrock.start-here-about", "max" to plugin.maxEventRadius)) {
            onPlayer(plugin, player) { openEventRadiusForm(plugin, player, spec) }
        }
        if (plugin.events.isRunning(spec.key)) {
            buttons += BedrockForms.Button("§c${t("admin.menu.radius.stop")}", t("admin.bedrock.stop-about")) {
                onPlayer(plugin, player) { plugin.events.stop(player, spec.key) }
            }
        }
        buttons += BedrockForms.Button("§e◀ ${t("admin.menu.back-to-events")}") { onPlayer(plugin, player) { openEventList(plugin, player) } }
        BedrockForms.simple(player, t("admin.menu.sub-title", "title" to spec.name), content, buttons)
    }

    private fun openEventRadiusForm(plugin: FemMobsPlugin, player: Player, spec: EventSpec) {
        val maxRadius = plugin.maxEventRadius.coerceAtLeast(5)
        val defaultRadius = 25.coerceIn(5, maxRadius)
        BedrockForms.custom(
            player = player,
            title = t("admin.bedrock.start-title", "event" to spec.name),
            content = "§7${t("admin.bedrock.start-about")}",
            fields = listOf(
                BedrockForms.Field.Slider("radius", Component.text(t("admin.bedrock.radius")), 5f, maxRadius.toFloat(), 5f, defaultRadius.toFloat()),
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
                abilities.isNotEmpty() -> "§6${t("admin.menu.mob.boss")}"
                profile.boss != null -> "§6${t("admin.menu.mob.mini-boss")}"
                profile.key in summoners -> "§5${t("admin.menu.mob.minion")}"
                else -> "§7${t("admin.bedrock.mob")}"
            }
            val hp = (profile.attributes[Attribute.MAX_HEALTH] ?: profile.health)?.let { " · ${t("admin.menu.mob.health-value", "health" to it.roundToInt())}" } ?: ""
            buttons += BedrockForms.Button(profile.name, "$role§7$hp · ${profile.key}") {
                onPlayer(plugin, player) { openMobSpawnForm(plugin, player, profile, summoners[profile.key]) }
            }
        }
        buttons += BedrockForms.Button("§e◀ ${t("admin.menu.back-to-menu")}") { onPlayer(plugin, player) { openMainMenu(plugin, player) } }
        BedrockForms.simple(player, t("admin.menu.sub-title", "title" to t("admin.menu.mobs.name")), t("admin.bedrock.mobs-tap"), buttons)
    }

    private fun openMobSpawnForm(plugin: FemMobsPlugin, player: Player, profile: MobProfile, summonedBy: List<String>?) {
        val maxAmount = minOf(64, plugin.maxMobsPerEvent).coerceAtLeast(1)
        val abilities = profile.boss?.abilities.orEmpty()
        val content = buildString {
            append("§7${t("admin.bedrock.profile")}: §f${profile.key} (${profile.entityType.name.lowercase()})")
            (profile.attributes[Attribute.MAX_HEALTH] ?: profile.health)?.let {
                append("\n§7${t("admin.menu.mob.health")}: §f${t("admin.menu.mob.health-value", "health" to it.roundToInt())}")
            }
            profile.attributes[Attribute.ATTACK_DAMAGE]?.let { append("\n§7${t("admin.menu.mob.damage")}: §f${t("admin.menu.mob.damage-value", "damage" to it)}") }
            profile.xp?.let { append("\n§7${t("admin.menu.mob.xp")}: §f$it") }
            if (abilities.isNotEmpty()) {
                append("\n§7${t("admin.menu.mob.abilities")}: §f" + abilities.joinToString(", ") { a ->
                    a.type.name.lowercase() + (a.effect?.let { " (${it.key.key.replace('_', ' ')})" } ?: "")
                })
            }
            summonedBy?.let { append("\n§7${t("admin.menu.mob.summoned-by")}: §f${it.distinct().joinToString(", ")}") }
        }
        BedrockForms.custom(
            player = player,
            title = t("admin.bedrock.spawn-title", "mob" to profile.name),
            content = content,
            fields = listOf(
                BedrockForms.Field.Slider("amount", Component.text(t("admin.bedrock.amount")), 1f, maxAmount.toFloat(), 1f, 1f),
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
            BedrockForms.Field.Toggle("structures", Component.text(t("admin.bedrock.world-structures")) , s.enabled),
            BedrockForms.Field.Toggle("stacking", Component.text(t("admin.bedrock.world-stacking",
                "natural" to st.max(StackSource.NATURAL), "spawners" to st.max(StackSource.SPAWNER))), st.enabled),
        )
        types.forEach { type ->
            fields += BedrockForms.Field.Toggle("type:${type.key}", Component.text(t("admin.bedrock.world-type", "type" to type.name)), type.enabled)
        }
        val content = "§7${t("admin.bedrock.world-active")}: §f${t("admin.bedrock.world-active-value", "active" to plugin.structures.activeCount,
            "alive" to plugin.structures.aliveTotal, "max" to s.maxMobsTotal, "resting" to plugin.structures.restingCount)}\n" +
            "§7${t("admin.bedrock.world-submit")}"
        BedrockForms.custom(player, t("admin.menu.sub-title", "title" to t("admin.menu.world.name")), content, fields, onSubmit = { values ->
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
                plugin.setConfigValues(player, updates, Msg.text("admin.bedrock.world-updated", "count" to updates.size))
            }
        })
    }

    // ---------------------------------------------------------------- /villager trader builder

    fun openTraderList(plugin: FemMobsPlugin, player: Player, back: (() -> Unit)? = null) {
        val traders = plugin.traders
        val saved = traders.saved.toList()
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button("§a${t("admin.bedrock.trader-create")}", t("admin.bedrock.trader-create-about")) {
            onPlayer(plugin, player) { openNewTraderForm(plugin, player, back) }
        }
        saved.forEach { trader ->
            buttons += BedrockForms.Button(trader.key, t("admin.bedrock.trader-entry", "kind" to traders.describeKind(trader), "trades" to trader.trades.size)) {
                onPlayer(plugin, player) { openTraderActions(plugin, player, trader, back) }
            }
        }
        if (back != null) buttons += BedrockForms.Button("§e◀ ${t("admin.menu.back-to-menu")}") { onPlayer(plugin, player) { back() } }
        val content = if (saved.isEmpty()) "§7${t("admin.bedrock.traders-none")}"
        else "§7${t("admin.bedrock.traders-tap", "count" to saved.size)}"
        BedrockForms.simple(player, t("admin.menu.sub-title", "title" to t("admin.menu.traders.name")), content, buttons)
    }

    private fun openNewTraderForm(plugin: FemMobsPlugin, player: Player, back: (() -> Unit)?) {
        BedrockForms.custom(
            player = player,
            title = t("admin.bedrock.new-trader"),
            content = "§7${t("admin.bedrock.new-trader-about")}",
            fields = listOf(BedrockForms.Field.Text("name", Component.text(t("admin.bedrock.trader-id")), "", t("admin.bedrock.trader-id-example"))),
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
            append("§7${t("admin.menu.trader.type")}: §f${traders.describeKind(spec)}")
            append("\n§7${t("admin.bedrock.display-name")}: §f${traders.displayName(spec)}")
            append("\n§7${t("admin.bedrock.trades-count", "count" to spec.trades.size)}")
            spec.trades.take(6).forEachIndexed { i, trade -> append("\n§7  #${i + 1} §f${traders.tradeText(trade)}") }
            if (spec.trades.size > 6) append("\n§7${t("admin.bedrock.more-trades", "count" to spec.trades.size - 6)}")
        }
        BedrockForms.simple(player, t("admin.bedrock.trader-title", "trader" to spec.key), content, listOf(
            BedrockForms.Button("§a${t("admin.bedrock.spawn-in-front")}") { onPlayer(plugin, player) { traders.spawnSaved(player, spec.key) } },
            BedrockForms.Button(t("admin.bedrock.edit-in-builder")) { onPlayer(plugin, player) { traders.edit(player, spec.key) } },
            BedrockForms.Button(t("admin.bedrock.apply"), t("admin.bedrock.apply-about", "range" to Tuning.current.traderApplyRange)) {
                onPlayer(plugin, player) { traders.applyToTarget(player, spec.key) }
            },
            BedrockForms.Button("§c${t("admin.bedrock.delete")}") {
                onPlayer(plugin, player) {
                    BedrockForms.modal(
                        player = player,
                        title = t("admin.bedrock.delete-title", "trader" to spec.key),
                        content = t("admin.bedrock.delete-about", "trader" to spec.key),
                        yesLabel = "§c${t("admin.bedrock.delete-yes")}",
                        noLabel = t("admin.bedrock.cancel"),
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
            BedrockForms.Button("§e◀ ${t("admin.bedrock.back-to-traders")}") { onPlayer(plugin, player) { openTraderList(plugin, player, back) } },
        ))
    }

    internal fun openTraderBuilder(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, notice: String? = null) {
        val traders = plugin.traders
        val spec = draft.spec
        val flags = listOfNotNull(
            t("admin.bedrock.flag-stay").takeIf { spec.stayInPlace },
            t("admin.bedrock.flag-invulnerable").takeIf { spec.invulnerable },
            t("admin.bedrock.flag-silent").takeIf { spec.silent },
            t("admin.bedrock.flag-despawn").takeIf { spec.neverDespawn },
        ).joinToString(", ").ifEmpty { t("admin.bedrock.none") }
        val incomplete = spec.trades.count { !it.complete }
        val content = buildString {
            if (!notice.isNullOrBlank()) append("§c$notice\n\n")
            append("§7${t("admin.menu.trader.type")}: §f${traders.describeKind(spec)}")
            append("\n§7${t("admin.bedrock.name")}: §f${spec.name?.let { MiniText.plain(it) } ?: t("admin.bedrock.none")}")
            append("\n§7${t("admin.bedrock.behavior")}: §f$flags")
            append("\n§7${t("admin.menu.trader.trades")}: §f${spec.trades.size}" + if (incomplete > 0) " §c${t("admin.bedrock.incomplete-count", "count" to incomplete)}" else "")
        }
        BedrockForms.simple(player, t("admin.bedrock.builder-title", "trader" to spec.key), content, listOf(
            BedrockForms.Button(t("admin.bedrock.appearance"), traders.describeKind(spec)) {
                onPlayer(plugin, player) { openTraderAppearanceForm(plugin, player, draft) }
            },
            BedrockForms.Button(t("admin.bedrock.name-behavior"), "${spec.name?.let { MiniText.plain(it) } ?: t("admin.bedrock.no-name")} · $flags") {
                onPlayer(plugin, player) { openTraderBehaviorForm(plugin, player, draft) }
            },
            BedrockForms.Button(
                t("admin.bedrock.trades-button", "count" to spec.trades.size),
                if (incomplete > 0) "§c${t("admin.bedrock.trades-incomplete", "count" to incomplete)}" else t("admin.bedrock.trades-about"),
            ) {
                onPlayer(plugin, player) { openTraderTradesList(plugin, player, draft) }
            },
            BedrockForms.Button(t("admin.bedrock.preview"), t("admin.bedrock.preview-about")) {
                onPlayer(plugin, player) {
                    traders.spawnDraft(player, spec)
                    openTraderBuilder(plugin, player, draft)
                }
            },
            BedrockForms.Button("§a${t("admin.bedrock.save")}", t("admin.bedrock.save-about")) {
                onPlayer(plugin, player) {
                    val error = traders.saveDraft(player, draft)
                    if (error != null) openTraderBuilder(plugin, player, draft, error)
                    else openTraderSavedForm(plugin, player, spec.key)
                }
            },
            BedrockForms.Button("§c${t("admin.bedrock.discard")}") {
                onPlayer(plugin, player) {
                    BedrockForms.modal(
                        player = player,
                        title = t("admin.bedrock.discard-title", "trader" to spec.key),
                        content = t("admin.bedrock.discard-about", "trader" to spec.key),
                        yesLabel = "§c${t("admin.bedrock.discard-yes")}",
                        noLabel = t("admin.bedrock.keep-editing"),
                        onYes = { onPlayer(plugin, player) { traders.discardDraft(player) } },
                        onNo = { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } },
                    )
                }
            },
        ))
    }

    private fun openTraderSavedForm(plugin: FemMobsPlugin, player: Player, key: String) {
        BedrockForms.simple(player, t("admin.bedrock.saved-title", "trader" to key), "§a${t("admin.bedrock.saved-about", "trader" to key)}", listOf(
            BedrockForms.Button("§a${t("admin.bedrock.spawn-now")}", t("admin.bedrock.spawn-now-about")) { onPlayer(plugin, player) { plugin.traders.spawnSaved(player, key) } },
            BedrockForms.Button(t("admin.bedrock.edit-again")) { onPlayer(plugin, player) { plugin.traders.edit(player, key) } },
            BedrockForms.Button(t("admin.bedrock.done")) {},
        ))
    }

    private fun openTraderAppearanceForm(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft) {
        val spec = draft.spec
        val professions = TraderSpec.professions()
        val biomes = TraderSpec.biomes()
        val kindOptions = listOf("villager" to Component.text(t("admin.traders.villager")), "wandering" to Component.text(t("admin.traders.wandering")))
        val profOptions = professions.map { it.toString() to Component.text(prettyKey(it)) }
        val biomeOptions = biomes.map { it.toString() to Component.text(prettyKey(it)) }
        BedrockForms.custom(
            player = player,
            title = t("admin.bedrock.appearance-title", "trader" to spec.key),
            content = "§7${t("admin.bedrock.appearance-about")}",
            fields = listOf(
                BedrockForms.Field.Select("kind", Component.text(t("admin.bedrock.kind")), kindOptions, if (spec.kind == TraderKind.WANDERING_TRADER) 1 else 0),
                BedrockForms.Field.Select("profession", Component.text(t("admin.bedrock.profession")), profOptions, professions.indexOf(spec.profession).coerceAtLeast(0)),
                BedrockForms.Field.Select("biome", Component.text(t("admin.bedrock.biome")), biomeOptions, biomes.indexOf(spec.biome).coerceAtLeast(0)),
                BedrockForms.Field.Slider("level", Component.text(t("admin.bedrock.level")), 1f, 5f, 1f, spec.level.toFloat()),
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
            title = t("admin.bedrock.behavior-title", "trader" to spec.key),
            content = "§7${t("admin.bedrock.behavior-about", "example" to "<gold>Bob")}",
            fields = listOf(
                BedrockForms.Field.Text("name", Component.text(t("admin.bedrock.display-name")), spec.name ?: "", "<gold>Bob"),
                BedrockForms.Field.Toggle("stay", Component.text(t("admin.bedrock.stay")), spec.stayInPlace),
                BedrockForms.Field.Toggle("invulnerable", Component.text(t("admin.bedrock.invulnerable")), spec.invulnerable),
                BedrockForms.Field.Toggle("silent", Component.text(t("admin.bedrock.silent")), spec.silent),
                BedrockForms.Field.Toggle("despawn", Component.text(t("admin.bedrock.despawn")), spec.neverDespawn),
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
        buttons += BedrockForms.Button("§a${t("admin.bedrock.add-trade")}", t("admin.bedrock.add-trade-about")) {
            onPlayer(plugin, player) {
                spec.trades += TradeSpec()
                openTradeEditor(plugin, player, draft, spec.trades.lastIndex)
            }
        }
        spec.trades.forEachIndexed { index, trade ->
            val uses = if (trade.maxUses == TradeSpec.UNLIMITED) t("admin.bedrock.unlimited") else t("admin.bedrock.uses-count", "uses" to trade.maxUses)
            val sub = if (trade.complete) "$uses · ${t(if (trade.fixedPrice) "admin.bedrock.fixed-price" else "admin.bedrock.dynamic-price")}"
            else "§c${t("admin.bedrock.incomplete")}"
            buttons += BedrockForms.Button("#${index + 1} ${traders.tradeText(trade)}", sub) {
                onPlayer(plugin, player) { openTradeEditor(plugin, player, draft, index) }
            }
        }
        buttons += BedrockForms.Button("§e◀ ${t("admin.bedrock.back-to-builder")}") { onPlayer(plugin, player) { openTraderBuilder(plugin, player, draft) } }
        val content = if (spec.trades.isEmpty()) "§7${t("admin.bedrock.trades-none")}"
        else "§7${t("admin.bedrock.trades-tap")}"
        BedrockForms.simple(player, t("admin.bedrock.trades-title", "trader" to spec.key), content, buttons)
    }

    private fun openTradeEditor(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, index: Int, notice: String? = null) {
        val spec = draft.spec
        val trade = spec.trades.getOrNull(index) ?: return openTraderTradesList(plugin, player, draft)
        val n = index + 1
        fun itemDesc(stack: ItemStack?, empty: String) = stack?.let {
            t("units.item", "amount" to it.amount, "item" to PlainTextComponentSerializer.plainText().serialize(it.effectiveName()))
        } ?: empty
        val uses = if (trade.maxUses == TradeSpec.UNLIMITED) t("admin.bedrock.unlimited") else "${trade.maxUses}"
        val content = buildString {
            if (!notice.isNullOrBlank()) append("§c$notice\n\n")
            append("§7${t("admin.bedrock.trade-hold")}\n")
            append("\n§7${t("admin.bedrock.cost1")}: §f${itemDesc(trade.cost1, "§c" + t("admin.bedrock.not-set"))}")
            append("\n§7${t("admin.bedrock.cost2")}: §f${itemDesc(trade.cost2, "§8" + t("admin.bedrock.none"))}")
            append("\n§7${t("admin.bedrock.result")}: §f${itemDesc(trade.result, "§c" + t("admin.bedrock.not-set"))}")
            append("\n§7${t("admin.bedrock.uses")}: §b$uses §7· ${t("admin.bedrock.xp")}: §b${trade.villagerXp} §7· " +
                "${t("admin.bedrock.fixed-price-label")}: §f${t(if (trade.fixedPrice) "admin.tag-on" else "admin.tag-off")}")
        }
        fun setFromHand(setter: (ItemStack) -> Unit) = onPlayer(plugin, player) {
            val held = player.inventory.itemInMainHand.takeUnless { it.type.isAir }?.clone()
            if (held == null) openTradeEditor(plugin, player, draft, index, t("admin.bedrock.hold-item"))
            else { setter(held); openTradeEditor(plugin, player, draft, index) }
        }
        val buttons = mutableListOf<BedrockForms.Button>()
        buttons += BedrockForms.Button(t("admin.bedrock.set-cost1"), itemDesc(trade.cost1, t("admin.bedrock.not-set-button"))) { setFromHand { trade.cost1 = it } }
        buttons += BedrockForms.Button(t("admin.bedrock.set-cost2"), itemDesc(trade.cost2, t("admin.bedrock.optional"))) { setFromHand { trade.cost2 = it } }
        if (trade.cost2 != null) {
            buttons += BedrockForms.Button(t("admin.bedrock.clear-cost2")) {
                onPlayer(plugin, player) { trade.cost2 = null; openTradeEditor(plugin, player, draft, index) }
            }
        }
        buttons += BedrockForms.Button(t("admin.bedrock.set-result"), itemDesc(trade.result, t("admin.bedrock.not-set-button"))) { setFromHand { trade.result = it } }
        buttons += BedrockForms.Button(t("admin.bedrock.trade-settings"), "${t("admin.bedrock.uses")}: $uses · ${t("admin.bedrock.xp")}: ${trade.villagerXp}") {
            onPlayer(plugin, player) { openTradeSettingsForm(plugin, player, draft, index) }
        }
        if (index > 0) {
            buttons += BedrockForms.Button(t("admin.bedrock.move-up")) {
                onPlayer(plugin, player) {
                    spec.trades.add(index - 1, spec.trades.removeAt(index))
                    openTradeEditor(plugin, player, draft, index - 1)
                }
            }
        }
        if (index < spec.trades.lastIndex) {
            buttons += BedrockForms.Button(t("admin.bedrock.move-down")) {
                onPlayer(plugin, player) {
                    spec.trades.add(index + 1, spec.trades.removeAt(index))
                    openTradeEditor(plugin, player, draft, index + 1)
                }
            }
        }
        buttons += BedrockForms.Button("§c${t("admin.bedrock.remove-trade")}") {
            onPlayer(plugin, player) {
                spec.trades.removeAt(index)
                openTraderTradesList(plugin, player, draft)
            }
        }
        buttons += BedrockForms.Button("§e◀ ${t("admin.bedrock.back-to-trades")}") {
            onPlayer(plugin, player) { openTraderTradesList(plugin, player, draft) }
        }
        BedrockForms.simple(player, t("admin.bedrock.trade-title", "number" to n, "trader" to spec.key), content, buttons)
    }

    private fun openTradeSettingsForm(plugin: FemMobsPlugin, player: Player, draft: TraderFeature.Draft, index: Int) {
        val trade = draft.spec.trades.getOrNull(index) ?: return openTraderTradesList(plugin, player, draft)
        val unlimited = trade.maxUses == TradeSpec.UNLIMITED
        val currentUses = if (unlimited) "16" else trade.maxUses.toString()
        BedrockForms.custom(
            player = player,
            title = t("admin.bedrock.settings-title", "number" to index + 1),
            fields = listOf(
                BedrockForms.Field.Toggle("unlimited", Component.text(t("admin.bedrock.settings-unlimited")), unlimited),
                BedrockForms.Field.Text("uses", Component.text(t("admin.bedrock.settings-uses")), currentUses, "16"),
                BedrockForms.Field.Text("xp", Component.text(t("admin.bedrock.settings-xp")), trade.villagerXp.toString(), "0"),
                BedrockForms.Field.Toggle("fixed", Component.text(t("admin.bedrock.settings-fixed")), trade.fixedPrice),
            ),
            onSubmit = { values ->
                onPlayer(plugin, player) {
                    var error: String? = null
                    if (values["unlimited"].toBoolean()) {
                        trade.maxUses = TradeSpec.UNLIMITED
                    } else {
                        val parsed = values["uses"]?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                        if (parsed != null) trade.maxUses = parsed else error = t("admin.traders.bad-uses")
                    }
                    val xp = values["xp"]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
                    if (xp != null) trade.villagerXp = xp else error = error ?: t("admin.bedrock.bad-xp")
                    trade.fixedPrice = values["fixed"].toBoolean()
                    openTradeEditor(plugin, player, draft, index, error)
                }
            },
            closed = { onPlayer(plugin, player) { openTradeEditor(plugin, player, draft, index) } },
        )
    }

    /** "Hard invasion", "Boss battle". */
    private fun eventKind(spec: EventSpec) =
        t(if (spec.difficulty == Difficulty.BOSS) "admin.menu.event.boss-battle" else "admin.menu.event.invasion", "difficulty" to spec.difficulty.label)
    private fun prettyKey(key: NamespacedKey) = key.key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
}
