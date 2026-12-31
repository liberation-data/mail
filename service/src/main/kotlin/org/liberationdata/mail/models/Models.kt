package org.liberationdata.mail.models

import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.JsonNode

/*
 * The one interface for Mail's local models. Every model runs on this computer, in a separate Fornax4j server
 * ([FornaxModels]); there is no cloud model and no key of the user's own. Each answer says which exact model gave it
 * ([Done.model]), for the UI to name.
 */

/** What Mail asks a model to do. Each role has one model, by its Fornax4j id ([RoleModels]). */
enum class Role(val json: String) {
    UNDERSTAND("understand"),
    SUMMARY("summary"),
    DRAFT("draft"),
    EMBED("embed"),
    VISION("vision");

    companion object {
        fun of(json: String): Role? = entries.firstOrNull { it.json == json }
    }
}

/**
 * How soon the work is wanted, sent to Fornax4j as `X-Fornax-Priority` (its GPU gate, #917): [INTERACTIVE] for what
 * someone waits for, [BACKGROUND] for indexing, describing and summarising ahead, which makes way for anyone's chat
 * or dictation and waits for images being drawn. The header only ever lowers a call's class.
 */
enum class Priority(val header: String) { INTERACTIVE("interactive"), BACKGROUND("background") }

/**
 * The model for each role, by the id Fornax4j's catalogue gives it. Until Fornax4j can be asked by role and size
 * (fornax#941), these are fixed, and preferences.json's `models` section overrides any of them.
 */
data class RoleModels(val ids: Map<Role, String>) {
    operator fun get(role: Role): String = ids.getValue(role)

    companion object {
        /** Gemma 4 E4B for summaries, as Qwen3 4B told what was only proposed as agreed (#663); Qwen3 4B Instruct 2507, Qwen3 Embedding 0.6B and Qwen3-VL 4B for the rest, as Fornax4j's catalogue names them. */
        val DEFAULT = RoleModels(mapOf(
            Role.UNDERSTAND to "qwen3-4b",
            Role.SUMMARY to "gemma4-e4b-q4",
            Role.DRAFT to "qwen3-4b",
            Role.EMBED to "qwen3-embedding-0.6b",
            Role.VISION to "qwen3-vl-4b",
        ))

        /**
         * Names to show for the default models before a running Fornax4j has listed its own (`title` in GET /v1/models),
         * so Settings names them even with no server.
         */
        val KNOWN_TITLES = mapOf(
            "gemma4-e4b-q4" to "Gemma 4 E4B (Q4_0, text only)",
            "qwen3-4b" to "Qwen3 4B Instruct 2507",
            "qwen3-embedding-0.6b" to "Qwen3 Embedding 0.6B",
            "qwen3-vl-4b" to "Qwen3-VL 4B",
        )

        /** What each default model Mail uses is to download, as Fornax4j's catalogue has it: its server says only once it downloads. */
        val KNOWN_BYTES = mapOf("gemma4-e4b-q4" to 4_590_807_392L, "qwen3-4b" to 2_497_281_120L)

        /** The defaults, with each role named in [overrides] (by its json name, a non-blank id) replaced. */
        fun withOverrides(overrides: Map<String, String>): RoleModels =
            RoleModels(DEFAULT.ids.mapValues { (role, id) -> overrides[role.json]?.trim()?.takeIf { it.isNotEmpty() } ?: id })
    }
}

/** A picture for a vision model: its bytes and type (image/png, image/jpeg, image/gif or image/bmp). */
class Picture(val bytes: ByteArray, val mimeType: String)

/** One message of a chat: `system`, `user` or `assistant`, with pictures for a vision model. */
data class Message(val role: String, val text: String, val pictures: List<Picture> = emptyList()) {
    companion object {
        fun system(text: String) = Message("system", text)
        fun user(text: String, pictures: List<Picture> = emptyList()) = Message("user", text, pictures)
    }
}

