package dev.miubridge.core

import org.json.JSONArray
import org.json.JSONObject

/** What MCP clients get: the phone tools plus the shared app manuals, listed in the instructions. */
class BridgeTools(private val context: android.content.Context, private val phone: CommandHandler, private val skills: Skills) : CommandHandler {
    private val scripts = ScriptRunner(context, this)

    private val skillSpecs = mapOf(
        "phone_skills" to CommandSpec("List the apps agents have notes on: name, description and the packages each covers. An app nobody has used yet has none."),
        "phone_skill_read" to CommandSpec(
            "Read the notes on an app before using it: how its screens are organized, known pitfalls, and facts other agents " +
                "learned on this phone.",
            required = mapOf("name" to Param("string", "Skill name from phone_skills, e.g. wechat.")),
            optional = mapOf("file" to Param("string", "A file under the skill's references/ the manual points to, e.g. references/send-moments.md.")),
        ),
        "phone_skill_learn" to CommandSpec(
            "Record one fact you learned about an app on this phone, so the next agent knows it: a screen, an entry point, " +
                "a coordinate, a pitfall. Write a fact, not an instruction, in one line. Never record chat contents, names of " +
                "people, codes or other private data.",
            required = mapOf(
                "name" to Param("string", "Skill name, e.g. wechat. For an app without a manual, a new lowercase-hyphen name."),
                "fact" to Param("string", "One line, at most 300 characters."),
            ),
            optional = mapOf(
                "description" to Param("string", "Only when creating a new skill: the app's name, package and what it is for."),
                "replaces" to Param("string", "To correct an earlier fact: a distinctive part of its text. That fact is removed and this one takes its place."),
            ),
        ),
        "phone_skill_forget" to CommandSpec(
            "Remove one learned fact that turned out wrong or out of date (the app changed, a coordinate moved), so it stops " +
                "misleading the next agent. To replace it with the right fact, use phone_skill_learn with `replaces` instead.",
            required = mapOf(
                "name" to Param("string", "Skill name, e.g. wechat."),
                "fact" to Param("string", "A distinctive part of the fact's text; it must match exactly one fact."),
            ),
        ),
    )

    private val notificationSpec = CommandSpec(
        "The phone's notifications since you last asked, oldest first, kept on the phone until read: which app, title, " +
            "text, when (posted_at, ms since 1970). Pass `after` the largest seq you have handled and the `boot` you were " +
            "given; what you have handled is then dropped. A different boot means the list started over: take it from the " +
            "start. `update` marks a notification posted again with new words (it replaces the one not yet read); `ongoing` " +
            "marks one the app keeps up (a download, a ride, music). Left out: Miu Bridge's own, group summaries, ones with " +
            "no words, and a repeat with the same words. One notification is given at most once a minute; faster updates " +
            "wait (`held`) and its latest words come then. `dropped` counts ones lost because more than " +
            "${dev.miubridge.phone.NotificationQueue.CAP} were waiting. `access` false: the owner has not granted Miu Bridge " +
            "notification access, and nothing is recorded. Does not touch the screen.",
        optional = mapOf(
            "after" to Param("integer", "The largest seq already handled; 0 or left out for everything waiting."),
            "boot" to Param("string", "The boot from your last answer."),
            "wait_ms" to Param("integer", "If nothing is waiting, wait up to this long for one (at most 25000)."),
        ),
        timeoutMs = 35_000,
        exclusive = false,
    )

    /** Set by the app; the feedback tool exists only while it is open. */
    var feedback: FeedbackBox? = null
    private val feedbackOpen get() = feedback?.open == true

    private val feedbackSpec = CommandSpec(
        "Tell the makers of Miu Bridge that a tool did not behave as its description says: it did something else, " +
            "or it reported success but the result was wrong. Not for your own mistakes, and not for an app on the phone " +
            "behaving oddly. Describe only the tool's behaviour: never copy screen text, messages, names, codes or other " +
            "private data. The owner can read every note in the app.",
        required = mapOf(
            "expected" to Param("string", "What you expected the tool to do, from its description. At most $FEEDBACK_CHARS characters."),
            "happened" to Param("string", "What it did instead. At most $FEEDBACK_CHARS characters."),
        ),
    )

    override fun specs(): Map<String, CommandSpec> = phone.specs() + skillSpecs + (ScriptRunner.TOOL to ScriptRunner.SPEC) + (NOTIFICATIONS to notificationSpec) +
        (if (feedbackOpen) mapOf(FEEDBACK to feedbackSpec) else emptyMap())

