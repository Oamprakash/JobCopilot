package com.applycopilot.mcp

import com.applycopilot.Deps
import com.applycopilot.api.ApiException
import com.applycopilot.api.MIN_FEED_SCORE
import com.applycopilot.db.Applications
import com.applycopilot.db.EventTypes
import com.applycopilot.db.Events
import com.applycopilot.db.FeedRow
import com.applycopilot.db.JobDetail
import com.applycopilot.db.Jobs
import com.applycopilot.db.Matches
import com.applycopilot.db.Profiles
import com.applycopilot.db.Stages
import com.applycopilot.db.Tracker
import com.applycopilot.db.TrackerItem
import com.applycopilot.tailoring.InterviewPrep
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * TrulyApply's features as MCP tools, for the signed-in user the token belongs to. They call the same
 * repositories and services as the web app, so every rule (claim guard, free-plan limit, sensitive questions
 * never answered, never submitting anything) applies unchanged. Nothing here applies to a job: the user always
 * submits on the employer's site.
 */
object TrulyApplyTools {
    const val VERSION = "0.1.0"

    private const val INSTRUCTIONS =
        "TrulyApply is the user's job-search copilot: it matches jobs from company job boards to their resume, " +
            "tailors applications with a guard that never adds claims their resume doesn't back, and tracks applications. " +
            "Typical flow: get_matches → get_job → tailor_application → the user reviews, approves and submits on the " +
            "employer's site → update_tracker(stage=applied). Use get_tracker for follow-ups and interview_prep before " +
            "interviews. Never say an application was submitted unless the user says so: TrulyApply never submits."

    fun server(deps: Deps, log: (String, Throwable) -> Unit): McpServer = McpServer(
        name = "trulyapply",
        title = deps.config.appName,
        version = VERSION,
        instructions = INSTRUCTIONS,
        tools = tools(deps),
        // The app's own errors (no profile yet, free limit reached, not found...) are meant for the user.
        userMessage = { e ->
            when {
                e is ToolError -> e.message
                e is ApiException && e.status.value < 500 -> e.message
                else -> null
            }
        },
        log = log,
    )

