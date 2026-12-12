package dev.femmobs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.geysermc.cumulus.form.CustomForm
import org.geysermc.cumulus.form.SimpleForm
import org.geysermc.floodgate.api.FloodgateApi

/**
 * Whether a player is on Bedrock (Geyser + Floodgate). Kept apart from [BedrockForms], which uses Floodgate's
 * classes: this one only reaches them once it knows Floodgate is running, so FemMobs runs fine without it.
 */
object Bedrock {
    fun isBedrock(player: Player): Boolean =
        Bukkit.getPluginManager().isPluginEnabled("floodgate") && runCatching { BedrockForms.isFloodgatePlayer(player) }.getOrDefault(false)
}

/**
 * Dialogs for Bedrock players: Bedrock can't click chat answers, so a dialog with answers or fields is sent as a
 * Bedrock form instead. Only used (and loaded) when [Bedrock.isBedrock] says so.
 */
object BedrockForms {
    /** Bedrock forms understand § colors but not hex ones; legacySection() picks the nearest named color. */
    private val legacy = LegacyComponentSerializer.legacySection()

    fun isFloodgatePlayer(player: Player): Boolean = FloodgateApi.getInstance().isFloodgatePlayer(player.uniqueId)

    /** One answer: its text, and what happens when it's picked (with the fields' values, if the dialog has any). */
    class Answer(val label: Component, val pick: (Map<String, String>) -> Unit)

    /** A field of the dialog, already resolved for this player. */
    sealed class Field(val key: String, val label: Component) {
        class Text(key: String, label: Component, val initial: String) : Field(key, label)
        class Select(key: String, label: Component, val options: List<Pair<String, Component>>, val initial: Int) : Field(key, label)
        class Toggle(key: String, label: Component, val initial: Boolean) : Field(key, label)
        class Slider(key: String, label: Component, val min: Float, val max: Float, val step: Float, val initial: Float) : Field(key, label)
    }

    /**
     * Shows the dialog as a form. With fields, the player first fills them in (a custom form), then picks an answer
     * (a button form); without, it's just the button form. [closed] runs when they close it without picking.
     */
    fun show(player: Player, title: Component, text: List<Component>, fields: List<Field>, answers: List<Answer>, closed: (() -> Unit)?) {
        if (fields.isEmpty()) buttons(player, title, text, answers, emptyMap(), closed)
        else {
            val form = CustomForm.builder().title(legacy.serialize(title))
            if (text.isNotEmpty()) form.label(text.joinToString("\n") { legacy.serialize(it) })
            fields.forEach { f ->
                val label = legacy.serialize(f.label)
                when (f) {
                    is Field.Text -> form.input(label, "", f.initial)
                    is Field.Select -> form.dropdown(label, f.options.map { legacy.serialize(it.second) }, f.initial.coerceIn(0, (f.options.size - 1).coerceAtLeast(0)))
                    is Field.Toggle -> form.toggle(label, f.initial)
                    is Field.Slider -> form.slider(label, f.min, f.max, f.step, f.initial.coerceIn(f.min, f.max))
                }
            }
            // The label (if any) is component 0, so the fields' answers start after it.
            val offset = if (text.isNotEmpty()) 1 else 0
            form.validResultHandler { response ->
                val values = fields.mapIndexed { i, f ->
                    val at = i + offset
                    f.key to when (f) {
                        is Field.Text -> response.asInput(at) ?: ""
                        is Field.Select -> f.options.getOrNull(response.asDropdown(at))?.first ?: ""
                        is Field.Toggle -> response.asToggle(at).toString()
                        is Field.Slider -> response.asSlider(at).let { if (it % 1f == 0f) it.toInt().toString() else it.toString() }
                    }
                }.toMap()
                // Nothing to choose between: submitting is the answer.
                if (answers.size == 1) answers[0].pick(values)
                else if (answers.isEmpty()) closed?.invoke()
                else buttons(player, title, emptyList(), answers, values, closed)
            }
            form.closedOrInvalidResultHandler(Runnable { closed?.invoke() })
            send(player, form.build())
        }
    }

    private fun buttons(player: Player, title: Component, text: List<Component>, answers: List<Answer>, values: Map<String, String>, closed: (() -> Unit)?) {
        val form = SimpleForm.builder().title(legacy.serialize(title)).content(text.joinToString("\n") { legacy.serialize(it) })
        answers.forEach { form.button(legacy.serialize(it.label)) }
        form.validResultHandler { response -> answers.getOrNull(response.clickedButtonId())?.pick?.invoke(values) }
        form.closedOrInvalidResultHandler(Runnable { closed?.invoke() })
        send(player, form.build())
    }

    private fun send(player: Player, form: org.geysermc.cumulus.form.Form) {
        runCatching { FloodgateApi.getInstance().sendForm(player.uniqueId, form) }
    }
}
