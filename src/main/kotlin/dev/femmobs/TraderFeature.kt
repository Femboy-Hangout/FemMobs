package dev.femmobs

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.suggestion.SuggestionProvider
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.command.CommandSender
import org.bukkit.entity.AbstractVillager
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.VillagerAcquireTradeEvent
import org.bukkit.event.entity.VillagerCareerChangeEvent
import org.bukkit.inventory.ItemStack
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level

/**
 * Custom villager / wandering trader builder. Traders are built step by step in chat with clickable
 * buttons, saved to traders.yml, and spawned in front of the player.
 */
class TraderFeature(private val plugin: FemMobsPlugin, dataFolder: File) : Listener {
    internal enum class Step(private val key: String) {
        TYPE("admin.traders.step-type"), PROFESSION("admin.traders.step-profession"), LOOK("admin.traders.step-look"),
        LEVEL("admin.traders.step-level"), BEHAVIOR("admin.traders.step-behavior"), TRADES("admin.traders.step-trades"),
        REVIEW("admin.traders.step-review");

        val title: String get() = t(key)
    }

    internal class Draft(val spec: TraderSpec, val isNew: Boolean) {
        @Volatile var step = Step.TYPE
        /** Index of the trade being edited on the Trades step, or null for the trade list. */
        @Volatile var editing: Int? = null
    }

    private val store = TraderStore(File(dataFolder, "traders.yml"))
    private val lock = Any()
    @Volatile private var traders: Map<String, TraderSpec> = emptyMap()
    private val drafts = ConcurrentHashMap<UUID, Draft>()

    fun load() {
        traders = store.load()
    }

    val count: Int get() = traders.size

    val saved: Collection<TraderSpec> get() = traders.values

    /** The trader's name without colors, or its key. */
    fun displayName(spec: TraderSpec): String = spec.name?.let { MiniMessage.miniMessage().stripTags(it) } ?: spec.key

    /** "5x Emerald + 1x Book → 1x Enchanted Book" in plain text, for menus. */
    fun tradeText(trade: TradeSpec): String {
        fun item(stack: ItemStack?) = stack?.let { t("units.item", "amount" to it.amount, "item" to PlainTextComponentSerializer.plainText().serialize(it.effectiveName())) } ?: "?"
        return item(trade.cost1) + (trade.cost2?.let { " + " + item(it) } ?: "") + " → " + item(trade.result)
    }

    // ---------------------------------------------------------------- commands

    private val traderSuggestions = SuggestionProvider<CommandSourceStack> { _, builder ->
        traders.keys.filter { it.startsWith(builder.remainingLowerCase) }.forEach(builder::suggest)
        builder.buildFuture()
    }

    fun command(): LiteralArgumentBuilder<CommandSourceStack> = Commands.literal("trader")
        .executes { ctx -> overview(ctx.source.sender); 1 }
        .then(Commands.literal("create").then(Commands.argument("name", StringArgumentType.word())
            .executes { ctx -> asPlayer(ctx.source.sender) { create(it, StringArgumentType.getString(ctx, "name")) } }))
        .then(Commands.literal("edit").then(Commands.argument("name", StringArgumentType.word()).suggests(traderSuggestions)
            .executes { ctx -> asPlayer(ctx.source.sender) { edit(it, StringArgumentType.getString(ctx, "name")) } }))
        .then(Commands.literal("spawn").then(Commands.argument("name", StringArgumentType.word()).suggests(traderSuggestions)
            .executes { ctx -> asPlayer(ctx.source.sender) { spawnSaved(it, StringArgumentType.getString(ctx, "name")) } }))
        .then(Commands.literal("apply").then(Commands.argument("name", StringArgumentType.word()).suggests(traderSuggestions)
            .executes { ctx -> asPlayer(ctx.source.sender) { applyToTarget(it, StringArgumentType.getString(ctx, "name")) } }))
        .then(Commands.literal("delete").then(Commands.argument("name", StringArgumentType.word()).suggests(traderSuggestions)
            .executes { ctx -> delete(ctx.source.sender, StringArgumentType.getString(ctx, "name")); 1 }))
        .then(Commands.literal("list").executes { ctx -> list(ctx.source.sender); 1 })
        // Builder actions; the chat buttons run these.
        .then(Commands.literal("b").then(Commands.argument("action", StringArgumentType.greedyString())
            .executes { ctx -> asPlayer(ctx.source.sender) { builderAction(it, StringArgumentType.getString(ctx, "action")) } }))

