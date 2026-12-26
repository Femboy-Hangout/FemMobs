package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.EntityType
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Player
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The step-by-step chat menu for one NPC (`/npc create`, `/npc edit`), like the trader builder. It keeps no copy of
 * the NPC: every button runs an ordinary command (`/npc set`, `/npc equip`, `/npc action`, ...), which saves the
 * NPC right away, and the menu is drawn again from the saved NPC. Java chat only: Bedrock chat can't click.
 */
class NpcMenu(
    private val lookup: (String) -> NpcSpec?,
    private val skinFiles: () -> List<String>,
    private val dialogIds: () -> Collection<String>,
    private val questsAvailable: () -> Boolean,
    private val questlines: () -> List<String>,
) {
    enum class Step(private val key: String) {
        LOOK("admin.npcs.menu.step-look"), GEAR("admin.npcs.menu.step-gear"), CLICK("admin.npcs.menu.step-click"),
        EXTRAS("admin.npcs.menu.step-extras"), DONE("admin.npcs.menu.step-done");

        val title: String get() = t(key)
    }

    /** Who has which NPC's menu open, at which step. */
    private val open = ConcurrentHashMap<UUID, Pair<String, Step>>()

    fun show(player: Player, id: String, step: Step? = null) {
        val npc = lookup(id) ?: return player.reply("admin.npcs.unknown", "npc" to id)
        if (Bedrock.isBedrock(player)) { player.reply("admin.npcs.menu.bedrock", "command" to "/npc set ${npc.id} <option> <value>"); return }
        val at = step ?: open[player.uniqueId]?.takeIf { it.first == npc.id }?.second ?: Step.LOOK
        open[player.uniqueId] = npc.id to at
        render(player, npc, at)
    }

    /** After a change to [id] by [player]: draws their menu again if it's open on that NPC. */
    fun refresh(player: Player, id: String) {
        val (openId, step) = open[player.uniqueId] ?: return
        if (!openId.equals(id, ignoreCase = true)) return
        val npc = lookup(openId) ?: run { open.remove(player.uniqueId); return }
        render(player, npc, step)
    }

    fun isOpen(player: Player, id: String) = open[player.uniqueId]?.first?.equals(id, ignoreCase = true) == true

    fun close(player: Player) { open.remove(player.uniqueId) }
    fun forget(id: String) { open.entries.removeIf { it.value.first.equals(id, ignoreCase = true) } }
    fun clear() = open.clear()

    // ---------------------------------------------------------------- drawing

    private fun render(player: Player, npc: NpcSpec, step: Step) {
        val id = npc.id
        val lines = mutableListOf<Component>()
        lines += Component.empty()
        lines += Component.text(t("admin.npcs.menu.header", "npc" to id), Msg.PINK_COLOR).decorate(TextDecoration.BOLD)
            .append(Component.text(t("admin.traders.step-count", "step" to step.ordinal + 1, "steps" to Step.entries.size), Msg.MUTED_COLOR)
                .decoration(TextDecoration.BOLD, false))
        lines += Component.join(JoinConfiguration.separator(Component.text(" › ", NamedTextColor.DARK_GRAY)), Step.entries.map { s ->
            val current = s == step
            Component.text(s.title, if (current) Msg.PINK_COLOR else Msg.MUTED_COLOR)
                .decoration(TextDecoration.UNDERLINED, current)
                .clickEvent(ClickEvent.runCommand("/npc edit $id ${s.name.lowercase()}"))
                .hoverEvent(HoverEvent.showText(Component.text(t("admin.traders.go-to", "step" to s.title))))
        })
        lines += Component.empty()
        lines += when (step) {
            Step.LOOK -> look(player, npc)
            Step.GEAR -> gear(npc)
            Step.CLICK -> click(npc)
            Step.EXTRAS -> extras(npc)
            Step.DONE -> done(npc)
        }
        lines += Component.empty()
        val nav = mutableListOf<Component>()
        if (step.ordinal > 0) nav += button(t("admin.traders.back"), "/npc edit $id ${Step.entries[step.ordinal - 1].name.lowercase()}", t("admin.traders.back-hover"), NamedTextColor.WHITE)
        if (step.ordinal < Step.entries.lastIndex) nav += button(t("admin.traders.next"), "/npc edit $id ${Step.entries[step.ordinal + 1].name.lowercase()}", t("admin.traders.next-hover"), NamedTextColor.WHITE)
        nav += button(t("admin.npcs.menu.close"), "/npc edit $id close", t("admin.npcs.menu.close-hover"), Msg.SUCCESS_COLOR)
        lines += join(nav)
        lines.forEach(player::sendMessage)
    }

    private fun look(player: Player, n: NpcSpec): List<Component> {
        val set = "/npc set ${n.id}"
        val lines = mutableListOf<Component>()
        lines += join(label(t("admin.npcs.menu.name")), MiniText.parse(n.name),
            button(t("admin.npcs.menu.change"), "$set name ", t("admin.npcs.menu.name-hover"), suggest = true))
        lines += join(label(t("admin.npcs.menu.skin")), Component.text(n.skin?.let(::shortSkin) ?: t("admin.npcs.skin-default"), NamedTextColor.AQUA),
            button(t("admin.npcs.menu.skin-mine"), "$set skin ${player.name}", t("admin.npcs.menu.skin-mine-hover")),
            button(t("admin.npcs.menu.skin-player"), "$set skin ", t("admin.npcs.menu.skin-player-hover"), suggest = true),
            button(t("admin.npcs.menu.skin-url"), "$set skin https://", t("admin.npcs.menu.skin-url-hover"), suggest = true),
            button(t("admin.npcs.skin-default"), "$set skin none", t("admin.npcs.menu.skin-default-hover")))
        val files = skinFiles()
        if (files.isNotEmpty()) lines += join(listOf(Component.text("  ", Msg.MUTED_COLOR)) +
            files.take(MAX_CHOICES).map { option(it.removeSuffix(".png"), n.skin == it, "$set skin $it", it) })
        lines += join(label(t("admin.npcs.menu.slim")), onOff(n.slim), button(t("admin.traders.toggle"), "$set slim ${!n.slim}", t("admin.npcs.menu.slim-hover")))
        lines += join(listOf(label(t("admin.npcs.menu.type"))) +
            TYPES.map { option(pretty(it.name), n.type == it, "$set type ${it.name.lowercase()}", it.name.lowercase()) } +
            (if (n.type !in TYPES) listOf(option(pretty(n.type.name), true, "$set type ${n.type.name.lowercase()}", n.type.name.lowercase())) else emptyList()) +
            button(t("admin.npcs.menu.other"), "$set type ", t("admin.npcs.menu.type-hover"), suggest = true))
        lines += join(listOf(label(t("admin.npcs.menu.size"))) +
            SCALES.map { option(trim(it), n.scale == it, "$set scale $it", "×${trim(it)}") } +
            button(t("admin.npcs.menu.other"), "$set scale ", t("admin.npcs.menu.size-hover"), suggest = true))
        if (n.type == EntityType.MANNEQUIN) {
            val poses = runCatching { Mannequin.validPoses().toList() }.getOrDefault(emptyList())
            lines += join(listOf(label(t("admin.npcs.menu.pose")), option(t("admin.npcs.pose-standing"), n.pose == null, "$set pose none", "none")) +
                poses.filter { it.name != "STANDING" }.map { option(pretty(it.name), n.pose == it, "$set pose ${it.name.lowercase()}", it.name.lowercase()) })
        }
        return lines
    }

    private fun gear(n: NpcSpec): List<Component> {
        val lines = mutableListOf<Component>(Component.text(t("admin.npcs.menu.gear-about"), NamedTextColor.WHITE))
        for ((slot, key) in SLOTS) {
            lines += join(label(slotLabel(slot)), item(n.equipment[slot]),
                button(t("admin.traders.use-hand"), "/npc equip ${n.id} $key", t("admin.npcs.menu.use-hand-hover")))
        }
        return lines
    }

    private fun click(n: NpcSpec): List<Component> {
        val set = "/npc set ${n.id}"
        val lines = mutableListOf<Component>()
        lines += join(label(t("admin.npcs.menu.click-now")), Component.text(does(n), NamedTextColor.AQUA))
        // Quest
        if (!questsAvailable()) lines += join(label(t("admin.npcs.menu.quest")), Component.text(t("admin.npcs.menu.no-femquests"), Msg.MUTED_COLOR))
        else {
            val all = questlines().sorted()
            lines += join(listOf(label(t("admin.npcs.menu.quest")), option(t("admin.bedrock.none"), n.quest == null, "$set quest none", t("admin.npcs.menu.quest-none-hover"))) +
                all.take(MAX_CHOICES).map { option(it, n.quest.equals(it, true), "$set quest $it", t("admin.npcs.menu.quest-hover", "quest" to it)) } +
                (if (all.size > MAX_CHOICES) listOf(button(t("admin.npcs.menu.other"), "$set quest ", t("admin.npcs.menu.quest-other-hover"), suggest = true)) else emptyList()))
        }
        // Dialog
        val ids = dialogIds().sorted()
        val suggestedDialog = "${n.id}_talk"
        lines += join(listOf(label(t("admin.npcs.menu.dialog")), option(t("admin.bedrock.none"), n.dialog == null, "$set dialog none", t("admin.npcs.menu.dialog-none-hover"))) +
            (listOfNotNull(n.dialog) + ids.filter { it != n.dialog }).take(MAX_CHOICES).map { option(it, n.dialog == it, "$set dialog $it", t("admin.npcs.menu.dialog-hover", "dialog" to it)) } +
            button(t("admin.npcs.menu.other"), "$set dialog ", t("admin.npcs.menu.dialog-other-hover"), suggest = true) +
            button(t("admin.npcs.menu.dialog-new"), "/dialog create $suggestedDialog ${n.id}", t("admin.npcs.menu.dialog-new-hover", "dialog" to suggestedDialog), Msg.SUCCESS_COLOR))
        // Click actions
        lines += label(t("admin.npcs.menu.actions"))
        if (n.actions.isEmpty()) lines += Component.text("  " + t("admin.npcs.menu.actions-none"), Msg.MUTED_COLOR)
        n.actions.forEachIndexed { i, a ->
            lines += join(Component.text("  ${i + 1}.", Msg.PINK_COLOR), Component.text(a, NamedTextColor.WHITE),
                button("✖", "/npc action ${n.id} remove ${i + 1}", t("admin.npcs.menu.action-remove-hover"), Msg.ERROR_COLOR))
        }
        val add = "/npc action ${n.id} add"
        lines += join(
            button(t("admin.npcs.menu.add-message"), "$add message ", t("admin.npcs.menu.add-message-hover"), suggest = true),
            button(t("admin.npcs.menu.add-command"), "$add command ", t("admin.npcs.menu.add-command-hover"), suggest = true),
            button(t("admin.npcs.menu.add-console"), "$add console ", t("admin.npcs.menu.add-console-hover"), suggest = true),
            button(t("admin.npcs.menu.add-sound"), "$add sound minecraft:entity.villager.yes", t("admin.npcs.menu.add-sound-hover"), suggest = true),
        )
        if (n.actions.isNotEmpty() && (n.dialog != null || n.quest != null)) {
            lines += Component.text(t("admin.npcs.menu.actions-replace"), Msg.MUTED_COLOR)
            lines += join(listOfNotNull(
                n.dialog?.takeIf { d -> n.actions.none { it.trim().equals("dialog $d", true) } }
                    ?.let { button(t("admin.npcs.menu.add-open-dialog"), "$add dialog $it", t("admin.npcs.menu.add-open-dialog-hover")) },
                n.quest?.takeIf { n.actions.none { it.trim().lowercase().startsWith("quest") } }
                    ?.let { button(t("admin.npcs.menu.add-open-quest"), "$add quest", t("admin.npcs.menu.add-open-quest-hover")) },
            ))
        }
        return lines
    }

    private fun extras(n: NpcSpec): List<Component> {
        val set = "/npc set ${n.id}"
        return listOf(
            join(listOf(label(t("admin.npcs.menu.glowing")), onOff(n.glowing), button(t("admin.traders.toggle"), "$set glowing ${!n.glowing}", t("admin.npcs.menu.glowing-hover"))) +
                GLOW_COLORS.map { c ->
                    val color = NamedTextColor.NAMES.value(c)!!
                    Component.text(if (n.glowColor == color) "[✔]" else "[■]", color).clickEvent(ClickEvent.runCommand("$set glow-color $c"))
                        .hoverEvent(HoverEvent.showText(Component.text(t("admin.npcs.menu.glow-color-hover", "color" to c))))
                }),
            join(label(t("admin.npcs.menu.look")), onOff(n.lookAtPlayers), button(t("admin.traders.toggle"), "$set look-at-players ${!n.lookAtPlayers}", t("admin.npcs.menu.look-hover"))),
            join(label(t("admin.npcs.menu.show-name")), onOff(n.showName), button(t("admin.traders.toggle"), "$set show-name ${!n.showName}", t("admin.npcs.menu.show-name-hover"))),
            join(label(t("admin.npcs.menu.description")), Component.text(n.description ?: t("admin.bedrock.none"), NamedTextColor.AQUA),
                button(t("admin.npcs.menu.change"), "$set description ", t("admin.npcs.menu.description-hover"), suggest = true),
                button(t("admin.traders.clear"), "$set description none", t("admin.npcs.menu.description-clear-hover"))),
            join(label(t("admin.npcs.menu.server")), Component.text(n.server ?: t("admin.bedrock.none"), NamedTextColor.AQUA),
                button(t("admin.npcs.menu.change"), "$set server ", t("admin.npcs.menu.server-hover"), suggest = true),
                button(t("admin.traders.clear"), "$set server none", t("admin.npcs.menu.server-clear-hover"))),
            join(label(t("admin.npcs.menu.collidable")), onOff(n.collidable), button(t("admin.traders.toggle"), "$set collidable ${!n.collidable}", t("admin.npcs.menu.collidable-hover"))),
            join(listOf(label(t("admin.npcs.menu.cooldown")), Component.text("${n.cooldownMs / 1000.0}s", NamedTextColor.AQUA)) +
                listOf(0.5, 1.0, 3.0, 10.0).map { s -> option("${trim(s)}s", n.cooldownMs == (s * 1000).toLong(), "$set cooldown $s", "${trim(s)}s") }),
            join(label(t("admin.npcs.menu.permission")), Component.text(n.permission ?: t("admin.bedrock.none"), NamedTextColor.AQUA),
                button(t("admin.npcs.menu.change"), "$set permission ", t("admin.npcs.menu.permission-hover"), suggest = true),
                button(t("admin.traders.clear"), "$set permission none", t("admin.npcs.menu.permission-clear-hover"))),
            join(listOf(label(t("admin.npcs.menu.protect")), option(t("admin.npcs.menu.protect-default"), n.protect == null, "$set protect default", t("admin.npcs.menu.protect-default-hover"))) +
                listOf(0, 3, 5, 8).map { r -> option(if (r == 0) t("admin.npcs.protect-off") else "$r", n.protect == r, "$set protect $r",
                    if (r == 0) t("admin.npcs.protect-off") else t("admin.npcs.protect-blocks", "blocks" to r)) }),
        )
    }

    private fun done(n: NpcSpec): List<Component> {
        val where = if (n.placed) "${n.world} ${n.x.toInt()} ${n.y.toInt()} ${n.z.toInt()}" else t("admin.npcs.not-placed")
        return listOf(
            join(label(t("admin.npcs.menu.name")), MiniText.parse(n.name)),
            join(label(t("admin.npcs.menu.where")), Component.text(where, NamedTextColor.AQUA)),
            join(label(t("admin.npcs.menu.click-now")), Component.text(does(n), NamedTextColor.AQUA)),
            Component.empty(),
            join(
                button(t("admin.npcs.menu.move-here"), "/npc movehere ${n.id}", t("admin.npcs.help-movehere")),
                button(t("admin.npcs.menu.teleport"), "/npc tp ${n.id}", t("admin.npcs.menu.teleport-hover")),
                button(t("admin.npcs.menu.copy"), "/npc copy ${n.id} ", t("admin.npcs.help-copy"), suggest = true),
                button(t("admin.npcs.menu.all-settings"), "/npc info ${n.id}", t("admin.npcs.help-info")),
                button(t("admin.npcs.menu.remove"), "/npc remove ${n.id}", t("admin.npcs.menu.remove-hover"), Msg.ERROR_COLOR, suggest = true),
            ),
        )
    }

    // ---------------------------------------------------------------- pieces

    /** What a right-click does now, in words. */
    private fun does(n: NpcSpec): String = when {
        n.actions.isNotEmpty() -> t("admin.npcs.does-actions", "count" to n.actions.size)
        n.dialog != null && n.quest != null -> t("admin.npcs.menu.does-dialog-quest", "dialog" to n.dialog, "quest" to n.quest)
        n.dialog != null -> t("admin.npcs.does-dialog", "dialog" to n.dialog)
        n.quest != null -> t("admin.npcs.does-quest", "quest" to n.quest)
        n.server != null -> t("admin.npcs.does-server", "server" to n.server)
        else -> t("admin.npcs.does-nothing")
    }

    private fun shortSkin(skin: String) = when {
        skin.startsWith("texture:", true) -> t("admin.npcs.menu.skin-texture")
        skin.length > 40 -> skin.take(37) + "..."
        else -> skin
    }

    private fun slotLabel(slot: EquipmentSlot) = when (slot) {
        EquipmentSlot.HAND -> t("admin.npcs.menu.slot-hand")
        EquipmentSlot.OFF_HAND -> t("admin.npcs.menu.slot-off-hand")
        EquipmentSlot.HEAD -> t("admin.npcs.menu.slot-head")
        EquipmentSlot.CHEST -> t("admin.npcs.menu.slot-chest")
        EquipmentSlot.LEGS -> t("admin.npcs.menu.slot-legs")
        else -> t("admin.npcs.menu.slot-feet")
    }

    private fun item(stack: ItemStack?): Component =
        stack?.displayName() ?: Component.text(t("admin.bedrock.none"), NamedTextColor.DARK_GRAY)

    private fun onOff(on: Boolean) = Component.text(t(if (on) "admin.tag-on" else "admin.tag-off"), if (on) Msg.SUCCESS_COLOR else Msg.ERROR_COLOR)

    private fun label(text: String) = Component.text("$text:", NamedTextColor.WHITE)

    private fun option(label: String, selected: Boolean, command: String, hover: String) =
        button(if (selected) "✔ $label" else label, command, hover, if (selected) Msg.SUCCESS_COLOR else Msg.MUTED_COLOR)

    private fun button(label: String, command: String, hover: String, color: TextColor = Msg.LAVENDER_COLOR, suggest: Boolean = false): Component =
        Component.text("[$label]", color)
            .clickEvent(if (suggest) ClickEvent.suggestCommand(command) else ClickEvent.runCommand(command))
            .hoverEvent(HoverEvent.showText(Component.text(hover)))

    private fun join(vararg parts: Component) = join(parts.toList())
    private fun join(parts: List<Component>) = Component.join(JoinConfiguration.separator(Component.space()), parts)

    private fun pretty(name: String) = name.lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
    private fun trim(v: Double) = if (v == Math.floor(v)) v.toInt().toString() else v.toString()

    companion object {
        /** Buttons per row of choices (skins, questlines, dialogs); the rest are typed. */
        private const val MAX_CHOICES = 15
        private val TYPES = listOf(EntityType.MANNEQUIN, EntityType.VILLAGER, EntityType.WANDERING_TRADER, EntityType.ZOMBIE,
            EntityType.SKELETON, EntityType.PIGLIN, EntityType.IRON_GOLEM, EntityType.ALLAY, EntityType.FOX, EntityType.CAT)
        private val SCALES = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)
        private val GLOW_COLORS = listOf("white", "gold", "yellow", "green", "aqua", "blue", "light_purple", "red")
        private val SLOTS = listOf(EquipmentSlot.HAND to "hand", EquipmentSlot.OFF_HAND to "off_hand", EquipmentSlot.HEAD to "head",
            EquipmentSlot.CHEST to "chest", EquipmentSlot.LEGS to "legs", EquipmentSlot.FEET to "feet")
    }
}