/** The model that did a piece of work: its id, and the name Fornax4j gives it to show people when it said one. */
data class ModelName(val id: String, val title: String?) {
    /** What the UI shows: "Qwen3 4B Instruct 2507", or the id. */
    val shown: String get() = title ?: id
}

/** An answer, and the exact model that gave it. */
data class Done<T>(val value: T, val model: ModelName)

/** Whether Mail can use its models now, as Settings › On-device AI shows it. Holds nothing secret: no token, no URL. */
data class ModelsStatus(
    /** `running`, `not-running` or `needs-update`. */
    val state: String,
    /** The Fornax4j server's version, when running, also when that is too old for Mail ([stuck]). */
    val version: String?,
    val roles: List<RoleStatus>,
    /** When this was found out (epoch ms). */
    val checked: Long,
    /** Whether Mail started the server (its install's launcher, run by Mail): Settings says so. */
    val startedByMail: Boolean = false,
    /** Not running, and what someone can do about it is known ([Stuck.json]): `not-installed`, `too-old`, `not-started` or `not-here`. */
    val stuck: String? = null,
    /** When `too-old`: the oldest Fornax4j that will do. */
    val needs: String? = null,
    /** The version of Fornax4j installed, where its install says it; null where it doesn't (#752). */
    val installed: String? = null,
    /**
     * Whether a restart would bring a later Fornax4j that Mail uses: the one running is older than the one installed
     * ([installed]), too old for Mail or just older (#752). Settings offers Restart Fornax4j then.
     */
    val restart: Boolean = false,
) {
    companion object {
        const val RUNNING = "running"
        const val NOT_RUNNING = "not-running"
        const val NEEDS_UPDATE = "needs-update"
    }
}

/**
 * A role's model: its id, the name Fornax4j gives it ([title], once it has listed it), whether it is on this computer
 * for Fornax4j to run ([available]; null when that isn't known, with no server running) and whether it is loaded now.
 */
data class RoleStatus(
    val role: String, val model: String, val title: String?, val available: Boolean?, val loaded: Boolean,
    /** What it is to download, in bytes, where known. */
    val bytes: Long? = null,
    /** Being downloaded now, whoever asked for it. */
    val download: Downloading? = null,
    /** Its last download failed, and why; null while one runs and once the model is here. */
    val problem: DownloadProblem? = null,
)

/** How far a model's download is, in bytes; null where Fornax4j doesn't know yet. */
data class Downloading(val done: Long?, val total: Long?)

/** Why a model couldn't be downloaded, as far as someone can do something about it. */
enum class DownloadProblem(@get:JsonValue val json: String) {
    /** The site with the models couldn't be reached. */
    NETWORK("network"),
    NO_SPACE("no-space"),
    /** What came isn't the file that was published. */
    NOT_GENUINE("not-genuine"),
    /** This Fornax4j downloads for nobody (`--no-download-route`). */
    OFF("off"),
    FAILED("failed");

    companion object {
        /** By Fornax4j's error codes for a download ("Downloading a model" in its server guide); null for any other code. */
        fun of(code: String): DownloadProblem? = when (code) {
            "hub_unreachable", "hub_offline" -> NETWORK
            "insufficient_disk" -> NO_SPACE
            "checksum_mismatch" -> NOT_GENUINE
            "download_route_off" -> OFF
            "hub_access_denied", "hub_rate_limited", "hub_error", "cache_not_writable" -> FAILED
            else -> null
        }
    }
}