    /**
     * Runs [action] on the player's own thread, which owns their inventory and surroundings: right away when
     * the command is already there (always on Paper), otherwise via the player's scheduler (Folia).
     * Any error is reported in chat and logged instead of disappearing.
     */
    private fun asPlayer(sender: CommandSender, action: (Player) -> Unit): Int {
        if (sender !is Player) { sender.reply("admin.traders.only-players"); return 0 }
        val guarded = {
            try {
                action(sender)
            } catch (error: Throwable) {
                plugin.logger.log(Level.WARNING, "Trader command failed for ${sender.name}", error)
                sender.sendMessage(Texts.parse("admin.traders.command-failed", "error" to error).colorIfAbsent(Msg.ERROR_COLOR))
            }
        }
        if (Bukkit.isOwnedByCurrentRegion(sender)) guarded()
        else if (sender.scheduler.run(plugin, { guarded() }, null) == null) plugin.logger.warning("Could not schedule trader command for ${sender.name}.")
        return 1
    }

    private fun overview(sender: CommandSender) {
        val draft = (sender as? Player)?.let { drafts[it.uniqueId] }
        if (draft != null) { render(sender, draft); return }
        if (sender is Player && Bedrock.isBedrock(sender) && BedrockForms.usable()) {
            BedrockAdminForms.openTraderList(plugin, sender)
            return
        }
        sender.sendMessage(Msg.text("admin.traders.title", "count" to traders.size, tone = Msg.Tone.INFO))
        listOf(
            "/villager create <name>" to "admin.traders.help-create",
            "/villager edit <name>" to "admin.traders.help-edit",
            "/villager spawn <name>" to "admin.traders.help-spawn",
            "/villager apply <name>" to "admin.traders.help-apply",
            "/villager list" to "admin.traders.help-list",
            "/villager delete <name>" to "admin.traders.help-delete",
        ).forEach { (command, key) -> sender.sendMessage(Msg.commandText(command, key)) }
    }

    private fun list(sender: CommandSender) {
        if (sender is Player && Bedrock.isBedrock(sender) && BedrockForms.usable()) {
            BedrockAdminForms.openTraderList(plugin, sender)
            return
        }
        if (traders.isEmpty()) { sender.reply("admin.traders.none", "command" to "/villager create <name>"); return }
        sender.sendMessage(Msg.text("admin.traders.list-title", "count" to traders.size, tone = Msg.Tone.INFO))
        traders.values.forEach { trader ->
            sender.sendMessage(join(
                Component.text("  ▸", Msg.PINK_COLOR),
                Component.text(trader.key, NamedTextColor.WHITE),
                Component.text("— " + t("admin.traders.list-entry", "kind" to describeKind(trader), "trades" to trader.trades.size), Msg.MUTED_COLOR),
                button(t("admin.traders.spawn"), "/villager spawn ${trader.key}", t("admin.traders.spawn-hover")),
                button(t("admin.traders.edit"), "/villager edit ${trader.key}", t("admin.traders.edit-hover")),
            ))
        }
    }

    internal fun create(player: Player, rawName: String) {
        plugin.logger.info("[trader] ${player.name} is creating trader '$rawName'.")
        val key = rawName.lowercase()
        if (!KEY_PATTERN.matches(key)) { player.reply("admin.traders.bad-name"); return }
        if (key in traders) { player.reply("admin.traders.exists", "trader" to key); return }
        val draft = Draft(TraderSpec(key), isNew = true)
        drafts[player.uniqueId] = draft
        render(player, draft)
    }

    internal fun edit(player: Player, rawName: String) {
        val saved = traders[rawName.lowercase()] ?: return player.reply("admin.traders.unknown", "trader" to rawName)
        val draft = Draft(saved.deepCopy(), isNew = false)
        drafts[player.uniqueId] = draft
        render(player, draft)
    }

    internal fun delete(sender: CommandSender, rawName: String) {
        val key = rawName.lowercase()
        synchronized(lock) {
            if (key !in traders) { sender.reply("admin.traders.unknown-short", "trader" to key); return }
            traders = LinkedHashMap(traders).also { it.remove(key) }
            store.save(traders.values)
        }
        sender.reply("admin.traders.deleted", "trader" to key)
    }

    internal fun spawnSaved(player: Player, rawName: String) {
        val spec = traders[rawName.lowercase()] ?: return player.reply("admin.traders.unknown", "trader" to rawName)
        spawn(player, spec)
    }