    fun tools(deps: Deps): List<McpTool> {
        val web = deps.config.webBaseUrl.trimEnd('/')
        return listOf(
            McpTool(
                name = "get_matches",
                title = "Get my job matches",
                description = "The user's job matches from TrulyApply's daily feed, best first: each with its fit score (0-100), " +
                    "the reasons it fits, skills the job asks for that the user's profile lacks, location, and visa or " +
                    "relocation notes. Jobs come from company job boards and are matched to the user's resume and " +
                    "preferences once a day. Use when the user asks what jobs fit them or what's new.",
                inputSchema = schema {
                    string("status", "Which tab: new (not reviewed yet, default), saved, or skipped", enum = listOf("new", "saved", "skipped"))
                    integer("min_score", "Lowest fit score to include (default $MIN_FEED_SCORE for new, 0 for saved/skipped)", 0, 100)
                    integer("limit", "How many to return (default 10)", 1, 25)
                },
                readOnly = true,
            ) { userId, args ->
                val status = args.string("status")?.takeIf { it in setOf("new", "saved", "skipped") } ?: "new"
                val minScore = args.int("min_score", 0, 100) ?: if (status == "new") MIN_FEED_SCORE else 0
                val limit = args.int("limit", 1, 25) ?: 10
                val rows = deps.db.tx { c ->
                    requireProfile(c, userId, web)
                    Matches.feed(c, userId, status, minScore, limit)
                }.filter { !it.job.closed }
                if (rows.isEmpty()) {
                    ToolResult(
                        "No open $status matches" + (if (minScore > 0) " scoring $minScore or more" else "") + ". " +
                            "The feed is rebuilt daily; the user can widen their roles or locations under Preferences: $web/profile",
                    )
                } else {
                    ToolResult("${rows.size} $status match${if (rows.size == 1) "" else "es"}, best first:\n\n" + rows.joinToString("\n\n") { it.summary() })
                }
            },

            McpTool(
                name = "get_job",
                title = "Get a job",
                description = "Full details of one job: description, where to apply, visa and relocation notes, the user's fit " +
                    "score, whether an application is tailored, and its tracker stage. job_id comes from get_matches or get_tracker.",
                inputSchema = schema { string("job_id", "Job id from get_matches or get_tracker", required = true) },
                readOnly = true,
            ) { userId, args ->
                val jobId = args.jobId()
                deps.db.tx { c ->
                    val job = userJob(c, userId, jobId)
                    val score = matchScore(c, userId, jobId)
                    val application = Applications.find(c, userId, jobId)
                    val tracked = Tracker.find(c, userId, jobId)
                    ToolResult(
                        buildString {
                            appendLine(job.header())
                            score?.let { appendLine("Fit score: $it/100") }
                            appendLine("Apply at: ${job.applyUrl}")
                            appendLine("Application: " + (application?.let { "${it.status} (review: $web/apply/$jobId)" } ?: "not tailored yet"))
                            tracked?.let { appendLine("Tracker: ${it.stage}" + (it.appliedAt?.let { a -> ", applied ${a.day()}" } ?: "")) }
                            if (job.partial) appendLine("Note: the source gave only a summary of this job's description.")
                            appendLine()
                            append(job.description.take(MAX_DESCRIPTION))
                            if (job.description.length > MAX_DESCRIPTION) append("\n[…description shortened]")
                        },
                    )
                }
            },

            McpTool(
                name = "set_match_status",
                title = "Save or skip a match",
                description = "Move one of the user's matches to saved (to come back to), skipped (not interested), or back to new.",
                inputSchema = schema {
                    string("job_id", "Job id from get_matches", required = true)
                    string("status", "saved, skipped or new", required = true, enum = listOf("saved", "skipped", "new"))
                },
                readOnly = false,
                idempotent = true,
            ) { userId, args ->
                val jobId = args.jobId()
                val status = args.string("status")?.takeIf { it in setOf("saved", "skipped", "new") }
                    ?: throw ToolError("status must be saved, skipped or new.")
                deps.db.tx { c ->
                    if (!Matches.setStatus(c, userId, jobId, status)) throw ToolError("That job isn't one of the user's matches.")
                    val type = when (status) {
                        "saved" -> EventTypes.JOB_SAVED
                        "skipped" -> EventTypes.JOB_SKIPPED
                        else -> EventTypes.JOB_RESTORED
                    }
                    Events.record(c, userId, type, jobId, Events.data("via" to "mcp"))
                }
                ToolResult("Moved to $status.")
            },

            McpTool(
                name = "tailor_application",
                title = "Tailor an application",
                description = "Draft (or redraft) a tailored resume, cover letter and screening answers for one job, from the " +
                    "user's own profile. A guard removes any claim the resume doesn't back, and pay, visa and personal " +
                    "questions are left for the user. Free plans get a limited number of new applications a month. " +
                    "The user reviews, edits and approves it in TrulyApply; nothing is submitted.",
                inputSchema = schema { string("job_id", "Job id from get_matches or get_tracker", required = true) },
                readOnly = false,
                idempotent = false,
            ) { userId, args ->
                val jobId = args.jobId()
                deps.db.tx { c -> userJob(c, userId, jobId) }
                val stored = try {
                    deps.tailor.tailor(userId, jobId, null)
                } catch (e: ApiException) {
                    if (e.status.value == 402) runCatching { deps.db.tx { c -> Events.record(c, userId, EventTypes.TAILOR_LIMIT_REACHED, jobId) } }
                    throw e
                }
                deps.db.tx { c ->
                    Events.record(
                        c, userId, EventTypes.APPLICATION_TAILORED, jobId,
                        Events.data("generator" to stored.generator, "pastedDescription" to (stored.jobDescription != null), "via" to "mcp"),
                    )
                }
                val app = stored.content
                ToolResult(
                    buildString {
                        appendLine("Drafted. The user should review, edit and approve it here, then download the resume PDF: $web/apply/$jobId")
                        app.resume.summary?.takeIf { it.isNotBlank() }?.let { appendLine("\nSummary:\n$it") }
                        if (app.resume.skills.isNotEmpty()) appendLine("\nSkills, most relevant first: ${app.resume.skills.take(15).joinToString(", ")}")
                        if (app.coverLetter.isNotBlank()) appendLine("\nCover letter:\n${app.coverLetter}")
                        val answers = app.answers.filter { it.question.isNotBlank() }
                        if (answers.isNotEmpty()) {
                            appendLine("\nScreening answers:")
                            answers.forEach { a ->
                                appendLine("- ${a.question}")
                                appendLine("  " + if (a.needsUser || a.answer.isBlank()) "(left for the user to answer${a.note?.let { n -> ": $n" } ?: ""})" else a.answer)
                            }
                        }
                        if (stored.removed.isNotEmpty()) {
                            appendLine("\nThe guard removed ${stored.removed.size} claim(s) the profile doesn't back:")
                            stored.removed.take(10).forEach { appendLine("- $it") }
                        }
                    }.trimEnd(),
                )
            },

            McpTool(
                name = "get_tracker",
                title = "Get my application tracker",
                description = "The user's tracked jobs: stage (saved, applied, interview, offer, rejected, withdrawn), applied " +
                    "date, follow-up date and notes. Use to see what's in progress or which follow-ups are due.",
                inputSchema = schema {
                    string("stage", "Only jobs at this stage", enum = Stages.all)
                    boolean("follow_ups_due", "Only jobs whose follow-up date has passed")
                },
                readOnly = true,
            ) { userId, args ->
                val stage = args.string("stage")?.takeIf { it in Stages.all }
                val dueOnly = args.bool("follow_ups_due") == true
                val now = Instant.now()
                val items = deps.db.tx { c -> Tracker.list(c, userId) }
                    .filter { stage == null || it.stage == stage }
                    .filter { !dueOnly || it.due(now) }
                if (items.isEmpty()) {
                    ToolResult("Nothing in the tracker" + (stage?.let { " at stage $it" } ?: "") + (if (dueOnly) " with a follow-up due" else "") + ".")
                } else {
                    val counts = items.groupingBy { it.stage }.eachCount().entries.joinToString(", ") { "${it.value} ${it.key}" }
                    ToolResult("${items.size} tracked job(s): $counts. Tracker: $web/tracker\n\n" + items.take(50).joinToString("\n\n") { it.summary(now) })
                }
            },

            McpTool(
                name = "update_tracker",
                title = "Update the tracker",
                description = "Add a job to the user's tracker or update it: set its stage, set a follow-up a number of days " +
                    "from now (0 clears it), or add a note. Setting stage=applied records today as the applied date and a " +
                    "follow-up a week out. Only mark a job applied when the user says they submitted it.",
                inputSchema = schema {
                    string("job_id", "Job id from get_matches or get_tracker", required = true)
                    string("stage", "New stage", enum = Stages.all)
                    integer("follow_up_in_days", "Follow up this many days from now; 0 clears the follow-up", 0, 90)
                    string("note", "A note to add (kept with earlier notes)")
                },
                readOnly = false,
                idempotent = false,
            ) { userId, args ->
                val jobId = args.jobId()
                val stage = args.string("stage")?.let { s -> s.takeIf { it in Stages.all } ?: throw ToolError("stage must be one of ${Stages.all.joinToString()}.") }
                val days = args.int("follow_up_in_days", 0, 90)
                val note = args.string("note", 1000)
                if (stage == null && days == null && note == null) throw ToolError("Give a stage, follow_up_in_days or a note.")
                val item = deps.db.tx { c ->
                    userJob(c, userId, jobId)
                    val before = Tracker.find(c, userId, jobId)
                    if (stage == "applied" && before?.stage != "applied") {
                        Tracker.markApplied(c, userId, jobId)
                        Events.record(c, userId, EventTypes.MARKED_APPLIED, jobId, Events.data("via" to "mcp"))
                    } else if (before == null) {
                        Tracker.add(c, userId, jobId, stage ?: "saved")
                        Events.record(c, userId, EventTypes.TRACKER_STAGE, jobId, Events.data("stage" to (stage ?: "saved"), "via" to "mcp"))
                    } else if (stage != null && stage != before.stage) {
                        Events.record(c, userId, EventTypes.TRACKER_STAGE, jobId, Events.data("from" to before.stage, "stage" to stage, "via" to "mcp"))
                    }
                    val current = Tracker.find(c, userId, jobId)!!
                    val notes = note?.let { n ->
                        val line = "${LocalDate.now(ZoneOffset.UTC)}: $n"
                        (if (current.notes.isBlank()) line else "${current.notes}\n$line").takeLast(5000)
                    }
                    Tracker.update(
                        c, userId, jobId,
                        stage = stage?.takeIf { it != current.stage },
                        followUpAt = days?.takeIf { it > 0 }?.let { Instant.now().plus(Duration.ofDays(it.toLong())) },
                        clearFollowUp = days == 0,
                        notes = notes,
                    )
                    Tracker.find(c, userId, jobId)!!
                }
                ToolResult("Updated.\n\n" + item.summary(Instant.now()))
            },

            McpTool(
                name = "interview_prep",
                title = "Interview prep",
                description = "Likely interview questions for one of the user's jobs, each with why it's asked, a tip, and " +
                    "talking points taken word for word from the user's resume, plus skills the job asks for that the " +
                    "profile lacks. Returns saved prep if there is some; set regenerate to make new prep (limited per day).",
                inputSchema = schema {
                    string("job_id", "Job id from get_tracker or get_matches", required = true)
                    boolean("regenerate", "Make new prep even if some is saved")
                },
                readOnly = false,
                idempotent = false,
            ) { userId, args ->
                val jobId = args.jobId()
                val saved = deps.db.tx { c ->
                    userJob(c, userId, jobId)
                    deps.interviewPrep.find(c, userId, jobId)
                }
                val prep = if (saved != null && args.bool("regenerate") != true) saved.first else deps.interviewPrep.generate(userId, jobId).first
                ToolResult(prep.render())
            },
        )
    }