/** Why a model couldn't do the work, in words the UI can show. Never holds the token or the server's URL. */
sealed class ModelsException(message: String) : RuntimeException(message) {
    /** No Fornax4j server is running on this computer (or the one found has gone, or no longer takes Mail's token). */
    class NoServer(detail: String = "") : ModelsException("Mail’s AI needs Fornax4j running on this computer.${if (detail.isBlank()) "" else " ($detail)"}")
    /** The server running is of a newer Fornax4j line than this Mail uses. */
    class NeedsUpdate : ModelsException("Mail needs an update for this Fornax4j.")
    /** The model isn't on this computer (not downloaded), or the server won't load it. */
    class NotAvailable(val model: String) : ModelsException("The model $model isn’t on this computer. Get it in Fornax4j Studio’s Models window, or with fornax pull $model.")
    /** The server is busy, short of memory, or took too long ([timedOut]): worth asking again later. */
    class Busy(detail: String, val timedOut: Boolean = false) : ModelsException("Fornax4j is busy: $detail")
    /** What was sent is more than the model can read at once. */
    class TooLong(model: String) : ModelsException("The text was too long for $model.")
    /** Fornax4j can't download the model. */
    class NotDownloaded(val problem: DownloadProblem) : ModelsException("Fornax4j couldn’t download the model.")
    /** Anything else: a refused request, a failed model, an answer Mail couldn't read. */
    class Failed(detail: String) : ModelsException(detail)
}

/** Mail's local models. Each call blocks its thread; interrupting the thread cancels the request. */
interface Models {
    /**
     * Asks [role]'s chat model, holding its answer to [schema] (a JSON Schema object), and gives the answer parsed.
     * [name] names the schema, as OpenAI's `json_schema.name`.
     */
    fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String = "answer", priority: Priority = Priority.INTERACTIVE, maxTokens: Int? = null): Done<JsonNode>

    /** Embeds each text with the embedding model: one vector each, in order, normalised (a dot product is the cosine). */
    fun embed(texts: List<String>, priority: Priority = Priority.INTERACTIVE): Done<List<FloatArray>>

    /**
     * Whether the models can be used now; [check] finds the server again first instead of giving what was last found.
     * [start] finds it again too, and when none runs may start one, with the launcher Fornax4j's install names: ALLOWED,
     * Settings' Start Fornax4j and the service's first look; IF_CHANGED, its later ones. Otherwise none is started, so a
     * server someone stopped stays stopped.
     */
    fun status(check: Boolean = false, start: Start = Start.NEVER): ModelsStatus

    /**
     * Has Fornax4j download [role]'s model, or with [cancel] stop that and delete what came so far, and gives the status
     * after. Only when someone asks: it is gigabytes. It goes on by itself, in Fornax4j; [status] says how far it is, and
     * why it failed. One under way, whoever started it, is joined.
     */
    fun download(role: Role, cancel: Boolean = false): ModelsStatus = status()

    /**
     * What the server running is doing now, for the question before a restart (#752): null when none runs, or it
     * couldn't be asked.
     */
    fun activity(): Activity? = null
}

/**
 * What the Fornax4j server running is doing, as far as it says (#752): the models loaded and being downloaded, by
 * Fornax4j's names for them, and how many requests it is working on now, all apps' together ([working]; null when it
 * doesn't say).
 *
 * Spec gap (#752): Fornax4j says neither which apps use it nor whose work is whose. Wanted: GET /v1/clients (or the
 * registry, #1024's section 5, through a route) with each registered app's name and whether it is connected now, and
 * the work under way per app (`{"client": "Liberation Mail", "kind": "chat", "model": "...", "started": ...}`), so the
 * question can say "Fornax4j Studio is downloading Qwen3 8B" rather than counts.
 */
data class Activity(val loaded: List<String>, val downloading: List<String>, val working: Int?)

/** [models] with every call at [priority] or lower: the background queue's view. */
class AtPriority(private val models: Models, private val priority: () -> Priority) : Models by models {
    constructor(models: Models, priority: Priority) : this(models, { priority })
    private fun lower(p: Priority) = if (p == Priority.BACKGROUND || priority() == Priority.BACKGROUND) Priority.BACKGROUND else Priority.INTERACTIVE
    override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?) =
        models.chat(role, messages, schema, name, lower(priority), maxTokens)
    override fun embed(texts: List<String>, priority: Priority) = models.embed(texts, lower(priority))
}