    internal fun spawnDraft(player: Player, spec: TraderSpec) = spawn(player, spec)

    private fun spawn(player: Player, spec: TraderSpec) {
        val label = spec.name?.let { MiniMessage.miniMessage().stripTags(it) } ?: spec.key
        plugin.spawnInFront(player, label, 1) { location ->
            @Suppress("UNCHECKED_CAST")
            val type = spec.entityClass as Class<AbstractVillager>
            location.world.spawn(location, type, false) { spec.applyTo(it) }
        }
    }

    internal fun applyToTarget(player: Player, rawName: String) {
        val spec = traders[rawName.lowercase()] ?: return player.reply("admin.traders.unknown", "trader" to rawName)
        val target = player.getTargetEntity(Tuning.current.traderApplyRange) as? AbstractVillager
            ?: return player.reply("admin.traders.apply-look", "range" to Tuning.current.traderApplyRange)
        if (target is Villager && (target.profession.key.key == "none" || target.profession.key.key == "nitwit")) {
            return player.reply("admin.traders.apply-jobless", "trader" to spec.key)
        }
        target.scheduler.run(plugin, {
            if (target is Villager && target.villagerExperience == 0) target.villagerExperience = 1 // keeps its job
            spec.applyTrades(target)
            plugin.tellText(player, "admin.traders.applied", "trader" to spec.key, "trades" to spec.trades.count { it.complete })
        }, null)
    }

    // ---------------------------------------------------------------- builder actions