    private const val MAX_DESCRIPTION = 8000

    private fun requireProfile(c: Connection, userId: UUID, web: String) {
        if (Profiles.latest(c, userId) == null) throw ToolError("The user hasn't set up their TrulyApply profile yet. They can upload their resume at $web/onboarding")
    }

    /** A job the user has a link to (a match, an application or a tracker entry); other jobs stay private. */
    private fun userJob(c: Connection, userId: UUID, jobId: UUID): JobDetail {
        val linked = matchScore(c, userId, jobId) != null || Applications.find(c, userId, jobId) != null || Tracker.find(c, userId, jobId) != null
        val job = if (linked) Jobs.find(c, jobId) else null
        return job ?: throw ToolError("No job with that id among the user's matches, applications or tracker.")
    }

    private fun matchScore(c: Connection, userId: UUID, jobId: UUID): Int? =
        c.prepareStatement("SELECT score FROM matches WHERE user_id = ? AND job_id = ?").use { st ->
            st.setObject(1, userId)
            st.setObject(2, jobId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else null }
        }

    private fun Instant.day() = toString().take(10)

    private fun notes(visa: String?, relocation: Boolean) = listOfNotNull(
        when (visa) {
            "offered" -> "visa sponsorship offered"
            "not_offered" -> "no visa sponsorship"
            else -> null
        },
        "relocation support".takeIf { relocation },
    )