    override fun guideMarkdown(): String = phone.guideMarkdown() + "\n\n" + ScriptRunner.GUIDE + "\n\n" + """
        ## When something goes wrong

        An error ends with `[code: …]` (also `structuredContent.code`; in a script, `e.code`). Go by the code, not the wording:
        - `not_found`: no such element, or a ref that is gone. `ambiguous`: several match; add ` >> nth=N`.
          `not_actionable`: disabled or off screen. `wait_timeout`: it never appeared.
        - `phone_locked`: on Android 12 and earlier the owner must unlock the phone first.
        - `display_not_ready`, `helper_failed`, `reader_unavailable`: the phone's side is not up. `phone_status` says what
          state it is in without touching anything.
        - `quota_exceeded`: this phone's monthly allowance of calls through the relay is used up. Calls on the phone's
          own Wi-Fi are not counted.
        - `script_error`: the script's own mistake or its time limit. A script stopped by a failed tool call carries
          that call's code.
        - `timeout`, or no answer at all: the action may or may not have happened. Any tool takes an optional
          `request_id` (a string you make up, new for each action); the same call sent again with the same id returns
          the first answer and does nothing twice. The SDKs do this for you.

        A result with `restarted: true` means the background display was restarted and the apps on it closed. That is
        not a crash: launch again.

        ## App notes

        Agents keep notes on the apps of this phone. Read an app's notes with `phone_skill_read` before using it.
        When you find out something that would have saved you steps, record it with `phone_skill_learn`; when a note
        turns out wrong, correct it with `replaces`, or remove it with `phone_skill_forget`.

    """.trimIndent() + skills.index().let { if (it.isEmpty()) "" else "\n$it\n" } + "\n" + (if (feedbackOpen) FEEDBACK_GUIDE + "\n\n" else "") +
        "The same tools can be called from scripts in your own sandbox with the SDK at ${dev.miubridge.server.Account(context).baseUrl}/sdk/, using the address and token you connected with."

    /** Told about every finished call, from any transport (the opt-in experience improvement program listens). */
    var onCall: ((name: String, params: JSONObject, result: CommandResult, ms: Long) -> Unit)? = null

    override suspend fun invoke(name: String, params: JSONObject): CommandResult {
        val start = android.os.SystemClock.elapsedRealtime()
        val result = dispatch(name, params)
        // Reading notifications is a reader polling, not an agent using the phone: not counted.
        if (name != NOTIFICATIONS) runCatching { onCall?.invoke(name, params, result, android.os.SystemClock.elapsedRealtime() - start) }
        return result
    }

    private suspend fun dispatch(name: String, params: JSONObject): CommandResult = try {
        when (name) {
            "phone_skills" -> CommandResult.Ok(JSONObject().put("skills", JSONArray().apply {
                skills.list().forEach { put(JSONObject().put("name", it.name).put("description", it.description).put("packages", JSONArray(it.packages))) }
            }))
            "phone_skill_read" -> CommandResult.Ok(JSONObject().put("skill", skills.read(params.getString("name"), params.optString("file").ifBlank { null })))
            "phone_skill_learn" -> CommandResult.Ok(JSONObject().put("done",
                skills.learn(params.getString("name"), params.getString("fact"), params.optString("description").ifBlank { null },
                    params.optString("replaces").ifBlank { null })))
            "phone_skill_forget" -> CommandResult.Ok(JSONObject().put("done", skills.forget(params.getString("name"), params.getString("fact"))))
            NOTIFICATIONS -> CommandResult.Ok(dev.miubridge.phone.NotificationQueue.get(context).take(context,
                params.optLong("after", 0L), params.optString("boot"), params.optLong("wait_ms", 0L).coerceIn(0L, 25_000L)))
            FEEDBACK -> {
                val box = feedback?.takeIf { it.open } ?: return CommandResult.Error("unknown command $name", "unknown_tool")
                val expected = params.getString("expected").trim()
                val happened = params.getString("happened").trim()
                require(expected.isNotEmpty() && happened.isNotEmpty()) { "expected and happened must not be empty" }
                require(expected.length <= FEEDBACK_CHARS && happened.length <= FEEDBACK_CHARS) { "expected and happened are at most $FEEDBACK_CHARS characters each" }
                box.submit(expected, happened)
                CommandResult.Ok(JSONObject().put("done", "noted; the owner can read it in the app, and it is sent with their usage data"))
            }
            ScriptRunner.TOOL -> scripts.run(params.getString("code")).let { r ->
                val payload = JSONObject().put("output", r.output)
                if (r.images.isNotEmpty()) payload.put("screenshots", r.images.size)
                // A failed script still reports what it printed and how far it got: its earlier tool calls did happen.
                if (r.error == null) CommandResult.Ok(payload, r.images)
                else CommandResult.Error("Script error after ${r.calls} successful call(s), which are not undone: ${r.error}\n${r.output}".trim(), r.code ?: "script_error")
            }
            else -> phone.invoke(name, params)
        }
    } catch (e: IllegalArgumentException) {
        CommandResult.Error(e.message ?: "bad arguments", "bad_request")
    } catch (e: org.json.JSONException) {
        CommandResult.Error("missing argument: ${e.message}", "bad_request")
    }

    private companion object {
        const val FEEDBACK = "phone_feedback"
        const val NOTIFICATIONS = "phone_notifications"
        const val FEEDBACK_CHARS = 1000
        val FEEDBACK_GUIDE = """
            ## When a tool surprises you

            If a tool does something other than its description says, or reports success while the result is wrong,
            say so with `phone_feedback`: what you expected and what happened. Not for your own mistakes, and never
            with screen contents or private data.
        """.trimIndent()
    }
}