    private fun builderAction(player: Player, input: String) {
        val draft = drafts[player.uniqueId]
            ?: return player.reply("admin.traders.no-draft", "command" to "/villager create <name>")
        val spec = draft.spec
        val args = input.trim().split(" ")
        val error: String? = when (args[0]) {
            "step" -> runCatching { Step.valueOf(args[1]) }.getOrNull()?.let { draft.step = it; draft.editing = null; null } ?: t("admin.traders.unknown-step")
            "next", "back" -> {
                val steps = steps(spec)
                val index = steps.indexOf(draft.step) + if (args[0] == "next") 1 else -1
                draft.step = steps[index.coerceIn(0, steps.size - 1)]
                draft.editing = null
                null
            }
            "type" -> { spec.kind = if (args.getOrNull(1) == "wandering") TraderKind.WANDERING_TRADER else TraderKind.VILLAGER; null }
            "profession" -> NamespacedKey.fromString(args.getOrElse(1) { "" })?.takeIf { it in TraderSpec.professions() }
                ?.let { spec.profession = it; null } ?: t("admin.traders.unknown-profession")
            "look" -> NamespacedKey.fromString(args.getOrElse(1) { "" })?.takeIf { it in TraderSpec.biomes() }
                ?.let { spec.biome = it; null } ?: t("admin.traders.unknown-look")
            "level" -> args.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..5 }?.let { spec.level = it; null } ?: t("admin.traders.bad-level")
            "name" -> {
                val text = input.trim().removePrefix("name").trim()
                if (text.isEmpty()) t("admin.traders.name-missing", "example" to "/villager b name <gold>Bob")
                else { spec.name = text; null }
            }
            "name-clear" -> { spec.name = null; null }
            "toggle" -> when (args.getOrNull(1)) {
                "stay" -> { spec.stayInPlace = !spec.stayInPlace; null }
                "invulnerable" -> { spec.invulnerable = !spec.invulnerable; null }
                "silent" -> { spec.silent = !spec.silent; null }
                "despawn" -> { spec.neverDespawn = !spec.neverDespawn; null }
                else -> t("admin.traders.unknown-setting")
            }
            "trade-add" -> {
                spec.trades += TradeSpec()
                draft.step = Step.TRADES
                draft.editing = spec.trades.lastIndex
                null
            }
            "trade" -> tradeAction(player, draft, args)
            "preview" -> { spawn(player, spec); null }
            "save" -> save(player, draft)
            "discard" -> {
                drafts.remove(player.uniqueId)
                player.sendMessage(Texts.parse("admin.traders.discarded", "trader" to spec.key).colorIfAbsent(Msg.MUTED_COLOR))
                return
            }
            else -> t("admin.traders.unknown-action")
        }
        if (error != null) player.sendMessage(Component.text(error, Msg.ERROR_COLOR))
        if (drafts[player.uniqueId] === draft) render(player, draft)
    }

    private fun tradeAction(player: Player, draft: Draft, args: List<String>): String? {
        val trades = draft.spec.trades
        val index = args.getOrNull(1)?.toIntOrNull()?.minus(1)
        if (index == null || index !in trades.indices) return t("admin.traders.trade-gone")
        val trade = trades[index]
        draft.step = Step.TRADES
        fun held(): ItemStack? = player.inventory.itemInMainHand.takeUnless { it.type.isAir }?.clone()
        return when (args.getOrNull(2)) {
            "edit" -> { draft.editing = index; null }
            "done" -> { draft.editing = null; null }
            "remove" -> { trades.removeAt(index); draft.editing = null; null }
            "up" -> { if (index > 0) trades.add(index - 1, trades.removeAt(index)); null }
            "down" -> { if (index < trades.lastIndex) trades.add(index + 1, trades.removeAt(index)); null }
            "cost1" -> held()?.let { trade.cost1 = it; null } ?: t("admin.traders.hold-item")
            "cost2" -> held()?.let { trade.cost2 = it; null } ?: t("admin.traders.hold-item")
            "cost2-clear" -> { trade.cost2 = null; null }
            "result" -> held()?.let { trade.result = it; null } ?: t("admin.traders.hold-item")
            "unlimited" -> { trade.maxUses = TradeSpec.UNLIMITED; null }
            "uses" -> args.getOrNull(3)?.toIntOrNull()?.takeIf { it > 0 }?.let { trade.maxUses = it; null } ?: t("admin.traders.bad-uses")
            "xp" -> args.getOrNull(3)?.toIntOrNull()?.takeIf { it >= 0 }?.let { trade.villagerXp = it; null } ?: t("admin.bedrock.bad-xp")
            "fixed" -> { trade.fixedPrice = !trade.fixedPrice; null }
            else -> t("admin.traders.unknown-trade-action")
        }
    }

    internal fun saveDraft(player: Player, draft: Draft): String? = save(player, draft, announce = false)

    internal fun discardDraft(player: Player) {
        val removed = drafts.remove(player.uniqueId) ?: return
        player.sendMessage(Texts.parse("admin.traders.discarded", "trader" to removed.spec.key).colorIfAbsent(Msg.MUTED_COLOR))
    }

    private fun save(player: Player, draft: Draft, announce: Boolean = true): String? {
        val spec = draft.spec
        val incomplete = spec.trades.withIndex().filter { !it.value.complete }.map { it.index + 1 }
        if (incomplete.isNotEmpty()) {
            draft.step = Step.TRADES
            return t("admin.traders.save-incomplete", "trades" to incomplete.joinToString(", "))
        }
        if (spec.trades.isEmpty()) { draft.step = Step.TRADES; return t("admin.traders.save-empty") }
        synchronized(lock) {
            if (draft.isNew && spec.key in traders) return t("admin.traders.save-taken", "trader" to spec.key)
            traders = LinkedHashMap(traders).also { it[spec.key] = spec.deepCopy() }
            store.save(traders.values)
        }
        drafts.remove(player.uniqueId)
        if (announce) {
            player.sendMessage(join(
                Texts.parse("admin.traders.saved", "trader" to spec.key).colorIfAbsent(Msg.SUCCESS_COLOR),
                button(t("admin.bedrock.spawn-now"), "/villager spawn ${spec.key}", t("admin.traders.spawn-now-hover")),
                button(t("admin.bedrock.edit-again"), "/villager edit ${spec.key}", t("admin.traders.edit-again-hover")),
            ))
        }
        return null
    }

    // ---------------------------------------------------------------- chat rendering

    private fun steps(spec: TraderSpec): List<Step> =
        if (spec.kind == TraderKind.VILLAGER) Step.entries
        else listOf(Step.TYPE, Step.BEHAVIOR, Step.TRADES, Step.REVIEW)

    private fun render(player: Player, draft: Draft) {
        if (Bedrock.isBedrock(player) && BedrockForms.usable()) {
            BedrockAdminForms.openTraderBuilder(plugin, player, draft)
            return
        }
        val spec = draft.spec
        val steps = steps(spec)
        if (draft.step !in steps) draft.step = Step.TYPE
        val lines = mutableListOf<Component>()
        lines += Component.empty()
        lines += Component.text(t("admin.traders.header", "trader" to spec.key), Msg.PINK_COLOR).decorate(TextDecoration.BOLD)
            .append(Component.text(t("admin.traders.step-count", "step" to steps.indexOf(draft.step) + 1, "steps" to steps.size), Msg.MUTED_COLOR)
                .decoration(TextDecoration.BOLD, false))
        // Clickable step bar: jump straight to any part.
        lines += Component.join(JoinConfiguration.separator(Component.text(" › ", NamedTextColor.DARK_GRAY)), steps.map { step ->
            val current = step == draft.step
            Component.text(step.title, if (current) Msg.PINK_COLOR else Msg.MUTED_COLOR)
                .decoration(TextDecoration.UNDERLINED, current)
                .clickEvent(ClickEvent.runCommand("$B step ${step.name}"))
                .hoverEvent(HoverEvent.showText(Component.text(t("admin.traders.go-to", "step" to step.title))))
        })
        lines += Component.empty()
        lines += when (draft.step) {
            Step.TYPE -> listOf(
                Component.text(t("admin.traders.type-question"), NamedTextColor.WHITE),
                join(
                    option(t("admin.traders.villager"), spec.kind == TraderKind.VILLAGER, "$B type villager", t("admin.traders.villager-hover")),
                    option(t("admin.traders.wandering"), spec.kind == TraderKind.WANDERING_TRADER, "$B type wandering", t("admin.traders.wandering-hover")),
                ),
            )
            Step.PROFESSION -> listOf(
                Component.text(t("admin.traders.profession-question"), NamedTextColor.WHITE),
                join(TraderSpec.professions().map { key -> option(pretty(key), spec.profession == key, "$B profession $key", key.toString()) }),
            )
            Step.LOOK -> listOf(
                Component.text(t("admin.traders.look-question"), NamedTextColor.WHITE),
                join(TraderSpec.biomes().map { key -> option(pretty(key), spec.biome == key, "$B look $key", key.toString()) }),
            )
            Step.LEVEL -> listOf(
                Component.text(t("admin.traders.level-question"), NamedTextColor.WHITE),
                join(TraderSpec.LEVEL_NAMES.mapIndexed { i, name -> option("${i + 1} $name", spec.level == i + 1, "$B level ${i + 1}", name) }),
            )
            Step.BEHAVIOR -> behaviorLines(spec)
            Step.TRADES -> draft.editing?.takeIf { it in spec.trades.indices }?.let { tradeEditorLines(spec, it) } ?: tradeListLines(spec)
            Step.REVIEW -> reviewLines(spec)
        }
        lines += Component.empty()
        val index = steps.indexOf(draft.step)
        val nav = mutableListOf<Component>()
        if (index > 0) nav += button(t("admin.traders.back"), "$B back", t("admin.traders.back-hover"), NamedTextColor.WHITE)
        if (index < steps.lastIndex) nav += button(t("admin.traders.next"), "$B next", t("admin.traders.next-hover"), NamedTextColor.WHITE)
        nav += button(t("admin.traders.save"), "$B save", t("admin.traders.save-hover"), Msg.SUCCESS_COLOR)
        nav += button(t("admin.bedrock.discard-yes"), "$B discard", t("admin.traders.discard-hover"), Msg.ERROR_COLOR)
        lines += join(nav)
        lines.forEach(player::sendMessage)
        plugin.logger.info("[trader] Showed ${player.name} the ${draft.step.title} step of '${spec.key}' (${lines.size} lines).")
    }

    private fun behaviorLines(spec: TraderSpec): List<Component> {
        val name = spec.name?.let { MiniMessage.miniMessage().deserialize(it) } ?: Component.text(t("admin.bedrock.none"), NamedTextColor.DARK_GRAY)
        fun toggle(label: String, on: Boolean, flag: String, hover: String) = join(
            Component.text("$label: ", NamedTextColor.WHITE),
            Component.text(t(if (on) "admin.tag-on" else "admin.tag-off"), if (on) Msg.SUCCESS_COLOR else Msg.ERROR_COLOR),
            button(t("admin.traders.toggle"), "$B toggle $flag", hover),
        )
        return listOf(
            join(
                Component.text("${t("admin.bedrock.name")}: ", NamedTextColor.WHITE).append(name),
                button(t("admin.traders.set-name"), "$B name ", t("admin.traders.set-name-hover", "examples" to "<gold>Bob, <#ff8800>Bob"), suggest = true),
                button(t("admin.traders.clear"), "$B name-clear", t("admin.traders.clear-name-hover")),
            ),
            toggle(t("admin.traders.stay"), spec.stayInPlace, "stay", t("admin.traders.stay-hover")),
            toggle(t("admin.bedrock.invulnerable"), spec.invulnerable, "invulnerable", t("admin.traders.invulnerable-hover")),
            toggle(t("admin.bedrock.silent"), spec.silent, "silent", t("admin.traders.silent-hover")),
            toggle(t("admin.bedrock.despawn"), spec.neverDespawn, "despawn", t("admin.traders.despawn-hover")),
        )
    }

    private fun tradeListLines(spec: TraderSpec): List<Component> {
        val lines = mutableListOf<Component>()
        if (spec.trades.isEmpty()) lines += Component.text(t("admin.traders.no-trades"), Msg.MUTED_COLOR)
        spec.trades.forEachIndexed { i, trade ->
            val n = i + 1
            lines += join(
                Component.text("#$n", Msg.PINK_COLOR),
                tradeSummary(trade),
                button(t("admin.traders.edit"), "$B trade $n edit", t("admin.traders.edit-trade-hover")),
                button("↑", "$B trade $n up", t("admin.bedrock.move-up")),
                button("↓", "$B trade $n down", t("admin.bedrock.move-down")),
                button("✖", "$B trade $n remove", t("admin.traders.remove-trade-hover"), Msg.ERROR_COLOR),
            )
        }
        lines += button(t("admin.bedrock.add-trade"), "$B trade-add", t("admin.traders.add-trade-hover"), Msg.SUCCESS_COLOR)
        return lines
    }

    private fun tradeEditorLines(spec: TraderSpec, index: Int): List<Component> {
        val trade = spec.trades[index]
        val n = index + 1
        val hand = t("admin.traders.hand-hover")
        val useHand = t("admin.traders.use-hand")
        val notSet = t("admin.bedrock.not-set")
        return listOf(
            Component.text(t("admin.traders.editing", "number" to n, "button" to "[$useHand]"), NamedTextColor.WHITE),
            join(label(t("admin.bedrock.cost1")), item(trade.cost1, notSet), button(useHand, "$B trade $n cost1", hand)),
            join(label(t("admin.bedrock.cost2")), item(trade.cost2, t("admin.bedrock.none")), button(useHand, "$B trade $n cost2", hand),
                button(t("admin.traders.clear"), "$B trade $n cost2-clear", t("admin.traders.clear-cost2-hover"))),
            join(label(t("admin.bedrock.result")), item(trade.result, notSet), button(useHand, "$B trade $n result", hand)),
            join(label(t("admin.bedrock.uses")), Component.text(usesText(trade), NamedTextColor.AQUA),
                button(t("admin.traders.unlimited"), "$B trade $n unlimited", t("admin.traders.unlimited-hover")),
                button(t("admin.traders.set-number"), "$B trade $n uses ", t("admin.traders.set-number-hover"), suggest = true)),
            join(label(t("admin.bedrock.settings-xp")), Component.text(trade.villagerXp.toString(), NamedTextColor.AQUA),
                button(t("admin.traders.set"), "$B trade $n xp ", t("admin.traders.xp-hover"), suggest = true)),
            join(label(t("admin.bedrock.fixed-price-label")), Component.text(t(if (trade.fixedPrice) "admin.tag-on" else "admin.tag-off"),
                if (trade.fixedPrice) Msg.SUCCESS_COLOR else Msg.ERROR_COLOR),
                button(t("admin.traders.toggle"), "$B trade $n fixed", t("admin.traders.fixed-hover"))),
            join(button(t("admin.traders.done"), "$B trade $n done", t("admin.traders.done-hover"), Msg.SUCCESS_COLOR),
                button(t("admin.traders.remove-trade"), "$B trade $n remove", t("admin.traders.delete-trade-hover"), Msg.ERROR_COLOR)),
        )
    }

    private fun reviewLines(spec: TraderSpec): List<Component> {
        val name = spec.name?.let { MiniMessage.miniMessage().deserialize(it) } ?: Component.text(t("admin.bedrock.none"), NamedTextColor.DARK_GRAY)
        val flags = listOfNotNull(
            t("admin.bedrock.flag-stay").takeIf { spec.stayInPlace }, t("admin.bedrock.flag-invulnerable").takeIf { spec.invulnerable },
            t("admin.bedrock.flag-silent").takeIf { spec.silent }, t("admin.bedrock.flag-despawn").takeIf { spec.neverDespawn },
        ).joinToString(", ").ifEmpty { t("admin.bedrock.none") }
        val lines = mutableListOf(
            join(label(t("admin.traders.trader")), Component.text(describeKind(spec), NamedTextColor.AQUA)),
            join(label(t("admin.bedrock.name")), name),
            join(label(t("admin.bedrock.behavior")), Component.text(flags, NamedTextColor.AQUA)),
            label(t("admin.bedrock.trades-button", "count" to spec.trades.size)),
        )
        spec.trades.forEachIndexed { i, trade -> lines += join(Component.text("  #${i + 1}", Msg.PINK_COLOR), tradeSummary(trade)) }
        lines += Component.empty()
        lines += join(
            button(t("admin.traders.save"), "$B save", t("admin.traders.save-review-hover"), Msg.SUCCESS_COLOR),
            button(t("admin.bedrock.preview"), "$B preview", t("admin.traders.preview-hover")),
        )
        return lines
    }

    internal fun describeKind(spec: TraderSpec): String =
        if (spec.kind == TraderKind.WANDERING_TRADER) t("admin.traders.wandering")
        else "${TraderSpec.LEVEL_NAMES[spec.level - 1]} ${pretty(spec.biome)} ${pretty(spec.profession)}"

    private fun tradeSummary(trade: TradeSpec): Component {
        val parts = mutableListOf(item(trade.cost1, "?"))
        trade.cost2?.let { parts += Component.text("+", Msg.MUTED_COLOR); parts += item(it, "") }
        parts += Component.text("→", Msg.MUTED_COLOR)
        parts += item(trade.result, "?")
        parts += Component.text("(${usesText(trade)}${if (trade.fixedPrice) "" else t("admin.traders.price-can-change")})", NamedTextColor.DARK_GRAY)
        if (!trade.complete) parts += Component.text(t("admin.traders.incomplete"), Msg.ERROR_COLOR)
        return join(parts)
    }

    private fun usesText(trade: TradeSpec) =
        if (trade.maxUses == TradeSpec.UNLIMITED) t("admin.traders.unlimited-uses") else t("admin.bedrock.uses-count", "uses" to trade.maxUses)

    private fun item(stack: ItemStack?, empty: String): Component =
        if (stack == null) Component.text(empty, if (empty == "?" || empty == t("admin.bedrock.not-set")) Msg.ERROR_COLOR else NamedTextColor.DARK_GRAY)
        else Component.text("${stack.amount}x ", NamedTextColor.WHITE).append(stack.displayName()) // displayName() hovers the full item

    private fun label(text: String) = Component.text("$text:", NamedTextColor.WHITE)

    private fun option(label: String, selected: Boolean, command: String, hover: String) =
        button(if (selected) "✔ $label" else label, command, hover, if (selected) Msg.SUCCESS_COLOR else Msg.MUTED_COLOR)

    private fun button(label: String, command: String, hover: String, color: TextColor = Msg.LAVENDER_COLOR, suggest: Boolean = false): Component =
        Component.text("[$label]", color)
            .clickEvent(if (suggest) ClickEvent.suggestCommand(command) else ClickEvent.runCommand(command))
            .hoverEvent(HoverEvent.showText(Component.text(hover)))

    private fun join(vararg parts: Component) = join(parts.toList())
    private fun join(parts: List<Component>) = Component.join(JoinConfiguration.separator(Component.space()), parts)

    private fun pretty(key: NamespacedKey) = key.key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

    // ---------------------------------------------------------------- protection

    /** Custom traders keep exactly the trades they were given. */
    @EventHandler(ignoreCancelled = true)
    fun onAcquireTrade(event: VillagerAcquireTradeEvent) {
        if (event.entity.scoreboardTags.contains(TraderSpec.TRADER_TAG)) event.isCancelled = true
    }

    /** Custom traders never lose or change their job (which would wipe their trades). */
    @EventHandler(ignoreCancelled = true)
    fun onCareerChange(event: VillagerCareerChangeEvent) {
        if (event.entity.scoreboardTags.contains(TraderSpec.TRADER_TAG)) event.isCancelled = true
    }

    fun clearDrafts() = drafts.clear()

    private companion object {
        const val B = "/villager b"
        val KEY_PATTERN = Regex("[a-z0-9_-]{1,32}")
    }
}