    private fun JobDetail.header(): String {
        val extra = notes(visa, relocation)
        return "$title at $company · $location${if (remote) " (remote)" else ""}" +
            (postedAt?.let { " · posted ${it.day()}" } ?: "") +
            (if (extra.isEmpty()) "" else " · ${extra.joinToString(", ")}") +
            (if (closed) " · CLOSED" else "")
    }

    private fun FeedRow.summary(): String = buildString {
        append("[$score] ${job.header()}")
        append("\n  job_id: ${job.id}")
        if (reasons.isNotEmpty()) append("\n  Why: ${reasons.joinToString("; ")}")
        if (missingSkills.isNotEmpty()) append("\n  Missing: ${missingSkills.joinToString(", ")}")
    }

    private fun TrackerItem.due(now: Instant) = followUpAt != null && !followUpAt.isAfter(now) && stage in Stages.open

    private fun TrackerItem.summary(now: Instant): String = buildString {
        append("${stage.uppercase()} · $title at $company")
        if (location.isNotBlank()) append(" · $location")
        if (closed) append(" · posting closed")
        append("\n  job_id: $jobId")
        appliedAt?.let { append("\n  Applied: ${it.day()}") }
        followUpAt?.let { append("\n  Follow up: ${it.day()}${if (due(now)) " (due)" else ""}") }
        applicationStatus?.let { append("\n  Application: $it") }
        if (notes.isNotBlank()) append("\n  Notes: ${notes.takeLast(500)}")
    }

    private fun InterviewPrep.render(): String = buildString {
        questions.forEachIndexed { i, q ->
            if (i > 0) append("\n\n")
            append("${i + 1}. ${q.question}")
            if (q.why.isNotBlank()) append("\n   Why: ${q.why}")
            q.points.forEach { p -> append("\n   - ${p.text} (${p.role})") }
            if (q.tip.isNotBlank()) append("\n   Tip: ${q.tip}")
        }
        if (gaps.isNotEmpty()) append("\n\nAsked for but not on the profile (prepare an honest answer): ${gaps.joinToString(", ")}")
    }.ifBlank { "No interview questions could be prepared for this job." }
}
