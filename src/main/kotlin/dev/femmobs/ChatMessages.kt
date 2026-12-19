package dev.femmobs

/** Everything from messages.yml: the chat prefix, the difficulty labels, event announcements, and boss kills. */
class ChatMessages(
    val prefix: String,
    private val labels: Map<Difficulty, String>,
    /** Server-wide defaults; an event's own `messages:` (in its file in events/) overrides single entries. */
    val events: EventMessages,
    val bossDeath: String,
    /** Who gets a boss's loot: <player>, <mob>, <percent>, <reason>. */
    val bossLoot: String,
    /** To the winner, when the loot is in their inventory: <mob>. */
    val bossLootReceived: String,
    val bossLootShared: String,
    /** To the winner, when some of it didn't fit and lies at their feet: <mob>, <count>, <seconds>. */
    val bossLootFull: String,
    /** Action bar when a block or bucket is refused near a living boss ("" = no message). */
    val bossNoBuilding: String,
    val structures: StructureMessages,
    /** Name of a stacked mob: <count> and <mob>. */
    val stackName: String,
) {
    fun label(difficulty: Difficulty): String = labels[difficulty] ?: "[${difficulty.label}]"

    companion object {
        /** From [Texts] (messages.yml, loaded just before); any message missing there uses the jar's. */
        fun load(): ChatMessages {
            fun text(path: String): String = Texts.server.getString(path) ?: Texts.bundled.getString(path)
                ?: throw IllegalArgumentException("messages.yml is missing '$path'")
            return ChatMessages(
                prefix = text("prefix"),
                labels = Difficulty.entries.associateWith { text("difficulty.${it.name.lowercase()}") },
                events = EventMessages(
                    start = text("events.start"),
                    warning = text("events.warning"),
                    endTime = text("events.end-time"),
                    endCleared = text("events.end-cleared"),
                    endStopped = text("events.end-stopped"),
                    leaderboard = text("events.leaderboard"),
                    leaderboardEntry = text("events.leaderboard-entry"),
                    bossBar = text("events.boss-bar"),
                    dropCleanup = text("events.drop-cleanup"),
                    rewards = text("events.rewards"),
                    rewardsSolo = text("events.rewards-solo"),
                    rewardsReceived = text("events.rewards-received"),
                    scaled = text("events.scaled"),
                ),
                bossDeath = text("boss-death"),
                // A new key: the old boss-loot text said the loot lies on the ground for <seconds>s.
                bossLoot = text("boss-loot-given"),
                bossLootReceived = text("boss-loot-received"),
                bossLootShared = text("boss-loot-shared"),
                bossLootFull = text("boss-loot-full"),
                bossNoBuilding = text("boss-no-building"),
                structures = StructureMessages(
                    activated = text("structures.activated"),
                    cleared = text("structures.cleared"),
                    recentlyCleared = text("structures.recently-cleared"),
                ),
                stackName = text("stacking.name"),
            )
        }

        /** Start, warning and end lines always carry the label, even when a custom text leaves it out. */
        fun labeled(template: String): String = if ("<difficulty>" in template) template else "<difficulty> $template"
    }
}

/** Sent only to the players inside a structure. Empty text turns a message off. */
class StructureMessages(val activated: String, val cleared: String, val recentlyCleared: String)
